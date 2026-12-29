package me.cortex.nvidium.mixin.minecraft.vk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.backend.api.RenderPassBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import me.cortex.nvidium.backend.vk.IRenderPassDescriptorHolder;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Remembers what the open render pass was begun with, so that nvidium can end it and begin it again. */
@Mixin(VulkanCommandEncoder.class)
public class MixinVulkanCommandEncoder implements IRenderPassDescriptorHolder {
    @Unique
    private @Nullable RenderPassDescriptor nvidium$openPass;

    @Inject(method = "createRenderPass", at = @At("HEAD"))
    private void nvidium$onBegin(RenderPassDescriptor descriptor, CallbackInfoReturnable<RenderPassBackend> cir) {
        nvidium$openPass = descriptor;
    }

    @Inject(method = "submitRenderPass", at = @At("RETURN"))
    private void nvidium$onEnd(CallbackInfo ci) {
        nvidium$openPass = null;
    }

    @Override
    public @Nullable RenderPassDescriptor nvidium$openPass() {
        return nvidium$openPass;
    }
}
