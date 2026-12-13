package net.vulkanmod.vulkan.debug;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.jni.VkNativeBridge;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * 帧导出与呈现链路自检，只在诊断开关打开时使用。
 */
public final class DebugDump {

    private static int logCounter;

    private DebugDump() {}

    public static int dumpFrameTarget() {
        return net.vulkanmod.vulkan.VkOptions.dumpFrame();
    }

    public static void dumpFrame(SwapChain swapChain, VkDevice device, int imageIndex,
                                 long drawCalls, long realDraws) {
        try {
            org.lwjgl.vulkan.VK10.vkDeviceWaitIdle(device);
            VulkanImage image;
            var images = swapChain.getImages();
            if (imageIndex >= 0 && imageIndex < images.size()) {
                image = images.get(imageIndex);
            } else {
                image = swapChain.getColorAttachment();
            }
            int width = image.width;
            int height = image.height;
            long pointer = MemoryUtil.nmemAlloc((long) width * height * 4);
            try {
                ImageUtil.downloadTexture(image, pointer);
                ByteBuffer pixels = MemoryUtil.memByteBuffer(pointer, width * height * 4);
                HashSet<Integer> distinct = new HashSet<>();
                for (int y = 0; y < 64; y++) {
                    for (int x = 0; x < 64; x++) {
                        distinct.add(pixels.getInt(((y * height / 64) * width + (x * width / 64)) * 4));
                    }
                }
                Initializer.LOGGER.info("[vkdump] idx={} imgId={} first=0x{} center=0x{} distinctSamples={} draws={} real={}",
                        imageIndex, image.getId(), Integer.toHexString(pixels.getInt(0)),
                        Integer.toHexString(pixels.getInt(((height / 2) * width + width / 2) * 4)),
                        distinct.size(), drawCalls, realDraws);
                java.io.File out = new java.io.File("vmframe.png");
                try (FileOutputStream stream = new FileOutputStream(out)) {
                    stream.write(encodePng(pixels, width, height));
                }
                Initializer.LOGGER.info("[vkdump] wrote {} {}x{}", out.getAbsolutePath(), width, height);
            } finally {
                MemoryUtil.nmemFree(pointer);
            }
        } catch (Throwable t) {
            Initializer.LOGGER.warn("[vkdump] failed", t);
        }
    }

    /** 呈现链路自检：dequeue 窗口缓冲 → GPU 清成纯绿 → queueBuffer。 */
    public static void testClear(int width, int height) {
        long image = VkNativeBridge.dequeueWindowImage(width, height);
        if (image == 0L) {
            if ((logCounter++ % 60) == 0) {
                Initializer.LOGGER.warn("[vkpresent] testClear: dequeue returned 0");
            }
            return;
        }
        try (MemoryStack stack = MemoryStack.stackPush()) {
            CommandPool.CommandBuffer commandBuffer = DeviceManager.getGraphicsQueue().beginCommands();
            VkCommandBuffer command = commandBuffer.getHandle();

            var barrier = org.lwjgl.vulkan.VkImageMemoryBarrier.calloc(1, stack);
            barrier.sType(org.lwjgl.vulkan.VK10.VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER);
            barrier.oldLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_UNDEFINED);
            barrier.newLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            barrier.srcQueueFamilyIndex(org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED);
            barrier.dstQueueFamilyIndex(org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED);
            barrier.image(image);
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

            var color = org.lwjgl.vulkan.VkClearColorValue.calloc(stack);
            color.float32(0, 0.0f);
            color.float32(1, 1.0f);
            color.float32(2, 0.0f);
            color.float32(3, 1.0f);
            org.lwjgl.vulkan.VK10.vkCmdClearColorImage(command, image,
                    org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, color, barrier.subresourceRange());

            barrier.oldLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            barrier.newLayout(org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL);
            barrier.srcAccessMask(org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT);
            barrier.dstAccessMask(0);
            org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier(command,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT,
                    org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
                    0, null, null, barrier);

            long fence = DeviceManager.getGraphicsQueue().submitCommands(commandBuffer);
            org.lwjgl.vulkan.VK10.vkWaitForFences(DeviceManager.vkDevice, fence, true, VUtil.UINT64_MAX);
        } catch (Throwable t) {
            Initializer.LOGGER.warn("[vkpresent] testClear failed: {}", t.toString());
            return;
        }
        int result = VkNativeBridge.queueWindowBuffer();
        if ((logCounter++ % 60) == 0) {
            Initializer.LOGGER.info("[vkpresent] testClear green {}x{} queue={}", width, height, result);
        }
    }

    private static byte[] encodePng(ByteBuffer rgba, int width, int height) throws Exception {
        byte[] raw = new byte[(width * 4 + 1) * height];
        int pointer = 0;
        for (int y = 0; y < height; y++) {
            raw[pointer++] = 0;
            int base = y * width * 4;
            for (int x = 0; x < width * 4; x++) {
                raw[pointer++] = rgba.get(base + x);
            }
        }

        Deflater deflater = new Deflater();
        deflater.setInput(raw);
        deflater.finish();
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        byte[] chunk = new byte[65536];
        while (!deflater.finished()) {
            compressed.write(chunk, 0, deflater.deflate(chunk));
        }
        deflater.end();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});

        ByteArrayOutputStream header = new ByteArrayOutputStream();
        writeInt(header, width);
        writeInt(header, height);
        header.write(8);
        header.write(6);
        header.write(0);
        header.write(0);
        header.write(0);
        writeChunk(out, "IHDR", header.toByteArray());
        writeChunk(out, "IDAT", compressed.toByteArray());
        writeChunk(out, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void writeInt(ByteArrayOutputStream out, int value) {
        out.write((value >>> 24) & 0xFF);
        out.write((value >>> 16) & 0xFF);
        out.write((value >>> 8) & 0xFF);
        out.write(value & 0xFF);
    }

    private static void writeChunk(ByteArrayOutputStream out, String type, byte[] data) throws Exception {
        writeInt(out, data.length);
        byte[] tag = type.getBytes(StandardCharsets.US_ASCII);
        out.write(tag);
        out.write(data);
        CRC32 crc = new CRC32();
        crc.update(tag);
        crc.update(data);
        writeInt(out, (int) crc.getValue());
    }
}
