package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.nio.LongBuffer;
import java.util.List;
import me.cortex.nvidium.backend.LayerMode;
import net.minecraft.client.renderer.RenderPassLayouts;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkFramebufferCreateInfo;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderPassBeginInfo;
import org.lwjgl.vulkan.VkSubpassBeginInfo;
import org.lwjgl.vulkan.VkSubpassEndInfo;
import org.lwjgl.vulkan.VkViewport;

/**
 * The Mojang render pass a terrain layer is drawn in. Mojang begins the pass before it hands terrain over and
 * goes on drawing in it afterwards; {@link #end} and {@link #resume} let nvidium step out of it for copies,
 * barriers and dispatches and come back with the contents intact. That works for passes with one subpass
 * only: the order-independent transparency pass has several and keeps its intermediate results in memory that
 * does not outlive it.
 */
final class VkLayerTarget {
    /** What a pipeline must know about the target: render pass compatibility and the subpass drawn in. */
    record Subpass(RenderPassLayout layout, int index) {
        int colourAttachments() {
            return layout.subpass(index).colorAttachments().size();
        }
    }

    private final VkContext ctx;
    private final RenderPassDescriptor descriptor;
    private final Subpass subpass;

    VkLayerTarget(VkContext ctx, RenderPassDescriptor descriptor, LayerMode mode) {
        this.ctx = ctx;
        this.descriptor = descriptor;
        int index = switch (mode) {
            case OPAQUE, TRANSLUCENT -> 0;
            case OIT_DEPTH_BOUNDS -> RenderPassLayouts.OIT_DEPTH_BOUNDS_SUBPASS.index();
            case OIT_TRANSMITTANCE -> RenderPassLayouts.OIT_TRANSMITTANCE_SUBPASS.index();
            case OIT_ACCUMULATE -> RenderPassLayouts.OIT_ACCUMULATE_SUBPASS.index();
        };
        RenderPassLayout layout = descriptor.layout();
        if (mode.isOit()
                ? !layout.equals(RenderPassLayouts.OIT)
                : layout.subpasses().size() != 1) {
            throw new IllegalStateException("nvidium: " + mode + " terrain in the render pass " + layout.name());
        }
        this.subpass = new Subpass(layout, index);
    }

    Subpass subpass() {
        return subpass;
    }

    void end(VkCommandBuffer cb) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK12.vkCmdEndRenderPass2(cb, VkSubpassEndInfo.calloc(stack).sType$Default());
        }
    }

    /** Begins a pass on the same attachments again, keeping what they hold, with Mojang's viewport and scissor. */
    void resume(VkCommandBuffer cb) {
        List<RenderPassDescriptor.Attachment> attachments = descriptor.attachments().stream()
                .map(a -> new RenderPassDescriptor.Attachment(a.textureView(), true, true, null))
                .toList();
        var area = descriptor.renderArea();
        var sized = attachments.getFirst().textureView();
        int width = sized.getWidth(0);
        int height = sized.getHeight(0);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            long renderPass = ctx.device().renderpassCache().getRenderPass(descriptor.layout(), attachments);
            LongBuffer views = stack.callocLong(attachments.size());
            for (int i = 0; i < attachments.size(); i++) {
                views.put(i, ((VulkanGpuTextureView) attachments.get(i).textureView()).vkImageView());
            }
            VkFramebufferCreateInfo framebufferInfo = VkFramebufferCreateInfo.calloc(stack)
                    .sType$Default()
                    .renderPass(renderPass)
                    .pAttachments(views)
                    .width(width)
                    .height(height)
                    .layers(1);
            LongBuffer pFramebuffer = stack.callocLong(1);
            VkAllocator.check(
                    VK12.vkCreateFramebuffer(ctx.vkDevice(), framebufferInfo, null, pFramebuffer),
                    "vkCreateFramebuffer");
            long framebuffer = pFramebuffer.get(0);
            ctx.encoder().queueForDestroy(() -> VK12.vkDestroyFramebuffer(ctx.vkDevice(), framebuffer, null));

            VkRenderPassBeginInfo begin = VkRenderPassBeginInfo.calloc(stack)
                    .sType$Default()
                    .renderPass(renderPass)
                    .framebuffer(framebuffer);
            begin.renderArea().offset().set(area.x(), area.y());
            begin.renderArea().extent().set(area.width(), area.height());
            VK12.vkCmdBeginRenderPass2(
                    cb,
                    begin,
                    VkSubpassBeginInfo.calloc(stack).sType$Default().contents(VK12.VK_SUBPASS_CONTENTS_INLINE));

            VkViewport.Buffer viewport = VkViewport.calloc(1, stack)
                    .width(width)
                    .height(height)
                    .minDepth(0.0f)
                    .maxDepth(1.0f);
            VK12.vkCmdSetViewport(cb, 0, viewport);
            VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
            scissor.offset().set(area.x(), area.y());
            scissor.extent().set(area.width(), area.height());
            VK12.vkCmdSetScissor(cb, 0, scissor);
        }
    }
}
