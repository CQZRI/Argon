package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.textures.GpuTextureView;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTExternalMemoryDmaBuf;
import org.lwjgl.vulkan.KHRExternalMemoryFd;
import org.lwjgl.vulkan.VkExportMemoryAllocateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkExternalMemoryImageCreateInfo;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkImageSubresource;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryDedicatedAllocateInfo;
import org.lwjgl.vulkan.VkMemoryGetFdInfoKHR;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkSubresourceLayout;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Set;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.VK10.*;

/**
 * DMA-BUF 共享 VkImage：VkLibrary 建一块可导出的线性 VkImage，把 dmabuf fd 交给
 * Rust 侧（{@code lr_shared_image} → wgpu-hal {@code texture_from_dmabuf_fd}）作为渲染目标；
 * VkLibrary 自己这边用 {@link #texture()} 包装成采样源。
 *
 * <p>要求设备启用 {@code VK_KHR_external_memory_fd} 与 {@code VK_EXT_external_memory_dma_buf}
 * （{@code DeviceManager.createLogicalDevice} 里按支持情况开启）。
 * 需要 LINEAR tiling 支持 COLOR_ATTACHMENT（部分移动 GPU 可能不支持，届时 create 会失败）。
 */
public final class VkLibrarySharedImage implements AutoCloseable {
    /** DRM_FORMAT_MOD_LINEAR */
    public static final long DRM_FORMAT_MOD_LINEAR = 0L;

    private final VkLibraryVulkanContext context;
    private final int width;
    private final int height;
    private final long image;
    private final long memory;
    private final int fd;
    private final long modifier;
    private final long stride;
    private final long offset;
    private final VkLibraryGpuTexture texture;
    private final GpuTextureView view;
    private boolean closed;

    private VkLibrarySharedImage(VkLibraryVulkanContext context, int width, int height,
                                 long image, long memory, int fd, long modifier, long stride, long offset,
                                 VkLibraryGpuTexture texture, GpuTextureView view) {
        this.context = context;
        this.width = width;
        this.height = height;
        this.image = image;
        this.memory = memory;
        this.fd = fd;
        this.modifier = modifier;
        this.stride = stride;
        this.offset = offset;
        this.texture = texture;
        this.view = view;
    }

    public static VkLibrarySharedImage create(int width, int height) {
        if (width <= 0 || height <= 0) {
            throw new IllegalArgumentException("shared image size " + width + "x" + height);
        }
        VkLibraryDevice device = VkLibraryDevice.instance();
        if (device == null) {
            throw new IllegalStateException("no VkLibrary device");
        }
        VkLibraryVulkanContext context = device.context();
        Set<String> extensions = context.enabledExtensions();
        if (!extensions.contains(KHRExternalMemoryFd.VK_KHR_EXTERNAL_MEMORY_FD_EXTENSION_NAME)
                || !extensions.contains(EXTExternalMemoryDmaBuf.VK_EXT_EXTERNAL_MEMORY_DMA_BUF_EXTENSION_NAME)) {
            throw new IllegalStateException("device lacks VK_KHR_external_memory_fd / VK_EXT_external_memory_dma_buf");
        }

        VkDevice vkDevice = context.device();
        long image = NULL;
        long memory = NULL;
        int fd;
        long stride;
        long offset;
        try (MemoryStack stack = stackPush()) {
            VkExtent3D extent = VkExtent3D.calloc(stack).set(width, height, 1);
            VkExternalMemoryImageCreateInfo externalInfo = VkExternalMemoryImageCreateInfo.calloc(stack).sType$Default()
                    .handleTypes(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT);
            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack).sType$Default()
                    .pNext(externalInfo.address())
                    .imageType(VK_IMAGE_TYPE_2D)
                    .format(VK_FORMAT_R8G8B8A8_UNORM)
                    .extent(extent)
                    .mipLevels(1)
                    .arrayLayers(1)
                    .samples(VK_SAMPLE_COUNT_1_BIT)
                    .tiling(VK_IMAGE_TILING_LINEAR)
                    .usage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                    .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateImage(vkDevice, info, null, out);
            if (result != VK_SUCCESS) {
                throw new IllegalStateException("vkCreateImage(shared) failed with VkResult " + result);
            }
            image = out.get(0);

            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetImageMemoryRequirements(vkDevice, image, requirements);

            // 可导出的外部内存必须是专用分配，并在分配时声明 DMA_BUF 句柄类型。
            VkMemoryDedicatedAllocateInfo dedicated = VkMemoryDedicatedAllocateInfo.calloc(stack).sType$Default()
                    .image(image);
            VkExportMemoryAllocateInfo exportInfo = VkExportMemoryAllocateInfo.calloc(stack).sType$Default()
                    .handleTypes(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT)
                    .pNext(dedicated.address());
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(context.findMemoryType(requirements.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT))
                    .pNext(exportInfo.address());
            result = vkAllocateMemory(vkDevice, allocation, null, out);
            if (result != VK_SUCCESS) {
                vkDestroyImage(vkDevice, image, null);
                throw new IllegalStateException("vkAllocateMemory(shared) failed with VkResult " + result);
            }
            memory = out.get(0);
            result = vkBindImageMemory(vkDevice, image, memory, 0);
            if (result != VK_SUCCESS) {
                vkFreeMemory(vkDevice, memory, null);
                vkDestroyImage(vkDevice, image, null);
                throw new IllegalStateException("vkBindImageMemory(shared) failed with VkResult " + result);
            }

            VkMemoryGetFdInfoKHR fdInfo = VkMemoryGetFdInfoKHR.calloc(stack).sType$Default()
                    .memory(memory)
                    .handleType(EXTExternalMemoryDmaBuf.VK_EXTERNAL_MEMORY_HANDLE_TYPE_DMA_BUF_BIT_EXT);
            IntBuffer fdOut = stack.mallocInt(1);
            result = KHRExternalMemoryFd.vkGetMemoryFdKHR(vkDevice, fdInfo, fdOut);
            if (result != VK_SUCCESS) {
                vkFreeMemory(vkDevice, memory, null);
                vkDestroyImage(vkDevice, image, null);
                throw new IllegalStateException("vkGetMemoryFdKHR(shared) failed with VkResult " + result);
            }
            fd = fdOut.get(0);

            VkImageSubresource subresource = VkImageSubresource.calloc(stack)
                    .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).arrayLayer(0);
            VkSubresourceLayout layout = VkSubresourceLayout.malloc(stack);
            vkGetImageSubresourceLayout(vkDevice, image, subresource, layout);
            stride = layout.rowPitch();
            offset = layout.offset();
        }

        VkLibraryGpuTexture texture;
        GpuTextureView view;
        try {
            // 线性 dmabuf 的 modifier = DRM_FORMAT_MOD_LINEAR (0)。
            // 初始布局记作 SHADER_READ_ONLY_OPTIMAL：VkLibrary 采样时不会再发 layout 转换
            // （由 Rust 侧渲染完成 + timeline semaphore 保证内容就绪）。
            texture = VkLibraryGpuTexture.wrapSharedImage(device, width, height, image, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
            view = device.createTextureView(texture);
        } catch (Throwable failure) {
            vkFreeMemory(vkDevice, memory, null);
            vkDestroyImage(vkDevice, image, null);
            throw failure;
        }

        System.out.println("[lod] shared image " + width + "x" + height + " fd=" + fd
                + " stride=" + stride + " offset=" + offset + " modifier=" + DRM_FORMAT_MOD_LINEAR);
        return new VkLibrarySharedImage(context, width, height, image, memory, fd,
                DRM_FORMAT_MOD_LINEAR, stride, offset, texture, view);
    }

    public int width() {
        return width;
    }

    public int height() {
        return height;
    }

    /** 导出的 dmabuf fd（成功交给 Rust import 后由 Vulkan 接管，Java 不再 close）。 */
    public int fd() {
        return fd;
    }

    public long modifier() {
        return modifier;
    }

    public long stride() {
        return stride;
    }

    public long offset() {
        return offset;
    }

    public long imageHandle() {
        return image;
    }

    /** 供 VkLibrary 采样用的 GpuTexture（包装，不拥有生命周期）。 */
    public VkLibraryGpuTexture texture() {
        return texture;
    }

    public GpuTextureView view() {
        return view;
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        VkDevice vkDevice = context.device();
        try {
            view.close();
        } catch (Throwable ignored) {
        }
        try {
            texture.close();
        } catch (Throwable ignored) {
        }
        vkDestroyImage(vkDevice, image, null);
        vkFreeMemory(vkDevice, memory, null);
    }
}
