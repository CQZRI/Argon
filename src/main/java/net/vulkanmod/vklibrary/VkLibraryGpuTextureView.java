package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.textures.GpuTextureView;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkImageViewCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

final class VkLibraryGpuTextureView extends GpuTextureView implements VkImageViewHandle {
    private final VkLibraryDevice device;
    private final VkLibraryVulkanContext context;
    private final VkLibraryGpuTexture texture;
    private final long view;
    private boolean closed;

    VkLibraryGpuTextureView(VkLibraryDevice device, VkLibraryGpuTexture texture, int baseMipLevel, int mipLevels) {
        super(texture, baseMipLevel, mipLevels);
        if (baseMipLevel < 0 || mipLevels <= 0 || baseMipLevel + mipLevels > texture.getMipLevels())
            throw new IllegalArgumentException("Invalid texture view mip range");
        this.device = device;
        this.context = device.context();
        this.texture = texture;
        boolean cube = (texture.usage() & VkLibraryGpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0;
        int layers = cube ? 6 : texture.getDepthOrLayers();
        try (MemoryStack stack = stackPush()) {
            VkImageViewCreateInfo info = VkImageViewCreateInfo.calloc(stack).sType$Default()
                    .image(texture.handle())
                    .viewType(cube ? VK_IMAGE_VIEW_TYPE_CUBE : layers > 1 ? VK_IMAGE_VIEW_TYPE_2D_ARRAY : VK_IMAGE_VIEW_TYPE_2D)
                    .format(VkLibraryVk.format(texture.getFormat()));
            info.subresourceRange().aspectMask(VkLibraryVk.aspect(texture.getFormat()))
                    .baseMipLevel(baseMipLevel).levelCount(mipLevels).baseArrayLayer(0).layerCount(layers);
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateImageView(context.device(), info, null, out);
            if (cube) {
                System.getLogger(VkLibraryGpuTextureView.class.getName()).log(System.Logger.Level.INFO,
                        "[vktex] CUBE layers=" + layers + " mips=" + mipLevels + " fmt=" + texture.getFormat());
            }
            if (result != VK_SUCCESS) throw new IllegalStateException("vkCreateImageView failed with VkResult " + result);
            view = out.get(0);
        }
        texture.retainView();
    }

    String viewTypeName() {
        return (texture.usage() & VkLibraryGpuTexture.USAGE_CUBEMAP_COMPATIBLE) != 0 ? "CUBE" : "2D";
    }

    long handle() { return view; }

    @Override public long vkImageViewHandle() { return view; }
    @Override public VkLibraryGpuTexture texture() { return texture; }
    @Override public synchronized boolean isClosed() { return closed; }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        device.invalidateDescriptorCache(view);
        device.defer(() -> {
            context.releaseLegacyFramebuffers(view);
            vkDestroyImageView(context.device(), view, null);
        });
        texture.releaseView();
    }
}
