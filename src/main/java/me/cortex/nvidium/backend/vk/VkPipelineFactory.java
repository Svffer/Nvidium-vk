package me.cortex.nvidium.backend.vk;

import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import me.cortex.nvidium.backend.LayerMode;
import me.cortex.nvidium.backend.ShaderType;
import me.cortex.nvidium.backend.TextureSlot;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineColorBlendAttachmentState;
import org.lwjgl.vulkan.VkPipelineColorBlendStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDepthStencilStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineDynamicStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPipelineMultisampleStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRasterizationStateCreateInfo;
import org.lwjgl.vulkan.VkPipelineRenderingCreateInfoKHR;
import org.lwjgl.vulkan.VkPipelineRepresentativeFragmentTestStateCreateInfoNV;
import org.lwjgl.vulkan.VkPipelineShaderStageCreateInfo;
import org.lwjgl.vulkan.VkPipelineViewportStateCreateInfo;

/**
 * Pipeline layout and pipeline creation for nvidium's Vulkan shaders.
 *
 * <p>All programs share one pipeline layout with a single push-descriptor set, fixed by the shaders:
 * binding 2 is the scene UBO, the others are the combined image samplers of {@link TextureSlot}. Descriptors are pushed before
 * every draw and dispatch, because Mojang binds its own, incompatible layouts in between. There are no push
 * constants: every buffer is reached through the 64-bit addresses in the scene block.
 *
 * <p>Graphics pipelines are mesh pipelines (task optional + mesh + fragment) with the fixed function state the
 * GL backend sets through {@code GlStateManager}: reverse-Z depth test, back-face culling with Mojang's
 * clockwise front face (Mojang renders with GL conventions into a y-flipped image and flips at present),
 * blending by {@link LayerMode}. {@link GraphicsState} enumerates the variants; attachment formats come from the
 * open render pass, so the same program can draw into any target the game hands over.
 */
final class VkPipelineFactory implements AutoCloseable {
    /** The scene block; every other binding below {@link TextureSlot#COUNT} is the texture slot of that number. */
    static final int BINDING_SCENE = 2;

    private static final int ALL_STAGES = EXTMeshShader.VK_SHADER_STAGE_TASK_BIT_EXT
            | EXTMeshShader.VK_SHADER_STAGE_MESH_BIT_EXT
            | VK12.VK_SHADER_STAGE_FRAGMENT_BIT
            | VK12.VK_SHADER_STAGE_COMPUTE_BIT;

    /**
     * Fixed-function variant of a graphics pipeline.
     *
     * @param formats attachments of the render pass it is used in
     * @param mode the layer: decides blending and depth writes
     * @param occlusion occlusion raster: depth test without depth or colour writes, representative fragment
     *     test when the device has it
     */
    record GraphicsState(VkLayerTarget.Formats formats, LayerMode mode, boolean occlusion) {}

    private final VkContext ctx;
    private final VkDeviceCapabilities capabilities;
    private final long descriptorSetLayout;
    private final long pipelineLayout;

    VkPipelineFactory(VkContext ctx, VkDeviceCapabilities capabilities) {
        this.ctx = ctx;
        this.capabilities = capabilities;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkDescriptorSetLayoutBinding.Buffer bindings =
                    VkDescriptorSetLayoutBinding.calloc(TextureSlot.COUNT, stack);
            for (int i = 0; i < TextureSlot.COUNT; i++) {
                bindings.get(i)
                        .binding(i)
                        .descriptorType(
                                i == BINDING_SCENE
                                        ? VK12.VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER
                                        : VK12.VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                        .descriptorCount(1)
                        .stageFlags(ALL_STAGES);
            }
            VkDescriptorSetLayoutCreateInfo setInfo = VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .flags(KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR)
                    .pBindings(bindings);
            LongBuffer pSetLayout = stack.callocLong(1);
            VkAllocator.check(
                    VK12.vkCreateDescriptorSetLayout(ctx.vkDevice(), setInfo, null, pSetLayout),
                    "vkCreateDescriptorSetLayout");
            this.descriptorSetLayout = pSetLayout.get(0);
            ctx.name(VK12.VK_OBJECT_TYPE_DESCRIPTOR_SET_LAYOUT, descriptorSetLayout, "nvidium descriptor set layout");

            VkPipelineLayoutCreateInfo layoutInfo = VkPipelineLayoutCreateInfo.calloc(stack)
                    .sType$Default()
                    .pSetLayouts(stack.longs(descriptorSetLayout));
            LongBuffer pLayout = stack.callocLong(1);
            VkAllocator.check(
                    VK12.vkCreatePipelineLayout(ctx.vkDevice(), layoutInfo, null, pLayout), "vkCreatePipelineLayout");
            this.pipelineLayout = pLayout.get(0);
            ctx.name(VK12.VK_OBJECT_TYPE_PIPELINE_LAYOUT, pipelineLayout, "nvidium pipeline layout");
        }
    }

    long pipelineLayout() {
        return pipelineLayout;
    }

    private static VkPipelineShaderStageCreateInfo.Buffer stages(
            MemoryStack stack, VkShader shader, List<ShaderType> types) {
        List<ShaderType> present = new ArrayList<>();
        for (ShaderType t : types) {
            if (shader.hasStage(t)) {
                present.add(t);
            }
        }
        VkPipelineShaderStageCreateInfo.Buffer stages = VkPipelineShaderStageCreateInfo.calloc(present.size(), stack);
        for (int i = 0; i < present.size(); i++) {
            stages.get(i)
                    .sType$Default()
                    .stage(VkSpirvCompiler.vkStage(present.get(i)))
                    .module(shader.module(present.get(i)))
                    .pName(stack.UTF8("main"));
        }
        return stages;
    }

    /** Mesh pipeline for a TASK/MESH/FRAGMENT program in the given fixed-function state. */
    long createGraphics(VkShader shader, GraphicsState state) {
        if (!shader.hasStage(ShaderType.MESH) || !shader.hasStage(ShaderType.FRAGMENT)) {
            throw new IllegalStateException("shader " + shader.name() + " is not a mesh+fragment program");
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages =
                    stages(stack, shader, List.of(ShaderType.TASK, ShaderType.MESH, ShaderType.FRAGMENT));

            VkPipelineViewportStateCreateInfo viewport = VkPipelineViewportStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .viewportCount(1)
                    .scissorCount(1);
            VkPipelineRasterizationStateCreateInfo raster = VkPipelineRasterizationStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .polygonMode(VK12.VK_POLYGON_MODE_FILL)
                    .cullMode(VK12.VK_CULL_MODE_BACK_BIT)
                    .frontFace(VK12.VK_FRONT_FACE_CLOCKWISE)
                    .lineWidth(1.0f);
            VkPipelineMultisampleStateCreateInfo multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .rasterizationSamples(VK12.VK_SAMPLE_COUNT_1_BIT);
            VkPipelineDepthStencilStateCreateInfo depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .depthTestEnable(true)
                    .depthWriteEnable(!state.occlusion() && !state.mode().isOit())
                    .depthCompareOp(VK12.VK_COMPARE_OP_GREATER_OR_EQUAL); // reverse-Z, as the GL backend

            VkPipelineColorBlendStateCreateInfo blend = VkPipelineColorBlendStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .pAttachments(blendAttachments(stack, state));

            // Like Mojang: only viewport and scissor are dynamic; nvidium sets both when it begins rendering.
            VkPipelineDynamicStateCreateInfo dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack)
                    .sType$Default()
                    .pDynamicStates(stack.ints(VK12.VK_DYNAMIC_STATE_VIEWPORT, VK12.VK_DYNAMIC_STATE_SCISSOR));

            VkPipelineRenderingCreateInfoKHR rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack)
                    .sType$Default()
                    .pColorAttachmentFormats(stack.ints(state.formats().colour().stream()
                            .mapToInt(Integer::intValue)
                            .toArray()))
                    .colorAttachmentCount(state.formats().colour().size())
                    .depthAttachmentFormat(state.formats().depth())
                    .stencilAttachmentFormat(state.formats().stencil());
            long pNext = rendering.address();
            if (state.occlusion() && capabilities.representativeFragmentTest()) {
                // One fragment per primitive is enough: the fragment shader only sets a visibility byte.
                VkPipelineRepresentativeFragmentTestStateCreateInfoNV representative =
                        VkPipelineRepresentativeFragmentTestStateCreateInfoNV.calloc(stack)
                                .sType$Default()
                                .representativeFragmentTestEnable(true)
                                .pNext(pNext);
                pNext = representative.address();
            }

            // Mesh pipelines have no vertex input or input assembly state.
            VkGraphicsPipelineCreateInfo.Buffer info = VkGraphicsPipelineCreateInfo.calloc(1, stack)
                    .sType$Default()
                    .pNext(pNext)
                    .pStages(stages)
                    .pViewportState(viewport)
                    .pRasterizationState(raster)
                    .pMultisampleState(multisample)
                    .pDepthStencilState(depth)
                    .pColorBlendState(blend)
                    .pDynamicState(dynamic)
                    .layout(pipelineLayout);
            LongBuffer pPipeline = stack.callocLong(1);
            VkAllocator.check(
                    VK12.vkCreateGraphicsPipelines(ctx.vkDevice(), 0, info, null, pPipeline),
                    "vkCreateGraphicsPipelines(" + shader.name() + ", " + state + ")");
            ctx.name(
                    VK12.VK_OBJECT_TYPE_PIPELINE,
                    pPipeline.get(0),
                    "nvidium " + shader.name() + " " + state.mode() + (state.occlusion() ? " occlusion" : ""));
            return pPipeline.get(0);
        }
    }

    private static VkPipelineColorBlendAttachmentState.Buffer blendAttachments(MemoryStack stack, GraphicsState state) {
        int count = state.formats().colour().size();
        VkPipelineColorBlendAttachmentState.Buffer attachments =
                VkPipelineColorBlendAttachmentState.calloc(count, stack);
        if (state.occlusion()) {
            return attachments; // write mask 0, no blending
        }
        for (int i = 0; i < count; i++) {
            VkPipelineColorBlendAttachmentState attachment = attachments
                    .get(i)
                    .colorWriteMask(VK12.VK_COLOR_COMPONENT_R_BIT
                            | VK12.VK_COLOR_COMPONENT_G_BIT
                            | VK12.VK_COLOR_COMPONENT_B_BIT
                            | VK12.VK_COLOR_COMPONENT_A_BIT);
            switch (state.mode()) {
                case OPAQUE -> {}
                case TRANSLUCENT ->
                    attachment
                            .blendEnable(true)
                            .srcColorBlendFactor(VK12.VK_BLEND_FACTOR_SRC_ALPHA)
                            .dstColorBlendFactor(VK12.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                            .colorBlendOp(VK12.VK_BLEND_OP_ADD)
                            .srcAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
                            .dstAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                            .alphaBlendOp(VK12.VK_BLEND_OP_ADD);
                case OIT_DEPTH_BOUNDS, OIT_TRANSMITTANCE, OIT_ACCUMULATE -> {
                    int op = state.mode() == LayerMode.OIT_DEPTH_BOUNDS ? VK12.VK_BLEND_OP_MAX : VK12.VK_BLEND_OP_ADD;
                    attachment
                            .blendEnable(true)
                            .srcColorBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
                            .dstColorBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
                            .colorBlendOp(op)
                            .srcAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
                            .dstAlphaBlendFactor(VK12.VK_BLEND_FACTOR_ONE)
                            .alphaBlendOp(op);
                }
            }
        }
        return attachments;
    }

    /** Compute pipeline for a COMPUTE program. */
    long createCompute(VkShader shader) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPipelineShaderStageCreateInfo.Buffer stages = stages(stack, shader, List.of(ShaderType.COMPUTE));
            if (stages.remaining() != 1) {
                throw new IllegalStateException("shader " + shader.name() + " is not a compute program");
            }
            VkComputePipelineCreateInfo.Buffer info = VkComputePipelineCreateInfo.calloc(1, stack)
                    .sType$Default()
                    .stage(stages.get(0))
                    .layout(pipelineLayout);
            LongBuffer pPipeline = stack.callocLong(1);
            VkAllocator.check(
                    VK12.vkCreateComputePipelines(ctx.vkDevice(), 0, info, null, pPipeline),
                    "vkCreateComputePipelines(" + shader.name() + ")");
            ctx.name(VK12.VK_OBJECT_TYPE_PIPELINE, pPipeline.get(0), "nvidium " + shader.name());
            return pPipeline.get(0);
        }
    }

    /** Pipelines made by this factory must be destroyed first; they are queued the same way, so FIFO order holds. */
    @Override
    public void close() {
        ctx.encoder().queueForDestroy(() -> {
            VK12.vkDestroyPipelineLayout(ctx.vkDevice(), pipelineLayout, null);
            VK12.vkDestroyDescriptorSetLayout(ctx.vkDevice(), descriptorSetLayout, null);
        });
    }
}
