package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import me.cortex.nvidium.backend.IDeviceMappedBuffer;
import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.IShader;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.NvidiumShader;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

public class TemporalTerrainRasterizer extends Phase {
    private final TerrainPrograms programs;

    public TemporalTerrainRasterizer(IRenderBackend backend) {
        super(backend);
        this.programs = new TerrainPrograms(
                backend, "terrain_temporal", NvidiumShader.TEMPORAL_TASK, NvidiumShader.TERRAIN_MESH);
    }

    public void raster(
            TerrainRenderPass pass,
            RenderPass renderPass,
            int regionCount,
            IDeviceMappedBuffer commandBuffer,
            GpuSampler terrainSampler) {
        IShader shader = programs.bind(pass, renderPass, LayerMode.OPAQUE, false, terrainSampler);

        timing.marker();
        backend.drawMeshTasksIndirect(shader, commandBuffer, 0, regionCount);
        timing.marker();
        timing.tick();

        programs.unbind();
    }

    public void delete() {
        super.delete();
        programs.delete();
    }
}
