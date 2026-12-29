package me.cortex.nvidium.sodiumCompat;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.config.StatisticsLoggingLevel;
import me.cortex.nvidium.config.TranslucencySortingLevel;
import me.cortex.nvidium.util.GlslPreprocessor;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.resources.Identifier;

public class ShaderLoader {
    public static String parse(Identifier path) {
        return parse(path, ShaderDefines.builder());
    }

    public static String parse(Identifier path, ShaderDefines.Builder builder) {
        return parse(path, builder, LayerMode.OPAQUE);
    }

    /** Source of a terrain shader for draws in the given layer. */
    public static String parse(Identifier path, LayerMode mode) {
        return parse(path, ShaderDefines.builder(), mode);
    }

    private static String parse(Identifier path, ShaderDefines.Builder builder, LayerMode mode) {
        defineLayer(builder, mode);

        if (Nvidium.IS_DEBUG) {
            builder.define("DEBUG");
        }

        // The later order-independent stages draw what the first one has already counted.
        boolean statistics = !mode.isOit() || mode == LayerMode.OIT_DEPTH_BOUNDS;
        for (int i = 1; statistics && i <= Nvidium.config.statistics_level.ordinal(); i++) {
            builder.define("STATISTICS_" + StatisticsLoggingLevel.values()[i].name());
        }

        if (!mode.isOit()) { // order-independent stages neither sort nor need sorted quads
            if (Nvidium.config.translucency_sorting_level.ordinal() >= TranslucencySortingLevel.SECTIONS.ordinal()) {
                builder.define("TRANSLUCENCY_SORTING_SECTIONS");
            }
            if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.QUADS) {
                builder.define("TRANSLUCENCY_SORTING_QUADS");
            }
            if (Nvidium.config.translucency_sorting_level == TranslucencySortingLevel.SODIUM) {
                builder.define("TRANSLUCENCY_SORTING_SODIUM");
            }
        }

        if (Nvidium.config.render_fog) {
            builder.define("RENDER_FOG");
        }

        if (Nvidium.config.use_sodium_vertex_format) {
            builder.define("USE_SODIUM_VERTEX_FORMAT");
        }
        if (Nvidium.config.cull_degenerate_triangles) {
            builder.define("CULL_DEGENERATE_TRIANGLES");
        }
        if (Nvidium.config.use_nv_fragment_shader_barycentric) {
            builder.define("USE_NV_FRAGMENT_SHADER_BARYCENTRIC");
        }

        if (RenderSystem.getDevice().getDeviceInfo().isZZeroToOne()) {
            builder.define("RENDERPEARL_DEPTH_IS_ZERO_TO_ONE");
        }

        builder.define("TEXTURE_MAX_SCALE", String.valueOf(NvidiumCompactChunkVertex.TEXTURE_MAX_VALUE));

        return GlslPreprocessor.process(path, builder.build());
    }

    /** What Mojang defines for its own terrain pipelines in {@code RenderPipelines}. */
    private static void defineLayer(ShaderDefines.Builder builder, LayerMode mode) {
        builder.define("ALPHA_CUTOUT", mode == LayerMode.OPAQUE ? 0.5f : 0.01f);
        if (mode == LayerMode.OPAQUE) {
            return;
        }
        builder.define("TRANSLUCENT_PASS");
        if (!mode.isOit()) {
            return;
        }
        builder.define("OIT")
                .define("OIT_WAVELET_RANK", LevelRenderer.OIT_WAVELET_RANK)
                .define("OIT_COEFF_COUNT", LevelRenderer.OIT_COEFFICIENT_COUNT)
                .define("OIT_COEFF_ATTACHMENT_COUNT", LevelRenderer.OIT_TRANSMITTANCE_TARGET_COUNT)
                .define(mode.name());
        if (mode.isAlphaOnly()) {
            builder.define("OIT_ALPHA_ONLY");
        }
    }
}
