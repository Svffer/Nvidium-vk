package me.cortex.nvidium.backend;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;

/**
 * Everything in nvidium that touches the GPU goes through this interface. There is exactly one
 * live implementation per game session, chosen from the type of Mojang's {@code GpuDevice}
 * backend ({@link me.cortex.nvidium.backend.gl.GlRenderBackend} for OpenGL). The renderer,
 * managers and streams are written against this interface only.
 *
 * <p>Threading: all methods must be called on the render thread.
 */
public interface IRenderBackend {
    /** Human-readable name used in logs and the debug overlay. */
    String name();

    /** Whether {@link #createSparseBuffer(long)} is usable on this backend/driver. */
    boolean supportsSparseBuffers();

    // ---------------------------------------------------------------- resources

    IClientMappedBuffer createClientMappedBuffer(long size);

    IDeviceMappedBuffer createDeviceOnlyMappedBuffer(long size);

    ISparseBuffer createSparseBuffer(long totalSize);

    IFence createFence();

    IShaderBuilder createShader(IShaderProcessor processor);

    default IShaderBuilder createShader() {
        return createShader((type, source) -> source);
    }

    ITimestampQuerySet createTimestampQuerySet();

    /** Whether shaders read attachments of earlier subpasses as {@code subpassInput} rather than as textures. */
    boolean hasSubpassInputs();

    /** Resource location of this backend's version of a renderer shader (see {@link NvidiumShader}). */
    Identifier shaderSource(NvidiumShader shader);

    /**
     * Byte stride of one indirect mesh-task command as written by the command-buffer-builder shader and
     * consumed by {@link #drawMeshTasksIndirect}: 8 on GL ({@code count, first}), 16 on Vulkan
     * ({@code VkDrawMeshTasksIndirectCommandEXT} plus the base section id).
     */
    int indirectCommandStride();

    // ---------------------------------------------------------------- buffer operations

    /** Makes host writes to a mapped range visible to the GPU. */
    void flushMapped(IClientMappedBuffer buffer, long offset, long size);

    /**
     * Makes GPU writes to a mapped range visible to the host; call before reading a download. No-op on
     * backends whose mapped memory is coherent (GL persistent maps).
     */
    default void invalidateMapped(IClientMappedBuffer buffer, long offset, long size) {}

    void copyBuffer(IBuffer src, IBuffer dst, long srcOffset, long dstOffset, long size);

    /** Fills {@code size} bytes at {@code offset} with zeros. */
    void clearBuffer(IBuffer buffer, long offset, long size);

    /** Memory barrier; {@code flags} is a combination of {@link Barrier} bits. */
    void barrier(int flags);

    /** Blocks until all previously submitted GPU work has completed. */
    void finish();

    /** Currently available device memory in MiB, or -1 if the backend cannot tell. */
    long getAvailableDeviceMemoryMB();

    // ---------------------------------------------------------------- frame integration

    /**
     * Called from the Sodium {@code renderLayer} hook in place of Sodium's terrain draw. The game has already
     * begun a render pass on the layer's attachments, stays its owner and goes on drawing in it afterwards.
     * nvidium's draws go straight into it with the fixed-function state of {@code mode} (reverse-Z depth
     * test, culling, blending).
     *
     * <p>Copies, barriers and dispatches are possible in {@link LayerMode#OPAQUE} only: Vulkan leaves the
     * pass for them and comes back for the next draw. The translucent modes may only draw.
     */
    void beginLayer(LayerMode mode);

    /** Counterpart of {@link #beginLayer}: hands the pass back to the game, open and with its contents intact. */
    void endLayer();

    /**
     * Binds the scene uniform for the following nvidium draws and dispatches. Must be paired
     * with {@link #endScene()}.
     */
    void beginScene(IDeviceMappedBuffer sceneUniform, int sceneSize);

    void endScene();

    /**
     * Switches to the state used by the GPU occlusion rasterizers: depth test on, no depth or
     * colour writes, representative fragment test where available.
     */
    void beginOcclusionRaster();

    void endOcclusionRaster();

    // ---------------------------------------------------------------- textures

    /** @param sampler {@code null} for an attachment of an earlier subpass, which is read unfiltered */
    void bindTexture(int slot, GpuTextureView texture, @Nullable GpuSampler sampler);

    void unbindTexture(int slot);

    // ---------------------------------------------------------------- draw / dispatch

    /** Launches {@code count} task (or mesh, if the program has no task stage) work groups. */
    void drawMeshTasks(IShader shader, int first, int count);

    /**
     * Executes {@code drawCount} mesh-task commands of {@link #indirectCommandStride()} bytes each, read
     * from {@code commands} starting at {@code offset}.
     */
    void drawMeshTasksIndirect(IShader shader, IDeviceMappedBuffer commands, long offset, int drawCount);

    void dispatchCompute(IShader shader, int x, int y, int z);
}
