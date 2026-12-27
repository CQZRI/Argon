/*
 * Decompiled with CFR 0.152.
 */
package lod.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lod.core.Config;
import lod.core.LodSection;
import lod.core.NodeKey;
import lod.core.TerrainSource;

public final class LodQuadTree {
    private final Config config;
    private final TerrainSource terrain;
    private final Map<NodeKey, LodSection> cache = new HashMap<NodeKey, LodSection>();

    public LodQuadTree(Config config, TerrainSource terrainSource) {
        this.config = config;
        this.terrain = terrainSource;
    }

    public Config config() {
        return this.config;
    }

    public List<LodSection> select(double d, double d2) {
        ArrayList<LodSection> arrayList = new ArrayList<LodSection>();
        int n = this.config.rootLevel();
        int n2 = this.config.nodeSize(n);
        long l = (long)Math.floor(d - this.config.maxDistance);
        long l2 = (long)Math.ceil(d + this.config.maxDistance);
        long l3 = (long)Math.floor(d2 - this.config.maxDistance);
        long l4 = (long)Math.ceil(d2 + this.config.maxDistance);
        for (long i = Math.floorDiv(l, n2) * (long)n2; i <= l2; i += (long)n2) {
            for (long j = Math.floorDiv(l3, n2) * (long)n2; j <= l4; j += (long)n2) {
                this.visit(n, i, j, d, d2, arrayList);
            }
        }
        return arrayList;
    }

    private void visit(int n, long l, long l2, double d, double d2, List<LodSection> list) {
        double d3 = this.distanceToNode(n, l, l2, d, d2);
        if (d3 > this.config.maxDistance) {
            return;
        }
        if (n == 0) {
            list.add(this.section(n, l, l2));
            return;
        }
        if (d3 <= this.config.subdivideBelow[n]) {
            int n2 = this.config.nodeSize(n) / 2;
            this.visit(n - 1, l, l2, d, d2, list);
            this.visit(n - 1, l + (long)n2, l2, d, d2, list);
            this.visit(n - 1, l, l2 + (long)n2, d, d2, list);
            this.visit(n - 1, l + (long)n2, l2 + (long)n2, d, d2, list);
            return;
        }
        list.add(this.section(n, l, l2));
    }

    private LodSection section(int n, long l, long l2) {
        NodeKey nodeKey2 = new NodeKey(n, l, l2);
        return this.cache.computeIfAbsent(nodeKey2, nodeKey -> LodSection.sample(nodeKey, this.config, this.terrain));
    }

    public int invalidateChunk(int chunkX, int chunkZ) {
        long minX = (long) chunkX * 16L;
        long minZ = (long) chunkZ * 16L;
        long maxX = minX + 16L;
        long maxZ = minZ + 16L;
        int removed = 0;
        var iterator = this.cache.entrySet().iterator();
        while (iterator.hasNext()) {
            NodeKey key = iterator.next().getKey();
            long size = this.config.nodeSize(key.level());
            long nodeMaxX = key.originX() + size;
            long nodeMaxZ = key.originZ() + size;
            if (key.originX() < maxX && nodeMaxX > minX
                    && key.originZ() < maxZ && nodeMaxZ > minZ) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private double distanceToNode(int n, long l, long l2, double d, double d2) {
        double d3 = this.config.nodeSize(n);
        double d4 = Math.max(0.0, Math.max((double)l - d, d - ((double)l + d3)));
        double d5 = Math.max(0.0, Math.max((double)l2 - d2, d2 - ((double)l2 + d3)));
        return Math.sqrt(d4 * d4 + d5 * d5);
    }

    public int cachedSections() {
        return this.cache.size();
    }

    public long cachedBytes() {
        long l = 0L;
        for (LodSection lodSection : this.cache.values()) {
            l += (long)lodSection.byteSize();
        }
        return l;
    }
}

