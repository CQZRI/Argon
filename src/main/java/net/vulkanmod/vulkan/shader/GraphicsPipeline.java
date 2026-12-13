package net.vulkanmod.vulkan.shader;

import net.vulkanmod.render.engine.VkGpuTexture;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import it.unimi.dsi.fastutil.objects.Object2LongMap;
import it.unimi.dsi.fastutil.objects.Object2LongOpenHashMap;
import net.vulkanmod.interfaces.VertexFormatMixed;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public class GraphicsPipeline extends Pipeline {
    private final Object2LongMap<PipelineState> graphicsPipelines = new Object2LongOpenHashMap<>();

    private final VertexFormat vertexFormat;
    private final VertexInputDescription vertexInputDescription;

    private long vertShaderModule = 0;
    private long fragShaderModule = 0;

    GraphicsPipeline(Builder builder) {
        super(builder.name);
        this.buffers = builder.UBOs;
        this.imageDescriptors = builder.imageDescriptors;
        this.pushConstants = builder.pushConstants;
        this.vertexFormat = builder.vertexFormat;

        this.vertexInputDescription = new VertexInputDescription(this.vertexFormat);

        createDescriptorSetLayout();
        createPipelineLayout();

        createShaderModules(builder);

        if (builder.renderPass != null)
            graphicsPipelines.computeIfAbsent(PipelineState.DEFAULT,
                    this::createGraphicsPipeline);

        createDescriptorSets(Renderer.getFramesNum());

        PIPELINES.add(this);
    }

    public long getHandle(PipelineState state) {
        return graphicsPipelines.computeIfAbsent(state, this::createGraphicsPipeline);
    }

    private long createGraphicsPipeline(PipelineState state) {
        try (MemoryStack stack = stackPush()) {
            ByteBuffer entryPoint = stack.UTF8("main");

            VkPipelineShaderStageCreateInfo.Buffer shaderStages = VkPipelineShaderStageCreateInfo.calloc(2, stack);

            VkPipelineShaderStageCreateInfo vertShaderStageInfo = shaderStages.get(0);

            vertShaderStageInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO);
            vertShaderStageInfo.stage(VK_SHADER_STAGE_VERTEX_BIT);
            vertShaderStageInfo.module(vertShaderModule);
            vertShaderStageInfo.pName(entryPoint);

            VkPipelineShaderStageCreateInfo fragShaderStageInfo = shaderStages.get(1);

            fragShaderStageInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO);
            fragShaderStageInfo.stage(VK_SHADER_STAGE_FRAGMENT_BIT);
            fragShaderStageInfo.module(fragShaderModule);
            fragShaderStageInfo.pName(entryPoint);

            // ===> VERTEX STAGE <===

            VkPipelineVertexInputStateCreateInfo vertexInputInfo = VkPipelineVertexInputStateCreateInfo.calloc(stack);
            vertexInputInfo.sType(VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO);

            if (vertexInputDescription != null) {
                vertexInputInfo.pVertexBindingDescriptions(vertexInputDescription.bindingDescriptions);
                vertexInputInfo.pVertexAttributeDescriptions(vertexInputDescription.attributeDescriptions);
            }

            // ===> ASSEMBLY STAGE <===

            final int topology = PipelineState.AssemblyRasterState.decodeTopology(state.assemblyRasterState);

            VkPipelineInputAssemblyStateCreateInfo inputAssembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack);
            inputAssembly.sType(VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO);
            inputAssembly.topology(topology);
            inputAssembly.primitiveRestartEnable(false);

            // ===> VIEWPORT & SCISSOR

            VkPipelineViewportStateCreateInfo viewportState = VkPipelineViewportStateCreateInfo.calloc(stack);
            viewportState.sType(VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO);

            viewportState.viewportCount(1);
            viewportState.scissorCount(1);

            // ===> RASTERIZATION STAGE <===

            final int polygonMode = PipelineState.AssemblyRasterState.decodePolygonMode(state.assemblyRasterState);
            final int cullMode = PipelineState.AssemblyRasterState.decodeCullMode(state.assemblyRasterState);

            VkPipelineRasterizationStateCreateInfo rasterizer = VkPipelineRasterizationStateCreateInfo.calloc(stack);
            rasterizer.sType(VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO);
            rasterizer.depthClampEnable(false);
            rasterizer.rasterizerDiscardEnable(false);
            rasterizer.polygonMode(polygonMode);
            rasterizer.lineWidth(1.0f);
            rasterizer.cullMode(cullMode);
            rasterizer.frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE);
            rasterizer.depthBiasEnable(true);

            // ===> MULTISAMPLING <===

            VkPipelineMultisampleStateCreateInfo multisampling = VkPipelineMultisampleStateCreateInfo.calloc(stack);
            multisampling.sType(VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO);
            multisampling.sampleShadingEnable(false);
            multisampling.rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);

            // ===> DEPTH TEST <===

            VkPipelineDepthStencilStateCreateInfo depthStencil = VkPipelineDepthStencilStateCreateInfo.calloc(stack);
            depthStencil.sType(VK_STRUCTURE_TYPE_PIPELINE_DEPTH_STENCIL_STATE_CREATE_INFO);
            depthStencil.depthTestEnable(PipelineState.DepthState.depthTest(state.depthState_i));
            depthStencil.depthWriteEnable(PipelineState.DepthState.depthMask(state.depthState_i));
            depthStencil.depthCompareOp(PipelineState.DepthState.decodeDepthFun(state.depthState_i));
            depthStencil.depthBoundsTestEnable(false);
            depthStencil.minDepthBounds(0.0f); // Optional
            depthStencil.maxDepthBounds(1.0f); // Optional
            depthStencil.stencilTestEnable(false);

            // ===> COLOR BLENDING <===

            VkPipelineColorBlendAttachmentState.Buffer colorBlendAttachment = VkPipelineColorBlendAttachmentState.calloc(1, stack);
            colorBlendAttachment.colorWriteMask(state.colorMask_i);

            if (PipelineState.BlendState.enable(state.blendState_i)) {
                colorBlendAttachment.blendEnable(true);
                colorBlendAttachment.srcColorBlendFactor(PipelineState.BlendState.getSrcRgbFactor(state.blendState_i));
                colorBlendAttachment.dstColorBlendFactor(PipelineState.BlendState.getDstRgbFactor(state.blendState_i));
                colorBlendAttachment.colorBlendOp(PipelineState.BlendState.blendOp(state.blendState_i));
                colorBlendAttachment.srcAlphaBlendFactor(PipelineState.BlendState.getSrcAlphaFactor(state.blendState_i));
                colorBlendAttachment.dstAlphaBlendFactor(PipelineState.BlendState.getDstAlphaFactor(state.blendState_i));
                colorBlendAttachment.alphaBlendOp(PipelineState.BlendState.blendOp(state.blendState_i));
            }
            else {
                colorBlendAttachment.blendEnable(false);
            }

            VkPipelineColorBlendStateCreateInfo colorBlending = VkPipelineColorBlendStateCreateInfo.calloc(stack);
            colorBlending.sType(VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO);
            colorBlending.logicOpEnable(PipelineState.LogicOpState.enable(state.logicOp_i));
            colorBlending.logicOp(PipelineState.LogicOpState.decodeFun(state.logicOp_i));
            colorBlending.pAttachments(colorBlendAttachment);
            colorBlending.blendConstants(stack.floats(0.0f, 0.0f, 0.0f, 0.0f));

            // ===> DYNAMIC STATES <===

            VkPipelineDynamicStateCreateInfo dynamicStates = VkPipelineDynamicStateCreateInfo.calloc(stack);
            dynamicStates.sType(VK_STRUCTURE_TYPE_PIPELINE_DYNAMIC_STATE_CREATE_INFO);

            if (topology == VK_PRIMITIVE_TOPOLOGY_LINE_LIST || polygonMode == VK_POLYGON_MODE_LINE) {
                dynamicStates.pDynamicStates(
                        stack.ints(VK_DYNAMIC_STATE_DEPTH_BIAS, VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR,
                                   VK_DYNAMIC_STATE_LINE_WIDTH));
            }
            else {
                dynamicStates.pDynamicStates(
                        stack.ints(VK_DYNAMIC_STATE_DEPTH_BIAS, VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            }

            VkGraphicsPipelineCreateInfo.Buffer pipelineInfo = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            pipelineInfo.sType(VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO);
            pipelineInfo.pStages(shaderStages);
            pipelineInfo.pVertexInputState(vertexInputInfo);
            pipelineInfo.pInputAssemblyState(inputAssembly);
            pipelineInfo.pViewportState(viewportState);
            pipelineInfo.pRasterizationState(rasterizer);
            pipelineInfo.pMultisampleState(multisampling);
            pipelineInfo.pDepthStencilState(depthStencil);
            pipelineInfo.pColorBlendState(colorBlending);
            pipelineInfo.pDynamicState(dynamicStates);
            pipelineInfo.layout(pipelineLayout);
            pipelineInfo.basePipelineHandle(VK_NULL_HANDLE);
            pipelineInfo.basePipelineIndex(-1);

            if (!Vulkan.DYNAMIC_RENDERING) {
                pipelineInfo.renderPass(state.renderPass.getId());
                pipelineInfo.subpass(0);
            }
            else {
                //dyn-rendering
                VkPipelineRenderingCreateInfoKHR renderingInfo = VkPipelineRenderingCreateInfoKHR.calloc(stack);
                renderingInfo.sType(KHRDynamicRendering.VK_STRUCTURE_TYPE_PIPELINE_RENDERING_CREATE_INFO_KHR);

                int vkmod$colorFormat;
                int vkmod$depthFormat;
                if (state.renderPass != null) {
                    Framebuffer framebuffer = state.renderPass.getFramebuffer();
                    vkmod$colorFormat = framebuffer.getFormat();
                    vkmod$depthFormat = framebuffer.getDepthFormat();
                } else {
                    // 与官方一致：用当前 render pass 的真实附件格式（无深度则为 UNDEFINED）
                    vkmod$colorFormat = net.vulkanmod.render.engine.VkRenderPass.vkmod$curColorFmt;
                    vkmod$depthFormat = net.vulkanmod.render.engine.VkRenderPass.vkmod$curDepthFmt;
                }
                renderingInfo.pColorAttachmentFormats(stack.ints(vkmod$colorFormat));
                renderingInfo.depthAttachmentFormat(vkmod$depthFormat);
                if (vkmod$depthFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D16_UNORM_S8_UINT
                        || vkmod$depthFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D24_UNORM_S8_UINT
                        || vkmod$depthFormat == org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT_S8_UINT) {
                    renderingInfo.stencilAttachmentFormat(vkmod$depthFormat);
                }
                pipelineInfo.pNext(renderingInfo);
            }

            LongBuffer pGraphicsPipeline = stack.mallocLong(1);

            int vkmod$result = vkCreateGraphicsPipelines(DeviceManager.vkDevice, PIPELINE_CACHE, pipelineInfo, null, pGraphicsPipeline);
            if (vkmod$result != org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                int vkmod$colorFmt = -1;
                int vkmod$depthFmt = -1;
                long vkmod$passId = -1;
                try {
                    Framebuffer vkmod$fb = state.renderPass != null
                            ? state.renderPass.getFramebuffer()
                            : Renderer.getInstance().getMainPass().getMainFramebuffer();
                    vkmod$colorFmt = vkmod$fb.getFormat();
                    vkmod$depthFmt = vkmod$fb.getDepthFormat();
                    vkmod$passId = state.renderPass != null ? state.renderPass.getId() : -1;
                } catch (Throwable t) {
                    net.vulkanmod.vulkan.util.SilentFailure.log("管线失败诊断格式探测", t);
                }
                net.vulkanmod.Initializer.LOGGER.warn(
                        "[vkpipeline-fail] {} result={} dynRen={} pass={} colorFmt={} depthFmt={} vtxBindings={} vtxAttrs={} topo={} poly={} cull={} front={} depthTest={} depthWrite={} cmp={} samples={} dynStates={}",
                        this.name, vkmod$result, Vulkan.DYNAMIC_RENDERING, vkmod$passId, vkmod$colorFmt, vkmod$depthFmt,
                        this.vertexInputDescription.bindingDescriptions == null ? 0 : this.vertexInputDescription.bindingDescriptions.capacity(),
                        this.vertexInputDescription.attributeDescriptions == null ? 0 : this.vertexInputDescription.attributeDescriptions.capacity(),
                        rasterizer.polygonMode(), rasterizer.polygonMode(), rasterizer.cullMode(), rasterizer.frontFace(),
                        depthStencil.depthTestEnable(), depthStencil.depthWriteEnable(), depthStencil.depthCompareOp(),
                        multisampling.rasterizationSamples(), dynamicStates.pDynamicStates() == null ? 0 : dynamicStates.pDynamicStates().capacity());

                if (Vulkan.DYNAMIC_RENDERING) {
                    // 失败兜底：去掉深度/模板格式再试一次（多为纯颜色 blit 管线）
                    try {
                        VkPipelineRenderingCreateInfoKHR vkmod$ri =
                                VkPipelineRenderingCreateInfoKHR.create(pipelineInfo.pNext());
                        vkmod$ri.depthAttachmentFormat(org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED);
                        vkmod$ri.stencilAttachmentFormat(org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED);
                        vkmod$result = vkCreateGraphicsPipelines(DeviceManager.vkDevice, PIPELINE_CACHE, pipelineInfo, null, pGraphicsPipeline);
                        net.vulkanmod.Initializer.LOGGER.warn("[vkpipeline-fail] {} retry without depth result={}", this.name, vkmod$result);
                    } catch (Throwable t) {
                        net.vulkanmod.Initializer.LOGGER.warn("[vkpipeline-fail] {} retry-without-depth error {}", this.name, t.toString());
                    }
                }

                if (vkmod$result != org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                    // 兜底：不用管线缓存再试（缓存损坏/来自旧驱动时 Mali 会直接拒绝）
                    int vkmod$noCache = vkCreateGraphicsPipelines(DeviceManager.vkDevice, org.lwjgl.vulkan.VK10.VK_NULL_HANDLE,
                            pipelineInfo, null, pGraphicsPipeline);
                    net.vulkanmod.Initializer.LOGGER.warn("[vkpipeline-fail] {} no-cache retry result={} cache=0x{}",
                            this.name, vkmod$noCache, Long.toHexString(PIPELINE_CACHE));
                    if (vkmod$noCache == org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                        vkmod$result = vkmod$noCache;
                    }
                }

                if (vkmod$result != org.lwjgl.vulkan.VK10.VK_SUCCESS && Vulkan.DYNAMIC_RENDERING && state.renderPass != null) {
                    pipelineInfo.pNext(0L);
                    pipelineInfo.renderPass(state.renderPass.getId());
                    pipelineInfo.subpass(0);
                    vkmod$result = vkCreateGraphicsPipelines(DeviceManager.vkDevice, PIPELINE_CACHE, pipelineInfo, null, pGraphicsPipeline);
                    net.vulkanmod.Initializer.LOGGER.warn("[vkpipeline-fail] {} classic renderPass retry result={}", this.name, vkmod$result);
                }
            }

            Vulkan.checkResult(vkmod$result, "Failed to create graphics pipeline " + this.name);

            return pGraphicsPipeline.get(0);
        }
    }

    private void createShaderModules(Builder builder) {
        ByteBuffer vsSpirv;
        if (builder.shadersSpirv.containsKey(SpirvCompiler.ShaderKind.VERTEX_SHADER)) {
            vsSpirv = builder.shadersSpirv.get(SpirvCompiler.ShaderKind.VERTEX_SHADER);
        }
        else {
            String vsh = builder.shadersSrc.get(SpirvCompiler.ShaderKind.VERTEX_SHADER);
            SpirvCompiler.SPIRV vertShaderSPIRV = SpirvCompiler.compileShader(String.format("%s.vsh", name), vsh, SpirvCompiler.ShaderKind.VERTEX_SHADER);
            vsSpirv = vertShaderSPIRV.bytecode();
        }

        ByteBuffer fsSpirv;
        if (builder.shadersSpirv.containsKey(SpirvCompiler.ShaderKind.FRAGMENT_SHADER)) {
            fsSpirv = builder.shadersSpirv.get(SpirvCompiler.ShaderKind.FRAGMENT_SHADER);
        }
        else  {
            String fsh = builder.shadersSrc.get(SpirvCompiler.ShaderKind.FRAGMENT_SHADER);
            SpirvCompiler.SPIRV fragShaderSPIRV = SpirvCompiler.compileShader(String.format("%s.fsh", name), fsh, SpirvCompiler.ShaderKind.FRAGMENT_SHADER);
            fsSpirv = fragShaderSPIRV.bytecode();
        }


        this.vertShaderModule = createShaderModule(vsSpirv);
        this.fragShaderModule = createShaderModule(fsSpirv);
    }

    public void cleanUp() {
        vkDestroyShaderModule(DeviceManager.vkDevice, vertShaderModule, null);
        vkDestroyShaderModule(DeviceManager.vkDevice, fragShaderModule, null);

        vertexInputDescription.cleanUp();

        destroyDescriptorSets();

        graphicsPipelines.forEach((state, pipeline) -> {
            vkDestroyPipeline(DeviceManager.vkDevice, pipeline, null);
        });
        graphicsPipelines.clear();

        vkDestroyDescriptorSetLayout(DeviceManager.vkDevice, descriptorSetLayout, null);
        vkDestroyPipelineLayout(DeviceManager.vkDevice, pipelineLayout, null);

        PIPELINES.remove(this);
        Renderer.getInstance().removeUsedPipeline(this);
    }

    static class VertexInputDescription {
        final VkVertexInputAttributeDescription.Buffer attributeDescriptions;
        final VkVertexInputBindingDescription.Buffer bindingDescriptions;

        VertexInputDescription(VertexFormat vertexFormat) {
            if (vertexFormat != null && vertexFormat != net.vulkanmod.render.vertex.CustomVertexFormat.NONE) {
                this.bindingDescriptions = getBindingDescription(vertexFormat);
                this.attributeDescriptions = getAttributeDescriptions(vertexFormat);
            }
            else {
                this.bindingDescriptions = null;
                this.attributeDescriptions = null;
            }
        }

        void cleanUp() {
            if (this.bindingDescriptions != null) {
                MemoryUtil.memFree(this.bindingDescriptions);
                MemoryUtil.memFree(this.attributeDescriptions);
            }
        }
    }

    private static VkVertexInputBindingDescription.Buffer getBindingDescription(VertexFormat vertexFormat) {
        VkVertexInputBindingDescription.Buffer bindingDescription = VkVertexInputBindingDescription.calloc(1);

        bindingDescription.binding(0);
        bindingDescription.stride(vertexFormat.getVertexSize());
        bindingDescription.inputRate(VK_VERTEX_INPUT_RATE_VERTEX);

        return bindingDescription;
    }

    private static VkVertexInputAttributeDescription.Buffer getAttributeDescriptions(VertexFormat vertexFormat) {
        List<VertexFormatElement> elements = vertexFormat.getElements();

        int size = elements.size();

        VkVertexInputAttributeDescription.Buffer attributeDescriptions = VkVertexInputAttributeDescription.calloc(size);

        for (int i = 0; i < size; ++i) {
            VkVertexInputAttributeDescription posDescription = attributeDescriptions.get(i);
            posDescription.binding(0);
            posDescription.location(i);

            VertexFormatElement formatElement = elements.get(i);
            posDescription.format(VkGpuTexture.vkFormat(formatElement.format()));
            posDescription.offset(formatElement.offset());
        }

        return attributeDescriptions;
    }
}
