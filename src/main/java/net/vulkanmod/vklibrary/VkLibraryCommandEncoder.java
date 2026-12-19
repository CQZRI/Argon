package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.buffers.*;
import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.GpuTexture;
import com.mojang.blaze3d.textures.GpuTextureView;
import org.joml.Vector4fc;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_ERROR_OUT_OF_POOL_MEMORY;

final class VkLibraryCommandEncoder implements CommandEncoderBackend {
    private static final int SUBMIT_SLOTS = 3;

    private final VkLibraryVulkanContext context;
    private final VkLibraryDevice device;
    private final SubmitSlot[] slots = new SubmitSlot[SUBMIT_SLOTS];
    private int slotIndex;
    private SubmitSlot slot;
    private VkLibraryTransientMemory transientMemory;
    private VkCommandBuffer commandBuffer;
    private boolean renderPassOpen;
    private long waitSemaphore;
    private long signalSemaphore;
    /** timeline semaphore 的 GPU 侧等待（跨 device 同步：等 Rust lod 帧写完共享纹理）。 */
    private long timelineWaitSemaphore;
    private long timelineWaitValue;
    /** 「消费完成」timeline semaphore 的 GPU 侧 signal（blit 提交里 signal，Rust 据此复用共享纹理）。 */
    private long timelineSignalSemaphore;
    private long timelineSignalValue;
    private VkLibraryRenderPass activeRenderPass;
    private long recordingSerial = 1;
    private long completedSerial;
    private boolean destroyed;
    private long readbackScratch;
    private int readbackScratchBytes;
    private int diagnosticSubmits;

    private static final class SubmitSlot {
        final VkCommandBuffer commandBuffer;
        final long fence;
        final VkLibraryTransientMemory transientMemory;
        VkLibraryDevice.SubmitBatch batch;
        long serial;
        boolean inFlight;

        SubmitSlot(VkCommandBuffer commandBuffer, long fence, VkLibraryTransientMemory transientMemory) {
            this.commandBuffer = commandBuffer;
            this.fence = fence;
            this.transientMemory = transientMemory;
        }
    }

    VkLibraryCommandEncoder(VkLibraryDevice device) {
        this.device = device;
        this.context = device.context();
        createSlots();
        prepareSlot(0);
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    private void createSlots() {
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocation = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(context.commandPool()).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(SUBMIT_SLOTS);
            PointerBuffer out = stack.mallocPointer(SUBMIT_SLOTS);
            check(vkAllocateCommandBuffers(context.device(), allocation, out), "vkAllocateCommandBuffers");
            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
            LongBuffer fenceOut = stack.mallocLong(1);
            for (int i = 0; i < SUBMIT_SLOTS; i++) {
                check(vkCreateFence(context.device(), fenceInfo, null, fenceOut), "vkCreateFence(submit)");
                slots[i] = new SubmitSlot(new VkCommandBuffer(out.get(i), context.device()),
                        fenceOut.get(0), new VkLibraryTransientMemory(device, this));
            }
        }
    }

    private void prepareSlot(int index) {
        if (destroyed) throw new IllegalStateException("VkLibrary command encoder is destroyed");
        slotIndex = index;
        slot = slots[index];
        if (slot.inFlight) {
            check(vkWaitForFences(context.device(), slot.fence, true, 5_000_000_000L),
                    "vkWaitForFences(submit slot)");
            check(vkResetFences(context.device(), slot.fence), "vkResetFences(submit slot)");
            completedSerial = Math.max(completedSerial, slot.serial);
            slot.inFlight = false;
            device.completeSubmit(slot.batch);
            slot.batch = null;
        }
        slot.transientMemory.recycle();
        check(vkResetCommandBuffer(slot.commandBuffer, 0), "vkResetCommandBuffer");
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            check(vkBeginCommandBuffer(slot.commandBuffer, begin), "vkBeginCommandBuffer");
        }
        commandBuffer = slot.commandBuffer;
        transientMemory = slot.transientMemory;
    }

    VkCommandBuffer commandBuffer() { return commandBuffer; }
    VkLibraryDevice device() { return device; }
    void waitFor(long semaphore) {
        if (waitSemaphore != NULL) throw new IllegalStateException("Only one surface acquire is supported per submit");
        waitSemaphore = semaphore;
    }

    void signal(long semaphore) {
        if (signalSemaphore != NULL) throw new IllegalStateException("Only one surface present is supported per submit");
        signalSemaphore = semaphore;
    }

    /**
     * 挂一个 timeline semaphore 的 GPU 侧等待到下一次 submit。
     *
     * <p>与 {@link #waitFor}（surface acquire 的二元信号量）正交：二者可同时存在，
     * 提交时用 {@code VkTimelineSemaphoreSubmitInfo} 指定 timeline wait 值。
     * 每帧只保留一次等待；同帧重复调用取更大的值（等待更晚完成的帧）。
     */
    void waitForTimeline(long semaphore, long value) {
        if (semaphore == NULL || value <= 0) return;
        if (timelineWaitSemaphore != NULL) {
            timelineWaitValue = Math.max(timelineWaitValue, value);
            return;
        }
        timelineWaitSemaphore = semaphore;
        timelineWaitValue = value;
    }

    /**
     * 在本次 submit 里 signal 一个 timeline semaphore 到 {@code value}。
     *
     * <p>与 {@link #signal}（surface present 的二元信号量）正交：可同时存在，
     * 提交时用 {@code VkTimelineSemaphoreSubmitInfo} 的 signal values 指定值。
     * 同帧重复调用取更大的值。
     */
    void signalTimeline(long semaphore, long value) {
        if (semaphore == NULL || value <= 0) return;
        if (timelineSignalSemaphore != NULL) {
            timelineSignalValue = Math.max(timelineSignalValue, value);
            return;
        }
        timelineSignalSemaphore = semaphore;
        timelineSignalValue = value;
    }

    @Override public void submit() {
        if (destroyed) throw new IllegalStateException("VkLibrary command encoder is destroyed");
        boolean logSubmit = diagnosticSubmits < 12 && net.vulkanmod.vulkan.VkOptions.probes();
        if (logSubmit) {
            diagnosticSubmits++;
            System.getLogger(VkLibraryCommandEncoder.class.getName()).log(System.Logger.Level.INFO,
                    "[vkdiag] submit#" + diagnosticSubmits + " enter slot=" + slotIndex + " passOpen=" + renderPassOpen);
        }
        if (renderPassOpen) submitRenderPass();
        check(vkEndCommandBuffer(commandBuffer), "vkEndCommandBuffer");
        try (MemoryStack stack = stackPush()) {
            VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(commandBuffer));
            long acquire = context.isShared()
                    ? net.vulkanmod.vulkan.Renderer.getInstance().takeAcquireSemaphore() : waitSemaphore;
            boolean hasTimelineWait = timelineWaitSemaphore != NULL;
            boolean hasTimelineSignal = timelineSignalSemaphore != NULL;
            int waitCount = (acquire != NULL ? 1 : 0) + (hasTimelineWait ? 1 : 0);
            int signalCount = (signalSemaphore != NULL ? 1 : 0) + (hasTimelineSignal ? 1 : 0);

            if (hasTimelineWait || hasTimelineSignal) {
                // VkTimelineSemaphoreSubmitInfo 的 values 数组与 pWaitSemaphores / pSignalSemaphores
                // 一一对应：二元信号量对应位置的值被忽略（填 0），timeline 填实际值。
                VkTimelineSemaphoreSubmitInfo timelineInfo = VkTimelineSemaphoreSubmitInfo.calloc(stack).sType$Default();
                if (waitCount > 0) {
                    LongBuffer waitValues = stack.mallocLong(waitCount);
                    int i = 0;
                    if (acquire != NULL) waitValues.put(i++, 0L);
                    if (hasTimelineWait) waitValues.put(i, timelineWaitValue);
                    waitValues.flip();
                    timelineInfo.waitSemaphoreValueCount(waitCount).pWaitSemaphoreValues(waitValues);
                }
                if (signalCount > 0) {
                    LongBuffer signalValues = stack.mallocLong(signalCount);
                    int i = 0;
                    if (signalSemaphore != NULL) signalValues.put(i++, 0L);
                    if (hasTimelineSignal) signalValues.put(i, timelineSignalValue);
                    signalValues.flip();
                    timelineInfo.signalSemaphoreValueCount(signalCount).pSignalSemaphoreValues(signalValues);
                }
                submit.pNext(timelineInfo.address());
            }
            if (waitCount > 0) {
                LongBuffer waits = stack.mallocLong(waitCount);
                IntBuffer stages = stack.mallocInt(waitCount);
                int i = 0;
                if (acquire != NULL) {
                    waits.put(i, acquire);
                    stages.put(i, context.isShared()
                            ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT);
                    i++;
                }
                if (hasTimelineWait) {
                    // 等 Rust 写完共享纹理后才允许本提交的任何命令（含 render pass 开头的
                    // image layout 转换 / 采样）开始：ALL_COMMANDS 兼顾布局转换的正确性。
                    waits.put(i, timelineWaitSemaphore);
                    stages.put(i, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
                    i++;
                }
                waits.flip();
                stages.flip();
                submit.waitSemaphoreCount(waitCount).pWaitSemaphores(waits).pWaitDstStageMask(stages);
            }
            if (signalCount > 0) {
                LongBuffer signals = stack.mallocLong(signalCount);
                int i = 0;
                if (signalSemaphore != NULL) signals.put(i++, signalSemaphore);
                if (hasTimelineSignal) signals.put(i, timelineSignalSemaphore);
                signals.flip();
                submit.pSignalSemaphores(signals);
            }
            check(vkQueueSubmit(context.graphicsQueue(), submit, slot.fence), "vkQueueSubmit");
        }
        VkLibraryFrameStats.workSubmitted();
        if (logSubmit) System.getLogger(VkLibraryCommandEncoder.class.getName()).log(System.Logger.Level.INFO,
                "[vkdiag] submit#" + diagnosticSubmits + " queued");
        slot.batch = device.detachSubmitBatch(transientMemory.retire());
        slot.serial = recordingSerial++;
        slot.inFlight = true;
        waitSemaphore = signalSemaphore = NULL;
        timelineWaitSemaphore = NULL;
        timelineWaitValue = 0;
        timelineSignalSemaphore = NULL;
        timelineSignalValue = 0;
        prepareSlot((slotIndex + 1) % SUBMIT_SLOTS);
    }

    /**
     * Returns a scratch allocation of at least {@code bytes}, reused across calls.
     *
     * <p>Host-visible device memory is typically write-combined, where scattered narrow reads are far
     * more expensive than one sequential bulk copy. Callers that need to inspect such memory copy the
     * whole range here first and read from the result, which is ordinary cached memory. Grows
     * monotonically so the render loop performs no allocation once warm.
     */
    long readbackScratch(int bytes) {
        if (bytes > readbackScratchBytes) {
            int capacity = Math.max(bytes, Math.max(readbackScratchBytes * 2, 4096));
            long grown = MemoryUtil.nmemAlignedAlloc(64, capacity);
            if (grown == NULL) throw new IllegalStateException("Out of memory growing readback scratch");
            if (readbackScratch != NULL) MemoryUtil.nmemAlignedFree(readbackScratch);
            readbackScratch = grown;
            readbackScratchBytes = capacity;
        }
        return readbackScratch;
    }

    void destroy() {
        if (destroyed) return;
        if (renderPassOpen) submitRenderPass();
        destroyed = true;
        if (readbackScratch != NULL) {
            MemoryUtil.nmemAlignedFree(readbackScratch);
            readbackScratch = NULL;
            readbackScratchBytes = 0;
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot == null) continue;
            if (submitSlot.inFlight) {
                check(vkWaitForFences(context.device(), submitSlot.fence, true, 5_000_000_000L),
                        "vkWaitForFences(destroy)");
                completedSerial = Math.max(completedSerial, submitSlot.serial);
                submitSlot.inFlight = false;
                device.completeSubmit(submitSlot.batch);
                submitSlot.batch = null;
            }
            submitSlot.transientMemory.destroy();
            vkDestroyFence(context.device(), submitSlot.fence, null);
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot != null) {
                vkFreeCommandBuffers(context.device(), context.commandPool(), submitSlot.commandBuffer);
            }
        }
        commandBuffer = null;
    }

    @Override public TransientMemory transientMemory() { return transientMemory; }
    @Override public RenderPassBackend createRenderPass(RenderPassDescriptor descriptor) {
        if (renderPassOpen) throw new IllegalStateException("A render pass is already open");
        activeRenderPass = new VkLibraryRenderPass(this, descriptor);
        renderPassOpen = true;
        return activeRenderPass;
    }
    @Override public void submitRenderPass() {
        if (renderPassOpen) {
            renderPassOpen = false;
            VkLibraryRenderPass pass = activeRenderPass;
            activeRenderPass = null;
            pass.end();
        }
    }

    void markRenderPassClosed() { renderPassOpen = false; }

    void transition(VkLibraryGpuTexture texture, int targetLayout) {
        int sourceLayout = texture.layout();
        if (sourceLayout == targetLayout) return;
        VkLibraryFrameStats.barrierRecorded();
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .oldLayout(sourceLayout).newLayout(targetLayout)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(texture.handle());
            barrier.subresourceRange().aspectMask(VkLibraryVk.aspect(texture.getFormat())).baseMipLevel(0)
                    .levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            barrier.srcAccessMask(sourceAccessForLayout(sourceLayout));
            barrier.dstAccessMask(destinationAccessForLayout(targetLayout));
            vkCmdPipelineBarrier(commandBuffer, sourceStageForLayout(sourceLayout), destinationStageForLayout(targetLayout),
                    0, null, null, barrier);
            texture.layout(targetLayout);
        }
    }

    // External attachments can lack TRANSFER_DST usage. Clear them with a load op
    // on their existing view; the shared renderer no longer starts an empty main pass.
    private void clearExternal(VkLibraryGpuTexture target, Vector4fc color, double depth) {
        GpuTextureView view = device.viewFor(target);
        RenderPassDescriptor pass = RenderPassDescriptor.create(() -> "VkLibrary shared clear")
                .withRenderArea(new RenderPass.RenderArea(0, 0, target.getWidth(0), target.getHeight(0)));
        if (color != null) pass.withColorAttachment(view, java.util.Optional.of(color));
        else pass.withDepthAttachment(view, java.util.OptionalDouble.of(depth));
        createRenderPass(pass);
        submitRenderPass();
    }

    @Override public void clearColorTexture(GpuTexture gpuTexture, Vector4fc color) {
        VkLibraryGpuTexture texture = texture(gpuTexture);
        if (texture.isExternal()) {
            clearExternal(texture, color, 0);
            return;
        }
        transition(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkClearColorValue clear = VkClearColorValue.calloc(stack).float32(stack.floats(color.x(), color.y(), color.z(), color.w()));
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearColorImage(commandBuffer, texture.handle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
        }
        restoreSampledLayout(texture);
    }
    @Override public void clearColorAndDepthTextures(GpuTexture color, Vector4fc value, GpuTexture depth, double depthValue) {
        clearColorTexture(color, value);
        if (depth != null) clearDepthTexture(depth, depthValue);
    }
    @Override public void clearColorAndDepthTextures(GpuTexture color, Vector4fc value, GpuTexture depth, double depthValue, int x, int y, int width, int height) {
        VkLibraryGpuTexture colorTexture = texture(color);
        VkLibraryGpuTexture depthTexture = texture(depth);
        if (width <= 0 || height <= 0) return;
        if (x < 0 || y < 0 || x + width > color.getWidth(0) || y + height > color.getHeight(0)) {
            throw new IllegalArgumentException("Clear rectangle exceeds texture bounds");
        }
        try (GpuTextureView colorView = device.createTextureView(colorTexture);
             GpuTextureView depthView = device.createTextureView(depthTexture)) {
            RenderPassDescriptor descriptor = RenderPassDescriptor.create(() -> "VkLibrary partial color/depth clear")
                    .withColorAttachment(colorView)
                    .withDepthAttachment(depthView)
                    .withRenderArea(new RenderPass.RenderArea(0, 0, color.getWidth(0), color.getHeight(0)));
            createRenderPass(descriptor);
            // vkCmdClearAttachments is recorded directly rather than through a draw, so the pass has
            // to be begun explicitly.
            activeRenderPass.ensureBegun();
            try (MemoryStack stack = stackPush()) {
                VkClearRect.Buffer rect = VkClearRect.calloc(1, stack).baseArrayLayer(0).layerCount(1);
                rect.rect().offset().set(x, y);
                rect.rect().extent().set(width, height);

                VkClearAttachment.Buffer attachments = VkClearAttachment.calloc(2, stack);
                attachments.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(0);
                attachments.get(0).clearValue().color()
                        .float32(stack.floats(value.x(), value.y(), value.z(), value.w()));
                attachments.get(1).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                attachments.get(1).clearValue().depthStencil().depth((float) depthValue).stencil(0);
                vkCmdClearAttachments(commandBuffer, attachments, rect);
            } finally {
                submitRenderPass();
            }
        }
    }
    @Override public void clearDepthTexture(GpuTexture gpuTexture, double value) {
        VkLibraryGpuTexture texture = texture(gpuTexture);
        if (texture.isExternal()) {
            clearExternal(texture, null, value);
            return;
        }
        clearDepthStencil(texture, VK_IMAGE_ASPECT_DEPTH_BIT, (float) value, 0);
    }

    // NeoForge 26.2 extends CommandEncoderBackend with this method.
    public void clearStencilTexture(GpuTexture target, int value) {
        if (!target.getFormat().hasStencilAspect()) throw new IllegalArgumentException("Texture has no stencil");
        clearDepthStencil(texture(target), VK_IMAGE_ASPECT_STENCIL_BIT, 0, value);
    }

    private void clearDepthStencil(VkLibraryGpuTexture texture, int aspect, float depth, int stencil) {
        transition(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkClearDepthStencilValue clear = VkClearDepthStencilValue.calloc(stack).depth(depth).stencil(stencil);
            VkImageSubresourceRange range = VkImageSubresourceRange.calloc(stack).aspectMask(aspect)
                    .baseMipLevel(0).levelCount(texture.getMipLevels()).baseArrayLayer(0).layerCount(texture.getDepthOrLayers());
            vkCmdClearDepthStencilImage(commandBuffer, texture.handle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, clear, range);
        }
        restoreSampledLayout(texture);
    }

    @Override public void writeToBuffer(GpuBufferSlice destination, ByteBuffer source) {
        long size = source.remaining();
        if (size == 0) return;
        if (size > destination.length()) throw new IllegalArgumentException("Destination buffer slice is too small");
        GpuBufferSlice staging = transientMemory.uploadStaging(source, 1);
        copyToBuffer(staging, destination.slice(0, size));
    }
    @Override public void copyToBuffer(GpuBufferSlice source, GpuBufferSlice destination) {
        if (source.length() > destination.length()) throw new IllegalArgumentException("Destination buffer slice is too small");
        try (MemoryStack stack = stackPush()) {
            VkBufferCopy.Buffer copy = VkBufferCopy.calloc(1, stack).srcOffset(source.offset())
                    .dstOffset(destination.offset()).size(source.length());
            vkCmdCopyBuffer(commandBuffer, buffer(source).handle(), buffer(destination).handle(), copy);
            int usage = destination.buffer().usage();
            int destinationStages = bufferDestinationStages(usage);
            int destinationAccess = bufferDestinationAccess(usage);
            VkBufferMemoryBarrier.Buffer barrier = VkBufferMemoryBarrier.calloc(1, stack).sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(destinationAccess)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer(destination).handle()).offset(destination.offset()).size(source.length());
            vkCmdPipelineBarrier(commandBuffer, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    destinationStages, 0, null, barrier, null);
        }
    }
    @Override public void writeToTexture(GpuTexture target, ByteBuffer source, int mip, int layer, int x, int y, int width, int height) {
        checkTextureRegion(target, mip, layer, x, y, width, height);
        int blockSize = target.getFormat().blockSize();
        long bytes = Math.multiplyExact((long) width * height, blockSize);
        if (bytes > source.remaining()) throw new IllegalArgumentException("Texture upload source is too small");
        // The mapped arena belongs to this submit slot and is recycled only after its fence.
        // Align to both four bytes and the texel size, including RGB formats (3/6/12 bytes).
        int alignment = blockSize;
        while ((alignment & 3) != 0) alignment += blockSize;
        ByteBuffer pixels = bytes == source.remaining() ? source : source.slice(source.position(), (int) bytes);
        GpuBufferSlice staging = transientMemory.uploadStaging(pixels, alignment);
        copyBufferToTexture(staging, 0, 0, width, height, target, x, y, width, height, mip, layer);
    }
    @Override public void copyBufferToTexture(GpuBufferSlice source, int rowOffset, int imageOffset, int rowLength, int imageHeight, GpuTexture target, int x, int y, int width, int height, int mip, int layer) {
        checkTextureRegion(target, mip, layer, x, y, width, height);
        int stride = rowLength == 0 ? width : rowLength;
        if (rowOffset < 0 || imageOffset < 0 || rowOffset > stride - (long) width
                || (imageHeight != 0 && imageOffset > imageHeight - (long) height)) {
            throw new IllegalArgumentException("Upload rectangle exceeds buffer image extent");
        }
        int blockSize = target.getFormat().blockSize();
        long first = (long) imageOffset * stride + rowOffset;
        long end = first + (long) (height - 1) * stride + width;
        if (end > source.length() / blockSize) throw new IllegalArgumentException("Upload exceeds source slice");
        long offset = Math.addExact(source.offset(), first * blockSize);
        VkLibraryGpuTexture texture = texture(target);
        transition(texture, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset)
                    .bufferRowLength(rowLength).bufferImageHeight(imageHeight);
            copy.imageSubresource().aspectMask(VkLibraryVk.aspect(target.getFormat())).mipLevel(mip).baseArrayLayer(layer).layerCount(1);
            copy.imageOffset().set(x, y, 0); copy.imageExtent().set(width, height, 1);
            vkCmdCopyBufferToImage(commandBuffer, buffer(source).handle(), texture.handle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        }
        if ((target.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            transition(texture, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
    }
    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, Runnable callback, int mip) {
        copyTextureToBuffer(source, target, offset, callback, mip, 0, 0, source.getWidth(mip), source.getHeight(mip));
    }
    @Override public void copyTextureToBuffer(GpuTexture source, GpuBuffer target, long offset, Runnable callback, int mip, int x, int y, int width, int height) {
        checkTextureRegion(source, mip, 0, x, y, width, height);
        long bytes = Math.multiplyExact((long) width * height, source.getFormat().blockSize());
        if (offset < 0 || offset > target.size() - bytes) {
            throw new IllegalArgumentException("Texture readback exceeds destination buffer");
        }
        VkLibraryGpuTexture texture = texture(source);
        transition(texture, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkBufferImageCopy.Buffer copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset);
            copy.imageSubresource().aspectMask(VkLibraryVk.aspect(source.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.imageOffset().set(x, y, 0); copy.imageExtent().set(width, height, 1);
            vkCmdCopyImageToBuffer(commandBuffer, texture.handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    ((VkLibraryGpuBuffer)target).handle(), copy);
        }
        restoreSampledLayout(texture);
        if (callback != null) device.afterSubmit(callback);
    }
    @Override public void copyTextureToTexture(GpuTexture source, GpuTexture target, int mip, int targetX, int targetY, int sourceX, int sourceY, int width, int height) {
        VkLibraryGpuTexture src = texture(source), dst = texture(target);
        transition(src, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL); transition(dst, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        try (MemoryStack stack = stackPush()) {
            VkImageCopy.Buffer copy = VkImageCopy.calloc(1, stack);
            copy.srcSubresource().aspectMask(VkLibraryVk.aspect(source.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.dstSubresource().aspectMask(VkLibraryVk.aspect(target.getFormat())).mipLevel(mip).baseArrayLayer(0).layerCount(1);
            copy.srcOffset().set(sourceX, sourceY, 0); copy.dstOffset().set(targetX, targetY, 0); copy.extent().set(width, height, 1);
            vkCmdCopyImage(commandBuffer, src.handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst.handle(),
                    VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        }
        restoreSampledLayout(src);
        restoreSampledLayout(dst);
    }
    @Override public GpuFence createFence() { return new VkLibraryFence(this, recordingSerial); }

    boolean awaitSubmitCompletion(long serial, long timeout) {
        if (serial <= completedSerial) return true;
        if (serial >= recordingSerial) {
            if (timeout == 0) return false;
            throw new IllegalStateException("Cannot wait for work that has not been submitted");
        }
        for (SubmitSlot submitSlot : slots) {
            if (submitSlot.inFlight && submitSlot.serial == serial) {
                int result = vkWaitForFences(context.device(), submitSlot.fence, true, timeout);
                if (result == VK_TIMEOUT) return false;
                check(result, "vkWaitForFences(logical fence)");
                completedSerial = Math.max(completedSerial, serial);
                return true;
            }
        }
        return serial <= completedSerial;
    }
    @Override public void writeTimestamp(GpuQueryPool pool, int index) {
        ((VkLibraryQueryPool) pool).record(commandBuffer, index, recordingSerial);
    }

    // Sample the graphics queue's timestamp domain without submitting the caller's open pass.
    long timestampNow() {
        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocation = VkCommandBufferAllocateInfo.calloc(stack).sType$Default()
                    .commandPool(context.commandPool()).level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1);
            PointerBuffer out = stack.mallocPointer(1);
            check(vkAllocateCommandBuffers(context.device(), allocation, out), "vkAllocateCommandBuffers(timestamp)");
            VkCommandBuffer command = new VkCommandBuffer(out.get(0), context.device());
            LongBuffer handle = stack.mallocLong(1);
            long pool = NULL;
            long fence = NULL;
            try {
                VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(1);
                check(vkCreateQueryPool(context.device(), info, null, handle), "vkCreateQueryPool(timestamp)");
                pool = handle.get(0);
                check(vkCreateFence(context.device(), VkFenceCreateInfo.calloc(stack).sType$Default(), null, handle),
                        "vkCreateFence(timestamp)");
                fence = handle.get(0);
                check(vkBeginCommandBuffer(command, VkCommandBufferBeginInfo.calloc(stack).sType$Default()
                        .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)), "vkBeginCommandBuffer(timestamp)");
                vkCmdResetQueryPool(command, pool, 0, 1);
                vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, 0);
                check(vkEndCommandBuffer(command), "vkEndCommandBuffer(timestamp)");
                VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(command));
                check(vkQueueSubmit(context.graphicsQueue(), submit, fence), "vkQueueSubmit(timestamp)");
                check(vkWaitForFences(context.device(), fence, true, -1L), "vkWaitForFences(timestamp)");
                check(vkGetQueryPoolResults(context.device(), pool, 0, 1, handle, Long.BYTES, VK_QUERY_RESULT_64_BIT),
                        "vkGetQueryPoolResults(timestamp)");
                return handle.get(0);
            } finally {
                if (fence != NULL) vkDestroyFence(context.device(), fence, null);
                if (pool != NULL) vkDestroyQueryPool(context.device(), pool, null);
                vkFreeCommandBuffers(context.device(), context.commandPool(), command);
            }
        }
    }

    private static void checkTextureRegion(GpuTexture texture, int mip, int layer, int x, int y, int width, int height) {
        if (mip < 0 || mip >= texture.getMipLevels() || layer < 0 || layer >= texture.getDepthOrLayers()
                || x < 0 || y < 0 || width <= 0 || height <= 0
                || x > texture.getWidth(mip) - width || y > texture.getHeight(mip) - height) {
            throw new IllegalArgumentException("Copy region exceeds texture bounds");
        }
    }

    private static VkLibraryGpuBuffer buffer(GpuBufferSlice slice) { return (VkLibraryGpuBuffer)slice.buffer(); }

    private VkLibraryGpuTexture texture(GpuTexture texture) {
        if (device.wrapVulkanTexture(texture) instanceof VkLibraryGpuTexture wrapped) return wrapped;
        throw new ClassCastException("Unsupported texture type for VkLibrary encoder: " + texture.getClass().getName());
    }

    private void restoreSampledLayout(VkLibraryGpuTexture texture) {
        if ((texture.usage() & GpuTexture.USAGE_TEXTURE_BINDING) != 0) {
            transition(texture, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        }
    }

    private static int sourceStageForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ->
                    VK_PIPELINE_STAGE_TRANSFER_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            default -> VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        };
    }

    private static int destinationStageForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL ->
                    VK_PIPELINE_STAGE_TRANSFER_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL -> VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            default -> VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
        };
    }

    private static int sourceAccessForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_UNDEFINED -> 0;
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_ACCESS_TRANSFER_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_ACCESS_TRANSFER_WRITE_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_ACCESS_SHADER_READ_BIT;
            default -> VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        };
    }

    private static int destinationAccessForLayout(int layout) {
        return switch (layout) {
            case VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL -> VK_ACCESS_TRANSFER_READ_BIT;
            case VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL -> VK_ACCESS_TRANSFER_WRITE_BIT;
            case VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL ->
                    VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
            case VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL, VK_IMAGE_LAYOUT_DEPTH_STENCIL_READ_ONLY_OPTIMAL ->
                    VK_ACCESS_SHADER_READ_BIT;
            default -> VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT;
        };
    }

    private static int bufferDestinationStages(int usage) {
        int stages = 0;
        if ((usage & (GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX)) != 0) {
            stages |= VK_PIPELINE_STAGE_VERTEX_INPUT_BIT;
        }
        if ((usage & (GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER)) != 0) {
            stages |= VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        }
        if ((usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) stages |= VK_PIPELINE_STAGE_DRAW_INDIRECT_BIT;
        if ((usage & (GpuBuffer.USAGE_COPY_SRC | GpuBuffer.USAGE_COPY_DST)) != 0) stages |= VK_PIPELINE_STAGE_TRANSFER_BIT;
        if ((usage & GpuBuffer.USAGE_MAP_READ) != 0) stages |= VK_PIPELINE_STAGE_HOST_BIT;
        return stages == 0 ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : stages;
    }

    private static int bufferDestinationAccess(int usage) {
        int access = 0;
        if ((usage & GpuBuffer.USAGE_VERTEX) != 0) access |= VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT;
        if ((usage & GpuBuffer.USAGE_INDEX) != 0) access |= VK_ACCESS_INDEX_READ_BIT;
        if ((usage & GpuBuffer.USAGE_UNIFORM) != 0) access |= VK_ACCESS_UNIFORM_READ_BIT;
        if ((usage & GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER) != 0) access |= VK_ACCESS_SHADER_READ_BIT;
        if ((usage & GpuBuffer.USAGE_INDIRECT_PARAMETERS) != 0) access |= VK_ACCESS_INDIRECT_COMMAND_READ_BIT;
        if ((usage & GpuBuffer.USAGE_COPY_SRC) != 0) access |= VK_ACCESS_TRANSFER_READ_BIT;
        if ((usage & GpuBuffer.USAGE_COPY_DST) != 0) access |= VK_ACCESS_TRANSFER_WRITE_BIT;
        if ((usage & GpuBuffer.USAGE_MAP_READ) != 0) access |= VK_ACCESS_HOST_READ_BIT;
        return access == 0 ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : access;
    }
}
