package me.cortex.nvidium.renderers;

import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.textures.GpuSampler;
import me.cortex.nvidium.backend.IDeviceMappedBuffer;
import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.IShader;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.NvidiumShader;
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.TerrainRenderPass;

public class TranslucentTerrainRasterizer extends Phase {
    private final TerrainPrograms programs;

    public TranslucentTerrainRasterizer(IRenderBackend backend) {
        super(backend);
        this.programs = new TerrainPrograms(
                backend, "terrain_translucent", NvidiumShader.TRANSLUCENT_TASK, NvidiumShader.TRANSLUCENT_MESH);
    }

    // Translucency is rendered in a very cursed and incorrect way
    // it hijacks the unassigned indirect command dispatch and uses that to dispatch the translucent chunks as well
    public void raster(
            TerrainRenderPass pass,
            RenderPass renderPass,
            LayerMode mode,
            boolean waterMask,
            int regionCount,
            IDeviceMappedBuffer commandBuffer,
            GpuSampler terrainSampler) {
        IShader shader = programs.bind(pass, renderPass, mode, waterMask, terrainSampler);

        timing.marker();
        backend.drawMeshTasksIndirect(shader, commandBuffer, 0, regionCount);
        timing.marker();
        if (!mode.isOit() || mode == LayerMode.OIT_ACCUMULATE) {
            timing.tick(); // the order-independent stages of a frame make up one sample
        }

        programs.unbind();
    }

    public void delete() {
        super.delete();
        programs.delete();
    }
}
