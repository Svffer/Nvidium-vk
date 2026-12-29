package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.util.DevHooks;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTConservativeRasterization;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRFragmentShaderBarycentric;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.NVRepresentativeFragmentTest;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.lwjgl.vulkan.VkPhysicalDeviceFragmentShaderBarycentricFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceRepresentativeFragmentTestFeaturesNV;

/**
 * Device bootstrap. Mojang creates the {@code VkDevice} with a fixed set of
 * extensions and features; device features can only be enabled at creation, so
 * {@link me.cortex.nvidium.mixin.minecraft.vk.MixinVulkanBackend} calls {@link #extendDeviceCreation}
 * right before {@code vkCreateDevice} to add what nvidium's mesh-shader pipeline needs, each one only
 * if the physical device supports it. {@link #onDeviceCreated} then records the outcome.
 *
 * <p>Everything is probed the way Mojang does it ({@link VulkanFeature} over a
 * {@code VkPhysicalDeviceFeatures2} pNext chain), see the Vulkan frame-protocol notes.
 */
public final class VkDeviceBootstrap {
    private VkDeviceBootstrap() {}

    // --- feature structs ------------------------------------------------------------------------
    private static final VulkanPNextStruct MESH_SHADER_FEATURES =
            new VulkanPNextStruct(VkPhysicalDeviceMeshShaderFeaturesEXT.class);
    private static final VulkanPNextStruct BARYCENTRIC_FEATURES =
            new VulkanPNextStruct(VkPhysicalDeviceFragmentShaderBarycentricFeaturesKHR.class);
    private static final VulkanPNextStruct REPRESENTATIVE_FRAGMENT_TEST_FEATURES =
            new VulkanPNextStruct(VkPhysicalDeviceRepresentativeFragmentTestFeaturesNV.class);

    // --- required: without these the mesh-shader pipeline cannot be built --------------------------
    private static final VulkanFeature TASK_SHADER = new VulkanFeature(MESH_SHADER_FEATURES, "taskShader");
    private static final VulkanFeature MESH_SHADER = new VulkanFeature(MESH_SHADER_FEATURES, "meshShader");
    private static final VulkanFeature BUFFER_DEVICE_ADDRESS =
            new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress");
    private static final VulkanFeature STORAGE_BUFFER_8BIT =
            new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "storageBuffer8BitAccess");
    private static final VulkanFeature SHADER_INT8 =
            new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderInt8");
    private static final VulkanFeature SCALAR_BLOCK_LAYOUT =
            new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "scalarBlockLayout");
    private static final VulkanFeature STORAGE_BUFFER_16BIT =
            new VulkanFeature(VulkanFeatureSets.VK11_FEATURES_STRUCT, "storageBuffer16BitAccess");
    // The scene uniform block ends in uint16_t regionCount / uint8_t frameId (same packing as GL).
    private static final VulkanFeature UNIFORM_8BIT =
            new VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "uniformAndStorageBuffer8BitAccess");
    private static final VulkanFeature UNIFORM_16BIT =
            new VulkanFeature(VulkanFeatureSets.VK11_FEATURES_STRUCT, "uniformAndStorageBuffer16BitAccess");
    private static final VulkanFeature SHADER_INT64 =
            new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt64");
    private static final VulkanFeature SHADER_INT16 =
            new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16");
    // No geometry shaders are used, but the glslang bundled with LWJGL's shaderc declares the SPIR-V
    // `Geometry` capability for gl_PrimitiveID in mesh and fragment shaders (newer glslang uses
    // MeshShadingEXT); the device must then have geometryShader enabled or vkCreateShaderModule fails.
    private static final VulkanFeature GEOMETRY_SHADER =
            new VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "geometryShader");

    // --- optional: optimisations of the occlusion raster, one shader each -----------------------------
    private static final VulkanFeature FRAGMENT_SHADER_BARYCENTRIC =
            new VulkanFeature(BARYCENTRIC_FEATURES, "fragmentShaderBarycentric");
    private static final VulkanFeature REPRESENTATIVE_FRAGMENT_TEST =
            new VulkanFeature(REPRESENTATIVE_FRAGMENT_TEST_FEATURES, "representativeFragmentTest");

    private static @Nullable VkDeviceCapabilities capabilities;
    private static boolean meshShaderEnabled;
    private static @Nullable VkRenderBackend backend;

    /** The capabilities recorded for the live Vulkan device, or {@code null} on other backends. */
    public static @Nullable VkDeviceCapabilities capabilities() {
        return capabilities;
    }

    /**
     * Called by the mixin at the head of Mojang's private {@code createDevice(FeatureSet, VulkanPhysicalDevice)}.
     *
     * @param mojang what the game enables
     * @return the same plus what nvidium needs and the device has; this goes into {@code VkDeviceCreateInfo}
     */
    public static FeatureSet extendDeviceCreation(VulkanPhysicalDevice physicalDevice, FeatureSet mojang) {
        Set<String> deviceExtensions = new HashSet<>();
        Set<VulkanFeature> features = new HashSet<>();
        List<String> missing = new ArrayList<>();
        boolean hasMeshExt = physicalDevice.hasDeviceExtension(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
        boolean hasPushDescriptorExt =
                physicalDevice.hasDeviceExtension(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
        boolean hasBarycentricExt = physicalDevice.hasDeviceExtension(
                KHRFragmentShaderBarycentric.VK_KHR_FRAGMENT_SHADER_BARYCENTRIC_EXTENSION_NAME);
        boolean hasRepresentativeExt = physicalDevice.hasDeviceExtension(
                NVRepresentativeFragmentTest.VK_NV_REPRESENTATIVE_FRAGMENT_TEST_EXTENSION_NAME);
        boolean hasConservativeExt = physicalDevice.hasDeviceExtension(
                EXTConservativeRasterization.VK_EXT_CONSERVATIVE_RASTERIZATION_EXTENSION_NAME);

        try (MemoryStack stack = MemoryStack.stackPush()) {
            // Query every feature of interest in one vkGetPhysicalDeviceFeatures2 call. Extension
            // structs are only chained when the extension exists (chaining an unknown struct is invalid).
            VkPhysicalDeviceFeatures2 supported =
                    VkPhysicalDeviceFeatures2.calloc(stack).sType$Default();
            List<VulkanFeature> required = new ArrayList<>(List.of(
                    BUFFER_DEVICE_ADDRESS,
                    STORAGE_BUFFER_8BIT,
                    SHADER_INT8,
                    SCALAR_BLOCK_LAYOUT,
                    STORAGE_BUFFER_16BIT,
                    UNIFORM_8BIT,
                    UNIFORM_16BIT,
                    SHADER_INT64,
                    SHADER_INT16,
                    GEOMETRY_SHADER));
            if (hasMeshExt) {
                required.add(TASK_SHADER);
                required.add(MESH_SHADER);
            } else {
                missing.add(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
            }
            if (!hasPushDescriptorExt) {
                missing.add(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            }
            List<VulkanFeature> optional = new ArrayList<>();
            if (hasBarycentricExt) optional.add(FRAGMENT_SHADER_BARYCENTRIC);
            if (hasRepresentativeExt) optional.add(REPRESENTATIVE_FRAGMENT_TEST);
            for (VulkanFeature f : required) f.struct().findOrCreateStructInPNextChain(supported, stack);
            for (VulkanFeature f : optional) f.struct().findOrCreateStructInPNextChain(supported, stack);
            VK12.vkGetPhysicalDeviceFeatures2(physicalDevice.vkPhysicalDevice(), supported);

            boolean allRequired = true;
            for (VulkanFeature f : required) {
                if (f.get(supported)) {
                    features.add(f);
                } else {
                    allRequired = false;
                    missing.add(f.name());
                }
            }
            meshShaderEnabled = hasMeshExt && hasPushDescriptorExt && allRequired;
            if (meshShaderEnabled) {
                deviceExtensions.add(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME);
                deviceExtensions.add(KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            }

            boolean barycentric = hasBarycentricExt && FRAGMENT_SHADER_BARYCENTRIC.get(supported);
            if (barycentric) {
                deviceExtensions.add(KHRFragmentShaderBarycentric.VK_KHR_FRAGMENT_SHADER_BARYCENTRIC_EXTENSION_NAME);
                features.add(FRAGMENT_SHADER_BARYCENTRIC);
            }
            boolean representative = hasRepresentativeExt && REPRESENTATIVE_FRAGMENT_TEST.get(supported);
            if (representative) {
                deviceExtensions.add(NVRepresentativeFragmentTest.VK_NV_REPRESENTATIVE_FRAGMENT_TEST_EXTENSION_NAME);
                features.add(REPRESENTATIVE_FRAGMENT_TEST);
            }
            if (hasConservativeExt) {
                deviceExtensions.add(EXTConservativeRasterization.VK_EXT_CONSERVATIVE_RASTERIZATION_EXTENSION_NAME);
            }

            VkDeviceCapabilities.MeshShaderLimits limits = hasMeshExt ? queryMeshLimits(physicalDevice, stack) : null;

            capabilities = new VkDeviceCapabilities(
                    hasMeshExt && TASK_SHADER.get(supported) && MESH_SHADER.get(supported),
                    BUFFER_DEVICE_ADDRESS.get(supported),
                    SHADER_INT64.get(supported),
                    SHADER_INT16.get(supported),
                    SHADER_INT8.get(supported),
                    STORAGE_BUFFER_8BIT.get(supported),
                    STORAGE_BUFFER_16BIT.get(supported),
                    SCALAR_BLOCK_LAYOUT.get(supported),
                    barycentric,
                    representative,
                    hasConservativeExt,
                    limits,
                    List.copyOf(missing));
        }
        return mojang.composite(new FeatureSet("nvidium", deviceExtensions, features));
    }

    /**
     * Called by the mixin at the head of {@code VulkanDevice.close()}: queues the backend's teardown into the
     * encoder's destruction queue, which Mojang drains right after (world unload without leaks).
     */
    public static void onDeviceClosing() {
        if (backend != null) {
            backend.close();
            backend = null;
            Nvidium.backend = null;
            Nvidium.IS_ENABLED = false;
        }
    }

    private static VkDeviceCapabilities.MeshShaderLimits queryMeshLimits(
            VulkanPhysicalDevice physicalDevice, MemoryStack stack) {
        VkPhysicalDeviceMeshShaderPropertiesEXT mesh =
                VkPhysicalDeviceMeshShaderPropertiesEXT.calloc(stack).sType$Default();
        VkPhysicalDeviceProperties2 props =
                VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(mesh);
        VK12.vkGetPhysicalDeviceProperties2(physicalDevice.vkPhysicalDevice(), props);
        return new VkDeviceCapabilities.MeshShaderLimits(
                mesh.maxTaskWorkGroupTotalCount(),
                mesh.maxTaskWorkGroupInvocations(),
                mesh.maxTaskPayloadSize(),
                mesh.maxMeshWorkGroupInvocations(),
                mesh.maxMeshOutputVertices(),
                mesh.maxMeshOutputPrimitives(),
                mesh.maxPreferredTaskWorkGroupInvocations(),
                mesh.maxPreferredMeshWorkGroupInvocations(),
                mesh.prefersLocalInvocationVertexOutput(),
                mesh.prefersLocalInvocationPrimitiveOutput());
    }

    /**
     * Called by the mixin when Mojang's {@code createDevice} returns. Creates the Vulkan render backend and
     * enables nvidium through {@link Nvidium#initBackend} when every requirement is met, exactly as
     * the GL device mixin does for OpenGL.
     */
    public static void onDeviceCreated(GpuDevice device) {
        VkDeviceCapabilities caps = capabilities;
        if (caps == null) {
            Nvidium.LOGGER.warn("Vulkan device created without nvidium's bootstrap hook; disabling nvidium");
            Nvidium.initBackend(null);
            return;
        }
        VkContext ctx = VkContext.from(device);
        if (caps.meetsRequirements() && meshShaderEnabled && ctx != null) {
            Nvidium.LOGGER.info(
                    "Vulkan device: VK_EXT_mesh_shader, bufferDeviceAddress, int64/int16/int8, 8/16-bit storage, "
                            + "scalarBlockLayout; optional: barycentric={}, representativeFragmentTest={}, "
                            + "conservativeRasterization={}",
                    caps.fragmentShaderBarycentric(),
                    caps.representativeFragmentTest(),
                    caps.conservativeRasterization());
            Nvidium.LOGGER.info("Mesh shader limits: {}", caps.meshLimits());
            if (Boolean.getBoolean("nvidium.vkSelfTest")) {
                DevHooks.invoke(
                        "me.cortex.nvidium.backend.vk.VkSelfTest",
                        "run",
                        new Class<?>[] {GpuDevice.class, VkDeviceCapabilities.class},
                        device,
                        caps);
            }
            backend = new VkRenderBackend(ctx, caps);
            Nvidium.initBackend(backend);
        } else {
            Nvidium.LOGGER.warn(
                    "Not all requirements met for nvidium on Vulkan, missing: {}{}",
                    caps.missing(),
                    meshShaderEnabled ? "" : " (VK_EXT_mesh_shader not enabled on the device)");
            Nvidium.initBackend(null);
        }
    }
}
