package me.cortex.nvidium.mixin.minecraft.gl;

import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.backend.opengl.GlBackend;
import com.mojang.renderpearl.backend.opengl.GlDevice;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.backend.gl.GlRenderBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(GlDevice.class)
public class MixinGlDevice {
    @Inject(
            method = "<init>",
            at =
                    @At(
                            value = "INVOKE",
                            target = "Lorg/lwjgl/opengl/GL;createCapabilities()Lorg/lwjgl/opengl/GLCapabilities;",
                            shift = At.Shift.AFTER),
            remap = false)
    private void init(GlBackend glBackend, GpuDebugOptions debugOptions, CallbackInfo ci) {
        Nvidium.initBackend(GlRenderBackend.tryCreate());
    }
}
