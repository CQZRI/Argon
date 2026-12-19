package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.textures.GpuTexture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.VK10.*;

/** VkLibrary-owned 2D, array, or cube-compatible Vulkan image. */
final class VkLibraryGpuTexture extends GpuTexture {
    private final VkLibraryDevice device;
    private final VkLibraryVulkanContext context;
    private final long image;
    private final long memory;
    private int views;
    private int layout = VK_IMAGE_LAYOUT_UNDEFINED;
    private boolean closed;
    private boolean destroyed;
    private final net.vulkanmod.vulkan.texture.VulkanImage externalImage;
    /// 是否拥有 image/memory 的生命周期（共享镜像由 VkLibrarySharedImage 管）。
    private final boolean ownsImage;

    VkLibraryGpuTexture(VkLibraryDevice device, int usage, String label, GpuFormat format,
                       int width, int height, int depthOrLayers, int mipLevels) {
        super(usage, label, format, width, height, depthOrLayers, mipLevels);
        if (width <= 0 || height <= 0 || depthOrLayers <= 0 || mipLevels <= 0)
            throw new IllegalArgumentException("Texture dimensions and mip count must be positive");
        this.device = device;
        this.context = device.context();
        long createdImage = NULL;
        long allocatedMemory = NULL;
        try (MemoryStack stack = stackPush()) {
            VkExtent3D extent = VkExtent3D.calloc(stack).set(width, height, 1);
            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack).sType$Default()
                    .flags((usage & USAGE_CUBEMAP_COMPATIBLE) != 0 ? VK_IMAGE_CREATE_CUBE_COMPATIBLE_BIT : 0)
                    .imageType(VK_IMAGE_TYPE_2D).format(VkLibraryVk.format(format)).extent(extent)
                    .mipLevels(mipLevels).arrayLayers(depthOrLayers).samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_OPTIMAL).usage(VkLibraryVk.textureUsage(usage, format))
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateImage(context.device(), info, null, out), "vkCreateImage");
            createdImage = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(context.device(), createdImage, requirements);
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                    .allocationSize(requirements.size()).memoryTypeIndex(context.findMemoryType(
                            requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT));
            check(vkAllocateMemory(context.device(), allocation, null, out), "vkAllocateMemory(image)");
            allocatedMemory = out.get(0);
            check(vkBindImageMemory(context.device(), createdImage, allocatedMemory, 0), "vkBindImageMemory");
        } catch (Throwable failure) {
            if (allocatedMemory != NULL) vkFreeMemory(context.device(), allocatedMemory, null);
            if (createdImage != NULL) vkDestroyImage(context.device(), createdImage, null);
            throw failure;
        }
        image = createdImage;
        memory = allocatedMemory;
        externalImage = null;
        ownsImage = true;
    }

    /** 包装 VulkanMod 渲染器持有的图像（不拥有其生命周期）。 */
    static VkLibraryGpuTexture wrap(VkLibraryDevice device, GpuTexture source,
                                    net.vulkanmod.vulkan.texture.VulkanImage image) {
        return new VkLibraryGpuTexture(device, source, image);
    }

    private VkLibraryGpuTexture(VkLibraryDevice device, GpuTexture source,
                               net.vulkanmod.vulkan.texture.VulkanImage image) {
        super(source.usage(), source.getLabel(), source.getFormat(),
                source.getWidth(0), source.getHeight(0), source.getDepthOrLayers(), source.getMipLevels());
        this.device = device;
        this.context = device.context();
        this.image = image.getId();
        this.memory = NULL;
        this.externalImage = image;
        ownsImage = false;
    }

    /** 包装一块外部（DMA-BUF 共享）VkImage：不拥有 image/memory 的生命周期。 */
    static VkLibraryGpuTexture wrapSharedImage(VkLibraryDevice device, int width, int height, long image, int initialLayout) {
        return new VkLibraryGpuTexture(device, width, height, image, initialLayout);
    }

    private VkLibraryGpuTexture(VkLibraryDevice device, int width, int height, long image, int initialLayout) {
        super(GpuTexture.USAGE_TEXTURE_BINDING, "lod-shared-frame", GpuFormat.RGBA8_UNORM, width, height, 1, 1);
        this.device = device;
        this.context = device.context();
        this.image = image;
        this.memory = NULL;
        this.externalImage = null;
        this.layout = initialLayout;
        this.ownsImage = false;
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    boolean isExternal() { return externalImage != null; }

    long handle() { return image; }
    int layout() { return isExternal() ? externalImage.getCurrentLayout() : layout; }
    void layout(int value) {
        if (isExternal()) externalImage.setCurrentLayout(value);
        else layout = value;
    }

    synchronized void retainView() {
        if (destroyed) throw new IllegalStateException("Texture is destroyed");
        views++;
    }

    synchronized void releaseView() {
        if (--views < 0) throw new IllegalStateException("Texture view reference underflow");
        destroyIfUnreferenced();
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        destroyIfUnreferenced();
    }

    private void destroyIfUnreferenced() {
        if (!closed || views != 0 || destroyed) return;
        destroyed = true;
        device.defer(this::destroyNow);
    }

    private void destroyNow() {
        if (!ownsImage) return;
        vkDestroyImage(context.device(), image, null);
        vkFreeMemory(context.device(), memory, null);
    }

    @Override public synchronized boolean isClosed() { return closed; }
}
