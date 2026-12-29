package me.cortex.nvidium.mixin.minecraft.gl;

import com.mojang.renderpearl.backend.opengl.GlCommandEncoder;
import com.mojang.renderpearl.backend.opengl.GlRenderPipeline;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What the encoder believes is bound; it skips binding the same pipeline again. */
@Mixin(GlCommandEncoder.class)
public interface GlCommandEncoderAccessor {
    @Accessor("lastPipeline")
    void nvidium$setLastPipeline(@Nullable GlRenderPipeline pipeline);
}
