package lod.mc;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * 流式 section 地形：
 * - 脏队列：{@code LevelChunk.setBlockState} 改动过的 section（由 {@link #markDirty} 入队，立刻重发）；
 * - 慢扫：每帧只扫 {@link #SWEEP_PER_FRAME} 个候选，发现新加载 / 卸载的 section。
 * 内容（方块 id）变了才发 kind=7（绝对 section 坐标 + 4096×u32 体素）；全空气 / 消失发 kind=8。
 */
public final class VrSections {
    private static final int KIND_SECTION_ABS = 7;
    private static final int KIND_SECTION_REMOVE = 8;
    private static final int SECTION_HEADER = 16;
    private static final int SECTION = 16;
    private static final int VOXELS = SECTION * SECTION * SECTION;
    private static final int SCAN_PER_FRAME = Math.max(1, Integer.getInteger("argon.vr.scan", 4));
    private static final int SWEEP_PER_FRAME = Math.max(1, Integer.getInteger("argon.vr.sweep", 2));
    static final int RADIUS = Math.max(1, Integer.getInteger("argon.vr.radius", 6));
    static final long BUDGET_NS = budgetNs();

    private static final int[] SCRATCH = new int[VOXELS];
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    private static final HashMap<Long, Long> SENT = new HashMap<>();
    private static final ArrayDeque<int[]> DIRTY_QUEUE = new ArrayDeque<>();
    private static final HashSet<Long> DIRTY_SET = new HashSet<>();
    private static long cursor;
    private static boolean failed;
    private static ClientLevel lastLevel;
    private static int sentCount;
    private static boolean versionLookupFailed;
    private static Field palettedDataField;
    private static Method dataStorageMethod;
    private static Method dataPaletteMethod;
    private static Method storageRawMethod;
    private static Method paletteSizeMethod;

    private VrSections() {
    }

    /** 方块被改动：把对应 section 放进脏队列（去重，由 stream 立即处理）。 */
    public static void markDirty(int cx, int sy, int cz) {
        VrWorld.markLodPending(cx, cz);
        queueSection(cx, sy, cz);
    }

    private static void queueSection(int cx, int sy, int cz) {
        if (DIRTY_SET.add(key(cx, sy, cz))) {
            DIRTY_QUEUE.addLast(new int[]{cx, sy, cz});
        }
    }

    static int sentCount() {
        return sentCount;
    }

    static int pendingDirty() {
        return DIRTY_QUEUE.size();
    }

    static void reset(ClientLevel level) {
        lastLevel = level;
        SENT.clear();
        DIRTY_QUEUE.clear();
        DIRTY_SET.clear();
        cursor = 0;
        sentCount = 0;
    }

    private static long key(int cx, int sy, int cz) {
        return (((long) cx & 0x1FFFFFL) << 42) | (((long) sy & 0x1FFFFL) << 21)
                | ((long) cz & 0x1FFFFFL);
    }

    static int keyX(long value) {
        return signExtend((value >>> 42) & 0x1FFFFFL, 21);
    }

    static int keyY(long value) {
        return signExtend((value >>> 21) & 0x1FFFFL, 17);
    }

    static int keyZ(long value) {
        return signExtend(value & 0x1FFFFFL, 21);
    }

    private static int signExtend(long value, int bits) {
        long sign = 1L << (bits - 1);
        return (int) ((value ^ sign) - sign);
    }

    public static void markChunkLoaded(int cx, int cz) {
        VrWorld.markLodPending(cx, cz);
        if (lastLevel == null) {
            return;
        }
        LevelChunk chunk = lastLevel.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        int minSecY = lastLevel.getMinY() >> 4;
        for (int i = 0; i < chunk.getSections().length; i++) {
            queueSection(cx, minSecY + i, cz);
        }
    }

    public static void markChunkRemoved(int cx, int cz) {
        VrWorld.markLodPending(cx, cz);
        var iterator = SENT.keySet().iterator();
        while (iterator.hasNext()) {
            long value = iterator.next();
            if (keyX(value) != cx || keyZ(value) != cz) {
                continue;
            }
            if (remove(cx, keyY(value), cz)) {
                iterator.remove();
            }
        }
    }

    private static long budgetNs() {
        long ms = Long.getLong("argon.vr.budget.ms", 3L);
        return ms <= 0 ? Long.MAX_VALUE : ms * 1_000_000L;
    }

    private static void ensureVersionAccess() {
        if (versionLookupFailed || palettedDataField != null) {
            return;
        }
        try {
            palettedDataField = Class.forName("net.minecraft.world.level.chunk.PalettedContainer")
                    .getDeclaredField("data");
            palettedDataField.setAccessible(true);
            Class<?> dataClass = Class.forName("net.minecraft.world.level.chunk.PalettedContainer$Data");
            dataStorageMethod = dataClass.getMethod("storage");
            dataStorageMethod.setAccessible(true);
            dataPaletteMethod = dataClass.getMethod("palette");
            dataPaletteMethod.setAccessible(true);
            storageRawMethod = Class.forName("net.minecraft.util.BitStorage").getMethod("getRaw");
            storageRawMethod.setAccessible(true);
            paletteSizeMethod = Class.forName("net.minecraft.world.level.chunk.Palette").getMethod("getSize");
            paletteSizeMethod.setAccessible(true);
        } catch (Throwable failure) {
            versionLookupFailed = true;
            System.out.println("[vr] section version access unavailable: " + failure);
        }
    }

    private static long mix(long hash, long value) {
        hash ^= value;
        hash *= 0x100000001b3L;
        return hash;
    }

    private static long hashLongs(long hash, long[] values) {
        for (long value : values) {
            hash = mix(hash, value);
        }
        return hash;
    }

    private static long hashBytes(long hash, byte[] values) {
        for (byte value : values) {
            hash = mix(hash, value);
        }
        return hash;
    }

    private static long hashLayer(long hash, LayerLightEventListener listener, SectionPos pos) {
        DataLayer layer = listener.getDataLayerData(pos);
        return layer == null ? mix(hash, 0x9e3779b97f4a7c15L) : hashBytes(hash, layer.getData());
    }

    private static long sectionSignature(ClientLevel level, LevelChunkSection section,
                                          int cx, int sy, int cz) {
        ensureVersionAccess();
        if (versionLookupFailed) {
            return Long.MIN_VALUE;
        }
        long hash = 0xcbf29ce484222325L;
        try {
            Object data = palettedDataField.get(section.getStates());
            hash = mix(hash, System.identityHashCode(data));
            if (data != null) {
                Object storage = dataStorageMethod.invoke(data);
                long[] raw = (long[]) storageRawMethod.invoke(storage);
                hash = hashLongs(hash, raw);
                Object palette = dataPaletteMethod.invoke(data);
                hash = mix(hash, System.identityHashCode(palette));
                hash = mix(hash, ((Number) paletteSizeMethod.invoke(palette)).longValue());
            }
        } catch (Throwable failure) {
            versionLookupFailed = true;
            System.out.println("[vr] section version access failed: " + failure);
            return Long.MIN_VALUE;
        }
        long hashWithLight = hash;
        hashWithLight = hashLayer(hashWithLight,
                level.getLightEngine().getLayerListener(LightLayer.SKY), SectionPos.of(cx, sy, cz));
        return hashLayer(hashWithLight,
                level.getLightEngine().getLayerListener(LightLayer.BLOCK), SectionPos.of(cx, sy, cz));
    }

    static void stream(Minecraft minecraft, ClientLevel level, long startNs) {
        if (failed || minecraft.player == null) {
            return;
        }
        try {
            int budget = SCAN_PER_FRAME;
            while (budget > 0 && System.nanoTime() - startNs < BUDGET_NS) {
                int[] d = DIRTY_QUEUE.pollFirst();
                if (d == null) {
                    break;
                }
                DIRTY_SET.remove(key(d[0], d[1], d[2]));
                budget--;
                // 脏队列触发的：不比对哈希，直接重发（邻居块的光照变化跟着传播）
                process(level, d[0], d[1], d[2], true);
            }
            int pcx = ((int) Math.floor(minecraft.player.getX())) >> 4;
            int pcz = ((int) Math.floor(minecraft.player.getZ())) >> 4;
            LevelChunk probe = level.getChunkSource().getChunk(pcx, pcz, ChunkStatus.FULL, false);
            if (probe == null) {
                return;
            }
            int secCount = probe.getSections().length;
            if (secCount <= 0) {
                return;
            }
            int minSecY = level.getMinY() >> 4;
            int side = RADIUS * 2 + 1;
            long total = (long) side * side * secCount;
            for (int n = 0; n < SWEEP_PER_FRAME; n++) {
                if (System.nanoTime() - startNs >= BUDGET_NS) {
                    break;
                }
                long idx = cursor % total;
                cursor++;
                int cxo = (int) (idx % side) - RADIUS;
                int czo = (int) ((idx / side) % side) - RADIUS;
                int si = (int) ((idx / ((long) side * side)) % secCount);
                process(level, pcx + cxo, minSecY + si, pcz + czo, false);
            }
        } catch (Throwable failure) {
            failed = true;
            System.out.println("[vr] section streaming disabled: " + failure);
        }
    }

    private static void process(ClientLevel level, int cx, int sy, int cz, boolean force) {
        LevelChunk chunk = level.getChunkSource().getChunk(cx, cz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        int si = sy - (level.getMinY() >> 4);
        LevelChunkSection[] sections = chunk.getSections();
        long k = key(cx, sy, cz);
        boolean empty = si < 0 || si >= sections.length || sections[si] == null
                || sections[si].hasOnlyAir();
        if (empty) {
            if (SENT.containsKey(k) && remove(cx, sy, cz)) {
                SENT.remove(k);
                if (!VrOptions.SURFACE_LOD) {
                    VrWorld.markLodPending(cx, cz);
                }
            }
            return;
        }
        LevelChunkSection sec = sections[si];
        long signature = sectionSignature(level, sec, cx, sy, cz);
        Long prev = SENT.get(k);
        if (!force && signature != Long.MIN_VALUE && prev != null && prev.longValue() == signature) {
            return;
        }
        int baseX = cx << 4;
        int baseY = sy << 4;
        int baseZ = cz << 4;
        LayerLightEventListener skyListener =
                level.getLightEngine().getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockListener =
                level.getLightEngine().getLayerListener(LightLayer.BLOCK);
        SectionPos sectionPos = SectionPos.of(cx, sy, cz);
        DataLayer skyLayer = skyListener.getDataLayerData(sectionPos);
        DataLayer blockLayer = blockListener.getDataLayerData(sectionPos);
        int i = 0;
        for (int ly = 0; ly < SECTION; ly++) {
            int wy = baseY + ly;
            for (int lz = 0; lz < SECTION; lz++) {
                int wz = baseZ + lz;
                for (int lx = 0; lx < SECTION; lx++) {
                    BlockState state = sec.getBlockState(lx, ly, lz);
                    int id = VrCapture.idForState(level, state, baseX + lx, wy, wz) & 0xFFFF;
                    if (id != 0) {
                        int sky;
                        if (skyLayer != null) {
                            sky = skyLayer.get(lx, ly, lz) & 0xF;
                        } else {
                            POS.set(baseX + lx, wy, wz);
                            sky = level.getBrightness(LightLayer.SKY, POS) & 0xF;
                        }
                        int block;
                        if (blockLayer != null) {
                            block = blockLayer.get(lx, ly, lz) & 0xF;
                        } else {
                            POS.set(baseX + lx, wy, wz);
                            block = level.getBrightness(LightLayer.BLOCK, POS) & 0xF;
                        }
                        id |= (sky << 4 | block) << 16;
                    }
                    SCRATCH[i++] = id;
                }
            }
        }
        if (send(cx, sy, cz)) {
            SENT.put(k, signature);
            if (!VrOptions.SURFACE_LOD) {
                VrWorld.markLodPending(cx, cz);
            }
            sentCount++;
        }
    }

    private static boolean send(int cx, int sy, int cz) {
        int payload = 12 + VOXELS * 4;
        int record = SECTION_HEADER + payload;
        int offset = VrWorld.reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = VrWorld.ring().asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_SECTION_ABS);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, cx);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 20, sy);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 24, cz);
        int p = 28;
        for (int i = 0; i < VOXELS; i++) {
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, SCRATCH[i]);
            p += 4;
        }
        return VrHost.ringRecord(offset, record);
    }

    private static boolean remove(int cx, int sy, int cz) {
        int payload = 12;
        int record = SECTION_HEADER + payload;
        int offset = VrWorld.reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = VrWorld.ring().asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_SECTION_REMOVE);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, cx);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 20, sy);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 24, cz);
        return VrHost.ringRecord(offset, record);
    }
}
