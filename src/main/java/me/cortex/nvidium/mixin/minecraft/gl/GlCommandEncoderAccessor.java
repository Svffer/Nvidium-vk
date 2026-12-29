package me.cortex.nvidium.mixin.minecraft.gl;

import com.mojang.renderpearl.backend.opengl.GlCommandEncoder;
import com.mojang.renderpearl.backend.opengl.GlProgram;
import com.mojang.renderpearl.backend.opengl.GlRenderPipeline;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What the encoder believes is bound; it skips binding the same program or pipeline state again. */
@Mixin(GlCommandEncoder.class)
public interface GlCommandEncoderAccessor {
    @Accessor("lastProgram")
    void nvidium$setLastProgram(@Nullable GlProgram program);

    @Accessor("lastPipeline")
    void nvidium$setLastPipeline(@Nullable GlRenderPipeline pipeline);
}
