package me.cortex.nvidium.mixin.minecraft;

import com.mojang.renderpearl.backend.api.GpuDeviceBackend;
import com.mojang.renderpearl.frontend.FrontendGpuDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** {@code RenderSystem.getDevice()} wraps the real backend ({@code GlDevice} or {@code VulkanDevice}). */
@Mixin(FrontendGpuDevice.class)
public interface FrontendGpuDeviceAccessor {
    @Accessor("backend")
    GpuDeviceBackend nvidium$getBackend();
}
