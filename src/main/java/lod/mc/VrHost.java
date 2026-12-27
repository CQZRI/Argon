package lod.mc;

import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import net.minecraft.client.Minecraft;
import net.vulkanmod.vulkan.jni.VkNativeBridge;

/**
 * Rust 独立渲染器（libvr）的 Java 侧入口。
 *
 * <p>{@code -Dargon.vr=1} 时启用：Rust 自己创建 instance / device / surface / swapchain
 * 并上屏（P0 只画纯色清屏帧）。Java 侧按帧调用 {@link #tick()}，同时
 * {@code net.vulkanmod.vulkan.Renderer#presentFrame} 在启用时跳过 Java 自己的呈现，
 * 避免两个呈现者抢同一个 ANativeWindow。
 */
public final class VrHost {
    private static final String RESOURCE = NativePaths.resource("vr");

    /**
     * VrInitDesc：u32 struct_size | u32 version | i32 width | i32 height |
     * u64 instance | u64 physical_device | u64 device | u64 queue | u64 surface |
     * u32 queue_family | u32 reserved | u64 ring_ptr(out) | u64 ring_bytes(out)。
     */
    private static final MemoryLayout INIT_DESC = MemoryLayout.structLayout(
            ValueLayout.JAVA_INT.withName("struct_size"),
            ValueLayout.JAVA_INT.withName("version"),
            ValueLayout.JAVA_INT.withName("width"),
            ValueLayout.JAVA_INT.withName("height"),
            ValueLayout.JAVA_LONG.withName("instance"),
            ValueLayout.JAVA_LONG.withName("physical_device"),
            ValueLayout.JAVA_LONG.withName("device"),
            ValueLayout.JAVA_LONG.withName("queue"),
            ValueLayout.JAVA_LONG.withName("surface"),
            ValueLayout.JAVA_INT.withName("queue_family"),
            ValueLayout.JAVA_INT.withName("reserved"),
            ValueLayout.JAVA_LONG.withName("ring_ptr"),
            ValueLayout.JAVA_LONG.withName("ring_bytes"),
            ValueLayout.JAVA_LONG.withName("gipa"));

    private static MethodHandle vrInit;
    private static MethodHandle vrFrame;
    private static MethodHandle vrResize;
    private static MethodHandle vrSubmit;
    private static MethodHandle vrRingRecord;
    private static MethodHandle vrEnv;
    private static MethodHandle vrOutline;
    private static MethodHandle vrSky;
    private static MethodHandle vrGuiTexture;
    private static MethodHandle vrGuiSize;
    private static MethodHandle vrStat;
    private static MethodHandle vrShutdown;
    private static MethodHandle vrLastError;
    private static Arena arena;
    private static MemorySegment desc;
    private static boolean active;
    private static boolean failed;
    private static int width;
    private static int height;
    private static int windowWaits;
    private static int frameErrors;
    private static long statFrame;
    private static long statWorldNs;
    private static long statGuiNs;
    private static long statFrameNs;

    private VrHost() {
    }

    /** 默认开启（argon.vr 不设、空串、1、true 都算开；显式设 0/false 才关闭回旧路）。 */
    public static boolean enabled() {
        String value = System.getProperty("argon.vr");
        if (value == null) {
            return true;
        }
        return "".equals(value) || "1".equals(value) || "true".equalsIgnoreCase(value);
    }

    public static boolean active() {
        return active;
    }

    public static void tick() {
        if (!enabled() || failed) {
            return;
        }
        try {
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.getWindow() == null) {
                return;
            }
            int w = Math.max(1, minecraft.getWindow().getWidth());
            int h = Math.max(1, minecraft.getWindow().getHeight());
            if (!active) {
                if (!initialise(w, h)) {
                    return;
                }
                width = w;
                height = h;
            }
            if (w != width || h != height) {
                width = w;
                height = h;
                vrResize.invokeExact(w, h);
            }
            long t0 = System.nanoTime();
            VrWorld.tick();
            long t1 = System.nanoTime();
            VrGui.capture(minecraft);
            long t2 = System.nanoTime();
            int rc = (int) vrFrame.invokeExact();
            long t3 = System.nanoTime();
            statWorldNs = t1 - t0;
            statGuiNs = t2 - t1;
            statFrameNs = t3 - t2;
            if ((++statFrame % 300) == 0) {
                System.out.println("[vr] frame " + statFrame
                        + ": world=" + (statWorldNs / 1000) + "us gui=" + (statGuiNs / 1000)
                        + "us frame=" + (statFrameNs / 1000) + "us rust=" + (stat(6) / 1000)
                        + "us | sections=" + stat(0) + " meshes=" + stat(1) + " verts=" + stat(2)
                        + " draws=" + stat(3) + "/" + stat(4) + " guiDraws=" + stat(5)
                        + " dirty=" + stat(7) + " sdraws=" + stat(9) + " visible=" + stat(8)
                        + " lod=" + stat(10) + "/" + stat(11) + " lodDirty=" + stat(12)
                        + " lodVerts=" + stat(13) + " surfaces=" + stat(14) + " surfaceDirty=" + stat(15)
                        + " lodRefresh=" + VrWorld.lodRefreshCount()
                        + " lodSent=" + VrWorld.lodSentCount() + " lodRemoved=" + VrWorld.lodRemovedCount()
                        + " sent=" + VrSections.sentCount() + " pending=" + VrSections.pendingDirty()
                        + " lodPending=" + VrWorld.pendingLod());
            }
            if (rc != 0) {
                if ((frameErrors++ % 120) == 0) {
                    System.out.println("[vr] vr_frame failed: " + lastError());
                }
            } else {
                frameErrors = 0;
            }
        } catch (Throwable failure) {
            failed = true;
            System.out.println("[vr] disabled: " + failure);
        }
    }

    private static boolean initialise(int w, int h) {
        try {
            if (vrInit == null) {
                loadLibrary();
            }
            // VkLibrary（Java）拥有 instance/device/queue/surface；libvr 接管并在它的设备上渲染。
            long instance = net.vulkanmod.vulkan.Vulkan.getInstanceAddress();
            org.lwjgl.vulkan.VkDevice vkDevice = net.vulkanmod.vulkan.Vulkan.getVkDevice();
            long surface = net.vulkanmod.vulkan.Vulkan.getSurface();
            long physical = net.vulkanmod.vulkan.device.DeviceManager.physicalDevice == null
                    ? 0L : net.vulkanmod.vulkan.device.DeviceManager.physicalDevice.address();
            net.vulkanmod.vulkan.queue.Queue.QueueFamilyIndices families =
                    net.vulkanmod.vulkan.queue.Queue.getQueueFamilies();
            long queue = net.vulkanmod.vulkan.device.DeviceManager.getGraphicsQueue()
                    .vkQueue().address();
            if (instance == 0L || vkDevice == null || surface == 0L || physical == 0L
                    || families == null || queue == 0L) {
                if ((windowWaits++ % 120) == 0) {
                    System.out.println("[vr] waiting for VkLibrary device/surface");
                }
                return false;
            }
            desc.set(ValueLayout.JAVA_INT, 0, (int) INIT_DESC.byteSize());
            desc.set(ValueLayout.JAVA_INT, 4, 2);
            desc.set(ValueLayout.JAVA_INT, 8, w);
            desc.set(ValueLayout.JAVA_INT, 12, h);
            desc.set(ValueLayout.JAVA_LONG, 16, instance);
            desc.set(ValueLayout.JAVA_LONG, 24, physical);
            desc.set(ValueLayout.JAVA_LONG, 32, vkDevice.address());
            desc.set(ValueLayout.JAVA_LONG, 40, queue);
            desc.set(ValueLayout.JAVA_LONG, 48, surface);
            desc.set(ValueLayout.JAVA_INT, 56, families.graphicsFamily);
            long gipa = 0L;
            net.vulkanmod.vulkan.ffm.VulkanFunctionProvider provider =
                    net.vulkanmod.vulkan.ffm.VulkanFunctionProvider.instance();
            if (provider != null) {
                gipa = provider.getFunctionAddress("vkGetInstanceProcAddr");
            }
            desc.set(ValueLayout.JAVA_LONG, 80, gipa);
            System.out.println("[vr] calling vr_init (gipa=0x" + Long.toHexString(gipa)
                    + ", instance=0x" + Long.toHexString(instance) + ", device=0x"
                    + Long.toHexString(vkDevice.address()) + ", surface=0x" + Long.toHexString(surface) + ")");
            long tInit = System.nanoTime();
            int rc = (int) vrInit.invokeExact(desc);
            System.out.println("[vr] vr_init returned rc=" + rc + " in "
                    + ((System.nanoTime() - tInit) / 1_000_000) + "ms");
            if (rc != 0) {
                System.out.println("[vr] vr_init failed: " + lastError());
                failed = true;
                return false;
            }
            active = true;
            long ringPtr = desc.get(ValueLayout.JAVA_LONG, 64);
            long ringBytes = desc.get(ValueLayout.JAVA_LONG, 72);
            VrWorld.attach(ringPtr, ringBytes);
            System.out.println("[vr] initialised on VkLibrary device=0x"
                    + Long.toHexString(vkDevice.address()) + " size=" + w + "x" + h
                    + " ring=" + ringBytes + " ownership=" + VrOptions.ownership()
                    + " compat=" + VrOptions.compatibility()
                    + " exclusive=" + VrOptions.exclusive()
                    + " lod=" + (!VrOptions.lodEnabled() ? "off" : VrOptions.SURFACE_LOD ? "surface" : "legacy"));
            return true;
        } catch (Throwable failure) {
            failed = true;
            System.out.println("[vr] init failed: " + failure);
            return false;
        }
    }

    private static void loadLibrary() throws Exception {
        Path path;
        String override = System.getProperty("argon.vr.lib");
        if (override != null) {
            path = Path.of(override);
        } else {
            try (InputStream input = VrHost.class.getResourceAsStream(RESOURCE)) {
                if (input == null) {
                    throw new IllegalStateException("missing resource " + RESOURCE);
                }
                path = Files.createTempFile("vr-", ".so");
                path.toFile().deleteOnExit();
                Files.copy(input, path, StandardCopyOption.REPLACE_EXISTING);
            }
        }
        arena = Arena.ofShared();
        SymbolLookup lookup = SymbolLookup.libraryLookup(path, arena);
        Linker linker = Linker.nativeLinker();
        vrInit = linker.downcallHandle(lookup.find("vr_init").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
        vrFrame = linker.downcallHandle(lookup.find("vr_frame").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT));
        vrResize = linker.downcallHandle(lookup.find("vr_resize").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        vrSubmit = linker.downcallHandle(lookup.find("vr_submit").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_LONG));
        vrRingRecord = linker.downcallHandle(lookup.find("vr_ring_record").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        vrEnv = linker.downcallHandle(lookup.find("vr_env").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT));
        vrOutline = linker.downcallHandle(lookup.find("vr_outline").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT));
        vrSky = linker.downcallHandle(lookup.find("vr_sky").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT));
        vrGuiTexture = linker.downcallHandle(lookup.find("vr_gui_texture").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
        vrGuiSize = linker.downcallHandle(lookup.find("vr_gui_size").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT));
        vrStat = linker.downcallHandle(lookup.find("vr_stat").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));
        vrShutdown = linker.downcallHandle(lookup.find("vr_shutdown").orElseThrow(),
                FunctionDescriptor.ofVoid());
        vrLastError = linker.downcallHandle(lookup.find("vr_last_error").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
        desc = arena.allocate(INIT_DESC);
    }

    /** 把一条 ring 记录（offset/len）交给 Rust 解析并应用到世界状态。 */
    public static boolean ringRecord(int offset, int len) {
        if (!active || vrRingRecord == null) {
            return false;
        }
        try {
            int rc = (int) vrRingRecord.invokeExact(offset, len);
            if (rc != 0) {
                if ((frameErrors++ % 120) == 0) {
                    System.out.println("[vr] vr_ring_record failed: " + lastError());
                }
                return false;
            }
            return true;
        } catch (Throwable failure) {
            failed = true;
            System.out.println("[vr] ringRecord threw: " + failure);
            return false;
        }
    }

    /** 每帧环境：雾色 + 雾起止距离（同时作为清屏色）。 */
    public static void env(float r, float g, float b, float fogStart, float fogEnd) {
        if (!active || vrEnv == null) {
            return;
        }
        try {
            int rc = (int) vrEnv.invokeExact(r, g, b, fogStart, fogEnd);
            if (rc != 0 && (frameErrors++ % 120) == 0) {
                System.out.println("[vr] vr_env failed: " + lastError());
            }
        } catch (Throwable failure) {
            System.out.println("[vr] env threw: " + failure);
        }
    }

    /** 天空天顶颜色（地平线用雾色）。 */
    public static void sky(float r, float g, float b) {
        if (!active || vrSky == null) {
            return;
        }
        try {
            int rc = (int) vrSky.invokeExact(r, g, b);
            if (rc != 0 && (frameErrors++ % 120) == 0) {
                System.out.println("[vr] vr_sky failed: " + lastError());
            }
        } catch (Throwable failure) {
            System.out.println("[vr] sky threw: " + failure);
        }
    }

    /** GUI 贴图登记：传入 VkLibrary 的 VkImageView 句柄，返回 Rust 侧描述符槽位。 */
    public static int guiTexture(long viewHandle) {
        if (!active || vrGuiTexture == null) {
            return 0;
        }
        try {
            return (int) vrGuiTexture.invokeExact(viewHandle);
        } catch (Throwable failure) {
            System.out.println("[vr] guiTexture threw: " + failure);
            return 0;
        }
    }

    /** GUI 逻辑尺寸（GUI 像素）。 */
    public static void guiSize(float w, float h) {
        if (!active || vrGuiSize == null) {
            return;
        }
        try {
            int rc = (int) vrGuiSize.invokeExact(w, h);
            if (rc != 0 && (frameErrors++ % 120) == 0) {
                System.out.println("[vr] vr_gui_size failed: " + lastError());
            }
        } catch (Throwable failure) {
            System.out.println("[vr] guiSize threw: " + failure);
        }
    }

    /** 选中方块框线（坐标相对快照 origin；enabled=false 时不画）。 */
    public static void outline(int x, int y, int z, boolean enabled) {
        if (!active || vrOutline == null) {
            return;
        }
        try {
            int rc = (int) vrOutline.invokeExact(x, y, z, enabled ? 1 : 0);
            if (rc != 0 && (frameErrors++ % 120) == 0) {
                System.out.println("[vr] vr_outline failed: " + lastError());
            }
        } catch (Throwable failure) {
            System.out.println("[vr] outline threw: " + failure);
        }
    }

    /** 提交本帧相机参数。 */
    public static void submit(int w, int h, float x, float y, float z, float yaw, float pitch, long frameId) {
        if (!active || vrSubmit == null) {
            return;
        }
        try {
            int rc = (int) vrSubmit.invokeExact(w, h, x, y, z, yaw, pitch, frameId);
            if (rc != 0 && (frameErrors++ % 120) == 0) {
                System.out.println("[vr] vr_submit failed: " + lastError());
            }
        } catch (Throwable failure) {
            System.out.println("[vr] submit threw: " + failure);
        }
    }

    private static long stat(int which) {
        if (vrStat == null) {
            return 0L;
        }
        try {
            return (long) vrStat.invokeExact(which);
        } catch (Throwable failure) {
            return 0L;
        }
    }

    private static String lastError() {
        if (vrLastError == null) {
            return "<unavailable>";
        }
        try {
            MemorySegment pointer = (MemorySegment) vrLastError.invokeExact();
            return pointer.address() == 0L ? "" : pointer.reinterpret(512L).getString(0L);
        } catch (Throwable failure) {
            return "<error " + failure + ">";
        }
    }

    public static void shutdown() {
        if (active && vrShutdown != null) {
            try {
                vrShutdown.invokeExact();
            } catch (Throwable failure) {
                System.out.println("[vr] vr_shutdown threw: " + failure);
            }
            active = false;
        }
    }
}
