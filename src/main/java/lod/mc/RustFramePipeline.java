package lod.mc;

import com.mojang.blaze3d.platform.Window;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.vklibrary.VkLibrarySharedImage;

/**
 * Rust 渲染外包的帧管线（激进重写版）。
 *
 * <p>流程：脏区 16³ section → 直接写共享内存 ring（零拷贝，一次 lr_flush 通知）→
 * 每帧一次 lr_submit（异步，丢帧不排队）。渲染在 Rust 的 wgpu 渲染线程完成，
 * 完成后 signal timeline semaphore；Java 主 pass 合成前等待该值再采样共享纹理。
 */
public final class RustFramePipeline {
    private static final int GRID = 32;
    private static final int SECTION = WorldSectionDirty.SECTION;
    private static final int CAPTURE_FRAMES = Integer.getInteger("lod.capture.frames", 20);

    private static final int SECTION_HEADER = 16;
    private static final int SECTION_VOXELS = SECTION * SECTION * SECTION;
    private static final int SECTION_PAYLOAD = SECTION_VOXELS * 2 + SECTION_VOXELS;
    private static final int KIND_VOXEL_SECTION = 1;

    private static boolean started;
    private static ClientLevel level;
    private static boolean pipelineReady;
    private static boolean sharedImageReady;
    private static VkLibrarySharedImage sharedImage;
    private static boolean sharedFailed;
    private static ZeroCopyUploadRing ring;
    private static WorldSectionDirty dirty;
    private static WorldFrame.Snapshot lastSnapshot;
    private static int captureTick;
    private static long frameId;
    private static boolean ringFullAnnounced;

    private RustFramePipeline() {
    }

    private static void startIfPossible() {
        if (started || !NativeAccel.enabled()) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level == null) {
            return;
        }
        start(minecraft.level);
    }

    public static synchronized void start(ClientLevel clientLevel) {
        if (started) {
            return;
        }
        started = true;
        level = clientLevel;
        RustLogic.selfTest();
        RustFrame.initialise();
        if (!RustFrame.available()) {
            return;
        }
        ring = new ZeroCopyUploadRing(RustFrame.ringPtr(), RustFrame.ringCapacity());
        dirty = new WorldSectionDirty(GRID);
        dirty.markAll();
        captureTick = CAPTURE_FRAMES - 1;
        pipelineReady = true;
        System.out.println("[lod] rust frame pipeline started: " + RustFrame.status()
                + " backend=" + RustFrame.backendInfo());
    }

    /**
     * 是否已经在显示 Rust 渲染的整帧画面（为 true 时 LevelRendererMixin 取消 MC 世界渲染）。
     *
     * <p>{@code sharedImageReady} 只有在 VkLibrary 侧建出 DMA-BUF 共享 VkImage、
     * 调 {@link RustFrame#sharedImage} 导入成功并 {@link RenderSync#importFd} 成功后才会置位。
     */
    public static boolean showing() {
        return started && pipelineReady && sharedImageReady && RustCompositor.ready();
    }

    public static boolean pipelineReady() {
        return pipelineReady;
    }

    public static void markSharedImageReady() {
        sharedImageReady = true;
    }

    public static long frameId() {
        return frameId;
    }

    public static void tick() {
        if (!started) {
            startIfPossible();
        }
        if (!started || !pipelineReady) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        if (minecraft.level != level) {
            level = minecraft.level;
            lastSnapshot = null;
            if (dirty != null) {
                dirty.markAll();
            }
            captureTick = CAPTURE_FRAMES - 1;
        }
        if (level == null || minecraft.player == null) {
            return;
        }
        Window window = minecraft.getWindow();
        int width = Math.max(2, window.getWidth());
        int height = Math.max(2, window.getHeight());
        ensureSharedImage(width, height);
        if (++captureTick >= CAPTURE_FRAMES) {
            captureTick = 0;
            capture(minecraft);
        }
        submit(minecraft, width, height);
        if (showing()) {
            RenderSync.waitFor(frameId);
            RustCompositor.blit();
        }
    }

    /** 建立/重建 DMA-BUF 共享图像并把手柄交给 Rust 与 VkLibrary。 */
    private static void ensureSharedImage(int width, int height) {
        if (sharedFailed) {
            return;
        }
        if (sharedImage != null && sharedImage.width() == width && sharedImage.height() == height) {
            return;
        }
        try {
            if (sharedImage != null) {
                RustCompositor.setSharedView(null);
                sharedImage.close();
                sharedImage = null;
            }
            VkLibrarySharedImage image = VkLibrarySharedImage.create(width, height);
            if (!RenderSync.importFd(RustFrame.semaphoreFd())) {
                image.close();
                sharedFailed = true;
                return;
            }
            if (RustFrame.sharedImage(image.fd(), image.modifier(), image.stride(), image.offset(), width, height) != 0) {
                RenderSync.close();
                image.close();
                sharedFailed = true;
                return;
            }
            sharedImage = image;
            RustCompositor.setSharedView(image.view());
            RustCompositor.ensure();
            if (!RustCompositor.ready()) {
                sharedFailed = true;
                return;
            }
            markSharedImageReady();
            System.out.println("[lod] shared image ready " + width + "x" + height);
        } catch (Throwable failure) {
            sharedFailed = true;
            System.out.println("[lod] shared image failed: " + failure);
        }
    }

    private static void capture(Minecraft minecraft) {
        WorldFrame.Snapshot snapshot = WorldFrame.capture(level, minecraft.player);
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }
        if (lastSnapshot == null
                || snapshot.originX() != lastSnapshot.originX()
                || snapshot.originY() != lastSnapshot.originY()
                || snapshot.originZ() != lastSnapshot.originZ()) {
            dirty.markAll();
        } else {
            dirty.diff(lastSnapshot.voxels(), snapshot.voxels());
        }
        int[] sections = dirty.drain();
        for (int section : sections) {
            if (!writeSection(section, snapshot)) {
                dirty.markIndex(section);
            }
        }
        lastSnapshot = snapshot;
    }

    /**
     * 把一个 16³ section 写成 ring 记录（零拷贝直写）：
     * {@code [kind u32][section u32][payloadBytes u32][reserved u32] + voxels shorts + light bytes}。
     */
    private static boolean writeSection(int sectionIndex, WorldFrame.Snapshot snapshot) {
        int per = GRID / SECTION;
        int sx = sectionIndex % per;
        int sz = (sectionIndex / per) % per;
        int sy = sectionIndex / (per * per);
        int record = SECTION_HEADER + SECTION_PAYLOAD;
        int offset = ring.claim(record);
        if (offset < 0) {
            if (!ringFullAnnounced) {
                ringFullAnnounced = true;
                System.out.println("[lod] upload ring full (" + ring.capacity() + " bytes), dropping section updates");
            }
            return false;
        }
        ringFullAnnounced = false;
        MemorySegment seg = ring.slice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_VOXEL_SECTION);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, sectionIndex);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, SECTION_PAYLOAD);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);

        short[] voxels = snapshot.voxels();
        byte[] light = snapshot.light();
        int p = SECTION_HEADER;
        for (int y = 0; y < SECTION; y++) {
            for (int z = 0; z < SECTION; z++) {
                int row = ((sy * SECTION + y) * GRID + (sz * SECTION + z)) * GRID + sx * SECTION;
                for (int x = 0; x < SECTION; x++) {
                    seg.set(ValueLayout.JAVA_SHORT_UNALIGNED, p, voxels[row + x]);
                    p += 2;
                }
            }
        }
        for (int y = 0; y < SECTION; y++) {
            for (int z = 0; z < SECTION; z++) {
                int row = ((sy * SECTION + y) * GRID + (sz * SECTION + z)) * GRID + sx * SECTION;
                for (int x = 0; x < SECTION; x++) {
                    seg.set(ValueLayout.JAVA_BYTE, p, light[row + x]);
                    p += 1;
                }
            }
        }
        ring.publish(offset, record);
        return true;
    }

    private static void submit(Minecraft minecraft, int width, int height) {
        WorldFrame.Snapshot snapshot = lastSnapshot;
        if (snapshot == null) {
            return;
        }
        Vec3 eye = minecraft.player.getEyePosition();
        float yaw = (float) Math.toRadians(minecraft.player.getYRot());
        float pitch = (float) Math.toRadians(-minecraft.player.getXRot());
        RustFrame.submit(width, height,
                (float) (eye.x - snapshot.originX()),
                (float) (eye.y - snapshot.originY()),
                (float) (eye.z - snapshot.originZ()),
                yaw, pitch, ++frameId);
    }
}
