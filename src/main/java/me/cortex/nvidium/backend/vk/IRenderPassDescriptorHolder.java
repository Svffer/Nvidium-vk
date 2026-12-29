package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import org.jspecify.annotations.Nullable;

/** Implemented by Mojang's {@code VulkanCommandEncoder} through {@code MixinVulkanCommandEncoder}. */
public interface IRenderPassDescriptorHolder {
    /** The descriptor of the open render pass, or {@code null} outside of one. */
    @Nullable
    RenderPassDescriptor nvidium$openPass();
}
