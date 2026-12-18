package net.vulkanmod.render.engine;

import com.mojang.blaze3d.PrimitiveTopology;

import com.mojang.blaze3d.IndexType;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.buffers.GpuFence;
import com.mojang.blaze3d.opengl.*;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.pipeline.BlendFunction;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuQuery;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderPassDescriptor;
import com.mojang.blaze3d.systems.TransientMemory;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.logging.LogUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ARGB;
import net.vulkanmod.gl.VkGlFramebuffer;
import net.vulkanmod.gl.VkGlTexture;
import net.vulkanmod.interfaces.shader.ExtendedRenderPipeline;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.memory.buffer.Buffer;
import net.vulkanmod.vulkan.memory.buffer.StagingBuffer;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.queue.GraphicsQueue;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.descriptor.ImageDescriptor;
import net.vulkanmod.vulkan.shader.descriptor.UBO;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.jetbrains.annotations.Nullable;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public class VkCommandEncoder implements CommandEncoderBackend {
    private static final Logger LOGGER = LogUtils.getLogger();
    private final VkGpuDevice device;

    @Nullable
    private RenderPipeline lastPipeline;
    private boolean inRenderPass;

    @Nullable
    private EGlProgram lastProgram;

    @Override
    public void submit() {
        Renderer.getInstance().endFrame();
    }

    @Override
    public TransientMemory transientMemory() {
        return this.transientMemory;
    }

    @Override
    public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }

        GpuTextureView colorView = null;
        org.joml.Vector4fc clearColor = null;
        for (var attachment : descriptor.colorAttachments()) {
            if (attachment != null) {
                colorView = attachment.textureView();
                clearColor = attachment.clearValue().orElse(null);
                break;
            }
        }
        if (colorView == null) {
            throw new IllegalStateException("Render pass without a color attachment is not supported");
        }

        GpuTextureView depthView = null;
        Double clearDepth = null;
        if (descriptor.depthAttachment() != null) {
            depthView = descriptor.depthAttachment().textureView();
            var cd = descriptor.depthAttachment().clearValue();
            if (cd.isPresent()) {
                clearDepth = cd.getAsDouble();
            }
        }

        boolean mainTarget = Renderer.getInstance().getMainPass().getColorAttachment() == colorView.texture();
        boolean vkmod$ownScope = false;
        if (mainTarget) {
            // 与官方一致：每个 render pass 切换成独立的动态渲染作用域（rebindMainTarget 会结束旧作用域并开启 aux 作用域）
            this.inRenderPass = true;
            Renderer.getInstance().getMainPass().rebindMainTarget();
            this.lastPipeline = null;
            vkmod$ownScope = true;
        } else {
            // 离屏目标暂不支持（没有对应的 vulkan framebuffer 条目），跳过该 pass 的绘制以免画错目标
            this.lastPipeline = null;
            vkmod$setFormats(colorView, depthView);
            VkRenderPass vkmod$rp = new VkRenderPass(this, depthView != null, true);
            vkmod$rp.vkmod$skipDraws = true;
            if (!vkmod$warnedOffscreen) {
                vkmod$warnedOffscreen = true;
                net.vulkanmod.Initializer.LOGGER.warn("[vkpass] offscreen pass skipped (no vulkan framebuffer): {}",
                        descriptor.label().get());
            }
            return vkmod$rp;
        }

        // 描述符 pass 内的清屏暂不执行：帧级清屏已由 clearColorAndDepthTextures 完成

        Renderer.setViewport(0, 0, colorView.getWidth(0), colorView.getHeight(0));
        var vkmod$area = descriptor.renderArea;
        VkRenderPass vkmod$pass = null;
        Renderer.vkmod$renderPasses++;
        if (mainTarget) {
            // 嵌套在帧级动态渲染作用域内，管线格式必须与该作用域一致（含深度）
            try {
                var mainFb = Renderer.getInstance().getSwapChain();
                VkRenderPass.vkmod$curColorFmt = mainFb.getFormat();
                VkRenderPass.vkmod$curDepthFmt = mainFb.getDepthFormat();
            } catch (Throwable t) {
                net.vulkanmod.vulkan.util.SilentFailure.log("render-pass 主目标格式探测", t);
                vkmod$setFormats(colorView, depthView);
            }
        } else {
            vkmod$setFormats(colorView, depthView);
        }

        vkmod$pass = new VkRenderPass(this, depthView != null, !vkmod$ownScope);
        // 与官方一致：renderArea 作为裁剪区
        if (vkmod$area != null && !vkmod$area.fillsTexture(colorView)) {
            vkmod$pass.enableScissor(vkmod$area.x(), vkmod$area.y(), vkmod$area.width(), vkmod$area.height());
        }
        return vkmod$pass;
    }

    private static void vkmod$setFormats(GpuTextureView colorView, GpuTextureView depthView) {
        try {
            VkRenderPass.vkmod$curColorFmt = ((VkGpuTexture) ((VkTextureView) colorView).texture())
                    .getVulkanImage().format;
        } catch (Throwable t) {
            net.vulkanmod.vulkan.util.SilentFailure.log("render-pass 颜色格式探测", t);
            VkRenderPass.vkmod$curColorFmt = org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED;
        }
        if (depthView != null) {
            try {
                VkRenderPass.vkmod$curDepthFmt = ((VkGpuTexture) depthView.texture()).getVulkanImage().format;
                return;
            } catch (Throwable t) {
                net.vulkanmod.vulkan.util.SilentFailure.log("render-pass 深度格式探测", t);
            }
        }
        VkRenderPass.vkmod$curDepthFmt = org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED;
    }

    @Override
    public void submitRenderPass() {
    }

    @Override
    public void writeTimestamp(GpuQueryPool gpuQueryPool, int index) {
    }

    private int framebufferId = VkGlFramebuffer.genFramebufferId();
    private final TransientMemory transientMemory;

    protected VkCommandEncoder(VkGpuDevice glDevice) {
        this.device = glDevice;
        this.transientMemory = new VkTransientMemory(glDevice);
    }

    public RenderPassBackend createRenderPass(Supplier<String> supplier, GpuTextureView colorAttachmentView, OptionalInt optionalInt) {
        return this.createRenderPass(supplier, colorAttachmentView, optionalInt, null, OptionalDouble.empty());
    }

    public RenderPassBackend createRenderPass(Supplier<String> supplier, GpuTextureView colorAttachmentView, OptionalInt optionalInt, @Nullable GpuTextureView depthTexture, OptionalDouble optionalDouble) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        } else {
            if (optionalDouble.isPresent() && depthTexture == null) {
                LOGGER.warn("Depth clear value was provided but no depth texture is being used");
            }

            if (Renderer.getInstance().getMainPass().getColorAttachment() == colorAttachmentView.texture()) {
                Renderer.getInstance().getMainPass().rebindMainTarget();

                int j = 0;
                if (optionalInt.isPresent()) {
                    int k = optionalInt.getAsInt();
                    VRenderSystem.setClearColor(ARGB.redFloat(k), ARGB.greenFloat(k), ARGB.blueFloat(k), ARGB.alphaFloat(k));
                    j |= 16384;
                }

                if (depthTexture != null && optionalDouble.isPresent()) {
                    VRenderSystem.clearDepth(optionalDouble.getAsDouble());
                    j |= 256;
                }

                if (j != 0) {
                    Renderer.resetScissor();
                    VRenderSystem.depthMask(true);
                    for (int i = 0; i < 4; i++) VRenderSystem.colorMask(i, 1);
                    VRenderSystem.clear(j);
                }

                Renderer.setViewport(0, 0, colorAttachmentView.getWidth(0), colorAttachmentView.getHeight(0));
                Renderer.vkmod$renderPasses++;
                vkmod$setFormats(colorAttachmentView, depthTexture);
                return new VkRenderPass(this, depthTexture != null, true);
            }

            if (colorAttachmentView.isClosed()) {
                throw new IllegalStateException("Color texture is closed");
            } else if (depthTexture != null && depthTexture.isClosed()) {
                throw new IllegalStateException("Depth texture is closed");
            } else {
                this.inRenderPass = true;
                GpuTexture depthTexture1 = depthTexture != null ? depthTexture.texture() : null;
                VkFbo fbo = ((VkTextureView)colorAttachmentView).getFbo(depthTexture1);
                fbo.bind();

                int j = 0;
                if (optionalInt.isPresent()) {
                    int k = optionalInt.getAsInt();
                    VRenderSystem.setClearColor(ARGB.redFloat(k), ARGB.greenFloat(k), ARGB.blueFloat(k), ARGB.alphaFloat(k));
                    j |= 16384;
                }

                if (depthTexture != null && optionalDouble.isPresent()) {
                    VRenderSystem.clearDepth(optionalDouble.getAsDouble());
                    j |= 256;
                }

                if (j != 0) {
                    Renderer.resetScissor();
                    VRenderSystem.depthMask(true);
                    for (int i = 0; i < 4; i++) VRenderSystem.colorMask(i, 1);
                    VRenderSystem.clear(j);
                }

                Renderer.setViewport(0, 0, colorAttachmentView.getWidth(0), colorAttachmentView.getHeight(0));
                this.lastPipeline = null;
                Renderer.vkmod$renderPasses++;
                try {
                    VkRenderPass.vkmod$curColorFmt = ((VkGpuTexture) ((VkTextureView) colorAttachmentView).texture())
                            .getVulkanImage().format;
                } catch (Throwable t) {
                    net.vulkanmod.vulkan.util.SilentFailure.log("clear 通道颜色格式探测", t);
                    VkRenderPass.vkmod$curColorFmt = org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED;
                }
                if (depthTexture != null) {
                    try {
                        VkRenderPass.vkmod$curDepthFmt = ((VkGpuTexture) depthTexture.texture()).getVulkanImage().format;
                    } catch (Throwable t) {
                        net.vulkanmod.vulkan.util.SilentFailure.log("clear 通道深度格式探测", t);
                        VkRenderPass.vkmod$curDepthFmt = org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED;
                    }
                } else {
                    VkRenderPass.vkmod$curDepthFmt = org.lwjgl.vulkan.VK10.VK_FORMAT_UNDEFINED;
                }
                return new VkRenderPass(this, depthTexture != null, true);
            }
        }

    }

    public void clearColorTexture(GpuTexture colorAttachment, int clearColor) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }
        else if (Renderer.isRecording()) {
            if (Renderer.getInstance().getMainPass().getColorAttachment() == colorAttachment) {
                Renderer.getInstance().getMainPass().rebindMainTarget();

                VRenderSystem.setClearColor(ARGB.redFloat(clearColor), ARGB.greenFloat(clearColor), ARGB.blueFloat(clearColor), ARGB.alphaFloat(clearColor));
                Renderer.clearAttachments(0x4000);
            }
            else {
                VkGpuTexture vkGpuTexture = (VkGpuTexture) colorAttachment;
                VkGlFramebuffer.bindFramebuffer(GL30.GL_FRAMEBUFFER, framebufferId);
                VkGlFramebuffer.framebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, vkGpuTexture.glId(), 0);

                VkGlFramebuffer.beginRendering(VkGlFramebuffer.getFramebuffer(framebufferId));
                VRenderSystem.setClearColor(ARGB.redFloat(clearColor), ARGB.greenFloat(clearColor), ARGB.blueFloat(clearColor), ARGB.alphaFloat(clearColor));
                Renderer.clearAttachments(0x4000);
                Renderer.getInstance().endRenderPass();

                VkFbo fbo = ((VkGpuTexture)colorAttachment).getFbo(null);

                ((VkGpuTexture) colorAttachment).setClearColor(clearColor);

                Framebuffer boundFramebuffer = Renderer.getInstance().getBoundFramebuffer();
                if (boundFramebuffer != null && boundFramebuffer.getColorAttachment() == ((VkGpuTexture) colorAttachment).getVulkanImage()) {
                    fbo.clearAttachments();
                }
            }
        }
        else {
            GraphicsQueue graphicsQueue = DeviceManager.getGraphicsQueue();
            var commandBuffer = graphicsQueue.getCommandBuffer();
            VkGpuTexture vkGpuTexture = (VkGpuTexture) colorAttachment;

            VkGlFramebuffer glFramebuffer = VkGlFramebuffer.getFramebuffer(this.framebufferId);
            glFramebuffer.setAttachmentTexture(GL30.GL_COLOR_ATTACHMENT0, vkGpuTexture.glId());
            glFramebuffer.create();

            Framebuffer framebuffer = glFramebuffer.getFramebuffer();
            var renderPass = glFramebuffer.getRenderPass();
            try (MemoryStack stack = stackPush()) {
                framebuffer.beginRenderPass(commandBuffer.handle, renderPass, stack);
            }

            VRenderSystem.setClearColor(ARGB.redFloat(clearColor), ARGB.greenFloat(clearColor), ARGB.blueFloat(clearColor), ARGB.alphaFloat(clearColor));
            Renderer.clearAttachments(commandBuffer.handle, 0x4000, 0, 0, framebuffer.getWidth(), framebuffer.getHeight());
            renderPass.endRenderPass(commandBuffer.handle);

            long fence = graphicsQueue.submitCommands(commandBuffer);
            Synchronization.waitFence(fence);
        }
    }

    public void clearColorAndDepthTextures(GpuTexture colorAttachment, int clearColor, GpuTexture depthAttachment, double clearDepth) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }
        else {
            if (Renderer.getInstance().getMainPass().getColorAttachment() == colorAttachment) {
                Renderer.getInstance().getMainPass().rebindMainTarget();

                VRenderSystem.clearDepth(clearDepth);
                VRenderSystem.setClearColor(ARGB.redFloat(clearColor), ARGB.greenFloat(clearColor), ARGB.blueFloat(clearColor), ARGB.alphaFloat(clearColor));
                Renderer.clearAttachments(0x4100);
            }
            else {
                VkFbo fbo = ((VkGpuTexture)colorAttachment).getFbo(depthAttachment);

                ((VkGpuTexture) colorAttachment).setClearColor(clearColor);
                ((VkGpuTexture) depthAttachment).setDepthClearValue((float) clearDepth);

                Framebuffer boundFramebuffer = Renderer.getInstance().getBoundFramebuffer();
                if (boundFramebuffer != null && boundFramebuffer.getColorAttachment() == ((VkGpuTexture) colorAttachment).getVulkanImage()
                    && boundFramebuffer.getDepthAttachment() == ((VkGpuTexture) depthAttachment).getVulkanImage())
                {
                    fbo.clearAttachments();
                }
            }
        }
    }

    @Override
    public void clearColorTexture(GpuTexture colorAttachment, org.joml.Vector4fc color) {
        this.clearColorTexture(colorAttachment, net.minecraft.util.ARGB.colorFromFloat(color.w(), color.x(), color.y(), color.z()));
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorAttachment, org.joml.Vector4fc color, GpuTexture depthAttachment, double clearDepth) {
        this.clearColorAndDepthTextures(colorAttachment, net.minecraft.util.ARGB.colorFromFloat(color.w(), color.x(), color.y(), color.z()), depthAttachment, clearDepth);
    }

    @Override
    public void clearColorAndDepthTextures(GpuTexture colorAttachment, org.joml.Vector4fc color, GpuTexture depthAttachment, double clearDepth, int x0, int y0, int width, int height) {
        this.clearColorAndDepthTextures(colorAttachment, net.minecraft.util.ARGB.colorFromFloat(color.w(), color.x(), color.y(), color.z()), depthAttachment, clearDepth, x0, y0, width, height);
    }

    public void clearColorAndDepthTextures(GpuTexture colorAttachment, int clearColor, GpuTexture depthAttachment, double clearDepth, int x0, int y0, int width, int height) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }
        // 与官方一致：以完整纹理建立临时 pass，再用 vkCmdClearAttachments 按矩形清除
        try (MemoryStack stack = stackPush()) {
            GpuTextureView colorView = this.device.createTextureView(colorAttachment);
            GpuTextureView depthView = depthAttachment != null ? this.device.createTextureView(depthAttachment) : null;
            try {
                var desc = com.mojang.blaze3d.systems.RenderPassDescriptor.create(() -> "ClearColorDepthTextures")
                        .withColorAttachment(colorView)
                        .withRenderArea(new com.mojang.blaze3d.systems.RenderPass.RenderArea(
                                0, 0, colorAttachment.getWidth(0), colorAttachment.getHeight(0)));
                if (depthView != null) {
                    desc.withDepthAttachment(depthView);
                }
                RenderPassBackend pass = this.createRenderPass(desc);

                VkClearRect.Buffer rects = VkClearRect.calloc(1, stack);
                rects.baseArrayLayer(0);
                rects.layerCount(1);
                rects.rect().offset().set(x0, colorAttachment.getHeight(0) - height - y0);
                rects.rect().extent().set(width, height);

                int count = depthView != null ? 2 : 1;
                VkClearAttachment.Buffer attachments = VkClearAttachment.calloc(count, stack);
                VkClearValue colorValue = VkClearValue.calloc(stack);
                colorValue.color().float32(0, ARGB.redFloat(clearColor));
                colorValue.color().float32(1, ARGB.greenFloat(clearColor));
                colorValue.color().float32(2, ARGB.blueFloat(clearColor));
                colorValue.color().float32(3, ARGB.alphaFloat(clearColor));
                attachments.get(0).aspectMask(org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT);
                attachments.get(0).clearValue(colorValue);
                if (depthView != null) {
                    VkClearValue depthValue = VkClearValue.calloc(stack);
                    depthValue.depthStencil().depth((float) clearDepth);
                    attachments.get(1).aspectMask(org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_DEPTH_BIT);
                    attachments.get(1).clearValue(depthValue);
                }
                org.lwjgl.vulkan.VK12.vkCmdClearAttachments(Renderer.getCommandBuffer(), attachments, rects);

                ((VkRenderPass) pass).close();
            } finally {
                colorView.close();
                if (depthView != null) {
                    depthView.close();
                }
            }
        }
    }

    @Override
    public void clearDepthTexture(GpuTexture depthAttachment, double clearDepth) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before creating a new one!");
        }
        else {
            Framebuffer boundFramebuffer = Renderer.getInstance().getBoundFramebuffer();
            if (boundFramebuffer != null && boundFramebuffer.getDepthAttachment() == ((VkGpuTexture) depthAttachment).getVulkanImage()) {
                VRenderSystem.clearDepth(clearDepth);
                Renderer.clearAttachments(0x100);
            }
            else {
                ((VkGpuTexture) depthAttachment).setDepthClearValue((float) clearDepth);
            }
        }
    }

    @Override
    public void writeToBuffer(GpuBufferSlice gpuBufferSlice, ByteBuffer byteBuffer) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else {
            VkGpuBuffer vkGpuBuffer = (VkGpuBuffer) gpuBufferSlice.buffer();
            if (vkGpuBuffer.closed) {
                throw new IllegalStateException("Buffer already closed");
            }
            else {
                int size = byteBuffer.remaining();
                if (size + gpuBufferSlice.offset() > vkGpuBuffer.size()) {
                    throw new IllegalArgumentException(
                            "Cannot write more data than this buffer can hold (attempting to write " + size + " bytes at offset " + gpuBufferSlice.offset() + " to " + gpuBufferSlice.length() + " slice size)"
                    );
                } else {
                    long dstOffset = gpuBufferSlice.offset();

                    var commandBuffer = Renderer.getInstance().getTransferCb();

                    StagingBuffer stagingBuffer = Vulkan.getStagingBuffer();
                    stagingBuffer.copyBuffer(size, byteBuffer);

                    long srcOffset = stagingBuffer.getOffset();

                    try (MemoryStack stack = MemoryStack.stackPush()) {
                        if (!commandBuffer.isRecording()) {
                            commandBuffer.begin(stack);
                        }

                        VkMemoryBarrier.Buffer barrier = VkMemoryBarrier.calloc(1, stack);
                        barrier.sType$Default();

                        VkBufferMemoryBarrier.Buffer bufferMemoryBarriers = VkBufferMemoryBarrier.calloc(1, stack);
                        VkBufferMemoryBarrier bufferMemoryBarrier = bufferMemoryBarriers.get(0);
                        bufferMemoryBarrier.sType$Default();
                        bufferMemoryBarrier.buffer(vkGpuBuffer.buffer.getId());
                        bufferMemoryBarrier.srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                        bufferMemoryBarrier.dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
                        bufferMemoryBarrier.size(VK_WHOLE_SIZE);

                        vkCmdPipelineBarrier(commandBuffer.handle,
                                             VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT,
                                             0,
                                             barrier,
                                             bufferMemoryBarriers,
                                             null);

                        VkBufferCopy.Buffer copyRegion = VkBufferCopy.calloc(1, stack);
                        copyRegion.size(size);
                        copyRegion.srcOffset(srcOffset);
                        copyRegion.dstOffset(dstOffset);

                        vkCmdCopyBuffer(commandBuffer.handle, stagingBuffer.getId(), vkGpuBuffer.buffer.getId(), copyRegion);
                    }
                }
            }
        }
    }

    public GpuBufferSlice.MappedView mapBuffer(GpuBuffer gpuBuffer, boolean readable, boolean writable) {
        return this.mapBuffer(gpuBuffer.slice(), readable, writable);
    }

    public GpuBufferSlice.MappedView mapBuffer(GpuBufferSlice gpuBufferSlice, boolean readable, boolean writable) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else {
            VkGpuBuffer gpuBuffer = (VkGpuBuffer)(gpuBufferSlice.buffer());
            if (gpuBuffer.closed) {
                throw new IllegalStateException("Buffer already closed");
            } else if (!readable && !writable) {
                throw new IllegalArgumentException("At least read or write must be true");
            } else if (readable && (gpuBuffer.usage() & 1) == 0) {
                throw new IllegalStateException("Buffer is not readable");
            } else if (writable && (gpuBuffer.usage() & 2) == 0) {
                throw new IllegalStateException("Buffer is not writable");
            } else if (gpuBufferSlice.offset() + gpuBufferSlice.length() > gpuBuffer.size()) {
                throw new IllegalArgumentException(
                        "Cannot map more data than this buffer can hold (attempting to map "
                        + gpuBufferSlice.length()
                        + " bytes at offset "
                        + gpuBufferSlice.offset()
                        + " from "
                        + gpuBuffer.size()
                        + " size buffer)"
                );
            } else {
                int i = 0;
                if (readable) {
                    i |= 1;
                }

                if (writable) {
                    i |= 34;
                }

                ByteBuffer byteBuffer = MemoryUtil.memByteBuffer(gpuBuffer.getBuffer().getDataPtr() + gpuBufferSlice.offset(), (int) gpuBufferSlice.length());
                return new GpuBufferSlice.MappedView(gpuBufferSlice, byteBuffer, () -> {});
            }
        }
    }

    // NeoForge adds this operation to the vanilla command encoder.
    public void clearStencilTexture(GpuTexture texture, int value) {
        if (inRenderPass) throw new IllegalStateException("Cannot clear stencil during a render pass");
        if (!texture.getFormat().hasStencilAspect()) throw new IllegalArgumentException("Texture has no stencil");
        Renderer.getInstance().endRenderPass();
        VulkanImage image = ((VkGpuTexture) texture).getVulkanImage();
        VkCommandBuffer command = Renderer.getCommandBuffer();
        try (MemoryStack stack = stackPush()) {
            int layout = image.getCurrentLayout();
            image.transitionImageLayout(stack, command, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            var range = org.lwjgl.vulkan.VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_STENCIL_BIT)
                    .levelCount(texture.getMipLevels()).layerCount(texture.getDepthOrLayers());
            var clear = org.lwjgl.vulkan.VkClearDepthStencilValue.calloc(stack).stencil(value);
            vkCmdClearDepthStencilImage(command, image.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
            if (layout != VK_IMAGE_LAYOUT_UNDEFINED) image.transitionImageLayout(stack, command, layout);
        }
    }

    @Override
    public void copyBufferToTexture(GpuBufferSlice source, int sourceX, int sourceY, int sourceWidth, int sourceHeight,
                                    GpuTexture destination, int destinationX, int destinationY, int copyWidth,
                                    int copyHeight, int mipLevel, int arrayLayer) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        }
        VkGpuBuffer vkBuffer = (VkGpuBuffer) source.buffer();
        VkGpuTexture vkTexture = (VkGpuTexture) destination;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().beginCommands();
            VkCommandBuffer cmd = commandBuffer.getHandle();
            VulkanImage image = vkTexture.getVulkanImage();
            Buffer buffer = vkBuffer.getBuffer();

            int prevLayout = image.getCurrentLayout();
            image.transitionImageLayout(stack, cmd, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);

            int formatSize = image.formatSize;
            int bufferOffset = (int) (source.offset() + (long) (sourceX + sourceY * sourceWidth) * formatSize);
            ImageUtil.copyBufferToImageCmd(stack, cmd, buffer.getId(), image.getId(),
                    arrayLayer, mipLevel, copyWidth, copyHeight, destinationX, destinationY,
                    bufferOffset, sourceWidth, sourceHeight);

            image.transitionImageLayout(stack, cmd, prevLayout);
        }
    }

    public void copyToBuffer(GpuBufferSlice gpuBufferSlice, GpuBufferSlice gpuBufferSlice2) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else {
            VkGpuBuffer vkGpuBuffer = (VkGpuBuffer) gpuBufferSlice.buffer();
            VkGpuBuffer vkGpuBuffer2 = (VkGpuBuffer) gpuBufferSlice2.buffer();

            if (vkGpuBuffer.closed) {
                throw new IllegalStateException("Source buffer already closed");
            }
            if (vkGpuBuffer2.closed) {
                throw new IllegalStateException("Target buffer already closed");
            }
            if ((vkGpuBuffer.usage() & GpuBuffer.USAGE_COPY_SRC) == 0) {
                throw new IllegalStateException("Source buffer needs USAGE_COPY_SRC to be a source for a copy");
            }
            if ((vkGpuBuffer2.usage() & GpuBuffer.USAGE_COPY_DST) == 0) {
                throw new IllegalStateException("Target buffer needs USAGE_COPY_DST to be a destination for a copy");
            }
            if (gpuBufferSlice.length() != gpuBufferSlice2.length()) {
                throw new IllegalArgumentException("Cannot copy from slice of size " + gpuBufferSlice.length()
                                                   + " to slice of size " + gpuBufferSlice2.length() + ", they must be equal");
            }
            if (gpuBufferSlice.offset() + gpuBufferSlice.length() > vkGpuBuffer.size()) {
                throw new IllegalArgumentException("Cannot copy more data than the source buffer holds (attempting to copy "
                                                   + gpuBufferSlice.length() + " bytes at offset " + gpuBufferSlice.offset()
                                                   + " from " + vkGpuBuffer.size() + " size buffer)");
            }
            if (gpuBufferSlice2.offset() + gpuBufferSlice2.length() > vkGpuBuffer2.size()) {
                throw new IllegalArgumentException("Cannot copy more data than the target buffer can hold (attempting to copy "
                                                   + gpuBufferSlice2.length() + " bytes at offset " + gpuBufferSlice2.offset()
                                                   + " to " + vkGpuBuffer2.size() + " size buffer)");
            }

            try (MemoryStack stack = stackPush()) {
                VkBufferCopy.Buffer region = VkBufferCopy.calloc(1, stack);
                region.srcOffset(gpuBufferSlice.offset());
                region.dstOffset(gpuBufferSlice2.offset());
                region.size(gpuBufferSlice.length());

                vkCmdCopyBuffer(Renderer.getCommandBuffer(), vkGpuBuffer.buffer.getId(), vkGpuBuffer2.buffer.getId(), region);
            }
        }
    }

    public void writeToTexture(GpuTexture gpuTexture, NativeImage nativeImage) {
        int i = gpuTexture.getWidth(0);
        int j = gpuTexture.getHeight(0);
        if (nativeImage.getWidth() != i || nativeImage.getHeight() != j) {
            throw new IllegalArgumentException(
                    "Cannot replace texture of size " + i + "x" + j + " with image of size " + nativeImage.getWidth() + "x" + nativeImage.getHeight()
            );
        } else if (gpuTexture.isClosed()) {
            throw new IllegalStateException("Destination texture is closed");
        } else {
            this.writeToTexture(gpuTexture, nativeImage, 0, 0, 0, 0, i, j, 0, 0);
        }
    }

    public void writeToTexture(GpuTexture gpuTexture, NativeImage nativeImage, int level, int arrayLayer, int xOffset, int yOffset, int width, int height, int unpackSkipPixels, int unpackSkipRows) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else if (level >= 0 && level < gpuTexture.getMipLevels()) {
            if (unpackSkipPixels + width > nativeImage.getWidth() || unpackSkipRows + height > nativeImage.getHeight()) {
                throw new IllegalArgumentException(
                        "Copy source ("
                        + nativeImage.getWidth()
                        + "x"
                        + nativeImage.getHeight()
                        + ") is not large enough to read a rectangle of "
                        + width
                        + "x"
                        + height
                        + " from "
                        + unpackSkipPixels
                        + "x"
                        + unpackSkipRows
                );
            } else if (xOffset + width > gpuTexture.getWidth(level) || yOffset + height > gpuTexture.getHeight(level)) {
                throw new IllegalArgumentException(
                        "Dest texture (" + width + "x" + height + ") is not large enough to write a rectangle of " + width + "x" + height + " at " + xOffset + "x" + yOffset + " (at mip level " + level + ")"
                );
            } else if (gpuTexture.isClosed()) {
                throw new IllegalStateException("Destination texture is closed");
            } else {
                VTextureSelector.setActiveTexture(0);
                var glTexture = VkGlTexture.getTexture(((GlTexture) gpuTexture).glId());
//                VTextureSelector.bindTexture(((VkGpuTexture) gpuTexture).getVulkanImage());
                VTextureSelector.bindTexture(glTexture.getVulkanImage());
                VTextureSelector.uploadSubTexture(level, arrayLayer, width, height, xOffset, yOffset, unpackSkipRows, unpackSkipPixels, nativeImage.getWidth(), nativeImage.getPointer());
            }
        } else {
            throw new IllegalArgumentException("Invalid mipLevel " + level + ", must be >= 0 and < " + gpuTexture.getMipLevels());
        }
    }

    @Override
    public void writeToTexture(GpuTexture gpuTexture, ByteBuffer byteBuffer, int level, int j, int xOffset, int yOffset, int width, int height) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else if (level >= 0 && level < gpuTexture.getMipLevels()) {
            if (width * height * 4 > byteBuffer.remaining()) {
                throw new IllegalArgumentException(
                        "Copy would overrun the source buffer (remaining length of " + byteBuffer.remaining() + ", but copy is " + width + "x" + height + ")"
                );
            } else if (xOffset + width > gpuTexture.getWidth(level) || yOffset + height > gpuTexture.getHeight(level)) {
                throw new IllegalArgumentException(
                        "Dest texture ("
                        + gpuTexture.getWidth(level)
                        + "x"
                        + gpuTexture.getHeight(level)
                        + ") is not large enough to write a rectangle of "
                        + width
                        + "x"
                        + height
                        + " at "
                        + xOffset
                        + "x"
                        + yOffset
                );
            } else if (gpuTexture.isClosed()) {
                throw new IllegalStateException("Destination texture is closed");
            } else if ((gpuTexture.usage() & 1) == 0) {
                throw new IllegalStateException("Color texture must have USAGE_COPY_DST to be a destination for a write");
            } else if (j >= gpuTexture.getDepthOrLayers()) {
                throw new UnsupportedOperationException("Depth or layer is out of range, must be >= 0 and < " + gpuTexture.getDepthOrLayers());
            }
            else {
                VkGpuTexture vkTexture = (VkGpuTexture) gpuTexture;
                VTextureSelector.setActiveTexture(0);
                VTextureSelector.bindTexture(vkTexture.getVulkanImage());
                VTextureSelector.uploadSubTexture(level, j, width, height, xOffset, yOffset, 0, 0, width, org.lwjgl.system.MemoryUtil.memAddress(byteBuffer));
            }
        } else {
            throw new IllegalArgumentException("Invalid mipLevel, must be >= 0 and < " + gpuTexture.getMipLevels());
        }
    }

    @Override
    public void copyTextureToBuffer(GpuTexture gpuTexture, GpuBuffer gpuBuffer, long i, Runnable runnable, int j) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else {
            this.copyTextureToBuffer(gpuTexture, gpuBuffer, i, runnable, j, 0, 0, gpuTexture.getWidth(j), gpuTexture.getHeight(j));
        }
    }

    @Override
    public void copyTextureToBuffer(GpuTexture gpuTexture, GpuBuffer gpuBuffer, long dstOffset, Runnable runnable, int mipLevel, int xOffset, int yOffset, int width, int height) {
        VkGpuBuffer vkGpuBuffer = (VkGpuBuffer) gpuBuffer;
        VkGpuTexture vkGpuTexture = (VkGpuTexture) gpuTexture;

        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else if (mipLevel >= 0 && mipLevel < gpuTexture.getMipLevels()) {
            if (gpuTexture.getWidth(mipLevel) * gpuTexture.getHeight(mipLevel) * vkGpuTexture.getVulkanImage().formatSize + dstOffset > gpuBuffer.size()) {
                throw new IllegalArgumentException(
                        "Buffer of size "
                        + gpuBuffer.size()
                        + " is not large enough to hold "
                        + width
                        + "x"
                        + height
                        + " pixels ("
                        + vkGpuTexture.getVulkanImage().formatSize
                        + " bytes each) starting from offset "
                        + dstOffset
                );
            }
            else if (xOffset + width > gpuTexture.getWidth(mipLevel) || yOffset + height > gpuTexture.getHeight(mipLevel)) {
                throw new IllegalArgumentException(
                        "Copy source texture ("
                        + gpuTexture.getWidth(mipLevel)
                        + "x"
                        + gpuTexture.getHeight(mipLevel)
                        + ") is not large enough to read a rectangle of "
                        + width
                        + "x"
                        + height
                        + " from "
                        + xOffset
                        + ","
                        + yOffset
                );
            } else if (gpuTexture.isClosed()) {
                throw new IllegalStateException("Source texture is closed");
            } else if (gpuBuffer.isClosed()) {
                throw new IllegalStateException("Destination buffer is closed");
            } else {
                try (MemoryStack stack = MemoryStack.stackPush()) {
                    CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().beginCommands();
                    VkCommandBuffer vkCommandBuffer = commandBuffer.getHandle();
                    VulkanImage image = vkGpuTexture.getVulkanImage();
                    Buffer buffer = vkGpuBuffer.getBuffer();

                    int prevLayout = image.getCurrentLayout();
                    image.transitionImageLayout(stack, vkCommandBuffer, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
                    ImageUtil.copyImageToBuffer(stack, vkCommandBuffer, buffer.getId(), image.getId(), mipLevel, width, height, xOffset, yOffset, dstOffset, width, height);

                    image.transitionImageLayout(stack, vkCommandBuffer, prevLayout);
                }

                MemoryManager.getInstance().addFrameOp(runnable);
            }
        } else {
            throw new IllegalArgumentException("Invalid mipLevel " + mipLevel + ", must be >= 0 and < " + gpuTexture.getMipLevels());
        }
    }

    @Override
    public void copyTextureToTexture(GpuTexture gpuTexture, GpuTexture gpuTexture2, int mipLevel, int j, int k, int l, int m, int n, int o) {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else if (mipLevel >= 0 && mipLevel < gpuTexture.getMipLevels() && mipLevel < gpuTexture2.getMipLevels()) {
            if (j + n > gpuTexture2.getWidth(mipLevel) || k + o > gpuTexture2.getHeight(mipLevel)) {
                throw new IllegalArgumentException(
                        "Dest texture ("
                        + gpuTexture2.getWidth(mipLevel)
                        + "x"
                        + gpuTexture2.getHeight(mipLevel)
                        + ") is not large enough to write a rectangle of "
                        + n
                        + "x"
                        + o
                        + " at "
                        + j
                        + "x"
                        + k
                );
            } else if (l + n > gpuTexture.getWidth(mipLevel) || m + o > gpuTexture.getHeight(mipLevel)) {
                throw new IllegalArgumentException(
                        "Source texture ("
                        + gpuTexture.getWidth(mipLevel)
                        + "x"
                        + gpuTexture.getHeight(mipLevel)
                        + ") is not large enough to read a rectangle of "
                        + n
                        + "x"
                        + o
                        + " at "
                        + l
                        + "x"
                        + m
                );
            } else if (gpuTexture.isClosed()) {
                throw new IllegalStateException("Source texture is closed");
            } else if (gpuTexture2.isClosed()) {
                throw new IllegalStateException("Destination texture is closed");
            } else {
                // TODO implement
            }
        } else {
            throw new IllegalArgumentException("Invalid mipLevel " + mipLevel + ", must be >= 0 and < " + gpuTexture.getMipLevels() + " and < " + gpuTexture2.getMipLevels());
        }
    }

    @Override
    public GpuFence createFence() {
        if (this.inRenderPass) {
            throw new IllegalStateException("Close the existing render pass before performing additional commands");
        } else {
//            throw new UnsupportedOperationException();
            // TODO
            return new GpuFence() {
                @Override
                public void close() {

                }

                @Override
                public boolean awaitCompletion(long l) {
                    return true;
                }
            };
        }
    }


    protected <T> void executeDrawMultiple(
            VkRenderPass renderPass,
            Collection<RenderPass.Draw<T>> collection,
            @Nullable GpuBuffer indexBuffer,
            @Nullable IndexType indexType,
            Collection<String> collection2,
            T object
    ) {
        if (renderPass.vkmod$skipDraws) {
            return;
        }
        if (this.trySetup(renderPass)) {
            if (indexType == null) {
                indexType = IndexType.SHORT;
            }

            Pipeline pipeline = ExtendedRenderPipeline.of(renderPass.getPipeline()).getPipeline();

            for (RenderPass.Draw draw : collection) {
                IndexType indexType2 = draw.indexType() == null ? indexType : draw.indexType();
                renderPass.setIndexBuffer(draw.indexBuffer() == null ? indexBuffer : draw.indexBuffer(), indexType2);
                renderPass.setVertexBuffer(draw.slot(), draw.vertexBuffer() == null ? null : draw.vertexBuffer().slice());

                if (VkRenderPass.VALIDATION) {
                    if (renderPass.indexBuffer == null) {
                        throw new IllegalStateException("Missing index buffer");
                    }

                    if (renderPass.indexBuffer.isClosed()) {
                        throw new IllegalStateException("Index buffer has been closed!");
                    }

                    if (renderPass.vertexBuffers[0] == null) {
                        throw new IllegalStateException("Missing vertex buffer at slot 0");
                    }

                    if (renderPass.vertexBuffers[0].isClosed()) {
                        throw new IllegalStateException("Vertex buffer at slot 0 has been closed!");
                    }
                }

                BiConsumer<T, RenderPass.UniformUploader> biConsumer = draw.uniformUploaderConsumer();
                if (biConsumer != null) {
                    biConsumer.accept(object, (string, gpuBufferSlice) -> {
                        EGlProgram glProgram = ExtendedRenderPipeline.of(renderPass.pipeline).getProgram();
                        if (glProgram.getUniform(string) instanceof Uniform.Ubo ubo1) {

                            int blockBinding;
                            try {
                                blockBinding = ubo1.blockBinding();
                            } catch (Throwable var7) {
                                throw new MatchException(var7.toString(), var7);
                            }

                            VkGpuBuffer gpuBuffer1 = (VkGpuBuffer) gpuBufferSlice.buffer();

                            UBO ubo = pipeline.getUBO(blockBinding);
                            ubo.setUseGlobalBuffer(false);
                            ubo.getBufferSlice().set(gpuBuffer1.buffer, gpuBufferSlice.offset(), (int) gpuBufferSlice.length());
                        }
                    });

                    Renderer.getInstance().uploadAndBindUBOs(pipeline);
                }

                this.drawFromBuffers(renderPass, draw.baseVertex(), draw.firstIndex(), draw.indexCount(), indexType2, renderPass.pipeline, 1);
            }
        }
    }

    protected void executeDraw(VkRenderPass renderPass, int vertexOffset, int firstIndex, int vertexCount, @Nullable IndexType indexType, int instanceCount) {
        this.executeDraw(renderPass, vertexOffset, firstIndex, vertexCount, indexType, instanceCount, 0);
    }

    protected void executeDraw(VkRenderPass renderPass, int vertexOffset, int firstIndex, int vertexCount, @Nullable IndexType indexType, int instanceCount, int firstInstance) {
        if (renderPass.vkmod$skipDraws) {
            return;
        }
        if (this.trySetup(renderPass)) {
            if (VkRenderPass.VALIDATION) {
                if (indexType != null) {
                    if (renderPass.indexBuffer == null) {
                        throw new IllegalStateException("Missing index buffer");
                    }

                    if (renderPass.indexBuffer.isClosed()) {
                        throw new IllegalStateException("Index buffer has been closed!");
                    }
                }

                // 无顶点输入的管线（blit / 全屏三角形）合法地不绑定顶点缓冲
                boolean needsVertexInput = renderPass.pipeline != null
                        && renderPass.pipeline.getVertexFormatBinding(0) != null;

                if (needsVertexInput && renderPass.vertexBuffers[0] == null) {
                    throw new IllegalStateException("Missing vertex buffer at slot 0");
                }

                if (renderPass.vertexBuffers[0] != null && renderPass.vertexBuffers[0].isClosed()) {
                    throw new IllegalStateException("Vertex buffer at slot 0 has been closed!");
                }
            }

            this.drawFromBuffers(renderPass, vertexOffset, firstIndex, vertexCount, indexType, renderPass.pipeline, instanceCount, firstInstance);
        }
    }

    public void drawFromBuffers(VkRenderPass renderPass, int vertexOffset, int firstIndex, int vertexCount,
                                @Nullable IndexType indexType, RenderPipeline renderPipeline, int instanceCount)
    {
        this.drawFromBuffers(renderPass, vertexOffset, firstIndex, vertexCount, indexType, renderPipeline, instanceCount, 0);
    }

    public void drawFromBuffers(VkRenderPass renderPass, int vertexOffset, int firstIndex, int vertexCount,
                                @Nullable IndexType indexType, RenderPipeline renderPipeline, int instanceCount, int firstInstance)
    {
        Renderer.vkmod$drawCalls++;
        if (instanceCount == 0 || vertexCount == 0) return;

        VkCommandBuffer vkCommandBuffer = Renderer.getCommandBuffer();
        VkGpuBuffer vertexBuffer = (VkGpuBuffer)renderPass.vertexBuffers[0];
        try (MemoryStack stack = stackPush()) {
            bindVertexBuffers(renderPass, vkCommandBuffer, stack);
            if (indexType != null && renderPass.indexBuffer != null) {
                VkGpuBuffer indexBuffer = (VkGpuBuffer)renderPass.indexBuffer;

                int vkIndexType = switch (indexType) {
                    case SHORT -> VK_INDEX_TYPE_UINT16;
                    case INT -> VK_INDEX_TYPE_UINT32;
                };

//                VK11.vkCmdBindIndexBuffer(vkCommandBuffer, indexBuffer.buffer.getId(), 0, vkIndexType);
                VK11.vkCmdBindIndexBuffer(vkCommandBuffer, indexBuffer.buffer.getId(), indexBuffer.offset, vkIndexType);
                VK11.vkCmdDrawIndexed(vkCommandBuffer, vertexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
                Renderer.vkmod$realDraws++;
                if ((vkmod$drawLog++ % 400) == 0) {
                    net.vulkanmod.Initializer.LOGGER.info(
                            "[vkdraw] {} idxCount={} firstIdx={} vtxOff={} inst={} vbuf={}+{} ibuf={} scissor={} vp={}x{}",
                            renderPipeline.getLocation(), vertexCount, firstIndex, vertexOffset, instanceCount,
                            vertexBuffer != null ? vertexBuffer.buffer.getId() : 0L, vertexBuffer != null ? vertexBuffer.offset : 0L,
                            indexBuffer != null ? indexBuffer.buffer.getId() : 0L,
                            renderPass.isScissorEnabled()
                                    ? (renderPass.getScissorX() + "," + renderPass.getScissorY() + " " + renderPass.getScissorWidth() + "x" + renderPass.getScissorHeight())
                                    : "off",
                            Renderer.vkmod$vpW, Renderer.vkmod$vpH);
                }
            }
            else {
                var autoIndexBuffer = Renderer.getDrawer().getAutoIndexBuffer(renderPipeline.getPrimitiveTopology(), vertexCount);
                if (autoIndexBuffer != null) {
                    int indexCount = autoIndexBuffer.getIndexCount(vertexCount);
                    VK11.vkCmdBindIndexBuffer(vkCommandBuffer, autoIndexBuffer.getIndexBuffer().getId(), 0, autoIndexBuffer.getIndexBuffer().indexType.value);
                    VK11.vkCmdDrawIndexed(vkCommandBuffer, indexCount, instanceCount, firstIndex, vertexOffset, firstInstance);
                    Renderer.vkmod$realDraws++;
                }
                else {
                    VK11.vkCmdDraw(vkCommandBuffer, vertexCount, instanceCount, vertexOffset, firstInstance);
                    Renderer.vkmod$realDraws++;
                }
            }
        }
    }

    private static void bindVertexBuffers(VkRenderPass pass, VkCommandBuffer command, MemoryStack stack) {
        for (int slot = 0; slot < pass.vertexBuffers.length; slot++) {
            VkGpuBuffer buffer = (VkGpuBuffer) pass.vertexBuffers[slot];
            if (buffer != null) {
                VK11.vkCmdBindVertexBuffers(command, slot, stack.longs(buffer.buffer.getId()),
                        stack.longs(buffer.offset + pass.vertexOffsets[slot]));
            }
        }
    }

    protected void executeIndirectDraw(VkRenderPass renderPass, GpuBufferSlice commands, int drawCount, boolean indexed) {
        if (renderPass.vkmod$skipDraws) {
            return;
        }
        Renderer.vkmod$drawCalls++;
        if (!this.trySetup(renderPass)) {
            return;
        }
        VkCommandBuffer cmd = Renderer.getCommandBuffer();
        try (MemoryStack stack = stackPush()) {
            bindVertexBuffers(renderPass, cmd, stack);
            if (indexed && renderPass.indexBuffer != null) {
                VkGpuBuffer indexBuffer = (VkGpuBuffer) renderPass.indexBuffer;
                int vkIndexType = renderPass.indexType == IndexType.INT ? VK_INDEX_TYPE_UINT32 : VK_INDEX_TYPE_UINT16;
                VK11.vkCmdBindIndexBuffer(cmd, indexBuffer.buffer.getId(), indexBuffer.offset, vkIndexType);
            }
            VkGpuBuffer indirect = (VkGpuBuffer) commands.buffer();
            long buffer = indirect.buffer.getId();
            long offset = indirect.offset + commands.offset();
            // 设备缺 multiDrawIndirect，drawCount>1 一律拆成单次
            if (indexed) {
                int stride = org.lwjgl.vulkan.VkDrawIndexedIndirectCommand.SIZEOF;
                for (int i = 0; i < drawCount; i++) {
                    org.lwjgl.vulkan.VK10.vkCmdDrawIndexedIndirect(cmd, buffer, offset + (long) i * stride, 1, stride);
                }
            } else {
                int stride = org.lwjgl.vulkan.VkDrawIndirectCommand.SIZEOF;
                for (int i = 0; i < drawCount; i++) {
                    org.lwjgl.vulkan.VK10.vkCmdDrawIndirect(cmd, buffer, offset + (long) i * stride, 1, stride);
                }
            }
        }
    }

    public boolean trySetup(VkRenderPass renderPass) {
        if (VkRenderPass.VALIDATION) {
            if (renderPass.pipeline == null) {
                throw new IllegalStateException("Can't draw without a render pipeline");
            }


        }

        applyPipelineState(renderPass.pipeline);
        setupUniforms(renderPass);

        if (renderPass.isScissorEnabled()) {
            ;;
            Renderer.setScissor(
                    renderPass.getScissorX(), renderPass.getScissorY(), renderPass.getScissorWidth(), renderPass.getScissorHeight()
            );
        } else {
            Renderer.resetScissor();
        }

        return bindPipeline(renderPass.pipeline);
    }

    public void setupUniforms(VkRenderPass renderPass) {
        RenderPipeline renderPipeline = renderPass.pipeline;
        EGlProgram glProgram = ExtendedRenderPipeline.of(renderPass.pipeline).getProgram();
        Pipeline pipeline = ExtendedRenderPipeline.of(renderPass.pipeline).getPipeline();

        for (UBO ubo : pipeline.getBuffers()) {
            String uniformName = ubo.name;
            Uniform uniform = glProgram.getUniform(uniformName);

            GpuBufferSlice gpuBufferSlice = renderPass.uniforms.get(uniformName);

            // In case uniform buffer is not set, fallback to global buffer
            if (gpuBufferSlice == null) {
                ubo.setUseGlobalBuffer(true);
                ubo.setUpdate(true);
                continue;
            }

            VkGpuBuffer gpuBuffer = (VkGpuBuffer) gpuBufferSlice.buffer();

            assert ubo != null;
            ubo.setUseGlobalBuffer(false);
            ubo.getBufferSlice().set(gpuBuffer.buffer, gpuBufferSlice.offset(), (int) gpuBufferSlice.length());
        }

        for (ImageDescriptor imageDescriptor : pipeline.getImageDescriptors()) {
            String uniformName = imageDescriptor.name;
            int samplerIndex = imageDescriptor.imageIdx;

            var textureSampler = renderPass.samplers.get(uniformName);
            if (textureSampler == null) {
                continue;
            }

            VkTextureView textureView = textureSampler.view();
            VkGpuTexture gpuTexture = textureView.texture();
            if (gpuTexture.isClosed()) {
                continue;
            }

            VkGlTexture.activeTexture(33984 + samplerIndex);
            VkGlTexture.bindTexture(gpuTexture.id);

            gpuTexture.getVulkanImage().setSampler(textureSampler.sampler().getId());
        }

    }

    private static boolean vkmod$warnedNoPipe = false;
    private static int vkmod$drawLog = 0;
    private static boolean vkmod$warnedOffscreen = false;

    public boolean bindPipeline(RenderPipeline renderPipeline) {
        Pipeline pipeline = ExtendedRenderPipeline.of(renderPipeline).getPipeline();

        if (pipeline == null) {
            if (!vkmod$warnedNoPipe) {
                vkmod$warnedNoPipe = true;
                net.vulkanmod.Initializer.LOGGER.warn("[vkbind] no compiled pipeline for {}, draws skipped",
                        renderPipeline.getLocation());
            }
            return false;
        }

        Renderer renderer = Renderer.getInstance();
        renderer.bindGraphicsPipeline((GraphicsPipeline) pipeline);
//        VTextureSelector.bindShaderTextures(pipeline);

        renderer.uploadAndBindUBOs(pipeline);

        return true;
    }

    public void applyPipelineState(RenderPipeline renderPipeline) {
        if (this.lastPipeline != renderPipeline) {
            this.lastPipeline = renderPipeline;

            var depthState = renderPipeline.getDepthStencilState();
            if (depthState != null && depthState.depthTest() != CompareOp.ALWAYS_PASS) {
                VRenderSystem.enableDepthTest();
                VRenderSystem.depthFunc(GlConst.toGl(depthState.depthTest()));
            } else {
                VRenderSystem.disableDepthTest();
            }

            if (renderPipeline.isCull()) {
                VRenderSystem.enableCull();
            } else {
                VRenderSystem.disableCull();
            }

            if (renderPipeline.getColorTargetState().blendFunction().isPresent()) {
                VRenderSystem.enableBlend();
                BlendFunction blendFunction = renderPipeline.getColorTargetState().blendFunction().get();
                VRenderSystem.blendFuncSeparate(
                        GlConst.toGl(blendFunction.color().sourceFactor()),
                        GlConst.toGl(blendFunction.color().destFactor()),
                        GlConst.toGl(blendFunction.alpha().sourceFactor()),
                        GlConst.toGl(blendFunction.alpha().destFactor())
                );
            } else {
                VRenderSystem.disableBlend();
            }

            VRenderSystem.setPolygonModeGL(GlConst.toGl(renderPipeline.getPolygonMode()));
            VRenderSystem.depthMask(depthState != null && depthState.writeDepth());
            var colorState = renderPipeline.getColorTargetState();
            VRenderSystem.colorMask(0, colorState.writeRed() ? 1 : 0);
            VRenderSystem.colorMask(1, colorState.writeGreen() ? 1 : 0);
            VRenderSystem.colorMask(2, colorState.writeBlue() ? 1 : 0);
            VRenderSystem.colorMask(3, colorState.writeAlpha() ? 1 : 0);
            if (depthState == null || (depthState.depthBiasConstant() == 0.0F && depthState.depthBiasScaleFactor() == 0.0F)) {
                VRenderSystem.disablePolygonOffset();
            } else {
                VRenderSystem.polygonOffset(depthState.depthBiasScaleFactor(), depthState.depthBiasConstant());
                VRenderSystem.enablePolygonOffset();
            }

            VRenderSystem.disableColorLogicOp();

            VRenderSystem.setPrimitiveTopologyGL(GlConst.toGl(renderPipeline.getPrimitiveTopology()));
        }
    }

    public void finishRenderPass(boolean forceEnd) {
        if (forceEnd) {
            Renderer.getInstance().endRenderPass();
        }

        this.inRenderPass = false;
    }

    protected VkGpuDevice getDevice() {
        return this.device;
    }
}
