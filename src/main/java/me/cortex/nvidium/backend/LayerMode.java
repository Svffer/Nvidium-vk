package me.cortex.nvidium.backend;

import net.minecraft.client.renderer.oit.OitStage;
import org.jspecify.annotations.Nullable;

/**
 * What a terrain layer is drawn into, and with it the fixed-function state of nvidium's draws. The game
 * draws translucent terrain either once with classic alpha blending or, with "improved transparency", in
 * three order-independent stages with their own attachments and blending.
 */
public enum LayerMode {
    /** Solid and cutout terrain plus everything nvidium computes for the frame. No blending, writes depth. */
    OPAQUE,
    /** Classic translucency: {@code SRC_ALPHA / ONE_MINUS_SRC_ALPHA}, writes depth. */
    TRANSLUCENT,
    /** Nearest and furthest translucent depth per pixel: {@code MAX} blending, no depth writes. */
    OIT_DEPTH_BOUNDS,
    /** Transmittance over depth in several targets: additive blending, no depth writes. */
    OIT_TRANSMITTANCE,
    /** Colour weighted by the transmittance in front of it: additive blending, no depth writes. */
    OIT_ACCUMULATE;

    public static LayerMode translucent(@Nullable OitStage stage) {
        if (stage == null) {
            return TRANSLUCENT;
        }
        return switch (stage) {
            case DEPTH_BOUNDS -> OIT_DEPTH_BOUNDS;
            case TRANSMITTANCE -> OIT_TRANSMITTANCE;
            case ACCUMULATE -> OIT_ACCUMULATE;
        };
    }

    public boolean isOit() {
        return this != OPAQUE && this != TRANSLUCENT;
    }

    /** Whether the stage leaves colour and lighting out and only needs coverage and depth. */
    public boolean isAlphaOnly() {
        return this == OIT_DEPTH_BOUNDS || this == OIT_TRANSMITTANCE;
    }
}
