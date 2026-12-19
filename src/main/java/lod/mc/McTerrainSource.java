/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.client.Minecraft
 *  net.minecraft.client.multiplayer.ClientLevel
 *  net.minecraft.world.level.chunk.LevelChunk
 *  net.minecraft.world.level.chunk.LevelChunkSection
 *  net.minecraft.world.level.levelgen.Heightmap
 *  net.minecraft.world.level.levelgen.Heightmap$Types
 *  net.minecraft.world.level.material.MapColor$Brightness
 */
package lod.mc;

import lod.core.TerrainSource;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

public final class McTerrainSource
implements TerrainSource {
    private static final Heightmap.Types TYPE = Heightmap.Types.MOTION_BLOCKING;
    private final ClientLevel level;
    private final int minY;
    private LevelChunk chunk;
    private int chunkX = Integer.MIN_VALUE;
    private int chunkZ = Integer.MIN_VALUE;
    private Heightmap heightmap;
    private LevelChunkSection[] sections;

    public McTerrainSource(ClientLevel clientLevel) {
        this.level = clientLevel;
        this.minY = clientLevel.getMinY();
    }

    public static McTerrainSource current() {
        return new McTerrainSource(Minecraft.getInstance().level);
    }

    public boolean isLoaded(int n, int n2) {
        return this.chunkAt(n, n2) != null;
    }

    @Override
    public int height(int n, int n2) {
        LevelChunk levelChunk = this.chunkAt(n, n2);
        if (levelChunk == null) {
            return this.minY;
        }
        if (this.heightmap != null) {
            return this.heightmap.getFirstAvailable(n & 0xF, n2 & 0xF);
        }
        return levelChunk.getHeight(TYPE, n & 0xF, n2 & 0xF);
    }

    @Override
    public int surfaceColor(int n, int n2, int n3) {
        LevelChunk levelChunk = this.chunkAt(n, n2);
        if (levelChunk == null || this.sections == null || this.sections.length == 0) {
            return 0;
        }
        int n4 = Math.max(n3 - 1, this.minY);
        int n5 = n4 - this.minY >> 4;
        if (n5 < 0 || n5 >= this.sections.length) {
            return 0;
        }
        LevelChunkSection levelChunkSection = this.sections[n5];
        if (levelChunkSection == null) {
            return 0;
        }
        return levelChunkSection.getBlockState(n & 0xF, n4 & 0xF, n2 & 0xF).getBlock().defaultMapColor().calculateARGBColor(MapColor.Brightness.NORMAL);
    }

    private LevelChunk chunkAt(int n, int n2) {
        int n3 = n >> 4;
        int n4 = n2 >> 4;
        if (n3 == this.chunkX && n4 == this.chunkZ) {
            return this.chunk;
        }
        this.chunkX = n3;
        this.chunkZ = n4;
        LevelChunk levelChunk = this.level.getChunk(n3, n4);
        LevelChunk levelChunk2 = this.chunk = levelChunk != null && levelChunk.getPos().x() == n3 && levelChunk.getPos().z() == n4 ? levelChunk : null;
        if (this.chunk == null) {
            this.heightmap = null;
            this.sections = null;
            return null;
        }
        this.heightmap = this.chunk.hasPrimedHeightmap(TYPE) ? this.chunk.getOrCreateHeightmapUnprimed(TYPE) : null;
        this.sections = this.chunk.getSections();
        return this.chunk;
    }
}

