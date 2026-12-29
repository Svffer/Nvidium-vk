package me.cortex.nvidium.backend;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * What a terrain program is compiled for besides the configuration: the layer and which textures of the
 * game's render pass its fragment shader reads.
 *
 * @param mode the layer
 * @param skyInFog "improved fog": distant terrain fades into the sky behind it, not into the fog colour
 * @param cloudsInFog the same with the clouds in front of that sky
 * @param waterMask fragments behind the water mask (water inside boats) are dropped
 */
public record TerrainVariant(LayerMode mode, boolean skyInFog, boolean cloudsInFog, boolean waterMask) {
    /**
     * @param passTextures names of what the game has set on the pass; it sets the fog textures only when the
     *     video settings ask for them
     */
    public static TerrainVariant of(LayerMode mode, Set<String> passTextures, boolean fog, boolean waterMask) {
        boolean sky = fog && !mode.isAlphaOnly() && passTextures.contains("SkySampler");
        return new TerrainVariant(mode, sky, sky && passTextures.contains("CloudsSampler"), waterMask);
    }

    /** Names of the pass textures the program reads; see {@link TextureSlot#MOJANG_SAMPLERS}. */
    public List<String> passTextures() {
        List<String> names = new ArrayList<>();
        if (mode == LayerMode.OIT_TRANSMITTANCE || mode == LayerMode.OIT_ACCUMULATE) {
            names.add("DepthBoundsSampler");
        }
        if (mode == LayerMode.OIT_ACCUMULATE) {
            names.add("Bins0");
            names.add("Bins1");
        }
        if (skyInFog) {
            names.add("SkySampler");
        }
        if (cloudsInFog) {
            names.add("CloudsSampler");
            names.add("CloudsDepthSampler");
        }
        if (waterMask) {
            names.add("WaterMaskSampler");
        }
        return names;
    }
}
