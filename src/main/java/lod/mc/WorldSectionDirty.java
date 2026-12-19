package lod.mc;

/**
 * 16³ section 脏区增量跟踪。
 *
 * <p>比较相邻两次 32³ 世界快照（{@link WorldFrame.Snapshot#voxels()}），只把体素发生变化的
 * 16³ section 标脏。脏区索引与 Rust 侧约定一致：
 * {@code index = (sectionY * perAxis + sectionZ) * perAxis + sectionX}，其中
 * {@code perAxis = size / 16}。
 */
public final class WorldSectionDirty {
    public static final int SECTION = 16;

    private final int size;
    private final int perAxis;
    private final boolean[] dirty;
    private int count;

    public WorldSectionDirty(int size) {
        if (size <= 0 || size % SECTION != 0) {
            throw new IllegalArgumentException("snapshot size must be a multiple of 16: " + size);
        }
        this.size = size;
        this.perAxis = size / SECTION;
        this.dirty = new boolean[perAxis * perAxis * perAxis];
    }

    public int sectionCount() {
        return dirty.length;
    }

    public int sectionIndex(int sx, int sy, int sz) {
        return (sy * perAxis + sz) * perAxis + sx;
    }

    public void mark(int sx, int sy, int sz) {
        markIndex(sectionIndex(sx, sy, sz));
    }

    public void markIndex(int index) {
        if (index < 0 || index >= dirty.length) {
            return;
        }
        if (!dirty[index]) {
            dirty[index] = true;
            count++;
        }
    }

    public void markAll() {
        for (int i = 0; i < dirty.length; i++) {
            if (!dirty[i]) {
                dirty[i] = true;
                count++;
            }
        }
    }

    public boolean isEmpty() {
        return count == 0;
    }

    /** 取出并清空全部脏区（section 索引数组）。 */
    public int[] drain() {
        if (count == 0) {
            return new int[0];
        }
        int[] out = new int[count];
        int n = 0;
        for (int i = 0; i < dirty.length; i++) {
            if (dirty[i]) {
                out[n++] = i;
                dirty[i] = false;
            }
        }
        count = 0;
        return out;
    }

    /**
     * 比较两份体素数组，把发生变化的 16³ section 标脏。
     *
     * @return 是否有变化
     */
    public boolean diff(short[] previous, short[] next) {
        if (previous == null || next == null || previous.length != next.length) {
            markAll();
            return true;
        }
        boolean changed = false;
        for (int sy = 0; sy < perAxis; sy++) {
            for (int sz = 0; sz < perAxis; sz++) {
                for (int sx = 0; sx < perAxis; sx++) {
                    if (sectionChanged(previous, next, sx, sy, sz)) {
                        mark(sx, sy, sz);
                        changed = true;
                    }
                }
            }
        }
        return changed;
    }

    private boolean sectionChanged(short[] a, short[] b, int sx, int sy, int sz) {
        int x0 = sx * SECTION;
        int y0 = sy * SECTION;
        int z0 = sz * SECTION;
        for (int y = y0; y < y0 + SECTION; y++) {
            for (int z = z0; z < z0 + SECTION; z++) {
                int row = (y * size + z) * size + x0;
                for (int x = 0; x < SECTION; x++) {
                    if (a[row + x] != b[row + x]) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
