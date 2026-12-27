package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.GpuTextureView;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

/** VkLibrary-owned swapchain with explicit acquire, blit, and present synchronization. */
final class VkLibraryGpuSurface implements GpuSurfaceBackend {
    private static final int NO_IMAGE = -1;
    private static final int ACQUIRE_SEMAPHORES = 3;

    private final VkLibraryVulkanContext context;
    private final long surface;
    private final Set<GpuSurface.PresentMode> supportedPresentModes;
    private final long[] acquireSemaphores = new long[ACQUIRE_SEMAPHORES];
    private int acquireSemaphoreIndex = ACQUIRE_SEMAPHORES - 1;

    private long swapchain;
    private long[] images = new long[0];
    private int[] imageLayouts = new int[0];
    private long[] presentSemaphores = new long[0];
    private int width;
    private int height;
    private int currentImage = NO_IMAGE;
    private int configuredPresentMode;
    private boolean suboptimal;
    private boolean outOfDate;
    private boolean closed;

    private final boolean shared;
    private GpuTextureView sharedPendingView;
    private boolean rendererFrameSkipped;

    VkLibraryGpuSurface(VkLibraryDevice device, long window) {
        this.shared = device.context().isShared();
        context = device.context();
        surface = context.surface();
        // The shared renderer owns acquire/present synchronization. An offscreen
        // renderer may not even have a VkSurfaceKHR to query.
        if (shared && Renderer.getInstance().getSwapChain().vkmod$isOffscreen) {
            supportedPresentModes = Set.copyOf(Renderer.getInstance().getSwapChain().supportedPresentModes());
        } else {
            supportedPresentModes = Collections.unmodifiableSet(queryPresentModes());
        }
        if (!shared) createAcquireSemaphores();
    }

    private static void check(int result, String operation) {
        if (result < 0) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    private Set<GpuSurface.PresentMode> queryPresentModes() {
        try (MemoryStack stack = stackPush()) {
            IntBuffer count = stack.ints(0);
            check(vkGetPhysicalDeviceSurfacePresentModesKHR(context.physicalDevice(), surface, count, null),
                    "vkGetPhysicalDeviceSurfacePresentModesKHR(count)");
            IntBuffer modes = stack.mallocInt(count.get(0));
            check(vkGetPhysicalDeviceSurfacePresentModesKHR(context.physicalDevice(), surface, count, modes),
                    "vkGetPhysicalDeviceSurfacePresentModesKHR");
            EnumSet<GpuSurface.PresentMode> result = EnumSet.noneOf(GpuSurface.PresentMode.class);
            for (int i = 0; i < modes.capacity(); i++) {
                switch (modes.get(i)) {
                    case VK_PRESENT_MODE_IMMEDIATE_KHR -> result.add(GpuSurface.PresentMode.IMMEDIATE);
                    case VK_PRESENT_MODE_MAILBOX_KHR -> result.add(GpuSurface.PresentMode.MAILBOX);
                    case VK_PRESENT_MODE_FIFO_KHR -> result.add(GpuSurface.PresentMode.FIFO);
                    case VK_PRESENT_MODE_FIFO_RELAXED_KHR -> result.add(GpuSurface.PresentMode.FIFO_RELAXED);
                    default -> { }
                }
            }
            return result;
        }
    }

    private void createAcquireSemaphores() {
        try (MemoryStack stack = stackPush()) {
            VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            LongBuffer out = stack.mallocLong(1);
            for (int i = 0; i < acquireSemaphores.length; i++) {
                check(vkCreateSemaphore(context.device(), info, null, out),
                        "vkCreateSemaphore(acquire)");
                acquireSemaphores[i] = out.get(0);
            }
        }
    }

    @Override
    public void configure(GpuSurface.Configuration configuration) throws SurfaceException {
        ensureOpen();
        if (shared) {
            Renderer.getInstance().getSwapChain().configure(configuration);
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VkSurfaceCapabilitiesKHR capabilities = VkSurfaceCapabilitiesKHR.calloc(stack);
            check(vkGetPhysicalDeviceSurfaceCapabilitiesKHR(context.physicalDevice(), surface, capabilities),
                    "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");
            int requestedWidth;
            int requestedHeight;
            if (capabilities.currentExtent().width() != -1) {
                requestedWidth = capabilities.currentExtent().width();
                requestedHeight = capabilities.currentExtent().height();
            } else {
                requestedWidth = Math.clamp(configuration.width(),
                        capabilities.minImageExtent().width(), capabilities.maxImageExtent().width());
                requestedHeight = Math.clamp(configuration.height(),
                        capabilities.minImageExtent().height(), capabilities.maxImageExtent().height());
            }

            int presentMode = supportedPresentModes.contains(configuration.presentMode())
                    ? com.mojang.blaze3d.vulkan.VulkanConst.toVk(configuration.presentMode()) : VK_PRESENT_MODE_FIFO_KHR;
            if (swapchain != NULL && !suboptimal && !outOfDate && width == requestedWidth
                    && height == requestedHeight && configuredPresentMode == presentMode) return;
            destroySwapchain();

            int[] format = chooseSurfaceFormat(stack);
            int imageCount = Math.max(3, capabilities.minImageCount());
            if (capabilities.maxImageCount() > 0) imageCount = Math.min(imageCount, capabilities.maxImageCount());
            VkSwapchainCreateInfoKHR info = VkSwapchainCreateInfoKHR.calloc(stack).sType$Default()
                    .surface(surface).minImageCount(imageCount).imageFormat(format[0]).imageColorSpace(format[1])
                    .imageExtent(VkExtent2D.calloc(stack).set(requestedWidth, requestedHeight))
                    .imageArrayLayers(1).imageUsage(VK_IMAGE_USAGE_TRANSFER_DST_BIT)
                    .preTransform(capabilities.currentTransform())
                    .compositeAlpha(chooseCompositeAlpha(capabilities.supportedCompositeAlpha()))
                    .presentMode(presentMode).clipped(true).oldSwapchain(NULL);
            if (context.graphicsFamily() == context.presentFamily()) {
                info.imageSharingMode(VK_SHARING_MODE_EXCLUSIVE);
            } else {
                info.imageSharingMode(VK_SHARING_MODE_CONCURRENT)
                        .pQueueFamilyIndices(stack.ints(context.graphicsFamily(), context.presentFamily()));
            }

            LongBuffer out = stack.mallocLong(1);
            check(vkCreateSwapchainKHR(context.device(), info, null, out), "vkCreateSwapchainKHR");
            swapchain = out.get(0);
            IntBuffer count = stack.ints(0);
            check(vkGetSwapchainImagesKHR(context.device(), swapchain, count, null),
                    "vkGetSwapchainImagesKHR(count)");
            LongBuffer handles = stack.mallocLong(count.get(0));
            check(vkGetSwapchainImagesKHR(context.device(), swapchain, count, handles),
                    "vkGetSwapchainImagesKHR");
            images = new long[count.get(0)];
            imageLayouts = new int[images.length];
            presentSemaphores = new long[images.length];
            for (int i = 0; i < images.length; i++) images[i] = handles.get(i);

            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default();
            for (int i = 0; i < presentSemaphores.length; i++) {
                check(vkCreateSemaphore(context.device(), semaphoreInfo, null, out), "vkCreateSemaphore(present)");
                presentSemaphores[i] = out.get(0);
            }
            width = requestedWidth;
            height = requestedHeight;
            configuredPresentMode = presentMode;
            currentImage = NO_IMAGE;
            suboptimal = false;
            outOfDate = false;
        } catch (RuntimeException exception) {
            suboptimal = outOfDate = true;
            throw new SurfaceException(exception);
        }
    }

    private int[] chooseSurfaceFormat(MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        check(vkGetPhysicalDeviceSurfaceFormatsKHR(context.physicalDevice(), surface, count, null),
                "vkGetPhysicalDeviceSurfaceFormatsKHR(count)");
        VkSurfaceFormatKHR.Buffer formats = VkSurfaceFormatKHR.malloc(count.get(0));
        try {
            check(vkGetPhysicalDeviceSurfaceFormatsKHR(context.physicalDevice(), surface, count, formats),
                    "vkGetPhysicalDeviceSurfaceFormatsKHR");
            for (int i = 0; i < formats.capacity(); i++) {
                VkSurfaceFormatKHR candidate = formats.get(i);
                if (candidate.colorSpace() == VK_COLOR_SPACE_SRGB_NONLINEAR_KHR
                        && (candidate.format() == VK_FORMAT_R8G8B8A8_UNORM
                        || candidate.format() == VK_FORMAT_B8G8R8A8_UNORM)) {
                    return new int[]{candidate.format(), candidate.colorSpace()};
                }
            }
            VkSurfaceFormatKHR fallback = formats.get(0);
            return new int[]{fallback.format(), fallback.colorSpace()};
        } finally {
            formats.free();
        }
    }

    private static int chooseCompositeAlpha(int supported) {
        int[] candidates = {VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR, VK_COMPOSITE_ALPHA_PRE_MULTIPLIED_BIT_KHR,
                VK_COMPOSITE_ALPHA_POST_MULTIPLIED_BIT_KHR, VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR};
        for (int candidate : candidates) if ((supported & candidate) != 0) return candidate;
        throw new IllegalStateException("Surface supports no composite alpha mode");
    }

    @Override public boolean isSuboptimal() { return suboptimal; }

    @Override
    public void acquireNextTexture() throws SurfaceException {
        if (shared) {
            ensureOpen();
            VkLibraryRenderPass.nextDiagFrame();
            boolean exclusive = lod.mc.VrHost.enabled() && lod.mc.VrHost.active()
                    && lod.mc.VrOptions.exclusive();
            this.rendererFrameSkipped = exclusive;
            if (!exclusive) {
                Renderer.getInstance().beginSharedFrame();
            }
            return;
        }
        ensureConfigured();
        if (currentImage != NO_IMAGE) throw new IllegalStateException("A swapchain image is already acquired");
        try (MemoryStack stack = stackPush()) {
            IntBuffer index = stack.ints(NO_IMAGE);
            acquireSemaphoreIndex = (acquireSemaphoreIndex + 1) % acquireSemaphores.length;
            int result = vkAcquireNextImageKHR(context.device(), swapchain, 5_000_000_000L,
                    acquireSemaphores[acquireSemaphoreIndex], NULL, index);
            if (result == VK_TIMEOUT || result == VK_NOT_READY) {
                throw new SurfaceException("No swapchain image available before the acquire timeout");
            }
            if (result == VK_ERROR_OUT_OF_DATE_KHR) {
                suboptimal = outOfDate = true;
                throw new SurfaceException("Swapchain became out of date while acquiring an image");
            }
            if (result == VK_SUBOPTIMAL_KHR) suboptimal = true;
            else check(result, "vkAcquireNextImageKHR");
            currentImage = index.get(0);
        } catch (SurfaceException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            throw new SurfaceException(exception);
        }
    }

    @Override
    public void blitFromTexture(CommandEncoderBackend backend, GpuTextureView sourceView) {
        if (shared) {
            this.sharedPendingView = this.rendererFrameSkipped ? null : sourceView;
            return;
        }
        ensureConfigured();
        if (currentImage == NO_IMAGE) throw new IllegalStateException("No swapchain image has been acquired");
        VkLibraryCommandEncoder encoder = (VkLibraryCommandEncoder)backend;
        encoder.waitFor(acquireSemaphores[acquireSemaphoreIndex]);
        VkLibraryGpuTexture source = (VkLibraryGpuTexture)sourceView.texture();
        encoder.transition(source, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
        long destination = images[currentImage];
        try (MemoryStack stack = stackPush()) {
            VkImageMemoryBarrier.Buffer toTransfer = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .oldLayout(imageLayouts[currentImage]).newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(destination).srcAccessMask(0).dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT);
            toTransfer.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(encoder.commandBuffer(), VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, toTransfer);

            VkImageBlit.Buffer blit = VkImageBlit.calloc(1, stack);
            int blitWidth = Math.min(width, sourceView.getWidth(0));
            int blitHeight = Math.min(height, sourceView.getHeight(0));
            blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(sourceView.baseMipLevel())
                    .baseArrayLayer(0).layerCount(1);
            blit.srcOffsets(0).set(0, 0, 0);
            blit.srcOffsets(1).set(blitWidth, blitHeight, 1);
            blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).baseArrayLayer(0).layerCount(1);
            blit.dstOffsets(0).set(0, blitHeight, 0);
            blit.dstOffsets(1).set(blitWidth, 0, 1);
            vkCmdBlitImage(encoder.commandBuffer(), source.handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    destination, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, blit, VK_FILTER_NEAREST);

            VkImageMemoryBarrier.Buffer toPresent = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                    .oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL).newLayout(VK_IMAGE_LAYOUT_PRESENT_SRC_KHR)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .image(destination).srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(0);
            toPresent.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1)
                    .baseArrayLayer(0).layerCount(1);
            vkCmdPipelineBarrier(encoder.commandBuffer(), VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, null, null, toPresent);
        }
        imageLayouts[currentImage] = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
        encoder.signal(presentSemaphores[currentImage]);
    }

    @Override
    public void present() {
        if (shared) {
            if (this.rendererFrameSkipped) {
                this.rendererFrameSkipped = false;
                this.sharedPendingView = null;
                return;
            }
            Renderer renderer = Renderer.getInstance();
            GpuTextureView view = sharedPendingView;
            sharedPendingView = null;
            // The official MainTarget gets a flipped copy. External views that alias
            // the swapchain instead defer that conversion to the final window blit.
            boolean flipWindowY = false;
            if (view != null) {
                SwapChain chain = renderer.getSwapChain();
                VkLibraryGpuTexture source = (VkLibraryGpuTexture) view.texture();
                if (source.handle() == chain.getColorAttachment().getId()) {
                    flipWindowY = true;
                } else if (Renderer.isRecording()) {
                    blitToSwapchain(renderer, view);
                }
            }
            renderer.endFrame();
            renderer.presentFrame(flipWindowY);
            VkLibraryFrameStats.framePresented();
            return;
        }
        ensureConfigured();
        if (currentImage == NO_IMAGE) throw new IllegalStateException("No swapchain image has been acquired");
        int image = currentImage;
        currentImage = NO_IMAGE;
        try (MemoryStack stack = stackPush()) {
            VkPresentInfoKHR info = VkPresentInfoKHR.calloc(stack).sType$Default()
                    .pWaitSemaphores(stack.longs(presentSemaphores[image]))
                    .swapchainCount(1)
                    .pSwapchains(stack.longs(swapchain)).pImageIndices(stack.ints(image));
            int result = vkQueuePresentKHR(context.presentQueue(), info);
            if (result == VK_ERROR_OUT_OF_DATE_KHR) { suboptimal = outOfDate = true; return; }
            if (result == VK_SUBOPTIMAL_KHR) suboptimal = true;
            else check(result, "vkQueuePresentKHR");
            VkLibraryFrameStats.framePresented();
        }
    }

    @Override public Collection<GpuSurface.PresentMode> supportedPresentModes() { return supportedPresentModes; }

    private void ensureOpen() { if (closed) throw new IllegalStateException("Surface is closed"); }

    private void ensureConfigured() {
        ensureOpen();
        if (swapchain == NULL || outOfDate) throw new IllegalStateException("Swapchain is not configured or is out of date");
    }

    private void destroySwapchain() {
        if (swapchain == NULL) return;
        vkDeviceWaitIdle(context.device());
        for (long semaphore : presentSemaphores)
            if (semaphore != NULL) vkDestroySemaphore(context.device(), semaphore, null);
        vkDestroySwapchainKHR(context.device(), swapchain, null);
        swapchain = NULL;
        images = new long[0];
        imageLayouts = new int[0];
        presentSemaphores = new long[0];
        currentImage = NO_IMAGE;
    }

    @Override
    public void close() {
        if (closed) return;
        if (shared) {
            sharedPendingView = null;
            closed = true;
            return;
        }
        destroySwapchain();
        for (int i = 0; i < acquireSemaphores.length; i++) {
            if (acquireSemaphores[i] != NULL) {
                vkDestroySemaphore(context.device(), acquireSemaphores[i], null);
                acquireSemaphores[i] = NULL;
            }
        }
        closed = true;
    }

    /** Record before the frame's final layout transition and signal, on the same graphics queue. */
    private void blitToSwapchain(Renderer renderer, GpuTextureView view) {
        SwapChain swapChain = renderer.getSwapChain();
        VulkanImage destination = swapChain.getColorAttachment();
        VkLibraryGpuTexture source = (VkLibraryGpuTexture) view.texture();

        int mip = view.baseMipLevel();
        int width = Math.min(destination.width, view.getWidth(0));
        int height = Math.min(destination.height, view.getHeight(0));
        renderer.endRenderPass();
        VkCommandBuffer command = Renderer.getCommandBuffer();
        try (MemoryStack stack = stackPush()) {
            int layout = source.layout();
            if (layout == VK_IMAGE_LAYOUT_UNDEFINED) {
                throw new IllegalStateException("Cannot present an uninitialized source texture");
            }
            if (layout != VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL) {
                transitionSource(stack, command, source.handle(), mip, layout, true);
            }
            destination.transitionImageLayout(stack, command, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
            VkImageBlit.Buffer region = VkImageBlit.calloc(1, stack);
            region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(mip).layerCount(1);
            region.srcOffsets(1).set(width, height, 1);
            region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.dstOffsets(0).set(0, height, 0);
            region.dstOffsets(1).set(width, 0, 1);
            vkCmdBlitImage(command, source.handle(), VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                    destination.getId(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region, VK_FILTER_NEAREST);
            if (layout != VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL) {
                transitionSource(stack, command, source.handle(), mip, layout, false);
            }
        }
    }

    private static void transitionSource(MemoryStack stack, VkCommandBuffer command, long image,
                                         int mip, int originalLayout, boolean beforeCopy) {
        VkImageMemoryBarrier.Buffer barrier = VkImageMemoryBarrier.calloc(1, stack).sType$Default()
                .oldLayout(beforeCopy ? originalLayout : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .newLayout(beforeCopy ? VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL : originalLayout)
                .srcAccessMask(beforeCopy ? VK_ACCESS_MEMORY_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT)
                .dstAccessMask(beforeCopy ? VK_ACCESS_TRANSFER_READ_BIT : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .image(image);
        barrier.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(mip)
                .levelCount(1).baseArrayLayer(0).layerCount(1);
        vkCmdPipelineBarrier(command,
                beforeCopy ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT,
                beforeCopy ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                0, null, null, barrier);
    }
}
