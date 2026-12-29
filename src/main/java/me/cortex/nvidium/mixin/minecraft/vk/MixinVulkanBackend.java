package me.cortex.nvidium.mixin.minecraft.vk;

import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import me.cortex.nvidium.backend.vk.VkDeviceBootstrap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Device bootstrap. The private static {@code createDevice(FeatureSet, VulkanPhysicalDevice)} turns its
 * feature set into {@code VkDeviceCreateInfo}, so handing it a larger set is all that is needed.
 */
@Mixin(VulkanBackend.class)
public class MixinVulkanBackend {
    @ModifyVariable(
            method =
                    "createDevice(Lcom/mojang/renderpearl/backend/vulkan/init/FeatureSet;Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;)Lorg/lwjgl/vulkan/VkDevice;",
            at = @At("HEAD"),
            argsOnly = true)
    private static FeatureSet nvidium$extendDeviceCreation(
            FeatureSet enabled, FeatureSet original, VulkanPhysicalDevice physicalDevice) {
        return VkDeviceBootstrap.extendDeviceCreation(physicalDevice, enabled);
    }

    @Inject(
            method =
                    "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
            at = @At("RETURN"))
    private void nvidium$onDeviceCreated(
            String applicationName,
            int applicationVersion,
            GpuDebugOptions debugOptions,
            CallbackInfoReturnable<GpuDevice> cir) {
        VkDeviceBootstrap.onDeviceCreated(cir.getReturnValue());
    }
}
