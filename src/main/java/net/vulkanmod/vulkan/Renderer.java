package net.vulkanmod.vulkan;

import com.mojang.blaze3d.opengl.GlStateManager;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import net.vulkanmod.Initializer;
import net.vulkanmod.gl.VkGlFramebuffer;
import net.vulkanmod.render.shader.PipelineManager;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.UploadManager;
import net.vulkanmod.render.profiling.Profiler;
import net.vulkanmod.render.texture.ImageUploadHelper;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.Framebuffer;
import net.vulkanmod.vulkan.framebuffer.RenderPass;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.pass.DefaultMainPass;
import net.vulkanmod.vulkan.pass.MainPass;
import net.vulkanmod.vulkan.present.AndroidPresenter;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import net.vulkanmod.vulkan.shader.Pipeline;
import net.vulkanmod.vulkan.shader.PipelineState;
import net.vulkanmod.vulkan.shader.Uniforms;
import net.vulkanmod.vulkan.shader.layout.PushConstants;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.util.VUtil;
import net.vulkanmod.vulkan.util.VkResult;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static net.vulkanmod.vulkan.Vulkan.*;
import static org.lwjgl.opengl.GL11.GL_COLOR_BUFFER_BIT;
import static org.lwjgl.opengl.GL11.GL_DEPTH_BUFFER_BIT;
import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.KHRSurface.VK_ERROR_SURFACE_LOST_KHR;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;

public class Renderer {
    private static boolean eglConflictLogged = false;

    private static Renderer INSTANCE;

    private static VkDevice device;

    private static boolean swapChainUpdate = false;
    private static boolean surfaceLost = false;
    private static boolean mainPassPending = false;

    public static void initRenderer() {
        INSTANCE = new Renderer();
        INSTANCE.init();
    }

    public static void ensureMainPass() {
        if (INSTANCE != null && mainPassPending
                && net.vulkanmod.render.engine.VkGpuDevice.getInstance() != null) {
            INSTANCE.mainPass = DefaultMainPass.create();
            mainPassPending = false;
            Initializer.LOGGER.info("Renderer: DefaultMainPass created after VkGpuDevice ready");
        }
    }

    public static Renderer getInstance() {
        return INSTANCE;
    }

    public static void reset() {
        INSTANCE = null;
    }

    public static Drawer getDrawer() {
        return INSTANCE.drawer;
    }

    public static int getCurrentFrame() {
        return currentFrame;
    }

    public static int getCurrentImage() {
        return imageIndex;
    }

    private final Set<Pipeline> usedPipelines = new ObjectOpenHashSet<>();
    private Pipeline boundPipeline;
    private long boundPipelineHandle;

    private Drawer drawer;

    private SwapChain swapChain;

    private int framesNum;
    private List<VkCommandBuffer> mainCommandBuffers;
    private ArrayList<Long> imageAvailableSemaphores;
    private ArrayList<Long> renderFinishedSemaphores;
    private ArrayList<Long> inFlightFences;
    private List<CommandPool.CommandBuffer> transferCbs;

    private Framebuffer boundFramebuffer;
    private RenderPass boundRenderPass;

    private static int currentFrame = 0;
    private static int imageIndex = 0;
    private VkCommandBuffer currentCmdBuffer;
    private boolean recordingCmds = false;
    private long pendingAcquireSemaphore;
    private boolean sharedFrame;
    private int vkmod$pendingImage = -1;
    private boolean vkmod$hasPendingPresent = false;
    int recursion = 0;

    MainPass mainPass;

    private final List<Runnable> onResizeCallbacks = new ObjectArrayList<>();

    public Renderer() {
        device = Vulkan.getVkDevice();
        framesNum = Initializer.CONFIG.frameQueueSize;
    }

    public static void setLineWidth(float width) {
        if (INSTANCE.boundFramebuffer == null) {
            return;
        }
        vkCmdSetLineWidth(INSTANCE.currentCmdBuffer, width);
    }

    private void init() {
        MemoryManager.createInstance(Renderer.getFramesNum());
        Vulkan.createStagingBuffers();

        swapChain = new SwapChain();
        if (net.vulkanmod.render.engine.VkGpuDevice.getInstance() != null) {
            mainPass = DefaultMainPass.create();
        } else {
            mainPassPending = true;
            Initializer.LOGGER.warn("Renderer.init: VkGpuDevice not ready, deferring DefaultMainPass");
        }

        drawer = new Drawer();
        drawer.createResources(framesNum);

        Uniforms.setupDefaultUniforms();
        PipelineManager.init();
        UploadManager.createInstance();

        allocateCommandBuffers();
        createSyncObjects();
    }

    private void allocateCommandBuffers() {
        if (mainCommandBuffers != null) {
            mainCommandBuffers.forEach(commandBuffer -> vkFreeCommandBuffers(device, Vulkan.getCommandPool(), commandBuffer));
        }

        mainCommandBuffers = new ArrayList<>(framesNum);

        try (MemoryStack stack = stackPush()) {
            VkCommandBufferAllocateInfo allocInfo = VkCommandBufferAllocateInfo.calloc(stack);
            allocInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO);
            allocInfo.commandPool(getCommandPool());
            allocInfo.level(VK_COMMAND_BUFFER_LEVEL_PRIMARY);
            allocInfo.commandBufferCount(framesNum);

            PointerBuffer pCommandBuffers = stack.mallocPointer(framesNum);

            int vkResult = vkAllocateCommandBuffers(device, allocInfo, pCommandBuffers);
            if (vkResult != VK_SUCCESS) {
                throw new RuntimeException("Failed to allocate command buffers: %s".formatted(VkResult.decode(vkResult)));
            }

            for (int i = 0; i < framesNum; i++) {
                mainCommandBuffers.add(new VkCommandBuffer(pCommandBuffers.get(i), device));
            }
        }

        if (transferCbs != null) {
            transferCbs.forEach(commandBuffer -> {
                vkResetCommandBuffer(commandBuffer.handle, 0);
                commandBuffer.reset();
            });
        }

        transferCbs = new ArrayList<>(framesNum);

        for (int i = 0; i < framesNum; i++) {
            transferCbs.add(DeviceManager.getTransferQueue().getCommandPool().getCommandBuffer());
        }
    }

    private void createSyncObjects() {
        // WSI presentation waits on one semaphore per image. Local rotation uses only frame fences.
        int swapChainImages = swapChain.vkmod$isOffscreen ? 0 : swapChain.getImagesNum();
        renderFinishedSemaphores = new ArrayList<>(swapChainImages);

        imageAvailableSemaphores = new ArrayList<>(framesNum);
        inFlightFences = new ArrayList<>(framesNum);

        try (MemoryStack stack = stackPush()) {
            VkSemaphoreCreateInfo semaphoreInfo = VkSemaphoreCreateInfo.calloc(stack);
            semaphoreInfo.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);

            VkFenceCreateInfo fenceInfo = VkFenceCreateInfo.calloc(stack);
            fenceInfo.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
            fenceInfo.flags(VK_FENCE_CREATE_SIGNALED_BIT);

            LongBuffer pImageAvailableSemaphore = stack.mallocLong(1);
            LongBuffer pRenderFinishedSemaphore = stack.mallocLong(1);
            LongBuffer pFence = stack.mallocLong(1);

            for (int i = 0; i < framesNum; i++) {
                if (!swapChain.vkmod$isOffscreen) {
                    Vulkan.checkResult(vkCreateSemaphore(device, semaphoreInfo, null, pImageAvailableSemaphore),
                            "Creating acquire semaphore");
                    imageAvailableSemaphores.add(pImageAvailableSemaphore.get(0));
                }
                Vulkan.checkResult(vkCreateFence(device, fenceInfo, null, pFence), "Creating frame fence");
                inFlightFences.add(pFence.get(0));
            }

            for (int i = 0; i < swapChainImages; ++i) {
                Vulkan.checkResult(vkCreateSemaphore(device, semaphoreInfo, null, pRenderFinishedSemaphore),
                        "Creating present semaphore");
                renderFinishedSemaphores.add(pRenderFinishedSemaphore.get(0));
            }
        }
    }

    public void preInitFrame() {
        Profiler p = Profiler.getMainProfiler();
        p.pop();
        p.round();
        p.push("Frame_ops");

        drawer.resetBuffers(currentFrame);

        if (WorldRenderer.getInstance() != null) WorldRenderer.getInstance().uploadSections();
        UploadManager.INSTANCE.submitUploads();
    }

    private static int vkmod$frameCounter = 0;
    public static long vkmod$drawCalls = 0;
    public static long vkmod$realDraws = 0;
    private boolean vkmod$windowVulkanSet;
    private static boolean vkmod$vrSkipLogged;
    public static long vkmod$renderPasses = 0;
    public static int vkmod$vpW = 0;
    public static int vkmod$vpH = 0;
    private static final int vkmod$dumpFrameTarget = VkOptions.dumpFrame();

    public void beginFrame() {
        beginFrame(false);
    }

    /** Blaze3D records the shared attachments itself, before the final renderer submission. */
    public void beginSharedFrame() {
        beginFrame(true);
    }

    private void beginFrame(boolean shared) {
        this.recursion++;
        if (swapChain != null && swapChain.vkmod$isOffscreen && !vkmod$windowVulkanSet
                && net.vulkanmod.config.Platform.isAndroid() && net.vulkanmod.vulkan.jni.VkNativeBridge.isLoaded()) {
            try {
                net.vulkanmod.vulkan.jni.VkNativeBridge.setWindowVulkan(
                        net.vulkanmod.vulkan.Vulkan.getInstanceAddress(),
                        net.vulkanmod.vulkan.Vulkan.getVkDevice().address());
                vkmod$windowVulkanSet = true;
            } catch (Throwable t) {
                Initializer.LOGGER.warn("[vkpresent] setWindowVulkan failed: {}", t.toString());
            }
        }
        int vkmod$f = vkmod$frameCounter++;
        if (this.recursion == 1 && (vkmod$f < 5 || (vkmod$f % 60) == 0) && VkOptions.probes()) {
            Initializer.LOGGER.info("Renderer.beginFrame #{} acquired={} images={}",
                                    vkmod$frameCounter, swapChain.isAcquired(), swapChain.getImagesNum());
        }

        if (swapChainUpdate && recursion <= 1) {
            if (surfaceLost) {
                Initializer.LOGGER.warn("Swapchain surface lost, recreating Vulkan surface");
                vkDeviceWaitIdle(device);
                swapChain.markSurfaceRecreated();
                Vulkan.recreateSurface();
                surfaceLost = false;
            }

            recreateSwapChain();
            swapChainUpdate = false;
        }

        // In case this is a recursive call end prev frame
        if (this.recursion > 1) {
            this.endFrame();
        }

        Profiler p = Profiler.getMainProfiler();
        p.pop();
        p.push("Frame_fence");

        Vulkan.checkResult(vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX),
                "Waiting for frame fence");

        p.pop();
        p.push("Begin_rendering");

        submitUploads();

        MemoryManager.getInstance().initFrame(currentFrame);
        drawer.setCurrentFrame(currentFrame);
        Vulkan.getStagingBuffers().beginFrame(currentFrame);

        this.preInitFrame();

        resetDescriptors();

        try (MemoryStack stack = stackPush()) {
            if (!swapChain.hasImages()) {
                this.recreateSwapChain();
                swapChainUpdate = false;

                if (!swapChain.hasImages()) {
                    throw new IllegalStateException("Swapchain has no images after recreation");
                }
            }

            IntBuffer pImageIndex = stack.ints(-1);

            int vkResult;
            int retries = 0;

            while (true) {
                if (swapChain.vkmod$isOffscreen) {
                    imageIndex = (imageIndex + 1) % swapChain.getImagesNum();
                    break;
                }
                long semaphore = imageAvailableSemaphores.get(currentFrame);
                if (net.vulkanmod.config.Platform.isAndroid() && swapChain.getId() == 0L) {
                    int cIndex = net.vulkanmod.vulkan.jni.VkNativeBridge.acquireNextImage(semaphore);
                    if (cIndex >= 0 && cIndex < swapChain.getImagesNum()) {
                        imageIndex = cIndex;
                        break;
                    }
                    if (cIndex >= 0) {
                        Initializer.LOGGER.warn("C acquire returned out-of-range index {} (images={})",
                                                cIndex, swapChain.getImagesNum());
                    }
                    vkResult = VK_TIMEOUT;
                } else {
                    // A zero timeout returns VK_NOT_READY under normal presentation backpressure.
                    vkResult = vkAcquireNextImageKHR(device, swapChain.getId(), 5_000_000_000L,
                                                     semaphore, VK_NULL_HANDLE, pImageIndex);
                }

                if (vkResult == VK_SUCCESS || vkResult == VK_SUBOPTIMAL_KHR) {
                    if (vkResult == VK_SUBOPTIMAL_KHR) {
                        swapChainUpdate = true;
                    }
                    imageIndex = pImageIndex.get(0);
                    break;
                }

                if (vkResult == VK_ERROR_SURFACE_LOST_KHR) {
                    surfaceLost = true;
                } else if (vkResult != VK_ERROR_OUT_OF_DATE_KHR && vkResult != VK_TIMEOUT) {
                    throw new RuntimeException("Cannot acquire next swap chain image: %s".formatted(VkResult.decode(vkResult)));
                }

                if (retries++ >= 2) {
                    throw new RuntimeException("Cannot acquire next swap chain image after swapchain recreation: %s".formatted(VkResult.decode(vkResult)));
                }

                Initializer.LOGGER.warn("vkAcquireNextImageKHR returned {}, recreating swapchain", VkResult.decode(vkResult));

                if (!eglConflictLogged && VkOptions.probes() && net.vulkanmod.vulkan.jni.VkNativeBridge.isLoaded()) {
                    eglConflictLogged = true;
                    Initializer.LOGGER.info("EGL conflict check:\n{}",
                                            net.vulkanmod.vulkan.jni.VkNativeBridge.probeEglConflict());
                }

                if (surfaceLost) {
                    vkDeviceWaitIdle(device);
                    swapChain.markSurfaceRecreated();
                    Vulkan.recreateSurface();
                    surfaceLost = false;
                }

                this.recreateSwapChain();
                swapChainUpdate = false;

                if (!swapChain.hasImages()) {
                    throw new IllegalStateException("Swapchain has no images after recreation");
                }
            }

            if (imageIndex < 0 || imageIndex >= swapChain.getImagesNum()) {
                throw new IllegalStateException("Invalid swapchain image index " + imageIndex
                        + " (images=" + swapChain.getImagesNum() + ")");
            }
            swapChain.setAcquired(true);
            // Offscreen images are rotated locally; no acquire operation signals a semaphore.
            pendingAcquireSemaphore = swapChain.vkmod$isOffscreen ? VK_NULL_HANDLE : imageAvailableSemaphores.get(currentFrame);
            currentCmdBuffer = mainCommandBuffers.get(currentFrame);
            Vulkan.checkResult(vkResetCommandBuffer(currentCmdBuffer, 0), "Resetting frame command buffer");
            sharedFrame = shared;
            this.beginMainRenderPass(stack);
        }

        p.pop();
    }

    /** The first graphics submission using this image consumes its acquire signal exactly once. */
    public long takeAcquireSemaphore() {
        long semaphore = pendingAcquireSemaphore;
        pendingAcquireSemaphore = VK_NULL_HANDLE;
        return semaphore;
    }

    private void beginMainRenderPass(MemoryStack stack) {
        VkCommandBufferBeginInfo beginInfo = VkCommandBufferBeginInfo.calloc(stack);
        beginInfo.sType(VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO);
        beginInfo.flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT);

        VkCommandBuffer commandBuffer = currentCmdBuffer;

        int vkResult = vkBeginCommandBuffer(commandBuffer, beginInfo);
        if (vkResult != VK_SUCCESS) {
            throw new RuntimeException("Failed to begin recording command buffer: %s".formatted(VkResult.decode(vkResult)));
        }

        recordingCmds = true;
        // An empty DONT_CARE pass would discard the image already drawn by VkLibrary.
        if (!sharedFrame) {
            mainPass.begin(commandBuffer, stack);
            resetDynamicState(commandBuffer);
        }
    }

    public void endFrame() {
        if (!recordingCmds)
            return;

        if (this.recursion == 0) {
            return;
        }
        this.recursion--;

        Profiler p = Profiler.getMainProfiler();
        p.push("End_rendering");

        mainPass.end(currentCmdBuffer);

        submitUploads();
        waitFences();

        submitFrame();
        recordingCmds = false;
        this.boundRenderPass = null;
        this.boundFramebuffer = null;

        p.pop();
        p.push("Post_rendering");
    }

    private VkSubmitInfo frameSubmitInfo(MemoryStack stack) {
        VkSubmitInfo submit = VkSubmitInfo.calloc(stack).sType$Default().pCommandBuffers(stack.pointers(currentCmdBuffer));
        int uploads = Synchronization.INSTANCE.getWaitSemaphoreCount();
        long acquire = takeAcquireSemaphore();
        int count = uploads + (acquire != VK_NULL_HANDLE ? 1 : 0);
        if (count == 0) return submit;

        LongBuffer waits = stack.mallocLong(count);
        IntBuffer stages = stack.mallocInt(count);
        Synchronization.INSTANCE.getWaitSemaphores(waits);
        for (int i = 0; i < uploads; i++) stages.put(i, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT);
        if (acquire != VK_NULL_HANDLE) {
            waits.put(uploads, acquire);
            stages.put(uploads, VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT);
        }
        return submit.pWaitSemaphores(waits.position(0)).waitSemaphoreCount(count).pWaitDstStageMask(stages);
    }

    private void submitWithFrameFence(VkSubmitInfo submit) {
        long fence = inFlightFences.get(currentFrame);
        Vulkan.checkResult(vkResetFences(device, fence), "Resetting frame fence");
        Vulkan.checkResult(vkQueueSubmit(DeviceManager.getGraphicsQueue().vkQueue(), submit, fence), "Submitting frame");
    }

    private void submitFrame() {
        try (MemoryStack stack = stackPush()) {
            VkSubmitInfo submitInfo = frameSubmitInfo(stack);
            if (swapChain.isAcquired() && !swapChain.vkmod$isOffscreen) {
                submitInfo.pSignalSemaphores(stack.longs(renderFinishedSemaphores.get(imageIndex)));
            }

            submitWithFrameFence(submitInfo);

            // Semaphore waited command buffers will be reset right after waiting this command buffer's fence
            Synchronization.INSTANCE.scheduleCbReset();

            if (swapChain.isAcquired()) {
                this.vkmod$pendingImage = imageIndex;
                this.vkmod$hasPendingPresent = true;
            }
        }
    }

    /**
     * 由 surface.present() 调用：把已提交的帧呈现到窗口（Metallum 式接口：呈现由 surface 掌握）。
     */
    public void presentFrame() {
        presentFrame(false);
    }

    public void presentFrame(boolean flipWindowY) {
        if (!this.vkmod$hasPendingPresent) {
            return;
        }
        if (lod.mc.VrHost.enabled()) {
            if (!vkmod$vrSkipLogged) {
                vkmod$vrSkipLogged = true;
                Initializer.LOGGER.info("[vr] Java present skipped (Rust owns the window)");
            }
            this.vkmod$hasPendingPresent = false;
            vkmod$completePresent();
            return;
        }
        this.vkmod$hasPendingPresent = false;
        int imageIndex = this.vkmod$pendingImage;

        try (MemoryStack stack = stackPush()) {
            int vkResult = VK_SUCCESS;
            if (swapChain.isAcquired()) {
                vkmod$dumpIfNeeded(imageIndex);

                if (swapChain.vkmod$isOffscreen) {
                    if (VkOptions.cpuPresent()) {
                        vkResult = AndroidPresenter.cpuPresent(swapChain, imageIndex, flipWindowY) ? VK_SUCCESS : VK_ERROR_UNKNOWN;
                    } else if (net.vulkanmod.config.Platform.isAndroid()) {
                        AndroidPresenter.blitPresent(swapChain, imageIndex, flipWindowY);
                    }
                } else if (net.vulkanmod.config.Platform.isAndroid() && swapChain.getId() == 0L) {
                    AndroidPresenter.blitPresent(swapChain, imageIndex, flipWindowY);
                    vkResult = net.vulkanmod.vulkan.jni.VkNativeBridge.presentImage(
                            imageIndex, renderFinishedSemaphores.get(imageIndex));
                } else {
                    VkPresentInfoKHR presentInfo = VkPresentInfoKHR.calloc(stack).sType$Default()
                            .pWaitSemaphores(stack.longs(renderFinishedSemaphores.get(imageIndex)))
                            .swapchainCount(1).pSwapchains(stack.longs(swapChain.getId()))
                            .pImageIndices(stack.ints(imageIndex));
                    vkResult = vkQueuePresentKHR(DeviceManager.getPresentQueue().vkQueue(), presentInfo);
                }

                if (vkResult != VK_SUCCESS) {
                    Initializer.LOGGER.warn("vkQueuePresentKHR returned {}", VkResult.decode(vkResult));
                } else if ((vkmod$frameCounter % 60) == 0) {
                    if (VkOptions.probes()) {
                        Initializer.LOGGER.info("presented image {} draws={} real={} passes={} vp={}x{}",
                                imageIndex, vkmod$drawCalls, vkmod$realDraws, vkmod$renderPasses, vkmod$vpW, vkmod$vpH);
                    }
                    vkmod$drawCalls = 0;
                    vkmod$realDraws = 0;
                    vkmod$renderPasses = 0;
                }

                if (vkResult == VK_ERROR_SURFACE_LOST_KHR) {
                    surfaceLost = true;
                    swapChainUpdate = true;
                } else if (vkResult == VK_ERROR_OUT_OF_DATE_KHR || vkResult == VK_SUBOPTIMAL_KHR) {
                    swapChainUpdate = true;
                } else if (vkResult != VK_SUCCESS) {
                    throw new RuntimeException("Failed to present rendered frame: %s".formatted(VkResult.decode(vkResult)));
                }
            }
        }

        vkmod$completePresent();
    }

    public boolean vkmod$hasPendingPresent() {
        return this.vkmod$hasPendingPresent;
    }

    public int vkmod$pendingImage() {
        return this.vkmod$pendingImage;
    }

    public void vkmod$dumpIfNeeded(int imageIndex) {
        if (vkmod$dumpFrameTarget > 0 && vkmod$frameCounter == vkmod$dumpFrameTarget) {
            net.vulkanmod.vulkan.debug.DebugDump.dumpFrame(swapChain, device, imageIndex, vkmod$drawCalls, vkmod$realDraws);
        }
    }

    public void vkmod$completePresent() {
        this.vkmod$hasPendingPresent = false;
        Vulkan.getStagingBuffers().endFrame(currentFrame);
        currentFrame = (currentFrame + 1) % framesNum;
        swapChain.setAcquired(false);
    }

    /**
     * Called in case draw results are needed before the end of the frame
     */
    public void flushCmds() {
        if (!this.recordingCmds)
            return;

        try (MemoryStack stack = stackPush()) {
            this.endRenderPass(currentCmdBuffer);
            Vulkan.checkResult(vkEndCommandBuffer(currentCmdBuffer), "Ending partial frame");
            submitUploads();
            waitFences();
            submitWithFrameFence(frameSubmitInfo(stack));
            Vulkan.checkResult(vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX),
                    "Waiting for partial frame");
            Synchronization.INSTANCE.scheduleCbReset();
            this.beginMainRenderPass(stack);
        }
    }

    private int vkmod$uploadLogCount;

    public void submitUploads() {
        var transferCb = transferCbs.get(currentFrame);
        boolean vkmod$logUpload = vkmod$uploadLogCount++ < 10 && VkOptions.probes();
        if (vkmod$logUpload) {
            Initializer.LOGGER.info("[vkdiag] submitUploads recording={} frame={}", transferCb.isRecording(), currentFrame);
        }

        if (transferCb.isRecording()) {
            final var transferQueue = DeviceManager.getTransferQueue();
            try (MemoryStack stack = MemoryStack.stackPush()) {
                transferCb.submitCommands(stack, transferQueue.vkQueue(), true);
            }

            Synchronization.INSTANCE.addCommandBuffer(transferCb, true);

            transferCbs.set(currentFrame, transferQueue.getCommandPool().getCommandBuffer());
        }

        ImageUploadHelper.INSTANCE.submitCommands();
    }

    public void endRenderPass() {
        endRenderPass(currentCmdBuffer);
    }

    public void endRenderPass(VkCommandBuffer commandBuffer) {
        if (!recordingCmds || this.boundFramebuffer == null)
            return;

        this.boundRenderPass.endRenderPass(commandBuffer);

        this.boundRenderPass = null;
        this.boundFramebuffer = null;

        VkGlFramebuffer.resetBoundFramebuffer();
    }

    public boolean beginRenderPass(RenderPass renderPass, Framebuffer framebuffer) {
        if (!recordingCmds) {
            this.beginFrame();

            recordingCmds = true;
        }

        if (this.boundFramebuffer != framebuffer) {
            this.endRenderPass(currentCmdBuffer);

            try (MemoryStack stack = stackPush()) {
                framebuffer.beginRenderPass(currentCmdBuffer, renderPass, stack);
            }

            this.boundFramebuffer = framebuffer;
            this.boundRenderPass = renderPass;

            Renderer.setViewportState(0, 0, framebuffer.getWidth(), framebuffer.getHeight());
            Renderer.setScissor(0, 0, framebuffer.getWidth(), framebuffer.getHeight());
        }

        return true;
    }

    public void addUsedPipeline(Pipeline pipeline) {
        usedPipelines.add(pipeline);
    }

    public void removeUsedPipeline(Pipeline pipeline) {
        usedPipelines.remove(pipeline);
    }

    private void waitFences() {
        // Make sure there are no uploads/transitions scheduled
        Synchronization.INSTANCE.waitFences();
        Vulkan.getStagingBuffer().reset();
    }

    private void resetDescriptors() {
        for (Pipeline pipeline : usedPipelines) {
            pipeline.resetDescriptorPool(currentFrame);
        }

        usedPipelines.clear();
        boundPipeline = null;
        boundPipelineHandle = 0;
    }

    void waitForSwapChain() {
        long acquire = takeAcquireSemaphore();
        if (acquire == VK_NULL_HANDLE) return;
        try (MemoryStack stack = stackPush()) {
            VkSubmitInfo info = VkSubmitInfo.calloc(stack).sType$Default()
                    .waitSemaphoreCount(1).pWaitSemaphores(stack.longs(acquire))
                    .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));
            submitWithFrameFence(info);
            Vulkan.checkResult(vkWaitForFences(device, inFlightFences.get(currentFrame), true, VUtil.UINT64_MAX),
                    "Waiting for acquired image");
        }
    }

    @SuppressWarnings("UnreachableCode")
    private void recreateSwapChain() {
        Initializer.LOGGER.info("Recreating swapchain");
        submitUploads();
        waitFences();
        Vulkan.waitIdle();

        mainCommandBuffers.forEach(commandBuffer -> vkResetCommandBuffer(commandBuffer, 0));
        recordingCmds = false;

        swapChain.recreate();

        //Semaphores need to be recreated in order to make them unsignaled
        destroySyncObjects();

        int newFramesNum = Initializer.CONFIG.frameQueueSize;

        if (framesNum != newFramesNum) {
            UploadManager.INSTANCE.submitUploads();

            framesNum = newFramesNum;
            MemoryManager.getInstance().freeAllBuffers();
            MemoryManager.createInstance(newFramesNum);
            createStagingBuffers();
            allocateCommandBuffers();

            Pipeline.recreateDescriptorSets(framesNum);

            drawer.createResources(framesNum);
        }

        createSyncObjects();
        this.mainPass.onResize();

        this.onResizeCallbacks.forEach(Runnable::run);

        currentFrame = 0;
    }

    public void cleanUpResources() {
        if (WorldRenderer.getInstance() != null) WorldRenderer.getInstance().cleanUp();
        destroySyncObjects();

        drawer.cleanUpResources();
        mainPass.cleanUp();
        AndroidPresenter.cleanUp();
        if (vkmod$windowVulkanSet) {
            net.vulkanmod.vulkan.jni.VkNativeBridge.setWindowVulkan(0L, 0L);
            vkmod$windowVulkanSet = false;
        }
        swapChain.cleanUp();

        PipelineManager.destroyPipelines();
        VTextureSelector.getWhiteTexture().free();
    }

    private void destroySyncObjects() {
        for (long fence : inFlightFences) vkDestroyFence(device, fence, null);
        for (long semaphore : imageAvailableSemaphores) vkDestroySemaphore(device, semaphore, null);

        for (long semaphore : renderFinishedSemaphores) {
            vkDestroySemaphore(device, semaphore, null);
        }
    }

    public void addOnResizeCallback(Runnable runnable) {
        this.onResizeCallbacks.add(runnable);
    }

    public void bindGraphicsPipeline(GraphicsPipeline pipeline) {
        VkCommandBuffer commandBuffer = currentCmdBuffer;

        int vkmod$fmtKey = (net.vulkanmod.render.engine.VkRenderPass.vkmod$curColorFmt & 0xFFFF)
                | ((net.vulkanmod.render.engine.VkRenderPass.vkmod$curDepthFmt & 0xFFFF) << 16);
        PipelineState currentState = PipelineState.getCurrentPipelineState(boundRenderPass, vkmod$fmtKey);
        final long handle = pipeline.getHandle(currentState);

        if (boundPipelineHandle == handle) {
            return;
        }

        vkCmdBindPipeline(commandBuffer, VK_PIPELINE_BIND_POINT_GRAPHICS, handle);
        boundPipelineHandle = handle;
        boundPipeline = pipeline;
        addUsedPipeline(pipeline);
    }

    public void uploadAndBindUBOs(Pipeline pipeline) {
        VkCommandBuffer commandBuffer = currentCmdBuffer;
        pipeline.bindDescriptorSets(commandBuffer, currentFrame);
    }

    public void pushConstants(Pipeline pipeline) {
        VkCommandBuffer commandBuffer = currentCmdBuffer;

        PushConstants pushConstants = pipeline.getPushConstants();

        try (MemoryStack stack = stackPush()) {
            ByteBuffer buffer = stack.malloc(pushConstants.getSize());
            long ptr = MemoryUtil.memAddress0(buffer);
            pushConstants.update(ptr);

            nvkCmdPushConstants(commandBuffer, pipeline.getLayout(), VK_SHADER_STAGE_VERTEX_BIT, 0, pushConstants.getSize(), ptr);
        }

    }

    public Pipeline getBoundPipeline() {
        return boundPipeline;
    }

    public void setBoundFramebuffer(Framebuffer framebuffer) {
        this.boundFramebuffer = framebuffer;
    }

    public Framebuffer getBoundFramebuffer() {
        return boundFramebuffer;
    }

    public void setBoundRenderPass(RenderPass boundRenderPass) {
        this.boundRenderPass = boundRenderPass;
    }

    public RenderPass getBoundRenderPass() {
        return boundRenderPass;
    }

    public void setMainPass(MainPass mainPass) {
        this.mainPass = mainPass;
    }

    public MainPass getMainPass() {
        return this.mainPass;
    }

    public SwapChain getSwapChain() {
        return swapChain;
    }

    public CommandPool.CommandBuffer getTransferCb() {
        return transferCbs.get(currentFrame);
    }

    private static void resetDynamicState(VkCommandBuffer commandBuffer) {
        vkCmdSetDepthBias(commandBuffer, 0.0F, 0.0F, 0.0F);

        vkCmdSetLineWidth(commandBuffer, 1.0F);
    }

    public static void setDepthBias(float constant, float slope) {
        VkCommandBuffer commandBuffer = INSTANCE.currentCmdBuffer;

        vkCmdSetDepthBias(commandBuffer, constant, 0.0f, slope);
    }

    public static void clearAttachments(int attachments) {
        clearAttachments(INSTANCE.currentCmdBuffer, attachments);
    }

    public static void clearAttachments(VkCommandBuffer commandBuffer, int attachments) {
        Framebuffer framebuffer = Renderer.getInstance().boundFramebuffer;
        if (framebuffer == null)
            return;

        clearAttachments(commandBuffer, attachments, framebuffer.getWidth(), framebuffer.getHeight());
    }

    public static void clearAttachments(int attachments, int width, int height) {
        clearAttachments(INSTANCE.currentCmdBuffer, attachments, width , height);
    }

    public static void clearAttachments(int attachments, int x, int y, int width, int height) {
        clearAttachments(INSTANCE.currentCmdBuffer, attachments, x, y, width , height);
    }

    public static void clearAttachments(VkCommandBuffer commandBuffer, int attachments, int width, int height) {
        clearAttachments(commandBuffer, attachments, 0, 0, width, height);
    }

    public static void clearAttachments(VkCommandBuffer commandBuffer, int attachments, int x, int y, int width, int height) {
        try (MemoryStack stack = stackPush()) {
            //ClearValues have to be different for each attachment to clear,
            //it seems it uses the same buffer: color and depth values override themselves
            VkClearValue colorValue = VkClearValue.calloc(stack);
            colorValue.color().float32(VRenderSystem.clearColor);

            VkClearValue depthValue = VkClearValue.calloc(stack);
            depthValue.depthStencil().set(VRenderSystem.clearDepthValue, 0); //Use fast depth clears if possible

            int attachmentsCount = attachments == (GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT) ? 2 : 1;
            final VkClearAttachment.Buffer pAttachments = VkClearAttachment.malloc(attachmentsCount, stack);
            switch (attachments) {
                case GL_DEPTH_BUFFER_BIT -> {

                    VkClearAttachment clearDepth = pAttachments.get(0);
                    clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                    clearDepth.colorAttachment(0);
                    clearDepth.clearValue(depthValue);
                }
                case GL_COLOR_BUFFER_BIT -> {

                    VkClearAttachment clearColor = pAttachments.get(0);
                    clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                    clearColor.colorAttachment(0);
                    clearColor.clearValue(colorValue);
                }
                case GL_DEPTH_BUFFER_BIT | GL_COLOR_BUFFER_BIT -> {

                    VkClearAttachment clearColor = pAttachments.get(0);
                    clearColor.aspectMask(VK_IMAGE_ASPECT_COLOR_BIT);
                    clearColor.colorAttachment(0);
                    clearColor.clearValue(colorValue);

                    VkClearAttachment clearDepth = pAttachments.get(1);
                    clearDepth.aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
                    clearDepth.colorAttachment(0);
                    clearDepth.clearValue(depthValue);
                }
                default -> throw new RuntimeException("unexpected value");
            }

            //Rect to clear
            VkRect2D renderArea = VkRect2D.malloc(stack);
            renderArea.offset().set(x, y);
            renderArea.extent().set(width, height);

            VkClearRect.Buffer pRect = VkClearRect.malloc(1, stack);
            pRect.rect(renderArea);
            pRect.baseArrayLayer(0);
            pRect.layerCount(1);

            vkCmdClearAttachments(commandBuffer, pAttachments, pRect);
        }
    }

    public static void setInvertedViewport(int x, int y, int width, int height) {
        setViewportState(x, y + height, width, -height);
    }

    public static void resetViewport() {
        Framebuffer framebuffer = INSTANCE.getMainPass().getMainFramebuffer();

        if (framebuffer == null) {
            return;
        }

        int width = framebuffer.getWidth();
        int height = framebuffer.getHeight();

        if (width > 0 && height > 0) {
            setViewportState(0, 0, width, height);
        }
    }

    public static void setViewportState(int x, int y, int width, int height) {
        GlStateManager._viewport(x, y, width, height);
    }

    public static void setViewport(int x, int y, int width, int height) {
        try (MemoryStack stack = stackPush()) {
            setViewport(x, y, width, height, stack);
        }
    }

    public static void setViewport(int x, int y, int width, int height, MemoryStack stack) {
        if (!INSTANCE.recordingCmds)
            return;

        vkmod$vpW = width;
        vkmod$vpH = height;
        VkViewport.Buffer viewport = VkViewport.malloc(1, stack);
        viewport.x(x);
        viewport.y(height + y);
        viewport.width(width);
        viewport.height(-height);
        viewport.minDepth(0.0f);
        viewport.maxDepth(1.0f);

        vkCmdSetViewport(INSTANCE.currentCmdBuffer, 0, viewport);
    }

    public static void setScissor(int x, int y, int width, int height) {
        if (!INSTANCE.recordingCmds || INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            Framebuffer framebuffer = INSTANCE.boundFramebuffer;
            int framebufferHeight = framebuffer.getHeight();

            x = Math.max(0, x);
            width = Math.min(width, framebuffer.getWidth());

            VkRect2D.Buffer scissor = VkRect2D.malloc(1, stack);
            scissor.offset().set(x, framebufferHeight - (y + height));
            scissor.extent().set(width, height);

            vkCmdSetScissor(INSTANCE.currentCmdBuffer, 0, scissor);
        }
    }

    public static void resetScissor() {
        if (INSTANCE.boundFramebuffer == null)
            return;

        try (MemoryStack stack = stackPush()) {
            VkRect2D.Buffer scissor = INSTANCE.boundFramebuffer.scissor(stack);
            vkCmdSetScissor(INSTANCE.currentCmdBuffer, 0, scissor);
        }
    }

    public static void pushDebugSection(String s) {
        Vulkan.Debug.pushDebugSection(INSTANCE.currentCmdBuffer, s);
    }

    public static void popDebugSection() {
        Vulkan.Debug.popDebugSection(INSTANCE.currentCmdBuffer);
    }

    public static int getFramesNum() {
        return INSTANCE.framesNum;
    }

    public static VkCommandBuffer getCommandBuffer() {
        return INSTANCE.currentCmdBuffer;
    }

    public static boolean isRecording() {
        return INSTANCE.recordingCmds;
    }

    public static void scheduleSwapChainUpdate() {
        swapChainUpdate = true;
    }
}
