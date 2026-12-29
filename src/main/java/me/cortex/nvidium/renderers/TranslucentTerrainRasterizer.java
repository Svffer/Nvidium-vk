package me.cortex.nvidium.renderers;

import static me.cortex.nvidium.backend.ShaderType.*;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import me.cortex.nvidium.backend.IDeviceMappedBuffer;
import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.IShader;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.NvidiumShader;
import me.cortex.nvidium.backend.TextureSlot;
import me.cortex.nvidium.mixin.minecraft.FrontendRenderPassAccessor;
import me.cortex.nvidium.sodiumCompat.ShaderLoader;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.Minecraft;

public class TranslucentTerrainRasterizer extends Phase {
    /** One program per layer mode, built on first use: which ones are needed is a video setting. */
    private final Map<LayerMode, IShader> shaders = new EnumMap<>(LayerMode.class);

    public TranslucentTerrainRasterizer(IRenderBackend backend) {
        super(backend);
    }

    private IShader createShader(LayerMode mode) {
        return backend.createShader()
                .named("terrain_translucent")
                .addSource(TASK, ShaderLoader.parse(backend.shaderSource(NvidiumShader.TRANSLUCENT_TASK), mode))
                .addSource(MESH, ShaderLoader.parse(backend.shaderSource(NvidiumShader.TRANSLUCENT_MESH), mode))
                .addSource(FRAGMENT, ShaderLoader.parse(backend.shaderSource(NvidiumShader.TERRAIN_FRAG), mode))
                .compile();
    }

    /** Textures the game has set on its pass for the stage: results of the earlier stages. */
    private static List<String> stageInputs(LayerMode mode) {
        return switch (mode) {
            case OPAQUE, TRANSLUCENT, OIT_DEPTH_BOUNDS -> List.of();
            case OIT_TRANSMITTANCE -> List.of("DepthBoundsSampler");
            case OIT_ACCUMULATE -> List.of("DepthBoundsSampler", "Coeff0", "Coeff1");
        };
    }

    // Translucency is rendered in a very cursed and incorrect way
    // it hijacks the unassigned indirect command dispatch and uses that to dispatch the translucent chunks as well
    public void raster(
            TerrainRenderPass pass,
            RenderPass renderPass,
            LayerMode mode,
            int regionCount,
            IDeviceMappedBuffer commandBuffer,
            GpuSampler terrainSampler) {
        backend.bindTexture(TextureSlot.ATLAS, pass.getAtlas(), terrainSampler);
        backend.bindTexture(
                TextureSlot.LIGHTMAP,
                Minecraft.getInstance().gameRenderer.lightmap(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));

        List<String> inputs = stageInputs(mode);
        if (!inputs.isEmpty()) {
            Map<String, Object> uniforms = ((FrontendRenderPassAccessor) renderPass).nvidium$getUniforms();
            for (String name : inputs) {
                if (!(uniforms.get(name) instanceof TextureViewAndSampler texture)) {
                    throw new IllegalStateException("nvidium: the game set no " + name + " for " + mode);
                }
                backend.bindTexture(TextureSlot.MOJANG_SAMPLERS.get(name), texture.view(), texture.sampler());
            }
        }

        IShader shader = shaders.computeIfAbsent(mode, this::createShader);
        timing.marker();
        backend.drawMeshTasksIndirect(shader, commandBuffer, 0, regionCount);
        timing.marker();
        if (!mode.isOit() || mode == LayerMode.OIT_ACCUMULATE) {
            timing.tick(); // the order-independent stages of a frame make up one sample
        }

        for (String name : inputs) {
            backend.unbindTexture(TextureSlot.MOJANG_SAMPLERS.get(name));
        }
        backend.unbindTexture(TextureSlot.ATLAS);
        backend.unbindTexture(TextureSlot.LIGHTMAP);
    }

    public void delete() {
        super.delete();
        shaders.values().forEach(IShader::delete);
        shaders.clear();
    }
}
