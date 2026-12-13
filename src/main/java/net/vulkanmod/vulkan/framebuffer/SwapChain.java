package net.vulkanmod.vulkan.framebuffer;

import com.mojang.blaze3d.systems.CommandEncoderBackend;
import com.mojang.blaze3d.systems.GpuSurface;
import com.mojang.blaze3d.systems.GpuSurfaceBackend;
import com.mojang.blaze3d.systems.SurfaceException;
import com.mojang.blaze3d.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.Long2ReferenceOpenHashMap;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.util.MathUtil;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.queue.Queue;
import net.vulkanmod.vulkan.texture.SamplerManager;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import static net.vulkanmod.vulkan.Vulkan.*;
import static net.vulkanmod.vulkan.device.DeviceManager.vkDevice;
import static net.vulkanmod.vulkan.util.VUtil.UINT32_MAX;
import static org.lwjgl.glfw.GLFW.glfwGetFramebufferSize;
import static org.lwjgl.system.MemoryStack.stackGet;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

public class SwapChain extends Framebuffer implements GpuSurfaceBackend {
    // Necessary until tearing-control-unstable-v1 is fully implemented on all GPU Drivers for Wayland
    // (As Immediate Mode (and by extension Screen tearing) doesn't exist on some Wayland installations currently)
    private static final int defUncappedMode = checkPresentMode(VK_PRESENT_MODE_IMMEDIATE_KHR, VK_PRESENT_MODE_MAILBOX_KHR);

    private final Long2ReferenceOpenHashMap<long[]> FBO_map = new Long2ReferenceOpenHashMap<>();

    private long swapChainId = VK_NULL_HANDLE;
    private List<VulkanImage> swapChainImages;
    private VkExtent2D extent2D;
    public boolean isBGRAformat;
    private boolean vsync = false;
    private boolean skipSwapchainDestroy = false;
    private boolean hasImages = false;
    private boolean acquired = false;
    public boolean vkmod$isOffscreen = false;

    public SwapChain() {
        this.attachmentCount = 2;
        this.depthFormat = Vulkan.getDefaultDepthFormat();

        if (net.vulkanmod.config.Platform.isAndroid()) {
            this.vsync = true;
        }

        this.hasColorAttachment = true;
        this.hasDepthAttachment = true;

        recreate();
    }

    public void markSurfaceRecreated() {
        this.skipSwapchainDestroy = true;
    }

    public void recreate() {
        Initializer.LOGGER.info("SwapChain.recreate: waiting for device idle");
        Vulkan.waitIdle();

        if (this.depthAttachment != null) {
            this.depthAttachment.free();
            this.depthAttachment = null;
        }

        if (!DYNAMIC_RENDERING) {
            this.FBO_map.forEach((pass, framebuffers) -> Arrays.stream(framebuffers).forEach(id -> vkDestroyFramebuffer(getVkDevice(), id, null)));
            this.FBO_map.clear();
        }

        createSwapChain();
    }

    private void createSwapChain() {
        // 离屏模式：不创建真实交换链，渲染到自有图像，present 时 blit 到窗口
        if (isOffscreenEnabled()) {
            this.vkmod$isOffscreen = true;
            int w = FALLBACK_WIDTH;
            int h = FALLBACK_HEIGHT;
            try {
                int[] ww = new int[1];
                int[] hh = new int[1];
                org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(net.vulkanmod.vulkan.Vulkan.getWindow(), ww, hh);
                if (ww[0] > 0 && hh[0] > 0) {
                    w = ww[0];
                    h = hh[0];
                }
            } catch (Throwable t) {
                net.vulkanmod.vulkan.util.SilentFailure.log("离屏帧缓冲尺寸获取", t);
            }
            this.width = w;
            this.height = h;
            this.format = org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
            this.swapChainImages = new ArrayList<>(3);
            for (int i = 0; i < 3; i++) {
                VulkanImage img = VulkanImage.builder(w, h)
                        .setName("Offscreen-" + i)
                        .setFormat(org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM)
                        .setUsage(org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_TRANSFER_DST_BIT
                                | org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT)
                        .createVulkanImage();
                img.setSampler(SamplerManager.getSampler(true, true, 0));
                this.swapChainImages.add(img);
            }
            this.hasImages = true;
            this.acquired = false;
            this.createDepthResources();
            return;
        }

        // 默认走 C 层交换链（其图像经 dequeue/queueBuffer 零拷贝上屏，不走 Vulkan WSI）；
        // -Dvulkanmod.stdSwapchain=1 强制标准 Java 交换链
        if (!net.vulkanmod.vulkan.VkOptions.forceStandardSwapchain()
                && net.vulkanmod.config.Platform.isAndroid()
                && net.vulkanmod.vulkan.Vulkan.getInstance() != null
                && net.vulkanmod.vulkan.Vulkan.getSurface() != 0) {
            try {
                int[] fbWidth = new int[1];
                int[] fbHeight = new int[1];
                org.lwjgl.glfw.GLFW.glfwGetFramebufferSize(
                        net.vulkanmod.vulkan.Vulkan.getWindow(), fbWidth, fbHeight);
                int width = fbWidth[0] > 0 ? fbWidth[0] : FALLBACK_WIDTH;
                int height = fbHeight[0] > 0 ? fbHeight[0] : FALLBACK_HEIGHT;
                if (net.vulkanmod.vulkan.jni.VkNativeBridge.isLoaded()) {
                    net.vulkanmod.vulkan.jni.VkNativeBridge.setBuffersGeometry(width, height);
                }

                String result = net.vulkanmod.vulkan.jni.VkNativeBridge.createSwapchain(
                        net.vulkanmod.vulkan.Vulkan.getInstance().address(),
                        net.vulkanmod.vulkan.Vulkan.getSurface(),
                        width, height,
                        net.vulkanmod.vulkan.Vulkan.getVkDevice().address());
                Initializer.LOGGER.info("C swapchain: {}", result);

                if (result != null && result.startsWith("swapchain ok")) {
                    long[] images = net.vulkanmod.vulkan.jni.VkNativeBridge.getSwapchainImages();
                    int format = net.vulkanmod.vulkan.jni.VkNativeBridge.getSwapchainFormat();
                    this.format = format;
                    this.width = net.vulkanmod.vulkan.jni.VkNativeBridge.getSwapchainWidth();
                    this.height = net.vulkanmod.vulkan.jni.VkNativeBridge.getSwapchainHeight();
                    this.swapChainImages = new ArrayList<>(images.length);
                    for (long imageId : images) {
                        long imageView = VulkanImage.createImageView(imageId, format, VK_IMAGE_ASPECT_COLOR_BIT, 1, 1);
                        VulkanImage image = new VulkanImage("Swapchain", imageId, format, 1, this.width, this.height, 4, 0, imageView);
                        image.setSampler(SamplerManager.getSampler(true, true, 0));
                        this.swapChainImages.add(image);
                    }
                    this.hasImages = true;
                    this.acquired = false;
                    this.createDepthResources();
                    return;
                }
            } catch (Throwable t) {
                Initializer.LOGGER.warn("C swapchain failed, using Java path", t);
            }
        }

        try (MemoryStack stack = stackPush()) {
            VkDevice device = Vulkan.getVkDevice();
            DeviceManager.SurfaceProperties surfaceProperties = DeviceManager.querySurfaceProperties(device.getPhysicalDevice(), stack);

            VkSurfaceFormatKHR surfaceFormat = getFormat(surfaceProperties.formats);
            int presentMode = getPresentMode(surfaceProperties.presentModes);
            VkExtent2D extent = getExtent(surfaceProperties.capabilities);

            Initializer.LOGGER.info("SwapChain.createSwapChain: extent={}x{} presentMode={}", extent.width(), extent.height(), presentMode);
            if (net.vulkanmod.vulkan.jni.VkNativeBridge.isLoaded()) {
                net.vulkanmod.vulkan.jni.VkNativeBridge.setBuffersGeometry(extent.width(), extent.height());
            }

            if (extent.width() == 0 && extent.height() == 0) {
                if (this.swapChainId != VK_NULL_HANDLE) {
                    vkDestroySwapchainKHR(device, this.swapChainId, null);
                    this.swapChainId = VK_NULL_HANDLE;
                }

                this.width = 0;
                this.height = 0;
                this.hasImages = false;
                this.acquired = false;
                return;
            }

            int requestedImages = surfaceProperties.capabilities.minImageCount() + 1;
            if (surfaceProperties.capabilities.maxImageCount() > 0 && requestedImages > surfaceProperties.capabilities.maxImageCount()) {
                requestedImages = surfaceProperties.capabilities.maxImageCount();
            }

            IntBuffer imageCount = stack.ints(requestedImages);

            VkSwapchainCreateInfoKHR createInfo = VkSwapchainCreateInfoKHR.calloc(stack);

            createInfo.sType(VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR);
            createInfo.surface(Vulkan.getSurface());

            // Image settings
            this.format = surfaceFormat.format();

            VkExtent2D minExtent = surfaceProperties.capabilities.minImageExtent();
            VkExtent2D maxExtent = surfaceProperties.capabilities.maxImageExtent();
            VkExtent2D currentExtent = surfaceProperties.capabilities.currentExtent();
            int clampedW;
            int clampedH;
            if (currentExtent.width() != 0xFFFFFFFF) {
                clampedW = currentExtent.width();
                clampedH = currentExtent.height();
            } else {
                clampedW = Math.max(minExtent.width(), Math.min(maxExtent.width(), extent.width()));
                clampedH = Math.max(minExtent.height(), Math.min(maxExtent.height(), extent.height()));
            }
            VkExtent2D clampedExtent = VkExtent2D.create().set(clampedW, clampedH);

            createInfo.minImageCount(requestedImages);
            createInfo.imageFormat(this.format);
            createInfo.imageColorSpace(surfaceFormat.colorSpace());
            createInfo.imageExtent(clampedExtent);
            createInfo.imageArrayLayers(1);
            int supportedUsage = surfaceProperties.capabilities.supportedUsageFlags();
            Initializer.LOGGER.info("SwapChain: supportedUsageFlags=0x{}", Integer.toHexString(supportedUsage));
            int imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
            if ((supportedUsage & VK_IMAGE_USAGE_SAMPLED_BIT) != 0) {
                imageUsage |= VK_IMAGE_USAGE_SAMPLED_BIT;
            }
            createInfo.imageUsage(imageUsage);

            Queue.QueueFamilyIndices indices = Queue.getQueueFamilies();

            if (indices.graphicsFamily != indices.presentFamily) {
                createInfo.imageSharingMode(VK_SHARING_MODE_CONCURRENT);
                createInfo.pQueueFamilyIndices(stack.ints(indices.graphicsFamily, indices.presentFamily));
            } else {
                createInfo.imageSharingMode(VK_SHARING_MODE_EXCLUSIVE);
            }

            // ANativeWindow 上报的 currentTransform 与 MC 26.2 的 swapchain 配合会出问题（VulkanFixes 同类修复）
            int currentTransform = surfaceProperties.capabilities.currentTransform();
            if ((currentTransform & org.lwjgl.vulkan.KHRSurface.VK_SURFACE_TRANSFORM_ROTATE_90_BIT_KHR) != 0
                    || (currentTransform & org.lwjgl.vulkan.KHRSurface.VK_SURFACE_TRANSFORM_ROTATE_270_BIT_KHR) != 0) {
                Initializer.LOGGER.info("[vkswap] surface currentTransform=0x{}, swapping extent {}x{} -> {}x{}",
                        Integer.toHexString(currentTransform), this.extent2D.width(), this.extent2D.height(),
                        this.extent2D.height(), this.extent2D.width());
                createInfo.imageExtent().set(this.extent2D.height(), this.extent2D.width());
            }
            createInfo.preTransform(org.lwjgl.vulkan.KHRSurface.VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR);
            createInfo.compositeAlpha(VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR);
            createInfo.presentMode(presentMode);
            createInfo.clipped(true);

            if (DeviceManager.fullScreenExclusiveControl) {
                VkSurfaceFullScreenExclusiveInfoEXT fullScreenExclusiveInfo = VkSurfaceFullScreenExclusiveInfoEXT.calloc(stack);
                fullScreenExclusiveInfo.sType(EXTFullScreenExclusive.VK_STRUCTURE_TYPE_SURFACE_FULL_SCREEN_EXCLUSIVE_INFO_EXT);
                fullScreenExclusiveInfo.fullScreenExclusive(EXTFullScreenExclusive.VK_FULL_SCREEN_EXCLUSIVE_DISALLOWED_EXT);
                createInfo.pNext(fullScreenExclusiveInfo.address());
            }

            if (this.swapChainId != VK_NULL_HANDLE) {
                if (!this.skipSwapchainDestroy) {
                    vkDestroySwapchainKHR(device, this.swapChainId, null);
                }
                this.skipSwapchainDestroy = false;
            }

            LongBuffer pSwapChain = stack.longs(VK_NULL_HANDLE);

            int result = vkCreateSwapchainKHR(device, createInfo, null, pSwapChain);
            Initializer.LOGGER.info("SwapChain: vkCreateSwapchainKHR -> {}", result);
            Vulkan.checkResult(result, "Failed to create swap chain");

            this.swapChainId = pSwapChain.get(0);

            vkGetSwapchainImagesKHR(device, this.swapChainId, imageCount, null);

            LongBuffer pSwapchainImages = stack.mallocLong(imageCount.get(0));

            vkGetSwapchainImagesKHR(device, this.swapChainId, imageCount, pSwapchainImages);

            this.swapChainImages = new ArrayList<>(imageCount.get(0));
            this.hasImages = true;

            this.extent2D = clampedExtent;
            this.width = clampedExtent.width();
            this.height = clampedExtent.height();

            for (int i = 0; i < pSwapchainImages.capacity(); i++) {
                long imageId = pSwapchainImages.get(i);
                long imageView = VulkanImage.createImageView(imageId, this.format, VK_IMAGE_ASPECT_COLOR_BIT, 1, 1);

                VulkanImage image = new VulkanImage("Swapchain", imageId, this.format, 1, this.width, this.height, 4, 0, imageView);
                long samplerId = SamplerManager.getSampler(true, true, 0);
                image.setSampler(samplerId);
                this.swapChainImages.add(image);
            }
        }

        createDepthResources();
    }

    private long[] createFramebuffers(RenderPass renderPass) {

        try (MemoryStack stack = MemoryStack.stackPush()) {

            long[] framebuffers = new long[this.swapChainImages.size()];

            for (int i = 0; i < this.swapChainImages.size(); ++i) {
                LongBuffer attachments = stack.longs(this.swapChainImages.get(i).getImageView(), this.depthAttachment.getImageView());

                LongBuffer pFramebuffer = stack.mallocLong(1);

                VkFramebufferCreateInfo framebufferInfo = VkFramebufferCreateInfo.calloc(stack);
                framebufferInfo.sType(VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO);
                framebufferInfo.renderPass(renderPass.getId());
                framebufferInfo.width(this.width);
                framebufferInfo.height(this.height);
                framebufferInfo.layers(1);
                framebufferInfo.pAttachments(attachments);

                if (vkCreateFramebuffer(Vulkan.getVkDevice(), framebufferInfo, null, pFramebuffer) != VK_SUCCESS) {
                    throw new RuntimeException("Failed to create framebuffer");
                }

                framebuffers[i] = pFramebuffer.get(0);
            }

            return framebuffers;
        }
    }

    private void createDepthResources() {
        this.depthAttachment = VulkanImage.createDepthImage(depthFormat, this.width, this.height,
                                                            VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                                                            false, false);
    }

    @Override
    protected long getFramebufferId(RenderPass renderPass) {
        long[] framebuffers = this.FBO_map.computeIfAbsent(renderPass.id, renderPass1 -> createFramebuffers(renderPass));
        return framebuffers[Renderer.getCurrentImage()];
    }

    public void cleanUp() {
        VkDevice device = Vulkan.getVkDevice();

        if (!DYNAMIC_RENDERING) {
            this.FBO_map.forEach((pass, framebuffers) -> Arrays.stream(framebuffers).forEach(id -> vkDestroyFramebuffer(getVkDevice(), id, null)));
            this.FBO_map.clear();
        }

        vkDestroySwapchainKHR(device, this.swapChainId, null);
        this.swapChainImages.forEach(image -> vkDestroyImageView(device, image.getImageView(), null));

        this.depthAttachment.free();
    }

    private VkSurfaceFormatKHR getFormat(VkSurfaceFormatKHR.Buffer availableFormats) {
        List<VkSurfaceFormatKHR> list = availableFormats.stream().toList();

        VkSurfaceFormatKHR format = list.get(0);

        for (VkSurfaceFormatKHR availableFormat : list) {
            if (availableFormat.format() == VK_FORMAT_R8G8B8A8_UNORM && availableFormat.colorSpace() == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR)
                return availableFormat;

            if (availableFormat.format() == VK_FORMAT_B8G8R8A8_UNORM && availableFormat.colorSpace() == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR) {
                format = availableFormat;
            }
        }

        if (format.format() == VK_FORMAT_B8G8R8A8_UNORM)
            isBGRAformat = true;
        return format;
    }

    private int getPresentMode(IntBuffer availablePresentModes) {
        if (net.vulkanmod.config.Platform.isAndroid()) {
            return VK_PRESENT_MODE_FIFO_KHR;
        }

        int requestedMode = vsync ? VK_PRESENT_MODE_FIFO_KHR : defUncappedMode;

        // FIFO mode is the only mode that has to be supported
        if (requestedMode == VK_PRESENT_MODE_FIFO_KHR)
            return VK_PRESENT_MODE_FIFO_KHR;

        for (int i = 0; i < availablePresentModes.capacity(); i++) {
            if (availablePresentModes.get(i) == requestedMode) {
                return requestedMode;
            }
        }

        Initializer.LOGGER.warn("Requested mode not supported: " + getDisplayModeString(requestedMode) + ": using FIFO present mode");
        return VK_PRESENT_MODE_FIFO_KHR;
    }

    private String getDisplayModeString(int requestedMode) {
        return switch (requestedMode) {
            case VK_PRESENT_MODE_IMMEDIATE_KHR -> "Immediate";
            case VK_PRESENT_MODE_MAILBOX_KHR -> "Mailbox (FastSync)";
            case VK_PRESENT_MODE_FIFO_RELAXED_KHR -> "FIFO Relaxed (Adaptive VSync)";
            default -> "FIFO (VSync)";
        };
    }

    private static VkExtent2D getExtent(VkSurfaceCapabilitiesKHR capabilities) {

        if (capabilities.currentExtent().width() != UINT32_MAX) {
            return capabilities.currentExtent();
        }

        // Fallback
        IntBuffer width = stackGet().ints(0);
        IntBuffer height = stackGet().ints(0);

        glfwGetFramebufferSize(window, width, height);

        VkExtent2D actualExtent = VkExtent2D.malloc(MemoryStack.stackPush()).set(width.get(0), height.get(0));

        VkExtent2D minExtent = capabilities.minImageExtent();
        VkExtent2D maxExtent = capabilities.maxImageExtent();

        actualExtent.width(MathUtil.clamp(minExtent.width(), maxExtent.width(), actualExtent.width()));
        actualExtent.height(MathUtil.clamp(minExtent.height(), maxExtent.height(), actualExtent.height()));

        return actualExtent;
    }

    private static int checkPresentMode(int... requestedModes) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var a = DeviceManager.querySurfaceProperties(vkDevice.getPhysicalDevice(), stack).presentModes;
            for (int dMode : requestedModes) {
                for (int i = 0; i < a.capacity(); i++) {
                    if (a.get(i) == dMode) {
                        return dMode;
                    }
                }
            }
            return VK_PRESENT_MODE_FIFO_KHR; // If None of the request modes exist/are supported by Driver
        }
    }

    public long getId() {
        return this.swapChainId;
    }

    public List<VulkanImage> getImages() {
        return this.swapChainImages;
    }

    public long getImageId(int i) {
        return this.swapChainImages.get(i).getId();
    }

    public VkExtent2D getExtent() {
        return this.extent2D;
    }

    public VulkanImage getColorAttachment() {
        return this.swapChainImages.get(Renderer.getCurrentImage());
    }

    public long getColorAttachmentView() {
        return this.getColorAttachment().getImageView();
    }

    public boolean hasImages() {
        return this.hasImages;
    }

    public boolean isAcquired() {
        return this.acquired;
    }

    public void setAcquired(boolean acquired) {
        this.acquired = acquired;
    }

    public boolean isVsync() {
        return this.vsync;
    }

    public void setVsync(boolean vsync) {
        this.vsync = vsync;
    }

    public int getImagesNum() {
        return this.swapChainImages.size();
    }

    private static final int FALLBACK_WIDTH = 1280;
    private static final int FALLBACK_HEIGHT = 720;

    /** Android 默认走离屏 + C 层零拷贝；显式属性优先。 */
    private static boolean isOffscreenEnabled() {
        if (net.vulkanmod.vulkan.VkOptions.offscreenRequested()) return true;
        if (net.vulkanmod.vulkan.VkOptions.forceStandardSwapchain()) return false;
        if (net.vulkanmod.vulkan.VkOptions.forceCNativeSwapchain()) return false;
        return net.vulkanmod.config.Platform.isAndroid();
    }

    @Override
    public void configure(GpuSurface.Configuration configuration) throws SurfaceException {
        boolean newVsync = configuration.presentMode() == GpuSurface.PresentMode.FIFO
                || configuration.presentMode() == GpuSurface.PresentMode.FIFO_RELAXED;

        if (this.vsync == newVsync && this.swapChainId != VK_NULL_HANDLE && this.hasImages) {
            Initializer.LOGGER.info("SwapChain.configure: unchanged, reusing swapchain {}x{}", this.width, this.height);
            return;
        }

        Initializer.LOGGER.info("SwapChain.configure: resolving present mode");
        this.vsync = newVsync;
        this.recreate();
        Initializer.LOGGER.info("SwapChain.configure done: {}x{}", this.width, this.height);
    }

    @Override
    public boolean isSuboptimal() {
        return false;
    }

    @Override
    public void acquireNextTexture() throws SurfaceException {
        Renderer.getInstance().beginFrame();
    }

    @Override
    public void blitFromTexture(CommandEncoderBackend encoder, GpuTextureView textureView) {
        Renderer.getInstance().endFrame();
    }

    @Override
    public void present() {
        Renderer.getInstance().presentFrame();
    }

    @Override
    public void close() {
        this.cleanUp();
    }

    @Override
    public Collection<GpuSurface.PresentMode> supportedPresentModes() {
        return List.of(GpuSurface.PresentMode.FIFO, GpuSurface.PresentMode.IMMEDIATE,
                       GpuSurface.PresentMode.MAILBOX, GpuSurface.PresentMode.FIFO_RELAXED);
    }
}
