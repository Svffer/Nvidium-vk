package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.util.ArrayDeque;
import me.cortex.nvidium.Nvidium;
import me.cortex.nvidium.backend.Barrier;
import me.cortex.nvidium.backend.IBuffer;
import me.cortex.nvidium.backend.IClientMappedBuffer;
import me.cortex.nvidium.backend.IDeviceMappedBuffer;
import me.cortex.nvidium.backend.IFence;
import me.cortex.nvidium.backend.IRenderBackend;
import me.cortex.nvidium.backend.IShader;
import me.cortex.nvidium.backend.IShaderBuilder;
import me.cortex.nvidium.backend.IShaderProcessor;
import me.cortex.nvidium.backend.ISparseBuffer;
import me.cortex.nvidium.backend.ITimestampQuerySet;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.NvidiumShader;
import me.cortex.nvidium.backend.TextureSlot;
import me.cortex.nvidium.backend.vk.buffers.VkBuffer;
import me.cortex.nvidium.backend.vk.buffers.VkClientMappedBuffer;
import me.cortex.nvidium.backend.vk.buffers.VkDeviceOnlyBuffer;
import net.minecraft.resources.Identifier;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRSynchronization2;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VK13;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDependencyInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkMemoryBarrier2;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

/**
 * nvidium on Mojang's Vulkan backend. Memory: buffers with device addresses from
 * an own VMA allocator; fences on the submit index. Frame: everything is recorded on Mojang's main command
 * buffer. A layer ({@link #beginLayer}/{@link #endLayer}) starts and ends inside the render pass the game has
 * open; in the opaque layer nvidium ends that rendering instance before any copy, fill, barrier or dispatch
 * and resumes it for the next draw ({@link VkLayerTarget}), so the GL call order of {@code RenderPipeline}
 * (uploads, draw, compute, occlusion raster, compute, draw) maps onto a few rendering instances per frame.
 * Pipelines come from {@link VkPipelineFactory}; descriptors are pushed before every draw and dispatch.
 */
public final class VkRenderBackend implements IRenderBackend, AutoCloseable {
    // VK_EXT_mesh_shader sync2 stage bits (LWJGL exposes them on EXTMeshShader as well).
    private static final long STAGE_TASK_SHADER = 0x80000L;
    private static final long STAGE_MESH_SHADER = 0x100000L;
    private static final long STAGE_ALL_SHADERS = VK13.VK_PIPELINE_STAGE_2_COMPUTE_SHADER_BIT
            | VK13.VK_PIPELINE_STAGE_2_FRAGMENT_SHADER_BIT
            | STAGE_TASK_SHADER
            | STAGE_MESH_SHADER;

    private final VkContext ctx;
    private final VkAllocator allocator;
    private final VkDeviceCapabilities capabilities;
    private final VkSpirvCompiler compiler;
    private final VkPipelineFactory pipelines;
    private final double timestampPeriodNs;

    // --- layer state (valid between beginLayer and endLayer) ---
    private @Nullable LayerMode layer;
    private @Nullable VkLayerTarget target;
    private boolean rendering; // a rendering instance on the layer's attachments is open
    private boolean leftMojangPass; // the instance the game began has been ended
    private boolean occlusionRaster;

    // --- descriptor state ---
    private VkBuffer sceneBuffer;
    private int sceneSize;
    private final long[] textureViews = new long[TextureSlot.COUNT];
    private final long[] textureSamplers = new long[TextureSlot.COUNT];

    public VkRenderBackend(VkContext ctx, VkDeviceCapabilities capabilities) {
        this.ctx = ctx;
        this.capabilities = capabilities;
        this.allocator = new VkAllocator(ctx.vkDevice());
        this.compiler = new VkSpirvCompiler(Nvidium.IS_DEBUG);
        this.pipelines = new VkPipelineFactory(ctx, capabilities);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK12.vkGetPhysicalDeviceProperties(ctx.vkDevice().getPhysicalDevice(), props);
            this.timestampPeriodNs = props.limits().timestampPeriod();
        }
    }

    public VkContext context() {
        return ctx;
    }

    public VkAllocator allocator() {
        return allocator;
    }

    public VkDeviceCapabilities capabilities() {
        return capabilities;
    }

    @Override
    public String name() {
        return "Vulkan";
    }

    @Override
    public boolean supportsSparseBuffers() {
        return false; // VMA arena with reallocation instead; the GL Linux path already runs that way
    }

    // ---------------------------------------------------------------- resources

    // --- deferred release --------------------------------------------------------------------------
    // A deleted buffer may still be read by the submit being recorded and by the one in flight, so it is
    // freed once the submit it was deleted in has completed (what Mojang's destruction queue does too). The
    // queue is nvidium's own so that it can be drained early: Sodium recreates the world renderer in the
    // same tick it destroys the old one, and the new terrain arena (most of the VRAM) only fits once the
    // old one is gone.

    private record PendingRelease(VkAllocator.Allocation allocation, long submitIndex) {}

    private final ArrayDeque<PendingRelease> pendingReleases = new ArrayDeque<>();

    /** Submit index of the last nvidium command recorded; tells whether the current submit references anything of ours. */
    private long lastRecordedSubmit = -1;

    private void release(VkAllocator.Allocation allocation) {
        pollReleases();
        pendingReleases.addLast(new PendingRelease(allocation, ctx.currentSubmitIndex()));
    }

    /** Frees what belongs to completed submits. */
    private void pollReleases() {
        long completed = ctx.completedSubmitIndex();
        while (!pendingReleases.isEmpty() && pendingReleases.peekFirst().submitIndex() <= completed) {
            allocator.destroy(pendingReleases.removeFirst().allocation());
        }
    }

    /**
     * Waits for the GPU and frees everything that no pending command buffer can reference: buffers deleted
     * in earlier submits, and all of them if nvidium has not recorded into the current submit yet.
     */
    private void drainReleases() {
        ctx.device().graphicsQueue().waitIdle();
        long current = ctx.currentSubmitIndex();
        boolean currentUntouched = lastRecordedSubmit < current;
        var it = pendingReleases.iterator();
        while (it.hasNext()) {
            PendingRelease p = it.next();
            if (currentUntouched || p.submitIndex() < current) {
                allocator.destroy(p.allocation());
                it.remove();
            }
        }
    }

    private long pendingDeviceLocalBytes() {
        long bytes = 0;
        for (PendingRelease p : pendingReleases) {
            if (p.allocation().deviceAddress() != 0) {
                bytes += p.allocation().size();
            }
        }
        return bytes;
    }

    @Override
    public IClientMappedBuffer createClientMappedBuffer(long size) {
        pollReleases();
        VkAllocator.Allocation allocation = allocator.createHostBuffer(size, true);
        ctx.name(VK12.VK_OBJECT_TYPE_BUFFER, allocation.vkBuffer(), "nvidium host buffer " + (size >> 10) + " KiB");
        return new VkClientMappedBuffer(allocation, this::release);
    }

    @Override
    public IDeviceMappedBuffer createDeviceOnlyMappedBuffer(long size) {
        pollReleases();
        VkAllocator.Allocation allocation = allocator.tryCreateDeviceBuffer(size);
        if (allocation == null && !pendingReleases.isEmpty()) {
            Nvidium.LOGGER.info(
                    "nvidium Vulkan: {} MiB buffer does not fit next to {} MiB awaiting release; draining",
                    size >> 20,
                    pendingDeviceLocalBytes() >> 20);
            drainReleases();
            allocation = allocator.tryCreateDeviceBuffer(size);
        }
        if (allocation == null) {
            Nvidium.LOGGER.warn(
                    "nvidium Vulkan: {} MiB buffer does not fit in device-local memory; "
                            + "falling back to host memory, expect slow terrain draws",
                    size >> 20);
            allocation = allocator.createDeviceBufferAnywhere(size);
        }
        ctx.name(VK12.VK_OBJECT_TYPE_BUFFER, allocation.vkBuffer(), "nvidium device buffer " + (size >> 10) + " KiB");
        return new VkDeviceOnlyBuffer(allocation, this::release);
    }

    @Override
    public ISparseBuffer createSparseBuffer(long totalSize) {
        throw new UnsupportedOperationException("sparse buffers are not used on the Vulkan backend");
    }

    @Override
    public IFence createFence() {
        return new VkFence(ctx.encoder().createFence());
    }

    @Override
    public IShaderBuilder createShader(IShaderProcessor processor) {
        return new VkShader.Builder(ctx, pipelines, compiler, processor);
    }

    @Override
    public ITimestampQuerySet createTimestampQuerySet() {
        return new VkTimestampQuerySet(ctx, timestampPeriodNs);
    }

    @Override
    public boolean hasSubpassInputs() {
        return true;
    }

    @Override
    public Identifier shaderSource(NvidiumShader shader) {
        return shader.vk();
    }

    @Override
    public int indirectCommandStride() {
        return 16; // VkDrawMeshTasksIndirectCommandEXT {x, y, z} + base section id (read via gl_DrawID)
    }

    // ---------------------------------------------------------------- command buffer access

    private static VkBuffer vk(IBuffer buffer) {
        return (VkBuffer) buffer;
    }

    /** The main command buffer with no rendering open on it: for copies, fills, barriers, dispatches. */
    private VkCommandBuffer outsideRendering() {
        VkCommandBuffer cb = ctx.commandBuffer();
        lastRecordedSubmit = ctx.currentSubmitIndex();
        if (layer == null) {
            if (ctx.openPass() != null) {
                throw new IllegalStateException(
                        "nvidium: outside-pass command recorded while a Mojang render pass is open");
            }
            return cb;
        }
        if (layer != LayerMode.OPAQUE) {
            throw new IllegalStateException("nvidium: outside-pass command recorded in a " + layer + " layer");
        }
        if (rendering) {
            target().end(cb);
            rendering = false;
            if (!leftMojangPass) {
                // As Mojang does after each of its passes: what the game drew so far is visible to all later work.
                leftMojangPass = true;
                fullBarrier(cb);
            }
        }
        return cb;
    }

    /** The main command buffer with rendering open on the layer's attachments: for draws. */
    private VkCommandBuffer insideRendering() {
        VkCommandBuffer cb = ctx.commandBuffer();
        lastRecordedSubmit = ctx.currentSubmitIndex();
        if (!rendering) {
            target().resume(cb);
            rendering = true;
        }
        return cb;
    }

    private VkLayerTarget target() {
        if (target == null) {
            throw new IllegalStateException("nvidium: draw outside beginLayer/endLayer");
        }
        return target;
    }

    private static void fullBarrier(VkCommandBuffer cb) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(cb, stack);
        }
    }

    // ---------------------------------------------------------------- buffer operations

    @Override
    public void flushMapped(IClientMappedBuffer buffer, long offset, long size) {
        allocator.flush(vk(buffer).allocation(), offset, size);
    }

    @Override
    public void invalidateMapped(IClientMappedBuffer buffer, long offset, long size) {
        allocator.invalidate(vk(buffer).allocation(), offset, size);
    }

    @Override
    public void copyBuffer(IBuffer src, IBuffer dst, long srcOffset, long dstOffset, long size) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack)
                    .srcOffset(srcOffset)
                    .dstOffset(dstOffset)
                    .size(size);
            VK12.vkCmdCopyBuffer(outsideRendering(), vk(src).vkBuffer(), vk(dst).vkBuffer(), region);
        }
    }

    @Override
    public void clearBuffer(IBuffer buffer, long offset, long size) {
        // vkCmdFillBuffer needs 4-byte alignment; nvidium's clears are byte-granular (e.g. 255 bytes at
        // a 256-byte-aligned offset), so round outwards within the buffer.
        long start = offset & ~3L;
        long end = Math.min(buffer.getSize(), (offset + size + 3) & ~3L);
        VK12.vkCmdFillBuffer(outsideRendering(), vk(buffer).vkBuffer(), start, end - start, 0);
    }

    @Override
    public void barrier(int flags) {
        if (flags == Barrier.FRAMEBUFFER && rendering) {
            // Depth written by earlier draws of the same rendering instance is seen by later depth tests in
            // primitive order; a pipeline barrier is neither needed nor allowed inside the render pass.
            return;
        }
        long srcStage = VK13.VK_PIPELINE_STAGE_2_ALL_COMMANDS_BIT;
        long srcAccess = VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;
        long dstStage = 0;
        long dstAccess = 0;
        if ((flags & Barrier.SHADER_STORAGE) != 0) {
            // Also transfers: the region visibility tracker copies shader-written bytes to the download
            // stream right after this barrier (GL orders the copy implicitly).
            dstStage |= STAGE_ALL_SHADERS | VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            dstAccess |= VK13.VK_ACCESS_2_SHADER_READ_BIT
                    | VK13.VK_ACCESS_2_SHADER_WRITE_BIT
                    | VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
        }
        if ((flags & Barrier.COMMAND) != 0) {
            dstStage |= VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT;
            dstAccess |= VK13.VK_ACCESS_2_INDIRECT_COMMAND_READ_BIT;
        }
        if ((flags & Barrier.FRAMEBUFFER) != 0) {
            dstStage |= VK13.VK_PIPELINE_STAGE_2_EARLY_FRAGMENT_TESTS_BIT
                    | VK13.VK_PIPELINE_STAGE_2_LATE_FRAGMENT_TESTS_BIT
                    | VK13.VK_PIPELINE_STAGE_2_COLOR_ATTACHMENT_OUTPUT_BIT;
            dstAccess |= VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;
        }
        if ((flags & Barrier.CLIENT_MAPPED_BUFFER) != 0) {
            srcStage |= VK13.VK_PIPELINE_STAGE_2_HOST_BIT;
            srcAccess |= VK13.VK_ACCESS_2_HOST_WRITE_BIT;
            dstStage |= VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            dstAccess |= VK13.VK_ACCESS_2_TRANSFER_READ_BIT;
        }
        if ((flags & Barrier.BUFFER_UPDATE) != 0) {
            dstStage |= STAGE_ALL_SHADERS
                    | VK13.VK_PIPELINE_STAGE_2_DRAW_INDIRECT_BIT
                    | VK13.VK_PIPELINE_STAGE_2_TRANSFER_BIT;
            dstAccess |= VK13.VK_ACCESS_2_MEMORY_READ_BIT | VK13.VK_ACCESS_2_MEMORY_WRITE_BIT;
        }
        if (dstStage == 0) {
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkMemoryBarrier2.Buffer mem = VkMemoryBarrier2.calloc(1, stack)
                    .sType$Default()
                    .srcStageMask(srcStage)
                    .srcAccessMask(srcAccess)
                    .dstStageMask(dstStage)
                    .dstAccessMask(dstAccess);
            VkDependencyInfo dep =
                    VkDependencyInfo.calloc(stack).sType$Default().pMemoryBarriers(mem);
            KHRSynchronization2.vkCmdPipelineBarrier2KHR(outsideRendering(), dep);
        }
    }

    @Override
    public void finish() {
        ctx.device().graphicsQueue().waitIdle();
    }

    /** VMA's budget plus what awaits release: the new terrain arena is sized before the old one is freed. */
    @Override
    public long getAvailableDeviceMemoryMB() {
        pollReleases();
        return allocator.availableDeviceLocalMB() + (pendingDeviceLocalBytes() >> 20);
    }

    // ---------------------------------------------------------------- frame integration

    @Override
    public void beginLayer(LayerMode mode) {
        if (layer != null) {
            throw new IllegalStateException("nvidium: beginLayer while a layer is open");
        }
        RenderPassDescriptor openPass = ctx.openPass();
        if (openPass == null) {
            throw new IllegalStateException("nvidium: beginLayer without an open render pass");
        }
        target = new VkLayerTarget(ctx, openPass, mode);
        layer = mode;
        rendering = true;
        leftMojangPass = false;
        occlusionRaster = false;
    }

    @Override
    public void endLayer() {
        if (layer == null) {
            throw new IllegalStateException("nvidium: endLayer without beginLayer");
        }
        if (layer == LayerMode.OPAQUE) {
            // Everything nvidium wrote is visible to all later work, starting with the rest of the game's pass.
            fullBarrier(outsideRendering());
            insideRendering();
        }
        layer = null;
        target = null;
        rendering = false;
    }

    @Override
    public void beginScene(IDeviceMappedBuffer sceneUniform, int size) {
        sceneBuffer = vk(sceneUniform);
        sceneSize = size;
    }

    @Override
    public void endScene() {
        sceneBuffer = null;
    }

    @Override
    public void beginOcclusionRaster() {
        occlusionRaster = true;
    }

    @Override
    public void endOcclusionRaster() {
        occlusionRaster = false;
    }

    // ---------------------------------------------------------------- textures

    @Override
    public void bindTexture(int slot, GpuTextureView texture, @Nullable GpuSampler sampler) {
        textureViews[slot] = ((VulkanGpuTextureView) texture).vkImageView();
        textureSamplers[slot] = sampler == null ? 0 : ((VulkanGpuSampler) sampler).vkSampler();
    }

    @Override
    public void unbindTexture(int slot) {
        textureViews[slot] = 0;
        textureSamplers[slot] = 0;
    }

    /**
     * Pushes the scene UBO and, for graphics, the bound textures. Done before every draw/dispatch: Mojang's
     * pipelines use incompatible layouts, so pushed state does not survive its draws between nvidium's.
     */
    private void pushDescriptors(VkCommandBuffer cb, int bindPoint, boolean withTextures) {
        if (sceneBuffer == null) {
            throw new IllegalStateException("nvidium: draw/dispatch outside beginScene/endScene");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            int n = 1;
            if (withTextures) {
                for (long view : textureViews) {
                    if (view != 0) n++;
                }
            }
            VkWriteDescriptorSet.Buffer writes = VkWriteDescriptorSet.calloc(n, stack);
            int w = 0;
            VkDescriptorBufferInfo.Buffer scene = VkDescriptorBufferInfo.calloc(1, stack)
                    .buffer(sceneBuffer.vkBuffer())
                    .offset(0)
                    .range(sceneSize);
            writes.get(w++)
                    .sType$Default()
                    .dstBinding(VkPipelineFactory.BINDING_SCENE)
                    .dstArrayElement(0)
                    .descriptorCount(1)
                    .descriptorType(VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
                    .pBufferInfo(scene);
            if (withTextures) {
                for (int slot = 0; slot < textureViews.length; slot++) {
                    if (textureViews[slot] == 0) continue;
                    VkDescriptorImageInfo.Buffer image = VkDescriptorImageInfo.calloc(1, stack)
                            .sampler(textureSamplers[slot])
                            .imageView(textureViews[slot])
                            .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL); // Mojang keeps every texture in GENERAL
                    writes.get(w++)
                            .sType$Default()
                            .dstBinding(slot)
                            .dstArrayElement(0)
                            .descriptorCount(1)
                            .descriptorType(VkPipelineFactory.descriptorType(slot))
                            .pImageInfo(image);
                }
            }
            KHRPushDescriptor.vkCmdPushDescriptorSetKHR(cb, bindPoint, pipelines.pipelineLayout(), 0, writes);
        }
    }

    // ---------------------------------------------------------------- draw / dispatch

    private VkCommandBuffer bindGraphics(IShader shader) {
        VkCommandBuffer cb = insideRendering();
        if (layer == null) {
            throw new IllegalStateException("nvidium: draw outside beginLayer/endLayer");
        }
        var state = new VkPipelineFactory.GraphicsState(target().subpass(), layer, occlusionRaster);
        VK12.vkCmdBindPipeline(cb, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, ((VkShader) shader).graphicsPipeline(state));
        pushDescriptors(cb, VK12.VK_PIPELINE_BIND_POINT_GRAPHICS, true);
        return cb;
    }

    @Override
    public void drawMeshTasks(IShader shader, int first, int count) {
        if (first != 0) {
            throw new IllegalArgumentException("EXT mesh shading has no first-task offset");
        }
        EXTMeshShader.vkCmdDrawMeshTasksEXT(bindGraphics(shader), count, 1, 1);
    }

    @Override
    public void drawMeshTasksIndirect(IShader shader, IDeviceMappedBuffer commands, long offset, int drawCount) {
        EXTMeshShader.vkCmdDrawMeshTasksIndirectEXT(
                bindGraphics(shader), vk(commands).vkBuffer(), offset, drawCount, indirectCommandStride());
    }

    @Override
    public void dispatchCompute(IShader shader, int x, int y, int z) {
        VkCommandBuffer cb = outsideRendering();
        VK12.vkCmdBindPipeline(cb, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, ((VkShader) shader).computePipeline());
        pushDescriptors(cb, VK12.VK_PIPELINE_BIND_POINT_COMPUTE, false);
        VK12.vkCmdDispatch(cb, x, y, z);
    }

    /**
     * Destroys the allocator after everything queued before it: deletions go through
     * {@code queueForDestroy} (one submit later), so the allocator is closed through the same FIFO queue.
     */
    @Override
    public void close() {
        compiler.close();
        pipelines.close();
        ctx.encoder().queueForDestroy(() -> {
            for (PendingRelease p : pendingReleases) {
                allocator.destroy(p.allocation());
            }
            pendingReleases.clear();
            allocator.close();
        });
    }
}
