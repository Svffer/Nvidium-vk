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
    public static final int BINS_0 = 4;
    public static final int BINS_1 = 5;
    public static final int WATER_MASK = 6;
    public static final int SKY = 7;
    public static final int CLOUDS = 8;
    public static final int CLOUDS_DEPTH = 9;

    /** One more than the highest slot. */
    public static final int COUNT = 10;

    /**
     * Samplers that Mojang's shader includes and nvidium's terrain shaders declare without a binding, by name.
     * The same names are the keys of the textures the game sets on its render pass.
     */
    public static final Map<String, Integer> MOJANG_SAMPLERS = Map.of(
            "DepthBoundsSampler", DEPTH_BOUNDS,
            "Bins0", BINS_0,
            "Bins1", BINS_1,
            "WaterMaskSampler", WATER_MASK,
            "SkySampler", SKY,
            "CloudsSampler", CLOUDS,
            "CloudsDepthSampler", CLOUDS_DEPTH);

    /** Whether the slot holds an attachment written earlier in the same render pass, read at the same pixel only. */
    public static boolean isInputAttachment(int slot) {
        return slot == DEPTH_BOUNDS || slot == BINS_0 || slot == BINS_1;
    }
}
