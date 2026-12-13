package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.textures.GpuTexture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;

import java.nio.LongBuffer;
import java.util.function.IntSupplier;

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
    private final IntSupplier externalLayout;
    private boolean closed;
    private boolean destroyed;
    private final boolean external;

    VkLibraryGpuTexture(VkLibraryDevice device, int usage, String label, GpuFormat format,
                       int width, int height, int depthOrLayers, int mipLevels) {
        super(usage, label, format, width, height, depthOrLayers, mipLevels);
        if (width <= 0 || height <= 0 || depthOrLayers <= 0 || mipLevels <= 0)
            throw new IllegalArgumentException("Texture dimensions and mip count must be positive");
        this.device = device;
        this.context = device.context();
        this.externalLayout = null;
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
        external = false;
    }

    /**
     * 包装 VulkanMod 渲染器持有的图像（不拥有其生命周期）。
     * 不缓存 layout，而是持有 supplier 每次读取真实值。
     */
    static VkLibraryGpuTexture wrap(VkLibraryDevice device, GpuTexture source, long image,
                                    IntSupplier layoutSupplier) {
        return new VkLibraryGpuTexture(device, source, image, layoutSupplier);
    }

    private VkLibraryGpuTexture(VkLibraryDevice device, GpuTexture source, long image,
                                IntSupplier layoutSupplier) {
        super(source.usage(), source.getLabel(), source.getFormat(),
                source.getWidth(0), source.getHeight(0), source.getDepthOrLayers(), source.getMipLevels());
        this.device = device;
        this.context = device.context();
        this.image = image;
        this.memory = NULL;
        this.externalLayout = layoutSupplier;
        this.external = true;
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    boolean isExternal() { return external; }

    long handle() { return image; }
    /** 外部纹理每次读取渲染器的真实 layout；内部纹理用字段。 */
    int layout() {
        return external && externalLayout != null ? externalLayout.getAsInt() : layout;
    }

    /** 外部纹理的 layout 由渲染器管理，这里只更新内部纹理。 */
    void layout(int value) {
        if (!external) layout = value;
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
        if (external) return;
        vkDestroyImage(context.device(), image, null);
        vkFreeMemory(context.device(), memory, null);
    }

    @Override public synchronized boolean isClosed() { return closed; }
}
