package me.cortex.nvidium.mixin.minecraft;

import com.mojang.renderpearl.frontend.FrontendRenderPass;
import java.util.HashMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What the game has set on a render pass, by shader name; Mojang only hands it to the backend at draw time. */
@Mixin(FrontendRenderPass.class)
public interface FrontendRenderPassAccessor {
    @Accessor("uniforms")
    HashMap<String, Object> nvidium$getUniforms();
}
