package me.cortex.nvidium.backend.vk;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.RenderPassDescriptor;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRect2D;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingInfo;
import org.lwjgl.vulkan.VkViewport;

/**
 * The attachments of the Mojang render pass a terrain layer is drawn in. Mojang begins the pass before it
 * hands terrain over and goes on drawing in it afterwards; {@link #end} and {@link #resume} let nvidium step
 * out of it for copies, barriers and dispatches and come back with the contents intact.
 */
final class VkLayerTarget {
    /** What a pipeline must know about the target: {@code VkFormat}s, 0 for an absent depth or stencil aspect. */
    record Formats(List<Integer> colour, int depth, int stencil) {}

    private final List<@Nullable GpuTextureView> colour = new ArrayList<>();
    private final @Nullable GpuTextureView depthStencil;
    private final RenderPass.RenderArea renderArea;
    private final int width;
    private final int height;
    private final Formats formats;

    VkLayerTarget(RenderPassDescriptor descriptor) {
        List<Integer> colourFormats = new ArrayList<>();
        GpuTextureView sized = null;
        for (var attachment : descriptor.colorAttachments()) {
            GpuTextureView view = attachment == null ? null : attachment.textureView();
            colour.add(view);
            colourFormats.add(
                    view == null
                            ? VK12.VK_FORMAT_UNDEFINED
                            : VulkanConst.toVk(view.texture().getFormat()));
            sized = view == null ? sized : view;
        }
        var depthAttachment = descriptor.depthAttachment();
        depthStencil = depthAttachment == null ? null : depthAttachment.textureView();
        int depthFormat = VK12.VK_FORMAT_UNDEFINED;
        int stencilFormat = VK12.VK_FORMAT_UNDEFINED;
        if (depthStencil != null) {
            GpuFormat format = depthStencil.texture().getFormat();
            depthFormat = format.hasDepthAspect() ? VulkanConst.toVk(format) : depthFormat;
            stencilFormat = format.hasStencilAspect() ? VulkanConst.toVk(format) : stencilFormat;
            sized = sized == null ? depthStencil : sized;
        }
        if (sized == null) {
            throw new IllegalArgumentException("nvidium: render pass without attachments");
        }
        width = sized.getWidth(0);
        height = sized.getHeight(0);
        renderArea = descriptor.renderArea();
        formats = new Formats(List.copyOf(colourFormats), depthFormat, stencilFormat);
    }

    Formats formats() {
        return formats;
    }

    void end(VkCommandBuffer cb) {
        KHRDynamicRendering.vkCmdEndRenderingKHR(cb);
    }

    /** Begins rendering on the same attachments again, keeping what they hold, with Mojang's viewport and scissor. */
    void resume(VkCommandBuffer cb) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkRenderingAttachmentInfo.Buffer colourInfo = VkRenderingAttachmentInfo.calloc(colour.size(), stack);
            for (int i = 0; i < colour.size(); i++) {
                attachment(colourInfo.get(i), colour.get(i));
            }
            VkRenderingInfo info = VkRenderingInfo.calloc(stack)
                    .sType$Default()
                    .layerCount(1)
                    .viewMask(0)
                    .pColorAttachments(colourInfo);
            if (formats.depth() != VK12.VK_FORMAT_UNDEFINED) {
                info.pDepthAttachment(attachment(VkRenderingAttachmentInfo.calloc(stack), depthStencil));
            }
            if (formats.stencil() != VK12.VK_FORMAT_UNDEFINED) {
                info.pStencilAttachment(attachment(VkRenderingAttachmentInfo.calloc(stack), depthStencil));
            }
            info.renderArea().offset().set(renderArea.x(), renderArea.y());
            info.renderArea().extent().set(renderArea.width(), renderArea.height());
            KHRDynamicRendering.vkCmdBeginRenderingKHR(cb, info);

            VkViewport.Buffer viewport = VkViewport.calloc(1, stack)
                    .width(width)
                    .height(height)
                    .minDepth(0.0f)
                    .maxDepth(1.0f);
            VK12.vkCmdSetViewport(cb, 0, viewport);
            VkRect2D.Buffer scissor = VkRect2D.calloc(1, stack);
            scissor.offset().set(renderArea.x(), renderArea.y());
            scissor.extent().set(renderArea.width(), renderArea.height());
            VK12.vkCmdSetScissor(cb, 0, scissor);
        }
    }

    private static VkRenderingAttachmentInfo attachment(VkRenderingAttachmentInfo info, @Nullable GpuTextureView view) {
        info.sType$Default();
        if (view == null) {
            return info.imageView(VK12.VK_NULL_HANDLE)
                    .imageLayout(VK12.VK_IMAGE_LAYOUT_UNDEFINED)
                    .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                    .storeOp(VK12.VK_ATTACHMENT_STORE_OP_DONT_CARE);
        }
        return info.imageView(((VulkanGpuTextureView) view).vkImageView())
                .imageLayout(VK12.VK_IMAGE_LAYOUT_GENERAL) // Mojang keeps every texture in GENERAL
                .loadOp(VK12.VK_ATTACHMENT_LOAD_OP_LOAD)
                .storeOp(VK12.VK_ATTACHMENT_STORE_OP_STORE);
    }
}
