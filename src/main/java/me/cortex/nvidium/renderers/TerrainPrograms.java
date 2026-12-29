package me.cortex.nvidium.renderers;

import static me.cortex.nvidium.backend.ShaderType.*;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.util.TextureViewAndSampler;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.IShader;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.NvidiumShader;
import me.cortex.nvidium.backend.TerrainVariant;
import me.cortex.nvidium.backend.TextureSlot;
import me.cortex.nvidium.mixin.minecraft.FrontendRenderPassAccessor;
import me.cortex.nvidium.sodiumCompat.ShaderLoader;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;
import net.minecraft.client.Minecraft;

/**
 * The programs of one terrain rasterizer, one per {@link TerrainVariant}, and the textures they read. Built on
 * first use: which ones are needed depends on video settings and on what is in view.
 */
final class TerrainPrograms {
    private final IRenderBackend backend;
    private final String name;
    private final NvidiumShader task;
    private final NvidiumShader mesh;
    private final Map<TerrainVariant, IShader> shaders = new HashMap<>();
    private List<String> boundPassTextures = List.of();

    TerrainPrograms(IRenderBackend backend, String name, NvidiumShader task, NvidiumShader mesh) {
        this.backend = backend;
        this.name = name;
        this.task = task;
        this.mesh = mesh;
    }

    private IShader compile(TerrainVariant variant) {
        return backend.createShader()
                .named(name)
                .addSource(TASK, ShaderLoader.parse(backend.shaderSource(task), variant))
                .addSource(MESH, ShaderLoader.parse(backend.shaderSource(mesh), variant))
                .addSource(FRAGMENT, ShaderLoader.parse(backend.shaderSource(NvidiumShader.TERRAIN_FRAG), variant))
                .compile();
    }

    /** Binds everything the program for this draw reads and returns the program. */
    IShader bind(
            TerrainRenderPass pass,
            RenderPass renderPass,
            LayerMode mode,
            boolean waterMask,
            GpuSampler terrainSampler) {
        Map<String, Object> passTextures = ((FrontendRenderPassAccessor) renderPass).nvidium$getUniforms();
        TerrainVariant variant = TerrainVariant.of(mode, passTextures.keySet(), Nvidium.config.render_fog, waterMask);

        backend.bindTexture(TextureSlot.ATLAS, pass.getAtlas(), terrainSampler);
        backend.bindTexture(
                TextureSlot.LIGHTMAP,
                Minecraft.getInstance().gameRenderer.lightmap(),
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        boundPassTextures = variant.passTextures();
        for (String texture : boundPassTextures) {
            int slot = TextureSlot.MOJANG_SAMPLERS.get(texture);
            switch (passTextures.get(texture)) {
                case TextureViewAndSampler sampled -> backend.bindTexture(slot, sampled.view(), sampled.sampler());
                case GpuTextureView attachment -> backend.bindTexture(slot, attachment, null);
                case null, default ->
                    throw new IllegalStateException("nvidium: the game set no " + texture + " for " + variant);
            }
        }
        return shaders.computeIfAbsent(variant, this::compile);
    }

    void unbind() {
        for (String texture : boundPassTextures) {
            backend.unbindTexture(TextureSlot.MOJANG_SAMPLERS.get(texture));
        }
        boundPassTextures = List.of();
        backend.unbindTexture(TextureSlot.ATLAS);
        backend.unbindTexture(TextureSlot.LIGHTMAP);
    }

    void delete() {
        shaders.values().forEach(IShader::delete);
        shaders.clear();
    }
}
