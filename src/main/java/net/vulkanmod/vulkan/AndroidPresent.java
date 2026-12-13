package net.vulkanmod.vulkan;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.jni.VkNativeBridge;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.io.InputStream;
import java.nio.LongBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 官方 Vulkan 后端的 present 替代实现：不调用 vkQueuePresentKHR（本机 WSI 报 SURFACE_LOST），
 * 而是把已渲染完的 swapchain 图像 blit 到 ANativeWindow 缓冲再 queueBuffer。
 */
public final class AndroidPresent {

    private static boolean ready;
    private static VkDevice device;
    private static VkQueue queue;
    private static long pool;
    private static VkCommandBuffer cmd;
    private static long fence;
    private static int logCounter;

    private AndroidPresent() {}

    public static boolean isReady() {
        return ready;
    }

    public static void init(VkDevice vkDevice, long instanceHandle, int queueFamily, VkQueue vkQueue) {
        if (ready) {
            return;
        }
        loadNative();
        device = vkDevice;
        queue = vkQueue;
        VkNativeBridge.setWindowVulkan(instanceHandle, vkDevice.address());

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkCommandPoolCreateInfo poolInfo = VkCommandPoolCreateInfo.calloc(stack).sType$Default();
            poolInfo.queueFamilyIndex(queueFamily);
            LongBuffer pPool = stack.callocLong(1);
            VK10.vkCreateCommandPool(vkDevice, poolInfo, null, pPool);
            pool = pPool.get(0);

            VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack).sType$Default();
            allocInfo.commandPool(pool);
            allocInfo.level(VK10.VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            allocInfo.commandBufferCount(1);
            org.lwjgl.PointerBuffer pCmd = stack.callocPointer(1);
            VK10.vkAllocateCommandBuffers(vkDevice, allocInfo, pCmd);
            cmd = new VkCommandBuffer(pCmd.get(0), vkDevice);

            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack).sType$Default();
            LongBuffer pFence = stack.callocLong(1);
            VK10.vkCreateFence(vkDevice, fenceInfo, null, pFence);
            fence = pFence.get(0);
        }
        ready = true;
    }

    private static void loadNative() {
        if (VkNativeBridge.isLoaded()) {
            return;
        }
        try (InputStream in = AndroidPresent.class.getResourceAsStream("/linux/arm64/libvulkanmod_native.so")) {
            if (in == null) {
                Initializer.LOGGER.error("[vkpresent] native library not found in jar");
                return;
            }
            Path tmp = Files.createTempFile("vkm_native", ".so");
            Files.copy(in, tmp, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            VkNativeBridge.loadFrom(tmp);
        } catch (Throwable t) {
            Initializer.LOGGER.error("[vkpresent] failed to load native library", t);
        }
    }

    public static void present(long swapchainImage, int width, int height, long waitSemaphore) {
        if (!ready) {
            return;
        }
        VK10.vkQueueWaitIdle(queue);

        long dst = VkNativeBridge.dequeueWindowImage(width, height);
        if (dst == 0L) {
            if ((logCounter++ % 60) == 0) {
                Initializer.LOGGER.warn("[vkpresent] dequeueWindowImage returned 0");
            }
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            VK10.vkResetCommandBuffer(cmd, 0);
            VkCommandBufferBeginInfo begin = VkCommandBufferBeginInfo.calloc(stack).sType$Default();
            begin.flags(VK10.VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);
            VK10.vkBeginCommandBuffer(cmd, begin);

            barrier(stack, swapchainImage,
                    KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    0L, VK10.VK_ACCESS_TRANSFER_READ_BIT);
            barrier(stack, dst,
                    VK10.VK_IMAGE_LAYOUT_UNDEFINED, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    0L, VK10.VK_ACCESS_TRANSFER_WRITE_BIT);

            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.srcSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            region.srcSubresource().mipLevel(0);
            region.srcSubresource().baseArrayLayer(0);
            region.srcSubresource().layerCount(1);
            region.srcOffsets(0).set(0, 0, 0);
            region.srcOffsets(1).set(width, height, 1);
            region.dstSubresource().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            region.dstSubresource().mipLevel(0);
            region.dstSubresource().baseArrayLayer(0);
            region.dstSubresource().layerCount(1);
            region.dstOffsets(0).set(0, 0, 0);
            region.dstOffsets(1).set(width, height, 1);

            VK10.vkCmdBlitImage(cmd, swapchainImage, VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    dst, VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK10.VK_FILTER_NEAREST);

            barrier(stack, dst,
                    VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, VK10.VK_IMAGE_LAYOUT_GENERAL,
                    VK10.VK_ACCESS_TRANSFER_WRITE_BIT, 0L);

            VK10.vkEndCommandBuffer(cmd);

            VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default();
            if (waitSemaphore != 0L) {
                submit.pWaitSemaphores(stack.longs(waitSemaphore));
                submit.pWaitDstStageMask(stack.ints(VK10.VK_PIPELINE_STAGE_TRANSFER_BIT));
            }
            submit.pCommandBuffers(stack.pointers(cmd));

            VK10.vkResetFences(device, fence);
            VK10.vkQueueSubmit(queue, submit, fence);
            VK10.vkWaitForFences(device, fence, true, Long.MAX_VALUE);
        }

        VkNativeBridge.queueWindowBuffer();
        if ((logCounter++ % 120) == 0) {
            Initializer.LOGGER.info("[vkpresent] official-surface blit {}x{} -> window", width, height);
        }
    }

    private static void barrier(MemoryStack stack, long image, int oldLayout, int newLayout,
                                long srcAccess, long dstAccess) {
        VkImageMemoryBarrier.Buffer bar = VkImageMemoryBarrier.calloc(1, stack).sType$Default();
        bar.srcAccessMask((int) srcAccess);
        bar.dstAccessMask((int) dstAccess);
        bar.oldLayout(oldLayout);
        bar.newLayout(newLayout);
        bar.srcQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED);
        bar.dstQueueFamilyIndex(VK10.VK_QUEUE_FAMILY_IGNORED);
        bar.image(image);
        bar.subresourceRange().aspectMask(VK10.VK_IMAGE_ASPECT_COLOR_BIT);
        bar.subresourceRange().baseMipLevel(0);
        bar.subresourceRange().levelCount(1);
        bar.subresourceRange().baseArrayLayer(0);
        bar.subresourceRange().layerCount(1);
        VK10.vkCmdPipelineBarrier(cmd,
                VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                0, null, null, bar);
    }
}
