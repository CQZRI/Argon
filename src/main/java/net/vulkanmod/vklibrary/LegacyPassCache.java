package net.vulkanmod.vklibrary;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.LongBuffer;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * 传统 render pass / framebuffer 的缓存。
 *
 * <p>从 {@link VkLibraryVulkanContext} 剥离：上下文只应负责 instance/device/queue/surface 的
 * 生命周期，跨帧复用的 pass 与 framebuffer 句柄是渲染对象的缓存，不属于设备状态。
 *
 * <p>仅在不支持 dynamic rendering 的设备上使用（ARM64 Android 的降级路径）。
 */
final class LegacyPassCache {
    private final VkDevice device;
    private final Map<Key, Long> renderPasses = new HashMap<>();
    private final Map<FramebufferKey, Long> framebuffers = new HashMap<>();

    private static final class Key {
        final int[] colorFormats;
        final int[] colorLoadOps;
        final int depthFormat;
        final int depthLoadOp;
        final int hash;

        Key(int[] colorFormats, int[] colorLoadOps, int depthFormat, int depthLoadOp) {
            this.colorFormats = colorFormats.clone();
            this.colorLoadOps = colorLoadOps.clone();
            this.depthFormat = depthFormat;
            this.depthLoadOp = depthLoadOp;
            this.hash = 31 * (31 * Arrays.hashCode(this.colorFormats) + Arrays.hashCode(this.colorLoadOps))
                    + 31 * depthFormat + depthLoadOp;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            return other instanceof Key key
                    && depthFormat == key.depthFormat && depthLoadOp == key.depthLoadOp
                    && Arrays.equals(colorFormats, key.colorFormats)
                    && Arrays.equals(colorLoadOps, key.colorLoadOps);
        }
    }

    private static final class FramebufferKey {
        final long renderPass;
        final long[] views;
        final int width;
        final int height;
        final int hash;

        FramebufferKey(long renderPass, long[] views, int width, int height) {
            this.renderPass = renderPass;
            this.views = views.clone();
            this.width = width;
            this.height = height;
            this.hash = 31 * (31 * (31 * Long.hashCode(renderPass) + Arrays.hashCode(this.views)) + width) + height;
        }

        boolean contains(long view) {
            for (long candidate : views) if (candidate == view) return true;
            return false;
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            return other instanceof FramebufferKey key && renderPass == key.renderPass
                    && width == key.width && height == key.height && Arrays.equals(views, key.views);
        }
    }

    LegacyPassCache(VkDevice device) {
        this.device = device;
    }

    synchronized long renderPass(int[] colorFormats, int[] colorLoadOps, int depthFormat, int depthLoadOp) {
        Key key = new Key(colorFormats, colorLoadOps, depthFormat, depthLoadOp);
        Long cached = renderPasses.get(key);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            int attachmentCount = depthFormat == VK_FORMAT_UNDEFINED ? 0 : 1;
            for (int format : colorFormats) if (format != VK_FORMAT_UNDEFINED) attachmentCount++;
            VkAttachmentDescription.Buffer attachments = VkAttachmentDescription.calloc(attachmentCount, stack);
            VkAttachmentReference.Buffer colorReferences = VkAttachmentReference.calloc(colorFormats.length, stack);
            int attachmentIndex = 0;
            for (int i = 0; i < colorFormats.length; i++) {
                int format = colorFormats[i];
                if (format == VK_FORMAT_UNDEFINED) {
                    colorReferences.get(i).attachment(VK_ATTACHMENT_UNUSED)
                            .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                    continue;
                }
                attachments.get(attachmentIndex).format(format).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(colorLoadOps[i]).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
                        .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
                colorReferences.get(i).attachment(attachmentIndex++)
                        .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
            }
            VkAttachmentReference depthReference = null;
            if (depthFormat != VK_FORMAT_UNDEFINED) {
                attachments.get(attachmentIndex).format(depthFormat).samples(VK_SAMPLE_COUNT_1_BIT)
                        .loadOp(depthLoadOp).storeOp(VK_ATTACHMENT_STORE_OP_STORE)
                        .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
                        .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
                        .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
                        .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
                depthReference = VkAttachmentReference.calloc(stack).attachment(attachmentIndex)
                        .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
            }
            VkSubpassDescription.Buffer subpass = VkSubpassDescription.calloc(1, stack);
            subpass.get(0).pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
                    .colorAttachmentCount(colorReferences.remaining())
                    .pColorAttachments(colorReferences);
            if (depthReference != null) subpass.get(0).pDepthStencilAttachment(depthReference);
            VkRenderPassCreateInfo info = VkRenderPassCreateInfo.calloc(stack).sType$Default()
                    .pAttachments(attachments).pSubpasses(subpass);
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateRenderPass(device, info, null, out);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkCreateRenderPass(fallback) failed with VkResult " + result);
            }
            renderPasses.put(key, out.get(0));
            return out.get(0);
        }
    }

    synchronized long framebuffer(long renderPass, long[] views, int width, int height) {
        FramebufferKey key = new FramebufferKey(renderPass, views, width, height);
        Long cached = framebuffers.get(key);
        if (cached != null) return cached;
        try (MemoryStack stack = stackPush()) {
            VkFramebufferCreateInfo info = VkFramebufferCreateInfo.calloc(stack).sType$Default()
                    .renderPass(renderPass).pAttachments(stack.longs(views)).width(width).height(height).layers(1);
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateFramebuffer(device, info, null, out);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkCreateFramebuffer(fallback) failed with VkResult " + result);
            }
            framebuffers.put(key, out.get(0));
            return out.get(0);
        }
    }

    /** 视图销毁前调用：任何引用该视图的 framebuffer 必须先失效，否则句柄悬空。 */
    synchronized void releaseFramebuffersUsing(long view) {
        var iterator = framebuffers.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<FramebufferKey, Long> entry = iterator.next();
            if (entry.getKey().contains(view)) {
                vkDestroyFramebuffer(device, entry.getValue(), null);
                iterator.remove();
            }
        }
    }

    synchronized void destroy() {
        for (long framebuffer : framebuffers.values()) vkDestroyFramebuffer(device, framebuffer, null);
        framebuffers.clear();
        for (long renderPass : renderPasses.values()) vkDestroyRenderPass(device, renderPass, null);
        renderPasses.clear();
    }
}
