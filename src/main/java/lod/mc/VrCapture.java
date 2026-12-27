package lod.mc;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * 64³ 世界快照（WorldFrame 的扩容版，逻辑照搬）：体素 id + 光照 + 调色板。
 *
 * <p>调色板项 20 字节：6 个面各自 u16 瓦片编号 + u32 tint + u8 layer（与 WorldFrame 一致）。
 */
public final class VrCapture {
    public static final int SIZE = 64;
    private static final int ENTRIES = 20;

    private static final IdentityHashMap<BlockState, Short> ID_TO_INDEX = new IdentityHashMap<>();
    private static final List<Entry> PALETTE = new ArrayList<>(List.of(new Entry(new short[6], -1, (byte) 0)));
    private static final List<Boolean> PASSABLE = new ArrayList<>(List.of(Boolean.TRUE));
    private static final BlockPos.MutableBlockPos CURSOR = new BlockPos.MutableBlockPos();
    private static volatile Snapshot current;

    private VrCapture() {
    }

    public static Snapshot snapshot() {
        return current;
    }

    public static Snapshot capture(ClientLevel level, Player player) {
        int originX = (int) Math.floor(player.getX()) - SIZE / 2;
        int originY = Math.max(level.getMinY(), (int) Math.floor(player.getY()) - SIZE / 2);
        int originZ = (int) Math.floor(player.getZ()) - SIZE / 2;
        int total = SIZE * SIZE * SIZE;
        short[] voxels = new short[total];
        byte[] light = new byte[total];
        for (int y = 0; y < SIZE; y++) {
            int wy = originY + y;
            for (int z = 0; z < SIZE; z++) {
                int wz = originZ + z;
                for (int x = 0; x < SIZE; x++) {
                    int index = (y * SIZE + z) * SIZE + x;
                    voxels[index] = idFor(level, originX + x, wy, wz);
                    CURSOR.set(originX + x, wy, wz);
                    int sky = level.getBrightness(LightLayer.SKY, CURSOR);
                    int block = level.getBrightness(LightLayer.BLOCK, CURSOR);
                    light[index] = (byte) (sky << 4 | block & 0xF);
                }
            }
        }
        int paletteSize = PALETTE.size();
        byte[] palette = new byte[paletteSize * ENTRIES];
        for (int i = 0; i < paletteSize; i++) {
            Entry entry = PALETTE.get(i);
            int base = i * ENTRIES;
            for (int f = 0; f < 6; f++) {
                short tile = entry.tiles()[f];
                palette[base + f * 2] = (byte) (tile & 0xFF);
                palette[base + f * 2 + 1] = (byte) (tile >> 8 & 0xFF);
            }
            int tint = entry.tint();
            palette[base + 12] = (byte) (tint & 0xFF);
            palette[base + 13] = (byte) (tint >> 8 & 0xFF);
            palette[base + 14] = (byte) (tint >> 16 & 0xFF);
            palette[base + 15] = (byte) (tint >> 24 & 0xFF);
            palette[base + 16] = entry.layer();
        }
        boolean[] passable = new boolean[PASSABLE.size()];
        for (int i = 0; i < passable.length; i++) {
            passable[i] = PASSABLE.get(i);
        }
        Snapshot snapshot = new Snapshot(voxels, light, palette, paletteSize, passable, originX, originY, originZ);
        current = snapshot;
        return snapshot;
    }

    private static short idFor(ClientLevel level, int x, int y, int z) {
        return idForState(level, stateAt(level, x, y, z), x, y, z);
    }

    /** 取一个方块状态对应的调色板 id（首次出现会分配并向 BlockAtlas 登记瓦片）。 */
    public static short idForState(ClientLevel level, BlockState state, int x, int y, int z) {
        if (state == null || state.isAir()) {
            return 0;
        }
        Short index = ID_TO_INDEX.get(state);
        if (index != null) {
            return index;
        }
        ModelFaces faces = resolveModel(state);
        Entry entry = new Entry(faces.tiles(), tintFor(level, state, x, y, z), faces.layer());
        PALETTE.add(entry);
        PASSABLE.add(state.getCollisionShape((BlockGetter) level, CURSOR.set(x, y, z)).isEmpty());
        short id = (short) (PALETTE.size() - 1);
        ID_TO_INDEX.put(state, id);
        return id;
    }

    /** 调色板当前项数。 */
    public static int paletteSize() {
        return PALETTE.size();
    }

    /** 调色板字节（20 B/项：6×u16 tile + u32 tint + u8 layer）。 */
    public static byte[] paletteBytes() {
        int size = PALETTE.size();
        byte[] palette = new byte[size * ENTRIES];
        for (int i = 0; i < size; i++) {
            Entry entry = PALETTE.get(i);
            int base = i * ENTRIES;
            for (int f = 0; f < 6; f++) {
                short tile = entry.tiles()[f];
                palette[base + f * 2] = (byte) (tile & 0xFF);
                palette[base + f * 2 + 1] = (byte) (tile >> 8 & 0xFF);
            }
            int tint = entry.tint();
            palette[base + 12] = (byte) (tint & 0xFF);
            palette[base + 13] = (byte) (tint >> 8 & 0xFF);
            palette[base + 14] = (byte) (tint >> 16 & 0xFF);
            palette[base + 15] = (byte) (tint >> 24 & 0xFF);
            palette[base + 16] = entry.layer();
        }
        return palette;
    }

    private static ModelFaces resolveModel(BlockState state) {
        short[] tiles = new short[6];
        byte layer = 0;
        BlockStateModelSet modelSet = Minecraft.getInstance().getModelManager().getBlockStateModelSet();
        BlockStateModel model = modelSet.get(state);
        if (model == null) {
            return new ModelFaces(tiles, layer);
        }
        ArrayList<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(RandomSource.create(42L), parts);
        for (Direction direction : Direction.values()) {
            BakedQuad quad = null;
            for (BlockStateModelPart part : parts) {
                List<BakedQuad> quads = part.getQuads(direction);
                if (quads.isEmpty()) {
                    continue;
                }
                quad = quads.get(0);
                if (quad.materialInfo().layer() != ChunkSectionLayer.TRANSLUCENT) {
                    break;
                }
                layer = 1;
                break;
            }
            tiles[faceIndex(direction)] = BlockAtlas.indexOf(quad == null ? null : quad.materialInfo().sprite());
        }
        boolean allMissing = true;
        for (short tile : tiles) {
            if (tile == -1) {
                continue;
            }
            allMissing = false;
            break;
        }
        if (allMissing && !state.getFluidState().isEmpty()) {
            Material.Baked baked = modelSet.getParticleMaterial(state);
            short tile = BlockAtlas.indexOf(baked == null ? null : baked.sprite());
            for (int i = 0; i < 6; i++) {
                tiles[i] = tile;
            }
            layer = 1;
        }
        return new ModelFaces(tiles, layer);
    }

    private static int faceIndex(Direction direction) {
        return switch (direction) {
            case EAST -> 0;
            case WEST -> 1;
            case UP -> 2;
            case DOWN -> 3;
            case SOUTH -> 4;
            case NORTH -> 5;
        };
    }

    private static int tintFor(ClientLevel level, BlockState state, int x, int y, int z) {
        BlockTintSource source = Minecraft.getInstance().getBlockColors().getTintSource(state, 0);
        if (source == null) {
            return -1;
        }
        int color = source.colorInWorld(state, (BlockAndTintGetter) level, CURSOR.set(x, y, z));
        if (color == -1) {
            return -1;
        }
        return 0xFF000000 | color & 0xFFFFFF;
    }

    private static BlockState stateAt(ClientLevel level, int x, int y, int z) {
        LevelChunk chunk = level.getChunk(x >> 4, z >> 4);
        if (chunk == null || chunk.getPos().x() != x >> 4 || chunk.getPos().z() != z >> 4) {
            return null;
        }
        int sectionIndex = y - level.getMinY() >> 4;
        LevelChunkSection[] sections = chunk.getSections();
        if (sectionIndex < 0 || sectionIndex >= sections.length) {
            return null;
        }
        LevelChunkSection section = sections[sectionIndex];
        if (section == null || section.hasOnlyAir()) {
            return null;
        }
        return section.getBlockState(x & 0xF, y & 0xF, z & 0xF);
    }

    public static final class Snapshot {
        private final short[] voxels;
        private final byte[] light;
        private final byte[] palette;
        private final boolean[] passable;
        private final int paletteSize;
        private final int originX;
        private final int originY;
        private final int originZ;

        private Snapshot(short[] voxels, byte[] light, byte[] palette, int paletteSize,
                         boolean[] passable, int originX, int originY, int originZ) {
            this.voxels = voxels;
            this.light = light;
            this.palette = palette;
            this.paletteSize = paletteSize;
            this.passable = passable;
            this.originX = originX;
            this.originY = originY;
            this.originZ = originZ;
        }

        public short[] voxels() {
            return voxels;
        }

        public byte[] light() {
            return light;
        }

        public byte[] palette() {
            return palette;
        }

        public int paletteSize() {
            return paletteSize;
        }

        public boolean[] passable() {
            return passable;
        }

        public int originX() {
            return originX;
        }

        public int originY() {
            return originY;
        }

        public int originZ() {
            return originZ;
        }

        public boolean isEmpty() {
            for (short v : voxels) {
                if (v != 0) {
                    return false;
                }
            }
            return true;
        }
    }

    private record Entry(short[] tiles, int tint, byte layer) {
    }

    private record ModelFaces(short[] tiles, byte layer) {
    }
}
