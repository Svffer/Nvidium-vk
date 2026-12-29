package me.cortex.nvidium.backend;

import java.util.Map;

/**
 * Texture slots of the terrain programs: texture units on OpenGL, descriptor bindings on Vulkan, where
 * number 2 is the scene uniform block.
 */
public final class TextureSlot {
    private TextureSlot() {}

    public static final int ATLAS = 0;
    public static final int LIGHTMAP = 1;
    public static final int DEPTH_BOUNDS = 3;
    public static final int COEFFICIENTS_0 = 4;
    public static final int COEFFICIENTS_1 = 5;

    /** One more than the highest slot. */
    public static final int COUNT = 6;

    /**
     * Samplers that Mojang's shader includes declare without a binding, by name. The same names are the keys
     * of the textures the game sets on its render pass.
     */
    public static final Map<String, Integer> MOJANG_SAMPLERS =
            Map.of("DepthBoundsSampler", DEPTH_BOUNDS, "Coeff0", COEFFICIENTS_0, "Coeff1", COEFFICIENTS_1);
}
