/*
 * Decompiled with CFR 0.152.
 */
package lod.core;

public final class Config {
    public final int samplesPerNode;
    public final int maxLevel;
    public final double[] subdivideBelow;
    public final double maxDistance;

    public Config(int n, int n2, double[] dArray, double d) {
        if (Integer.bitCount(n) != 1) {
            throw new IllegalArgumentException("samplesPerNode must be a power of two: " + n);
        }
        if (dArray.length != n2 + 1) {
            throw new IllegalArgumentException("subdivideBelow needs maxLevel+1 entries");
        }
        for (int i = 1; i <= n2; ++i) {
            if (!(dArray[i] < dArray[i - 1])) continue;
            throw new IllegalArgumentException("subdivideBelow must be non-decreasing");
        }
        if (dArray[n2] >= d) {
            throw new IllegalArgumentException("top level would always split; keep subdivideBelow[top] < maxDistance");
        }
        this.samplesPerNode = n;
        this.maxLevel = n2;
        this.subdivideBelow = dArray;
        this.maxDistance = d;
    }

    public int sampleSpacing(int n) {
        return 1 << n;
    }

    public int nodeSize(int n) {
        return this.samplesPerNode * this.sampleSpacing(n);
    }

    public int rootLevel() {
        int n;
        for (n = 0; n < this.maxLevel && (double)this.nodeSize(n) < 2.0 * this.maxDistance; ++n) {
        }
        return n;
    }
}

