package lod.mc;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import lod.core.Config;
import lod.core.LodQuadTree;
import lod.core.LodSection;
import lod.core.NodeKey;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.Vec3;

/**
 * libvr 的世界数据：所有坐标都是世界绝对坐标（section 流式地形见 {@link VrSections}）。
 * 每帧：流式 section 记录 → 调色板/图集（变化时）→ 实体/粒子/选中框 → 雾/天空 → 相机。
 */
public final class VrWorld {
    private static final int SECTION_HEADER = 16;
    private static final int KIND_PALETTE = 2;
    private static final int KIND_ATLAS = 3;
    private static final int KIND_ENTITIES = 4;
    private static final int KIND_LOD = 9;
    private static final int KIND_LOD_REMOVE = 10;
    private static final int KIND_SURFACE = 11;
    private static final int KIND_SURFACE_REMOVE = 12;
    private static final int SURFACE_COUNT = 16 * 16;
    private static final int SURFACES_PER_FRAME = 4;
    private static final short[] SURFACE_HEIGHTS = new short[SURFACE_COUNT];
    private static final int[] SURFACE_COLORS = new int[SURFACE_COUNT];
    private static final ValueLayout.OfInt INT_LE = ValueLayout.JAVA_INT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final ValueLayout.OfShort SHORT_LE = ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(ByteOrder.LITTLE_ENDIAN);
    private static final int LOD_SAMPLES = 32;
    private static final int LOD_META = 24;
    private static final double[] LOD_SPLIT_FRACTIONS = {0.0, 0.032, 0.107, 0.341, 0.683};
    private static final int MAX_ENTITY_BOXES = 512;
    private static final float[] BOX_SCRATCH = new float[MAX_ENTITY_BOXES * 6];
    private static final int MAX_PARTICLES = 512;
    private static final float[] PARTICLE_SCRATCH = new float[MAX_PARTICLES * 9];
    private static boolean particleLookupFailed;

    /** 雾起止（格）：跟着流式 section 半径走。 */
    private static final float FOG_END = VrSections.RADIUS * 16 - 4.0f;
    private static final float FOG_START = FOG_END * 0.6f;

    private static boolean skyFailed;
    private static Object levelRenderState;
    private static java.lang.reflect.Field skyRenderStateField;
    private static java.lang.reflect.Field skyColorField;
    private static boolean fogLookupTried;
    private static boolean fogFailed;
    private static Object fogRenderer;
    private static java.lang.reflect.Method setupFogMethod;
    private static ClientLevel level;
    private static int sentPaletteSize = -1;
    private static boolean sentAtlas;
    private static long frameId;
    private static MemorySegment ring;
    private static int ringCapacity;
    private static int cursor;
    private static LodQuadTree lodTree;
    private static McTerrainSource lodSource;
    private static final HashMap<NodeKey, LodSection> SENT_LOD = new HashMap<>();
    private static final LongLinkedOpenHashSet LOD_PENDING = new LongLinkedOpenHashSet();
    private static final LongLinkedOpenHashSet SENT_SURFACES = new LongLinkedOpenHashSet();
    private static int scanRadius;
    private static int scanRemaining;
    private static long nextLodRefreshNs;
    private static int lodViewChunkX = Integer.MIN_VALUE;
    private static int lodViewChunkZ = Integer.MIN_VALUE;
    private static long lodRefreshCount;
    private static long lodSentCount;
    private static long lodRemovedCount;

    private VrWorld() {
    }

    /** 绑定 libvr 的共享 ring（vr_init 回填的地址/字节数）。 */
    public static void attach(long pointer, long capacity) {
        ring = MemorySegment.ofAddress(pointer).reinterpret(capacity);
        ringCapacity = (int) capacity;
        cursor = 0;
        level = null;
        SENT_SURFACES.clear();
        sentPaletteSize = -1;
        sentAtlas = false;
        frameId = 0;
        resetLod();
        VrSections.reset(null);
    }

    public static void tick() {
        if (ring == null) {
            return;
        }
        Minecraft minecraft = Minecraft.getInstance();
        ClientLevel current = minecraft == null ? null : minecraft.level;
        if (current != level) {
            if (!clearSurfaces()) {
                return;
            }
            level = current;
            sentPaletteSize = -1;
            sentAtlas = false;
            resetLod();
            VrSections.reset(level);
        }
        if (level == null || minecraft.player == null) {
            // 主菜单 / 没有世界：给 Rust 一个固定的深色渐变背景（天顶深、地平线略亮）
            VrHost.env(0.09f, 0.13f, 0.22f, 1.0e6f, 1.0e6f);
            VrHost.sky(0.03f, 0.05f, 0.10f);
            return;
        }
        long startNs = System.nanoTime();
        if (VrOptions.SURFACE_LOD) {
            streamSurfaces(minecraft, startNs);
        }
        VrSections.stream(minecraft, level, startNs);
        sendPalette();
        sendAtlas();
        if (!VrOptions.SURFACE_LOD) {
            refreshLodIfNeeded(minecraft);
        }
        submit(minecraft);
    }

    private static boolean sendPalette() {
        int size = VrCapture.paletteSize();
        if (size == sentPaletteSize) {
            return true;
        }
        byte[] palette = VrCapture.paletteBytes();
        if (!writeRecord(KIND_PALETTE, 0, palette, 0, palette.length)) {
            return false;
        }
        sentPaletteSize = size;
        // 新方块类型会往 BlockAtlas 追加新瓦片，图集要重发。
        sentAtlas = false;
        return true;
    }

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

    static MemorySegment ring() {
        return ring;
    }

    static int reserve(int len) {
        if (cursor + len > ringCapacity) {
            cursor = 0;
        }
        if (cursor + len > ringCapacity) {
            return -1;
        }
        int offset = cursor;
        cursor += len;
        return offset;
    }

    private static void resetLod() {
        lodTree = null;
        lodSource = null;
        SENT_LOD.clear();
        LOD_PENDING.clear();
        scanRemaining = 0;
        nextLodRefreshNs = 0L;
        lodViewChunkX = Integer.MIN_VALUE;
        lodViewChunkZ = Integer.MIN_VALUE;
        lodRefreshCount = 0L;
        lodSentCount = 0L;
        lodRemovedCount = 0L;
    }

    static void markLodPending(int cx, int cz) {
        if (!VrOptions.lodEnabled()) {
            return;
        }
        long key = ChunkPos.pack(cx, cz);
        if (SENT_SURFACES.contains(key)) {
            LOD_PENDING.addAndMoveToFirst(key);
        } else {
            LOD_PENDING.add(key);
        }
    }

    static int pendingLod() {
        return LOD_PENDING.size();
    }

    private static boolean clearSurfaces() {
        while (!SENT_SURFACES.isEmpty()) {
            long key = SENT_SURFACES.firstLong();
            if (!writeSurfaceRecord(KIND_SURFACE_REMOVE, ChunkPos.getX(key), ChunkPos.getZ(key), 0)) {
                return false;
            }
            SENT_SURFACES.removeFirstLong();
            lodRemovedCount++;
        }
        return true;
    }

    private static void streamSurfaces(Minecraft minecraft, long startNs) {
        if (!VrOptions.lodEnabled()) {
            if (clearSurfaces()) {
                resetLod();
            }
            return;
        }
        int cx = ((int) Math.floor(minecraft.player.getX())) >> 4;
        int cz = ((int) Math.floor(minecraft.player.getZ())) >> 4;
        // 与 ClientChunkCache.calculateStorageRange 一致，覆盖视距外的缓存边缘。
        int radius = Math.max(2, minecraft.options.getEffectiveRenderDistance()) + 3;
        if (scanRemaining == 0 && (startNs >= nextLodRefreshNs || cx != lodViewChunkX
                || cz != lodViewChunkZ || radius != scanRadius)) {
            lodViewChunkX = cx;
            lodViewChunkZ = cz;
            scanRadius = radius;
            int side = 2 * radius + 1;
            scanRemaining = side * side;
            nextLodRefreshNs = startNs + VrOptions.lodRefreshMs() * 1_000_000L;
            lodRefreshCount++;
        }
        var source = level.getChunkSource();
        // 视距缩小或缓存槽被替换时，ClientChunkCache 不一定调用 drop。
        int checks = Math.min(8, SENT_SURFACES.size());
        for (int i = 0; i < checks; i++) {
            long key = SENT_SURFACES.firstLong();
            SENT_SURFACES.addAndMoveToLast(key);
            if (source.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key), ChunkStatus.FULL, false) == null) {
                LOD_PENDING.addAndMoveToFirst(key);
            }
        }
        int side = scanRadius * 2 + 1;
        for (int i = 0; i < 32 && scanRemaining > 0; i++) {
            int index = side * side - scanRemaining--;
            int x = lodViewChunkX + scanOffset(index % side);
            int z = lodViewChunkZ + scanOffset(index / side);
            long key = ChunkPos.pack(x, z);
            if (!SENT_SURFACES.contains(key) && source.getChunk(x, z, ChunkStatus.FULL, false) != null) {
                LOD_PENDING.add(key);
            }
        }
        for (int i = 0; i < SURFACES_PER_FRAME && !LOD_PENDING.isEmpty(); i++) {
            if (i > 0 && System.nanoTime() - startNs >= VrSections.BUDGET_NS / 3) {
                break;
            }
            long key = LOD_PENDING.firstLong();
            int x = ChunkPos.getX(key);
            int z = ChunkPos.getZ(key);
            LevelChunk chunk = source.getChunk(x, z, ChunkStatus.FULL, false);
            if (chunk != null) {
                McTerrainSource.copySurface(chunk, SURFACE_HEIGHTS, SURFACE_COLORS);
                if (!writeSurfaceRecord(KIND_SURFACE, x, z, chunk.getMinY())) {
                    break;
                }
                SENT_SURFACES.add(key);
                lodSentCount++;
            } else if (SENT_SURFACES.contains(key)) {
                if (!writeSurfaceRecord(KIND_SURFACE_REMOVE, x, z, 0)) {
                    break;
                }
                SENT_SURFACES.remove(key);
                lodRemovedCount++;
            }
            LOD_PENDING.removeFirstLong();
        }
    }

    private static int scanOffset(int index) {
        return (index & 1) == 0 ? index / 2 : -(index + 1) / 2;
    }

    private static boolean writeSurfaceRecord(int kind, int cx, int cz, int minY) {
        int payload = kind == KIND_SURFACE ? 12 + SURFACE_COUNT * (Short.BYTES + Integer.BYTES) : 8;
        int record = SECTION_HEADER + payload;
        int offset = reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(INT_LE, 0, kind);
        seg.set(INT_LE, 4, 0);
        seg.set(INT_LE, 8, payload);
        seg.set(INT_LE, 12, 0);
        seg.set(INT_LE, 16, cx);
        seg.set(INT_LE, 20, cz);
        if (kind == KIND_SURFACE) {
            seg.set(INT_LE, 24, minY);
            MemorySegment.copy(SURFACE_HEIGHTS, 0, seg, SHORT_LE, 28, SURFACE_COUNT);
            MemorySegment.copy(SURFACE_COLORS, 0, seg, INT_LE, 28 + SURFACE_COUNT * Short.BYTES, SURFACE_COUNT);
        }
        return VrHost.ringRecord(offset, record);
    }

    private static void ensureLod(ClientLevel clientLevel) {
        if (lodTree != null && lodSource != null) {
            return;
        }
        lodSource = new McTerrainSource(clientLevel);
        double radius = VrOptions.lodRadius();
        double[] splits = new double[LOD_SPLIT_FRACTIONS.length];
        for (int i = 0; i < splits.length; i++) {
            splits[i] = LOD_SPLIT_FRACTIONS[i] * radius;
        }
        lodTree = new LodQuadTree(new Config(LOD_SAMPLES, 4, splits, radius), lodSource);
    }

    private static void refreshLodIfNeeded(Minecraft minecraft) {
        if (!VrOptions.lodEnabled()) {
            return;
        }
        ensureLod(level);
        int chunkX = ((int) Math.floor(minecraft.player.getX())) >> 4;
        int chunkZ = ((int) Math.floor(minecraft.player.getZ())) >> 4;
        long now = System.nanoTime();
        boolean due = now >= nextLodRefreshNs;
        if (due) {
            while (!LOD_PENDING.isEmpty()) {
                long key = LOD_PENDING.removeFirstLong();
                lodTree.invalidateChunk(ChunkPos.getX(key), ChunkPos.getZ(key));
            }
            nextLodRefreshNs = now + VrOptions.lodRefreshMs() * 1_000_000L;
            lodRefreshCount++;
        }
        if (due || chunkX != lodViewChunkX || chunkZ != lodViewChunkZ) {
            syncLodView(minecraft.player.getX(), minecraft.player.getZ());
            lodViewChunkX = chunkX;
            lodViewChunkZ = chunkZ;
            if (due) {
                nextLodRefreshNs = now + VrOptions.lodRefreshMs() * 1_000_000L;
            }
        }
    }

    private static void syncLodView(double x, double z) {
        List<LodSection> selected = lodTree.select(x, z);
        Set<NodeKey> visible = new HashSet<>();
        boolean failed = false;
        for (LodSection section : selected) {
            visible.add(section.key);
            if (SENT_LOD.get(section.key) == section) {
                continue;
            }
            if (writeLod(section)) {
                SENT_LOD.put(section.key, section);
                lodSentCount++;
            } else {
                failed = true;
            }
        }
        var iterator = SENT_LOD.keySet().iterator();
        while (iterator.hasNext()) {
            NodeKey key = iterator.next();
            if (visible.contains(key)) {
                continue;
            }
            if (writeLodRemove(key)) {
                iterator.remove();
                lodRemovedCount++;
            } else {
                failed = true;
            }
        }
        if (failed) {
            nextLodRefreshNs = 0L;
        }
    }

    private static boolean writeLod(LodSection section) {
        int samples = section.samplesPerSide();
        if (samples != LOD_SAMPLES) {
            return false;
        }
        int payload = LOD_META + samples * samples * 2 + samples * samples * 4;
        int record = SECTION_HEADER + payload;
        int offset = reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_LOD);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        int p = SECTION_HEADER;
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, section.key.level());
        p += 4;
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, p, section.key.originX());
        p += 8;
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, p, section.key.originZ());
        p += 8;
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, samples);
        p += 4;
        short[] heights = new short[samples * samples];
        int[] colors = new int[samples * samples];
        section.copySamples(heights, colors);
        for (short height : heights) {
            seg.set(ValueLayout.JAVA_SHORT_UNALIGNED, p, height);
            p += 2;
        }
        for (int color : colors) {
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, color);
            p += 4;
        }
        return VrHost.ringRecord(offset, record);
    }

    private static boolean writeLodRemove(NodeKey key) {
        int payload = 20;
        int record = SECTION_HEADER + payload;
        int offset = reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_LOD_REMOVE);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, key.level());
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 20, key.originX());
        seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 28, key.originZ());
        return VrHost.ringRecord(offset, record);
    }

    static long lodRefreshCount() {
        return lodRefreshCount;
    }

    static long lodSentCount() {
        return lodSentCount;
    }

    static long lodRemovedCount() {
        return lodRemovedCount;
    }

    private static boolean writeRecord(int kind, int index, byte[] payload, int off, int len) {
        int record = SECTION_HEADER + len;
        int offset = reserve(record);
        if (offset < 0) {
            return false;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, kind);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, index);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, len);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        MemorySegment.copy(payload, off, seg, ValueLayout.JAVA_BYTE, SECTION_HEADER, len);
        return VrHost.ringRecord(offset, record);
    }

    /** 每帧发一次实体包围盒（kind=4，绝对坐标），Rust 用线框画出来。 */
    private static void sendEntityBoxes(Minecraft minecraft, float eyeX, float eyeY, float eyeZ) {
        int count = 0;
        try {
            // 数据源：LevelRenderState.entityRenderStates（原版已做视锥剔除 + 插值，坐标为世界绝对坐标）
            net.minecraft.client.renderer.state.level.LevelRenderState lrs =
                    ((lod.mixins.accessor.LevelExtractorAccessor) minecraft.levelExtractor)
                            .vrgui$getLevelRenderState();
            if (lrs != null && lrs.entityRenderStates != null) {
                for (net.minecraft.client.renderer.entity.state.EntityRenderState state
                        : lrs.entityRenderStates) {
                    if (state == null || state.isInvisible) {
                        continue;
                    }
                    if (count >= MAX_ENTITY_BOXES) {
                        break;
                    }
                    double dx = state.x - eyeX;
                    double dz = state.z - eyeZ;
                    if (dx * dx + dz * dz > 160.0 * 160.0) {
                        continue;
                    }
                    float half = Math.max(state.boundingBoxWidth, 0.1f) * 0.5f;
                    float minX = (float) state.x - half;
                    float minY = (float) state.y;
                    float minZ = (float) state.z - half;
                    float maxX = (float) state.x + half;
                    float maxY = (float) state.y + Math.max(state.boundingBoxHeight, 0.1f);
                    float maxZ = (float) state.z + half;
                    int p = count * 6;
                    BOX_SCRATCH[p] = minX;
                    BOX_SCRATCH[p + 1] = minY;
                    BOX_SCRATCH[p + 2] = minZ;
                    BOX_SCRATCH[p + 3] = maxX;
                    BOX_SCRATCH[p + 4] = maxY;
                    BOX_SCRATCH[p + 5] = maxZ;
                    count++;
                }
            }
            for (net.minecraft.world.level.block.entity.BlockEntity blockEntity
                    : level.getGloballyRenderedBlockEntities()) {
                if (count >= MAX_ENTITY_BOXES) {
                    break;
                }
                net.minecraft.core.BlockPos pos = blockEntity.getBlockPos();
                double dx = pos.getX() - eyeX;
                double dz = pos.getZ() - eyeZ;
                if (dx * dx + dz * dz > 160.0 * 160.0) {
                    continue;
                }
                float minX = pos.getX();
                float minY = pos.getY();
                float minZ = pos.getZ();
                int p = count * 6;
                BOX_SCRATCH[p] = minX;
                BOX_SCRATCH[p + 1] = minY;
                BOX_SCRATCH[p + 2] = minZ;
                BOX_SCRATCH[p + 3] = minX + 1.0f;
                BOX_SCRATCH[p + 4] = minY + 1.0f;
                BOX_SCRATCH[p + 5] = minZ + 1.0f;
                count++;
            }
        } catch (Throwable failure) {
            count = 0;
        }
        int payload = 4 + count * 24;
        int record = SECTION_HEADER + payload;
        int offset = reserve(record);
        if (offset < 0) {
            return;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_ENTITIES);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, count);
        int p = 20;
        for (int i = 0; i < count * 6; i++) {
            seg.set(ValueLayout.JAVA_FLOAT_UNALIGNED, p, BOX_SCRATCH[i]);
            p += 4;
        }
        VrHost.ringRecord(offset, record);
    }

    /** 每帧发一次粒子（kind=5 彩色盒：bbox + rgb，绝对坐标），Rust 画成面向相机的彩色小方片。 */
    private static void sendParticles(Minecraft minecraft, float eyeX, float eyeY, float eyeZ) {
        int count = 0;
        if (!particleLookupFailed) {
            try {
                java.util.Map<?, ?> groups = ((lod.mixins.accessor.ParticleEngineAccessor)
                        minecraft.particleEngine).vrgui$getParticles();
                outer:
                for (Object group : groups.values()) {
                    if (group == null) {
                        continue;
                    }
                    java.util.Queue<net.minecraft.client.particle.Particle> queue =
                            ((lod.mixins.accessor.ParticleGroupAccessor) group).vrgui$getParticles();
                    if (queue == null) {
                        continue;
                    }
                    for (net.minecraft.client.particle.Particle particle : queue) {
                        if (particle == null) {
                            continue;
                        }
                        if (count >= MAX_PARTICLES) {
                            break outer;
                        }
                        net.minecraft.world.phys.AABB box = particle.getBoundingBox();
                        double dx = (box.minX + box.maxX) * 0.5 - eyeX;
                        double dz = (box.minZ + box.maxZ) * 0.5 - eyeZ;
                        if (dx * dx + dz * dz > 96.0 * 96.0) {
                            continue;
                        }
                        float r = 1.0f;
                        float g = 1.0f;
                        float b = 1.0f;
                        if (particle instanceof net.minecraft.client.particle.SingleQuadParticle quad) {
                            lod.mixins.accessor.SingleQuadParticleAccessor acc =
                                    (lod.mixins.accessor.SingleQuadParticleAccessor) quad;
                            r = acc.vrgui$rCol();
                            g = acc.vrgui$gCol();
                            b = acc.vrgui$bCol();
                        }
                        int p = count * 9;
                        PARTICLE_SCRATCH[p] = (float) box.minX;
                        PARTICLE_SCRATCH[p + 1] = (float) box.minY;
                        PARTICLE_SCRATCH[p + 2] = (float) box.minZ;
                        PARTICLE_SCRATCH[p + 3] = (float) box.maxX;
                        PARTICLE_SCRATCH[p + 4] = (float) box.maxY;
                        PARTICLE_SCRATCH[p + 5] = (float) box.maxZ;
                        PARTICLE_SCRATCH[p + 6] = r;
                        PARTICLE_SCRATCH[p + 7] = g;
                        PARTICLE_SCRATCH[p + 8] = b;
                        count++;
                    }
                }
            } catch (Throwable failure) {
                particleLookupFailed = true;
                count = 0;
                System.out.println("[vr] particles unavailable: " + failure);
            }
        }
        int payload = 4 + count * 36;
        int record = SECTION_HEADER + payload;
        int offset = reserve(record);
        if (offset < 0) {
            return;
        }
        MemorySegment seg = ring.asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, 5);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, count);
        int p = 20;
        for (int i = 0; i < count * 9; i++) {
            seg.set(ValueLayout.JAVA_FLOAT_UNALIGNED, p, PARTICLE_SCRATCH[i]);
            p += 4;
        }
        VrHost.ringRecord(offset, record);
    }

    /** 选中方块框线（hitResult 是 block 时画黑框，绝对坐标）。 */
    private static void sendOutline(Minecraft minecraft) {
        net.minecraft.world.phys.HitResult hit = minecraft.hitResult;
        if (hit != null && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK
                && hit instanceof net.minecraft.world.phys.BlockHitResult block) {
            net.minecraft.core.BlockPos pos = block.getBlockPos();
            VrHost.outline(pos.getX(), pos.getY(), pos.getZ(), true);
        } else {
            VrHost.outline(0, 0, 0, false);
        }
    }

    /** 从 LevelExtractor.levelRenderState.skyRenderState.skyColor 取天空天顶色。 */
    private static void applySky(Minecraft minecraft) {
        if (skyFailed) {
            return;
        }
        try {
            if (skyRenderStateField == null) {
                java.lang.reflect.Field field = minecraft.levelExtractor.getClass()
                        .getDeclaredField("levelRenderState");
                field.setAccessible(true);
                levelRenderState = field.get(minecraft.levelExtractor);
                if (levelRenderState == null) {
                    return;
                }
                skyRenderStateField = levelRenderState.getClass().getField("skyRenderState");
                skyColorField = skyRenderStateField.getType().getField("skyColor");
            }
            if (levelRenderState == null) {
                return;
            }
            Object skyState = skyRenderStateField.get(levelRenderState);
            if (skyState == null) {
                return;
            }
            int color = skyColorField.getInt(skyState);
            VrHost.sky(((color >> 16) & 0xFF) / 255.0f, ((color >> 8) & 0xFF) / 255.0f,
                    (color & 0xFF) / 255.0f);
        } catch (Throwable failure) {
            skyFailed = true;
            System.out.println("[vr] sky color unavailable: " + failure);
        }
    }

    /** 从游戏 FogRenderer 取雾色；取不到就用固定雾色。 */
    private static void applyEnvironment(Minecraft minecraft) {
        applySky(minecraft);
        if (!fogLookupTried) {
            fogLookupTried = true;
            try {
                java.lang.reflect.Field field = minecraft.gameRenderer.getClass()
                        .getDeclaredField("fogRenderer");
                field.setAccessible(true);
                fogRenderer = field.get(minecraft.gameRenderer);
                for (java.lang.reflect.Method method : fogRenderer.getClass().getMethods()) {
                    if (method.getName().equals("setupFog") && method.getParameterCount() == 5) {
                        setupFogMethod = method;
                        break;
                    }
                }
                if (setupFogMethod == null) {
                    fogFailed = true;
                    System.out.println("[vr] fog: setupFog not found");
                }
            } catch (Throwable failure) {
                fogFailed = true;
                System.out.println("[vr] fog lookup failed: " + failure);
            }
        }
        if (fogFailed || setupFogMethod == null) {
            VrHost.env(0.06f, 0.16f, 0.30f, FOG_START, FOG_END);
            return;
        }
        try {
            Object camera = minecraft.gameRenderer.mainCamera();
            int renderDistance = minecraft.options.getEffectiveRenderDistance();
            Object deltaTracker = minecraft.getDeltaTracker();
            float partial = ((net.minecraft.client.DeltaTracker) deltaTracker)
                    .getGameTimeDeltaPartialTick(false);
            Object fog = setupFogMethod.invoke(fogRenderer, camera, renderDistance, deltaTracker, partial, level);
            org.joml.Vector4f color = (org.joml.Vector4f) fog.getClass().getField("color").get(fog);
            VrHost.env(color.x, color.y, color.z, FOG_START, FOG_END);
        } catch (Throwable failure) {
            fogFailed = true;
            System.out.println("[vr] fog update failed, using fixed: " + failure);
        }
    }

    private static void submit(Minecraft minecraft) {
        applyEnvironment(minecraft);
        Vec3 eye = minecraft.player.getEyePosition();
        float eyeX = (float) eye.x;
        float eyeY = (float) eye.y;
        float eyeZ = (float) eye.z;
        sendEntityBoxes(minecraft, eyeX, eyeY, eyeZ);
        sendParticles(minecraft, eyeX, eyeY, eyeZ);
        sendOutline(minecraft);
        float yaw = (float) Math.toRadians(minecraft.player.getYRot());
        float pitch = (float) Math.toRadians(-minecraft.player.getXRot());
        int w = Math.max(1, minecraft.getWindow().getWidth());
        int h = Math.max(1, minecraft.getWindow().getHeight());
        VrHost.submit(w, h, eyeX, eyeY, eyeZ, yaw, pitch, ++frameId);
    }
}
