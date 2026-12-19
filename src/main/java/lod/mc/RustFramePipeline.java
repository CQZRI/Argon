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
    private static final int SECTION_PAYLOAD = SECTION_VOXELS * 4;
    private static final int KIND_VOXEL_SECTION = 1;
    private static final int KIND_PALETTE = 2;
    private static final int KIND_ATLAS = 3;

    private static boolean started;
    private static ClientLevel level;
    private static boolean pipelineReady;
    private static boolean sharedImageReady;
    private static VkLibrarySharedImage sharedImage;
    private static boolean sharedFailed;
    private static ZeroCopyUploadRing ring;
    private static WorldSectionDirty dirty;
    private static WorldFrame.Snapshot lastSnapshot;
    /** 上次发给 Rust 的调色板项数；改变（新方块类型出现）时重发调色板 + 图集。 */
    private static int sentPaletteSize = -1;
    private static boolean sentAtlas;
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
            // GPU-GPU 同步：把「等 Rust timeline 到 frameId」挂到下一次提交，
            // blit 的采样在同一提交的 fragment 阶段前自动等待，CPU 零阻塞。
            RenderSync.waitForGpu(frameId);
            // 反向同步：同一提交在 blit 完成后 signal「消费完成」timeline，
            // Rust 写共享纹理前轮询它，不会覆盖还在被采样的纹理。
            RenderSync.armConsumedSignal(frameId);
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
            if (!RenderSync.importFd(RustFrame.semaphoreFd())
                    || !RenderSync.importConsumedFd(RustFrame.consumedSemaphoreFd())) {
                RenderSync.close();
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
        // 瓦片数据：调色板（每项 6 个面的瓦片编号 + tint）+ 1024² 图集（pattern table）。
        if (!sendPalette(snapshot)) {
            dirty.markAll();
            return;
        }
        if (!sendAtlas()) {
            dirty.markAll();
            return;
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
     * 发送调色板表（kind=2）：每项 20 字节 = 6 个面各自的 u16 瓦片编号 + u32 tint + u8 layer。
     * 只有 paletteSize 变化（出现新方块类型）时才重发。失败（ring 满）返回 false，下帧重试。
     */
    private static boolean sendPalette(WorldFrame.Snapshot snapshot) {
        int size = snapshot.paletteSize();
        if (size == sentPaletteSize) {
            return true;
        }
        byte[] palette = snapshot.palette();
        int len = Math.min(palette.length, size * 20);
        if (!writeRecord(KIND_PALETTE, 0, palette, 0, len)) {
            return false;
        }
        sentPaletteSize = size;
        return true;
    }

    /** 发送 1024² 块图集（kind=3，RGBA）。只在首次（或调色板增长时）发一次。 */
    private static boolean sendAtlas() {
        if (sentAtlas) {
            return true;
        }
        byte[] atlas = BlockAtlas.rgba();
        if (!writeRecord(KIND_ATLAS, 0, atlas, 0, atlas.length)) {
            return false;
        }
        sentAtlas = true;
        return true;
    }

    /** 写一条 ring 记录：[kind u32][index u32][payloadBytes u32][reserved u32] + payload。 */
    private static boolean writeRecord(int kind, int index, byte[] payload, int off, int len) {
        int record = SECTION_HEADER + len;
        int offset = ring.claim(record);
        if (offset < 0) {
            if (!ringFullAnnounced) {
                ringFullAnnounced = true;
                System.out.println("[lod] upload ring full (" + ring.capacity() + " bytes), dropping updates");
            }
            return false;
        }
        ringFullAnnounced = false;
        MemorySegment seg = ring.slice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, kind);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, index);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, len);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        MemorySegment.copy(payload, off, seg, ValueLayout.JAVA_BYTE, SECTION_HEADER, len);
        ring.publish(offset, record);
        return true;
    }

    /**
     * 把一个 16³ section 写成 ring 记录（kind=1，零拷贝直写）：
     * {@code [kind u32][section u32][payloadBytes u32][reserved u32] + 16³ 个 u32}，
     * 每个体素 {@code palette_id | (light << 16)}，0 表示空气。
     *
     * <p>Rust 侧把 id 还原成 32³ 世界状态，按调色板的 6 个面瓦片编号从 1024² 图集取样：
     * 这是老主机「pattern table（图集）+ nametable（体素网格）」的瓦片思路。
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
                    int id = voxels[row + x] & 0xFFFF;
                    int packed = id == 0 ? 0 : (id | ((light[row + x] & 0xFF) << 16));
                    seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, packed);
                    p += 4;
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
