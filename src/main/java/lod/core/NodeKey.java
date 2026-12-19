/*
 * Decompiled with CFR 0.152.
 */
package lod.core;

public record NodeKey(int level, long originX, long originZ) {
    public static NodeKey align(int n, int n2, long l, long l2) {
        long l3 = Math.floorDiv(l, n2) * (long)n2;
        long l4 = Math.floorDiv(l2, n2) * (long)n2;
        return new NodeKey(n, l3, l4);
    }
}

