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

/**
 * FFM 绑定：liblodrender 0.2 的新 C ABI。
 *
 * <p>与旧版本的区别：不再每次渲染把世界/像素经指针拷来拷去，而是
 * {@code lr_init} 分配一块共享 ring 并把裸指针回填给 Java 直写，
 * 每帧一次 {@code lr_submit}；同步走 timeline semaphore（{@code semaphore_fd}）。
 */
public final class RustFrame {
    private static final String RESOURCE = NativePaths.resource("lodrender");

    /**
     * InitCfg 布局（rust/lodrender/src/lib.rs 用 offset_of!/size_of 编译期校验）：
     * offset 0 ring_bytes(u64) | 8 ring_ptr(u64) | 16 semaphore_fd(i32) |
     * 20 offscreen(u8) | 24 max_sections(u32) | 28 consumed_semaphore_fd(i32) | size 32。
     */
    private static final MemoryLayout INIT_CFG = MemoryLayout.structLayout(
            ValueLayout.JAVA_LONG.withName("ring_bytes"),
            ValueLayout.JAVA_LONG.withName("ring_ptr"),
            ValueLayout.JAVA_INT.withName("semaphore_fd"),
            ValueLayout.JAVA_BYTE.withName("offscreen"),
            MemoryLayout.paddingLayout(3),
            ValueLayout.JAVA_INT.withName("max_sections"),
            ValueLayout.JAVA_INT.withName("consumed_semaphore_fd"));

    private static final long DEFAULT_RING_BYTES = 8L << 20;

    private static Arena linkerArena;
    private static Arena cfgArena;
    private static MemorySegment cfg;
    private static MethodHandle lrInit;
    private static MethodHandle lrFlush;
    private static MethodHandle lrSubmit;
    private static MethodHandle lrTimelineValue;
    private static MethodHandle lrResize;
    private static MethodHandle lrFree;
    private static MethodHandle lrSharedImage;
    private static MethodHandle lrBackendInfo;
    private static MethodHandle lrLastError;

    private static long pipeline;
    private static long ringPtr;
    private static int ringCapacity;
    private static int semaphoreFd = -1;
    private static int consumedSemaphoreFd = -1;
    private static String status = "unavailable";

    private RustFrame() {
    }

    public static synchronized void initialise() {
        if (pipeline != 0L) {
            return;
        }
        try {
            Path path = libraryPath();
            linkerArena = Arena.ofShared();
            SymbolLookup lookup = SymbolLookup.libraryLookup(path, linkerArena);
            Linker linker = Linker.nativeLinker();

            lrInit = linker.downcallHandle(lookup.find("lr_init").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            lrFlush = linker.downcallHandle(lookup.find("lr_flush").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
            lrSubmit = linker.downcallHandle(lookup.find("lr_submit").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
                            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
                            ValueLayout.JAVA_FLOAT, ValueLayout.JAVA_FLOAT,
                            ValueLayout.JAVA_LONG));
            lrTimelineValue = linker.downcallHandle(lookup.find("lr_timeline_value").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
            lrResize = linker.downcallHandle(lookup.find("lr_resize").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            lrFree = linker.downcallHandle(lookup.find("lr_free").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
            lrSharedImage = linker.downcallHandle(lookup.find("lr_shared_image").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
            lrBackendInfo = linker.downcallHandle(lookup.find("lr_backend_info").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS));
            lrLastError = linker.downcallHandle(lookup.find("lr_last_error").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS));

            cfgArena = Arena.ofShared();
            cfg = cfgArena.allocate(INIT_CFG);
            int bytes = (int) Math.max(1L << 20, Long.getLong("lod.ring.bytes", DEFAULT_RING_BYTES));
            cfg.set(ValueLayout.JAVA_LONG, 0, bytes);
            cfg.set(ValueLayout.JAVA_LONG, 8, 0L);
            cfg.set(ValueLayout.JAVA_INT, 16, -1);
            cfg.set(ValueLayout.JAVA_BYTE, 20, (byte) 1); // offscreen
            cfg.set(ValueLayout.JAVA_INT, 24, 256);       // max_sections
            cfg.set(ValueLayout.JAVA_INT, 28, -1);        // consumed_semaphore_fd (out)

            MemorySegment result = (MemorySegment) lrInit.invokeExact(cfg);
            if (result.address() == 0L) {
                throw new IllegalStateException("lr_init failed: " + errorString());
            }
            pipeline = result.address();
            ringPtr = cfg.get(ValueLayout.JAVA_LONG, 8);
            ringCapacity = bytes;
            semaphoreFd = cfg.get(ValueLayout.JAVA_INT, 16);
            consumedSemaphoreFd = cfg.get(ValueLayout.JAVA_INT, 28);
            status = "ready (" + path.getFileName() + ", ring=" + bytes + ", sem=" + semaphoreFd
                    + ", consumed=" + consumedSemaphoreFd + ")";
        } catch (Throwable failure) {
            status = "unavailable: " + failure;
            pipeline = 0L;
        }
        System.out.println("[lod] rust pipeline " + status);
    }

    public static boolean available() {
        return pipeline != 0L;
    }

    public static String status() {
        return status;
    }

    public static long pipeline() {
        return pipeline;
    }

    public static long ringPtr() {
        return ringPtr;
    }

    public static int ringCapacity() {
        return ringCapacity;
    }

    public static int semaphoreFd() {
        return semaphoreFd;
    }

    /** 「消费完成」timeline 的 fd：Java 在 blit 提交里 signal，Rust 写共享纹理前轮询它。 */
    public static int consumedSemaphoreFd() {
        return consumedSemaphoreFd;
    }

    /** 通知 Rust 上传线程消费 ring 的 [offset, offset+len)；返回已消费游标。 */
    public static long flush(int offset, int len) {
        if (pipeline == 0L) {
            return 0L;
        }
        try {
            return (long) lrFlush.invokeExact(MemorySegment.ofAddress(pipeline), (long) offset, (long) len);
        } catch (Throwable failure) {
            System.out.println("[lod] lr_flush threw: " + failure);
            return 0L;
        }
    }

    /** 异步提交一帧（不等待）。 */
    public static void submit(int w, int h, float x, float y, float z, float yaw, float pitch, long frameId) {
        if (pipeline == 0L) {
            return;
        }
        try {
            lrSubmit.invokeExact(MemorySegment.ofAddress(pipeline), w, h, x, y, z, yaw, pitch, frameId);
        } catch (Throwable failure) {
            System.out.println("[lod] lr_submit threw: " + failure);
        }
    }

    public static long timelineValue() {
        if (pipeline == 0L) {
            return 0L;
        }
        try {
            return (long) lrTimelineValue.invokeExact(MemorySegment.ofAddress(pipeline));
        } catch (Throwable failure) {
            return 0L;
        }
    }

    public static void resize(int w, int h) {
        if (pipeline == 0L) {
            return;
        }
        try {
            lrResize.invokeExact(MemorySegment.ofAddress(pipeline), w, h);
        } catch (Throwable failure) {
            System.out.println("[lod] lr_resize threw: " + failure);
        }
    }

    /** 导入一块 DMA-BUF 图像（VkLibrary 导出的 fd）作为 Rust 渲染目标。 */
    public static int sharedImage(int fd, long drmModifier, long stride, long offset, int w, int h) {
        if (pipeline == 0L) {
            return -1;
        }
        try {
            int result = (int) lrSharedImage.invokeExact(MemorySegment.ofAddress(pipeline),
                    fd, drmModifier, stride, offset, w, h);
            if (result != 0) {
                System.out.println("[lod] lr_shared_image failed: " + errorString());
            }
            return result;
        } catch (Throwable failure) {
            System.out.println("[lod] lr_shared_image threw: " + failure);
            return -1;
        }
    }

    public static String backendInfo() {
        if (lrBackendInfo == null) {
            return "<unavailable>";
        }
        try {
            MemorySegment ptr = (MemorySegment) lrBackendInfo.invokeExact();
            return ptr.address() == 0L ? "<unset>" : ptr.reinterpret(256L).getString(0L);
        } catch (Throwable failure) {
            return "<error " + failure + ">";
        }
    }

    public static String lastError() {
        return errorString();
    }

    private static String errorString() {
        if (lrLastError == null) {
            return "<unavailable>";
        }
        try {
            MemorySegment ptr = (MemorySegment) lrLastError.invokeExact();
            return ptr.address() == 0L ? "" : ptr.reinterpret(256L).getString(0L);
        } catch (Throwable failure) {
            return "<error " + failure + ">";
        }
    }

    public static synchronized void shutdown() {
        if (pipeline != 0L && lrFree != null) {
            try {
                lrFree.invokeExact(MemorySegment.ofAddress(pipeline));
            } catch (Throwable failure) {
                System.out.println("[lod] lr_free threw: " + failure);
            }
            pipeline = 0L;
        }
    }

    private static Path libraryPath() throws Exception {
        String override = System.getProperty("lod.render.lib");
        if (override != null) {
            return Path.of(override);
        }
        try (InputStream input = RustFrame.class.getResourceAsStream(RESOURCE)) {
            if (input == null) {
                throw new IllegalStateException("missing resource " + RESOURCE);
            }
            Path path = Files.createTempFile("lodrender-", ".so");
            path.toFile().deleteOnExit();
            Files.copy(input, path, StandardCopyOption.REPLACE_EXISTING);
            return path;
        }
    }
}
