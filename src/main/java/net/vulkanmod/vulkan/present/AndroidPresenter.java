package net.vulkanmod.vulkan.present;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.VkOptions;
import net.vulkanmod.vulkan.debug.DebugDump;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.jni.VkNativeBridge;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;

/**
 * Android 呈现路径：离屏图像 → ANativeWindow 缓冲（GPU blit 或 CPU 回读），不走 WSI present。
 */
public final class AndroidPresenter {

    private static int logCounter;
    private static long cpuPointer;
    private static long cpuCapacity;

    private AndroidPresenter() {}

    public static void blitPresent(SwapChain swapChain, int imageIndex) {
        blitPresent(swapChain, imageIndex, false);
    }

    public static void blitPresent(SwapChain swapChain, int imageIndex, boolean flipY) {
        if (swapChain.getId() != 0L) {
            return;
        }
        VulkanImage source = swapChain.getImages().get(imageIndex);

        if (VkOptions.testFill()) {
            DebugDump.testClear(source.width, source.height);
            return;
        }

        long destination = VkNativeBridge.dequeueWindowImage(source.width, source.height);
        if (destination == 0L) {
            if ((logCounter++ % 60) == 0) {
                Initializer.LOGGER.warn("[vkpresent] dequeueWindowImage returned 0 (win buffer unavailable)");
            }
            return;
        }
        if (VkOptions.probes() && (logCounter++ % 60) == 0) {
            Initializer.LOGGER.info("[vkpresent] blit {}x{} -> window image 0x{}",
                    source.width, source.height, Long.toHexString(destination));
        }
        try (MemoryStack stack = stackPush()) {
            CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().beginCommands();
            VkCommandBuffer command = commandBuffer.getHandle();

            int previousLayout = source.getCurrentLayout();
            source.transitionImageLayout(stack, command, org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);

            var barrier = org.lwjgl.vulkan.VkImageMemoryBarrier.calloc(1, stack);
            barrier.sType(org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
            barrier.oldLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            barrier.newLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            barrier.srcQueueFamilyIndex(org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED);
            barrier.dstQueueFamilyIndex(org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED);
            barrier.image(destination);
            barrier.subresourceRange().aspectMask(org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            barrier.subresourceRange().baseMipLevel(0);
            barrier.subresourceRange().levelCount(1);
            barrier.subresourceRange().baseArrayLayer(0);
            barrier.subresourceRange().layerCount(1);
            barrier.srcAccessMask(0);
            barrier.dstAccessMask(org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
            org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier(command,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    0, null, null, barrier);

            var region = org.lwjgl.vulkan.VkImageBlit.calloc(1, stack);
            region.srcSubresource().aspectMask(org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            region.srcSubresource().mipLevel(0);
            region.srcSubresource().baseArrayLayer(0);
            region.srcSubresource().layerCount(1);
            region.srcOffsets(0).set(0, 0, 0);
            region.srcOffsets(1).set(source.width, source.height, 1);
            region.dstSubresource().aspectMask(org.lwjgl.vulkan.VK10.VK_IMAGE_ASPECT_COLOR_BIT);
            region.dstSubresource().mipLevel(0);
            region.dstSubresource().baseArrayLayer(0);
            region.dstSubresource().layerCount(1);
            region.dstOffsets(0).set(0, flipY ? source.height : 0, 0);
            region.dstOffsets(1).set(source.width, flipY ? 0 : source.height, 1);

            org.lwjgl.vulkan.VK10.vkCmdBlitImage(command, source.getId(),
                    org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    destination, org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                    region, org.lwjgl.vulkan.VK10.VK_FILTER_NEAREST);

            barrier.oldLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            barrier.newLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL);
            barrier.srcAccessMask(org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.dstAccessMask(0);
            org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier(command,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, barrier);

            source.transitionImageLayout(stack, command, previousLayout);

            DeviceManager.getGraphicsQueue().submitAndWait(commandBuffer);
        } catch (Throwable t) {
            Initializer.LOGGER.warn("[vkpresent] blit failed: {}", t.toString());
            return;
        }
        int result = VkNativeBridge.queueWindowBuffer();
        if (result != 0 && (logCounter++ % 60) == 0) {
            Initializer.LOGGER.warn("[vkpresent] queueWindowBuffer result={}", result);
        }
    }

    /** CPU 回读上屏：WSI 与 GPU blit 都不可用时的兜底。返回是否成功。 */
    public static boolean cpuPresent(SwapChain swapChain, int imageIndex) {
        return cpuPresent(swapChain, imageIndex, false);
    }

    public static boolean cpuPresent(SwapChain swapChain, int imageIndex, boolean flipY) {
        try {
            VulkanImage image = swapChain.getImages().get(imageIndex);
            long stride = (long) image.width * 4;
            long required = stride * (image.height + (flipY ? 1L : 0L));
            if (cpuPointer == 0L || cpuCapacity < required) {
                long replacement = MemoryUtil.nmemAllocChecked(required);
                if (cpuPointer != 0L) MemoryUtil.nmemFree(cpuPointer);
                cpuPointer = replacement;
                cpuCapacity = required;
            }
            ImageUtil.downloadTexture(image, cpuPointer);
            if (flipY) {
                // Use the extra row in the persistent readback buffer as swap space.
                long scratch = cpuPointer + stride * image.height;
                for (int y = 0; y < image.height / 2; y++) {
                    long top = cpuPointer + stride * y;
                    long bottom = cpuPointer + stride * (image.height - 1 - y);
                    MemoryUtil.memCopy(top, scratch, stride);
                    MemoryUtil.memCopy(bottom, top, stride);
                    MemoryUtil.memCopy(scratch, bottom, stride);
                }
            }
            return VkNativeBridge.blitToWindow(cpuPointer, image.width, image.height) == 0;
        } catch (Throwable t) {
            Initializer.LOGGER.warn("[vkcpu] present failed: {}", t.toString());
            return false;
        }
    }

    /** 释放 CPU 回读缓冲等进程级资源。 */
    public static void cleanUp() {
        if (cpuPointer != 0L) {
            MemoryUtil.nmemFree(cpuPointer);
            cpuPointer = 0L;
            cpuCapacity = 0L;
        }
        logCounter = 0;
    }
}
