package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.shaders.ShaderType;
import com.mojang.blaze3d.systems.*;
import com.mojang.blaze3d.textures.*;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkPhysicalDeviceLimits;

import java.nio.ByteBuffer;
import java.util.*;
import java.util.function.Supplier;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_API_VERSION_1_1;

/** Minecraft-facing device backed only by VkLibrary-owned Vulkan objects. */
public final class VkLibraryDevice implements GpuDeviceBackend {
    private static VkLibraryDevice INSTANCE;
    private final Map<GpuTexture, VkLibraryGpuTexture> wrappedTextures = new IdentityHashMap<>();
    private final Map<GpuTexture, VkLibraryGpuTextureView> wrappedViews = new IdentityHashMap<>();

    /** MC 当前使用的 VkLibrary 设备；渲染器据此把自建纹理包装成接口层类型。 */
    public static VkLibraryDevice instance() { return INSTANCE; }

    /** 把渲染器持有的 VulkanMod 纹理包装为 VkLibrary 纹理（同一 VkImage，不拥有生命周期）。 */
    public GpuTexture wrapVulkanTexture(GpuTexture source) {
        if (source == null) return null;
        if (source instanceof VkLibraryGpuTexture) return source;
        if (source instanceof net.vulkanmod.render.engine.VkGpuTexture vk) {
            return wrappedTextures.computeIfAbsent(source, key -> {
                net.vulkanmod.vulkan.texture.VulkanImage image = vk.getVulkanImage();
                return VkLibraryGpuTexture.wrap(this, vk, image);
            });
        }
        return source;
    }

    /** 为渲染器纹理提供 VkLibrary 视图（缓存）。 */
    public GpuTextureView viewFor(GpuTexture source) {
        if (!(wrapVulkanTexture(source) instanceof VkLibraryGpuTexture mali)) return null;
        VkLibraryGpuTextureView view = wrappedViews.get(mali);
        if (view == null || view.isClosed()) {
            view = new VkLibraryGpuTextureView(this, mali, 0, mali.getMipLevels());
            wrappedViews.put(mali, view);
        }
        return view;
    }

    /** Retire only swapchain attachments. Other wrapped textures can survive a resize. */
    public void releaseWrappedAttachment(long image) {
        var iterator = wrappedTextures.values().iterator();
        while (iterator.hasNext()) {
            VkLibraryGpuTexture texture = iterator.next();
            if (texture.handle() != image) continue;
            VkLibraryGpuTextureView view = wrappedViews.remove(texture);
            if (view != null) view.close();
            texture.close();
            iterator.remove();
        }
    }

    private void releaseWrappedTextures() {
        for (VkLibraryGpuTextureView view : wrappedViews.values()) view.close();
        wrappedViews.clear();
        for (VkLibraryGpuTexture texture : wrappedTextures.values()) texture.close();
        wrappedTextures.clear();
    }

    private static final System.Logger LOGGER = System.getLogger(VkLibraryDevice.class.getName());
    private final VkLibraryVulkanContext context;
    private final ShaderSource shaderSource;
    private final DeviceInfo deviceInfo;
    private final VkLibraryCommandEncoder commandEncoder;
    private List<AutoCloseable> deferred = new ArrayList<>();
    private List<Runnable> callbacks = new ArrayList<>();
    private SubmitBatch completingBatch;
    private final Map<RenderPipeline, VkLibraryRenderPipeline> pipelines = new IdentityHashMap<>();
    private final Map<ShaderKey, String> shaderSources = new HashMap<>();
    private RenderPipeline lastPipelineInfo;
    private VkLibraryRenderPipeline lastPipeline;
    private VkLibraryDescriptorCache descriptorCache;
    private boolean closed;

    private record ShaderKey(Identifier id, ShaderType type) {}
    static final class SubmitBatch {
        final List<AutoCloseable> resources;
        final List<Runnable> callbacks;

        SubmitBatch(List<AutoCloseable> resources, List<Runnable> callbacks) {
            this.resources = resources;
            this.callbacks = callbacks;
        }
    }

    public VkLibraryDevice(long window, ShaderSource shaderSource) {
        this(new VkLibraryVulkanContext(window), shaderSource);
    }

    /** 使用 VulkanMod 渲染器已有的设备，VkLibrary 只承担 MC 接口实现。 */
    public VkLibraryDevice(ShaderSource shaderSource) {
        this(VkLibraryVulkanContext.shared(), shaderSource);
    }

    private VkLibraryDevice(VkLibraryVulkanContext context, ShaderSource shaderSource) {
        INSTANCE = this;
        this.context = context;
        this.shaderSource = shaderSource;
        this.descriptorCache = new VkLibraryDescriptorCache(context, this);
        VkPhysicalDeviceLimits limits = context.properties().limits();
        int maxAnisotropy = Math.max(1, (int)limits.maxSamplerAnisotropy());
        long maxMemoryAllocationSize = context.maxMemoryAllocationSize();
        if (maxMemoryAllocationSize < 0) maxMemoryAllocationSize = Long.MAX_VALUE;
        // Interleaved multi-draw is emulated as a loop of single indexed draws, so no device limit
        // constrains how many draws one call may carry.
        int maxInterleavedDraws = Integer.MAX_VALUE;
        DeviceLimits blazeLimits = new DeviceLimits(maxAnisotropy, (int)limits.minUniformBufferOffsetAlignment(),
                limits.maxImageDimension2D(), maxMemoryAllocationSize, maxInterleavedDraws,
                limits.maxColorAttachments());
        // The multi-draw capabilities describe what VkLibrary's render pass accepts, not what the Vulkan
        // device exposes natively. Each is emulated with a loop of core Vulkan commands when the device
        // lacks the corresponding feature, so the Blaze3D-level capability holds on every supported
        // device. Advertising multiDrawDirectInterleaved matters for throughput: it lets callers pack
        // draws into a plain CPU array instead of an indirect-parameter buffer, which on tile-based GPUs
        // is host-visible memory the GPU has to read back once per draw.
        boolean multiDrawDirectInterleaved = !Boolean.getBoolean("vklibrary.forceNoMultiDrawDirect");
        DeviceFeatures features = new DeviceFeatures(false, multiDrawDirectInterleaved, false, true, true, false, true);
        DeviceType type = switch (context.properties().deviceType()) {
            case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU -> DeviceType.INTEGRATED;
            case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU -> DeviceType.DISCRETE;
            case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU -> DeviceType.VIRTUAL;
            case VK_PHYSICAL_DEVICE_TYPE_CPU -> DeviceType.CPU;
            default -> DeviceType.OTHER;
        };
        Set<String> backendExtensions = new HashSet<>();
        backendExtensions.add("VK_KHR_swapchain");
        if (context.pushDescriptors()) backendExtensions.add("VK_KHR_push_descriptor");
        if (context.dynamicRendering()) backendExtensions.add("VK_KHR_dynamic_rendering");
        if (context.vertexAttributeDivisor()) backendExtensions.add("VK_EXT_vertex_attribute_divisor");
        LOGGER.log(System.Logger.Level.INFO,
                "Vulkan capabilities: dynamicRendering={0}, pushDescriptors={1}, multiDrawIndirect={2}, "
                        + "fillModeNonSolid={3}, vertexAttributeDivisor={4}",
                context.dynamicRendering(), context.pushDescriptors(), context.multiDrawIndirect(),
                context.fillModeNonSolid(), context.vertexAttributeDivisor());
        deviceInfo = new DeviceInfo(context.deviceName(), vendorName(context.properties().vendorID()),
                driverInfo(context), true,
                // Exactly "Vulkan", matching the name Minecraft's own backend reports. Mods select
                // their Vulkan code paths by comparing this string with equals — Distant Horizons
                // picks its OpenGL renderer for anything else — so a distinctive name here would
                // route them onto paths that cannot run. VkLibrary identifies itself in driverInfo.
                "Vulkan", limits.timestampPeriod(), blazeLimits, features,
                Set.copyOf(backendExtensions),
                new HintsAndWorkarounds(false, false), type);
        commandEncoder = new VkLibraryCommandEncoder(this);
    }

    private static String vendorName(int id) {
        return switch (id) {
            case 0x1002 -> "AMD"; case 0x10DE -> "NVIDIA"; case 0x8086 -> "Intel";
            case 0x13B5 -> "ARM"; case 0x5143 -> "Qualcomm"; default -> "0x" + Integer.toHexString(id);
        };
    }

    /**
     * The debug-screen driver line. Minecraft's debug overlay prints {@code backendName + " " +
     * driverInfo}, and the backend name is fixed to exactly "Vulkan" (see the constructor), so this
     * method supplies everything after that: the instance version VkLibrary requested, the highest
     * version the physical device actually supports, the driver version, and VkLibrary's own identity,
     * e.g. "1.1 (device 1.4.341) driver 610.43.3 VkLibrary 0.1.0-alpha".
     */
    private static String driverInfo(VkLibraryVulkanContext context) {
        int deviceApi = context.properties().apiVersion();
        int driver = context.properties().driverVersion();
        // NVIDIA packs its driver version 10.8.8.6 instead of Vulkan's standard 10.10.12 split.
        String driverVersion = context.properties().vendorID() == 0x10DE
                ? (driver >>> 22) + "." + ((driver >>> 14) & 0xFF) + "." + ((driver >>> 6) & 0xFF)
                : VK_VERSION_MAJOR(driver) + "." + VK_VERSION_MINOR(driver) + "." + VK_VERSION_PATCH(driver);
        int instanceApi = context.isShared() ? org.lwjgl.vulkan.VK12.VK_API_VERSION_1_2 : VK_API_VERSION_1_1;
        return VK_VERSION_MAJOR(instanceApi) + "." + VK_VERSION_MINOR(instanceApi)
                + " (device " + VK_VERSION_MAJOR(deviceApi) + "." + VK_VERSION_MINOR(deviceApi) + "."
                + VK_VERSION_PATCH(deviceApi) + ") driver " + driverVersion
                + " VkLibrary " + VkLibraryVersion.get();
    }

    public VkLibraryVulkanContext context() { return context; }
    VkLibraryDescriptorCache descriptorCache() { return descriptorCache; }

    /**
     * Retires the cached descriptor sets and buffer views that reference {@code handle}, because
     * that resource is going away. Called from resource destruction.
     */
    void invalidateDescriptorCache(long handle) { descriptorCache.invalidate(handle); }

    synchronized void defer(AutoCloseable resource) {
        (completingBatch == null ? deferred : completingBatch.resources).add(resource);
    }
    synchronized void afterSubmit(Runnable callback) { callbacks.add(callback); }
    synchronized SubmitBatch detachSubmitBatch(AutoCloseable transientResources) {
        if (transientResources != null) deferred.add(transientResources);
        if (deferred.isEmpty() && callbacks.isEmpty()) return null;
        SubmitBatch batch = new SubmitBatch(deferred, callbacks);
        deferred = new ArrayList<>();
        callbacks = new ArrayList<>();
        return batch;
    }
    synchronized void completeSubmit(SubmitBatch batch) {
        if (batch == null) return;
        RuntimeException failure = null;
        completingBatch = batch;
        int resourceIndex = 0;
        for (; resourceIndex < batch.resources.size(); resourceIndex++) {
            try {
                batch.resources.get(resourceIndex).close();
            } catch (Exception e) {
                failure = new RuntimeException(e);
            }
        }
        for (Runnable callback : batch.callbacks) callback.run();
        for (; resourceIndex < batch.resources.size(); resourceIndex++) {
            try {
                batch.resources.get(resourceIndex).close();
            } catch (Exception e) {
                failure = new RuntimeException(e);
            }
        }
        completingBatch = null;
        if (failure != null) throw failure;
    }
    synchronized void completePending() { completeSubmit(detachSubmitBatch(null)); }

    @Override public GpuSurfaceBackend createSurface(long window) {
        if (window == 0) throw new IllegalArgumentException("window must be valid");
        return new VkLibraryGpuSurface(this, window);
    }
    VkLibraryCommandEncoder encoder() { return commandEncoder; }

    /**
     * 挂一个 timeline semaphore 的 GPU 侧等待到下一次提交。
     *
     * <p>供 lod 渲染外包使用：Rust 侧写完 DMA-BUF 共享纹理后 signal 该 timeline，
     * 这里在 VkLibrary 主 pass 采样前 wait，跨 device 同步全程留在 GPU 侧，
     * 消除 CPU 阻塞（{@code vkWaitSemaphoresKHR}）。
     */
    public static void waitForLodFrame(long semaphore, long value) {
        if (INSTANCE == null || semaphore == VK_NULL_HANDLE || value <= 0) return;
        INSTANCE.commandEncoder.waitForTimeline(semaphore, value);
    }

    /**
     * 在下一次 VkLibrary 提交里 signal「消费完成」timeline semaphore（lod 共享纹理反向同步）。
     *
     * <p>Rust 写共享纹理前会轮询该 timeline：Java 的 blit 提交完成（GPU 读完纹理）之前，
     * Rust 不会再覆盖同一块纹理。
     */
    public static void signalLodConsumed(long semaphore, long value) {
        if (INSTANCE == null || semaphore == VK_NULL_HANDLE || value <= 0) return;
        INSTANCE.commandEncoder.signalTimeline(semaphore, value);
    }

    @Override public CommandEncoderBackend createCommandEncoder() { ensureOpen(); return commandEncoder; }
    @Override public GpuSampler createSampler(AddressMode u, AddressMode v, FilterMode min, FilterMode mag, int anisotropy, OptionalDouble maxLod) {
        ensureOpen(); return new VkLibraryGpuSampler(this, u, v, min, mag, anisotropy, maxLod);
    }
    @Override public GpuTexture createTexture(Supplier<String> label, int usage, GpuFormat format, int width, int height, int layers, int mips) {
        return createTexture(label == null ? "" : label.get(), usage, format, width, height, layers, mips);
    }
    private int diagnosticTextures;

    @Override public GpuTexture createTexture(String label, int usage, GpuFormat format, int width, int height, int layers, int mips) {
        ensureOpen();
        if (diagnosticTextures < 20 && net.vulkanmod.vulkan.VkOptions.probes()) {
            LOGGER.log(System.Logger.Level.INFO, "[vkdiag] createTexture#" + (++diagnosticTextures)
                    + " " + label + " " + width + "x" + height + " mips=" + mips);
        }
        return new VkLibraryGpuTexture(this, usage, label, format, width, height, layers, mips);
    }
    @Override public GpuTextureView createTextureView(GpuTexture texture) { return createTextureView(texture, 0, texture.getMipLevels()); }
    @Override public GpuTextureView createTextureView(GpuTexture texture, int baseMip, int mips) {
        ensureOpen(); return new VkLibraryGpuTextureView(this, (VkLibraryGpuTexture)texture, baseMip, mips);
    }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, long size) {
        ensureOpen(); return new VkLibraryGpuBuffer(this, usage, size);
    }
    @Override public GpuBuffer createBuffer(Supplier<String> label, int usage, ByteBuffer initialData) {
        VkLibraryGpuBuffer buffer = new VkLibraryGpuBuffer(this, usage | GpuBuffer.USAGE_COPY_DST,
                initialData.remaining());
        commandEncoder.writeToBuffer(buffer.slice(), initialData);
        return buffer;
    }
    @Override public List<String> getLastDebugMessages() { return List.of(); }
    @Override public boolean isDebuggingEnabled() { return false; }
    private static final java.util.concurrent.atomic.AtomicInteger VKMOD$PIPE_COUNT = new java.util.concurrent.atomic.AtomicInteger();

    @Override public CompiledRenderPipeline precompilePipeline(RenderPipeline pipeline, ShaderSource source) {
        if (VKMOD$PIPE_COUNT.incrementAndGet() <= 60) {
            System.getLogger(VkLibraryDevice.class.getName()).log(System.Logger.Level.INFO,
                    "[vkpipeline] compile " + pipeline.getLocation());
        }
        ensureOpen();
        try {
            CompiledRenderPipeline compiled = pipelines.computeIfAbsent(pipeline,
                    ignored -> new VkLibraryRenderPipeline(this, pipeline, source == null ? shaderSource : source));
            if (VKMOD$PIPE_COUNT.get() <= 60) {
                System.getLogger(VkLibraryDevice.class.getName()).log(System.Logger.Level.INFO,
                        "[vkpipeline] ok " + pipeline.getLocation());
            }
            return compiled;
        } catch (Throwable failure) {
            System.getLogger(VkLibraryDevice.class.getName()).log(System.Logger.Level.ERROR,
                    "[vkpipeline] FAILED " + pipeline.getLocation() + " -> " + failure);
            throw failure;
        }
    }

    synchronized String shaderText(Identifier id, ShaderType type, ShaderSource preferredSource) {
        ShaderKey key = new ShaderKey(id, type);
        String text = preferredSource == null ? null : preferredSource.get(id, type);
        if (text == null && preferredSource != shaderSource && shaderSource != null) {
            text = shaderSource.get(id, type);
        }
        if (text != null) {
            shaderSources.put(key, text);
            return text;
        }
        return shaderSources.get(key);
    }
    VkLibraryRenderPipeline pipeline(RenderPipeline pipeline) {
        if (pipeline == lastPipelineInfo) return lastPipeline;
        return findPipeline(pipeline);
    }
    private synchronized VkLibraryRenderPipeline findPipeline(RenderPipeline pipeline) {
        ensureOpen();
        VkLibraryRenderPipeline result = pipelines.computeIfAbsent(pipeline,
                ignored -> new VkLibraryRenderPipeline(this, pipeline, shaderSource));
        lastPipelineInfo = pipeline;
        lastPipeline = result;
        return result;
    }
    @Override public synchronized void clearPipelineCache() {
        lastPipelineInfo = null;
        lastPipeline = null;
        for (VkLibraryRenderPipeline pipeline : pipelines.values()) pipeline.close();
        pipelines.clear();
        // Set layout handles may be reused by the replacement pipelines, so cached sets keyed on the
        // old handles must not survive.
        descriptorCache.invalidateAll();
    }
    @Override public GpuQueryPool createTimestampQueryPool(int size) {
        ensureOpen();
        return new VkLibraryQueryPool(this, size);
    }
    @Override public long getTimestampNow() {
        ensureOpen();
        return commandEncoder.timestampNow();
    }
    @Override public DeviceInfo getDeviceInfo() { return deviceInfo; }

    private void ensureOpen() { if (closed) throw new IllegalStateException("VkLibrary device is closed"); }
    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        if (context.isShared()) vkDeviceWaitIdle(context.device());
        commandEncoder.destroy();
        releaseWrappedTextures();
        if (INSTANCE == this) INSTANCE = null;
        clearPipelineCache();
        completePending();
        descriptorCache.destroy();
        context.close();
    }
}
