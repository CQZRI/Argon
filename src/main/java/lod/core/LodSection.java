/*
 * Decompiled with CFR 0.152.
 */
package lod.core;

import lod.core.Config;
import lod.core.NodeKey;
import lod.core.TerrainSource;

public final class LodSection {
    public final NodeKey key;
    private final short[] heights;
    private final int[] colors;

    private LodSection(NodeKey nodeKey, short[] sArray, int[] nArray) {
        this.key = nodeKey;
        this.heights = sArray;
        this.colors = nArray;
    }

    public static LodSection sample(NodeKey nodeKey, Config config, TerrainSource terrainSource) {
        int n = config.samplesPerNode;
        int n2 = config.sampleSpacing(nodeKey.level());
        short[] sArray = new short[n * n];
        int[] nArray = new int[n * n];
        for (int i = 0; i < n; ++i) {
            int n3 = (int)(nodeKey.originZ() + (long)(i * n2) + (long)(n2 / 2));
            for (int j = 0; j < n; ++j) {
                int n4 = (int)(nodeKey.originX() + (long)(j * n2) + (long)(n2 / 2));
                int n5 = terrainSource.height(n4, n3);
                sArray[i * n + j] = (short)n5;
                nArray[i * n + j] = terrainSource.surfaceColor(n4, n3, n5);
            }
        }
        return new LodSection(nodeKey, sArray, nArray);
    }

    public void copySamples(short[] sArray, int[] nArray) {
        System.arraycopy(this.heights, 0, sArray, 0, this.heights.length);
        System.arraycopy(this.colors, 0, nArray, 0, this.colors.length);
    }

    public int samplesPerSide() {
        return (int)Math.sqrt(this.heights.length);
    }

    public int height(int n, int n2) {
        return this.heights[n2 * this.samplesPerSide() + n];
    }

    public int color(int n, int n2) {
        return this.colors[n2 * this.samplesPerSide() + n];
    }

    public int byteSize() {
        return this.heights.length * 2 + this.colors.length * 4;
    }
}

