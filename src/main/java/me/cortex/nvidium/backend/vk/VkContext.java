package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import me.cortex.nvidium.mixin.minecraft.FrontendGpuDeviceAccessor;
import me.cortex.nvidium.mixin.minecraft.vk.VulkanCommandEncoderAccessor;
import org.jspecify.annotations.Nullable;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

/**
 * The handles nvidium needs from Mojang's Vulkan backend (the Vulkan frame-protocol notes). One per
 * {@code GpuDevice}; cheap to construct, holds no resources of its own.
 */
public final class VkContext {
    private final VulkanDevice device;
    private final VulkanCommandEncoder encoder;

    private VkContext(VulkanDevice device) {
        this.device = device;
        this.encoder = device.createCommandEncoder(); // the single encoder instance
    }

    /** @return the context, or {@code null} if {@code gpuDevice} is not backed by Vulkan */
    public static VkContext from(GpuDevice gpuDevice) {
        if (((FrontendGpuDeviceAccessor) gpuDevice).nvidium$getBackend() instanceof VulkanDevice vk) {
            return new VkContext(vk);
        }
        return null;
    }

    public VulkanDevice device() {
        return device;
    }

    public VkDevice vkDevice() {
        return device.vkDevice();
    }

    public VulkanCommandEncoder encoder() {
        return encoder;
    }

    private VulkanCommandEncoderAccessor encoderAccess() {
        return (VulkanCommandEncoderAccessor) (Object) encoder;
    }

    /**
     * The main command buffer of the submit being recorded, which Mojang's render passes record into as well.
     * Whether a pass is open on it is the caller's business, see {@link #openPass}.
     */
    public VkCommandBuffer commandBuffer() {
        return encoderAccess().nvidium$commandBuffer();
    }

    /** What the open Mojang render pass was begun with, or {@code null} if none is open. */
    public @Nullable RenderPassDescriptor openPass() {
        return ((IRenderPassDescriptorHolder) (Object) encoder).nvidium$openPass();
    }

    /** Debug name for a Vulkan object (RenderDoc, validation messages); a no-op unless Mojang's debug labels are on. */
    public void name(int objectType, long handle, String label) {
        device.instance().debug().setObjectName(vkDevice(), objectType, handle, label);
    }

    /** Index of the submit being recorded (Mojang increments it once per frame in {@code submit()}). */
    public long currentSubmitIndex() {
        return encoderAccess().nvidium$getCurrentSubmitIndex();
    }

    public long completedSubmitIndex() {
        return encoderAccess().nvidium$getCompletedSubmitIndex();
    }
}
