package lod.mc;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * 零拷贝上传环（Java 侧）。
 *
 * <p>这块内存由 Rust 侧 {@code lr_init} 里的 {@code Box<[u8]>} 分配，裸指针经 InitCfg 回填；
 * 本类用 {@code MemorySegment.ofAddress} 直接写，不经 FFM 拷贝。写完后
 * {@link #publish(int, int)} 调 {@code lr_flush} 通知 Rust 上传线程，
 * Rust 消费到哪就通过返回值（{@code consumed_cursor}）告诉 Java 可以覆盖到哪。
 *
 * <p>单生产者（渲染线程）单消费者（Rust 上传线程）。
 */
public final class ZeroCopyUploadRing {
    private final MemorySegment segment;
    private final int capacity;
    /** 已写入的总字节数（单调递增，环位置 = written % capacity）。 */
    private long written;
    /** Rust 已消费的总字节数（来自 lr_flush 的返回值）。 */
    private long consumed;

    public ZeroCopyUploadRing(long pointer, int capacity) {
        if (pointer == 0L || capacity <= 0) {
            throw new IllegalArgumentException("invalid ring " + pointer + "/" + capacity);
        }
        this.capacity = capacity;
        this.segment = MemorySegment.ofAddress(pointer).reinterpret(capacity);
    }

    public int capacity() {
        return capacity;
    }

    /** 已用字节数（written - consumed）。 */
    public long used() {
        return written - consumed;
    }

    /**
     * 预留 {@code len} 字节，返回环内偏移；空间不足返回 -1。
     *
     * <p>记录不跨环尾：放不下时浪费尾部剩余空间跳到下一圈开头。
     */
    public int claim(int len) {
        if (len <= 0 || len > capacity) {
            return -1;
        }
        if (written - consumed + len > capacity) {
            return -1;
        }
        int offset = (int) (written % capacity);
        if (offset + len > capacity) {
            // 跳到下一圈开头
            written += capacity - offset;
            if (written - consumed + len > capacity) {
                return -1;
            }
            offset = 0;
        }
        written += len;
        return offset;
    }

    /** 取 ring 内 [offset, offset+len) 的视图，供直接写入。 */
    public MemorySegment slice(int offset, int len) {
        return segment.asSlice(offset, len);
    }

    /** 发布 [offset, offset+len) 给 Rust 消费；返回已消费游标。 */
    public long publish(int offset, int len) {
        long cursor = RustFrame.flush(offset, len);
        updateConsumed(cursor);
        return consumed;
    }

    /** 刷新已消费游标（可在空闲时调用 lr_flush(0,0) 之类的现状，此处只更新本地记录）。 */
    public void updateConsumed(long cursor) {
        if (cursor > consumed) {
            consumed = cursor;
        }
    }

    /** 便捷写入：一段连续字节（<16 字节的小头等）。 */
    public void putInt(int offset, int value) {
        segment.set(ValueLayout.JAVA_INT_UNALIGNED, offset, value);
    }
}
