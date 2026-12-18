package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.TransientMemory;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class VkLibraryTransientMemory implements TransientMemory {
    // One bounded, lazily allocated CPU arena per submit slot. Large/overflow
    // allocations still retire with the submission rather than increasing the high-water mark.
    private static final int CPU_ARENA_BYTES = 256 * 1024;
    private static final long BLOCK_SIZE = 16L * 1024L * 1024L;
    private static final int ALL_GPU_USAGES = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_COPY_SRC
            | GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_UNIFORM
            | GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER | GpuBuffer.USAGE_INDIRECT_PARAMETERS;
    private static final Runnable NOOP = () -> {};

    private final VkLibraryDevice device;
    private final VkLibraryCommandEncoder encoder;
    private ByteBuffer cpuArena;
    private int cpuOffset;
    private List<ByteBuffer> cpuAllocations = new ArrayList<>();
    private final List<MappedBlock> mappedBlocks = new ArrayList<>();
    private final List<GpuBlock> gpuBlocks = new ArrayList<>();
    private int mappedBlockIndex = -1;
    private int gpuBlockIndex = -1;

    private static final class MappedBlock implements Block {
        final VkLibraryGpuBuffer buffer;
        final GpuBufferSlice.MappedView mapping;
        long offset;

        @Override public long capacity() { return buffer.size(); }

        MappedBlock(VkLibraryGpuBuffer buffer, GpuBufferSlice.MappedView mapping) {
            this.buffer = buffer;
            this.mapping = mapping;
        }
    }

    private static final class GpuBlock implements Block {
        final VkLibraryGpuBuffer buffer;
        long offset;

        @Override public long capacity() { return buffer.size(); }

        GpuBlock(VkLibraryGpuBuffer buffer) {
            this.buffer = buffer;
        }
    }

    static final class Retired implements AutoCloseable {
        private final List<ByteBuffer> cpuAllocations;

        Retired(List<ByteBuffer> cpuAllocations) {
            this.cpuAllocations = cpuAllocations;
        }

        @Override public void close() {
            for (ByteBuffer allocation : cpuAllocations) MemoryUtil.memFree(allocation);
        }
    }

    VkLibraryTransientMemory(VkLibraryDevice device, VkLibraryCommandEncoder encoder) {
        this.device = device;
        this.encoder = encoder;
    }

    @Override public ByteBuffer allocateCpu(long size, long alignment, long minimumAllocation, long elementSize) {
        if (size < 0 || size > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid CPU allocation size");
        long boundary = Math.max(1, alignment);
        if (size > 0 && size <= CPU_ARENA_BYTES && boundary <= CPU_ARENA_BYTES) {
            if (cpuArena == null) cpuArena = MemoryUtil.memAlloc(CPU_ARENA_BYTES);
            long base = MemoryUtil.memAddress(cpuArena);
            long start = alignUp(base + cpuOffset, boundary);
            long offset = start - base;
            size = fitAllocation(size, minimumAllocation, elementSize, CPU_ARENA_BYTES - offset);
            if (offset <= CPU_ARENA_BYTES - size) {
                cpuOffset = (int) (offset + size);
                return MemoryUtil.memByteBuffer(start, (int) size);
            }
        }

        // Retain the original pointer for memFree, even if the returned view starts later.
        long bytes = Math.addExact(Math.max(1, size), boundary - 1);
        ByteBuffer allocation = MemoryUtil.memAlloc(Math.toIntExact(bytes));
        cpuAllocations.add(allocation);
        long address = alignUp(MemoryUtil.memAddress(allocation), boundary);
        return MemoryUtil.memByteBuffer(address, (int) size);
    }

    @Override public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage,
                                                               long minimumAllocation, long elementSize) {
        return allocateMapped(size, alignment, minimumAllocation, elementSize);
    }

    @Override public GpuBufferSlice allocateGpu(long size, long alignment, int usage,
                                                long minimumAllocation, long elementSize) {
        return allocateDeviceLocal(size, alignment, minimumAllocation, elementSize);
    }

    @Override public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage,
                                                                 long minimumAllocation, long elementSize) {
        return allocateMapped(size, alignment, minimumAllocation, elementSize);
    }

    @Override public GpuBufferSlice uploadStaging(List<ByteBuffer> sources, long alignment, int usage,
                                                  long minimumAllocation, long elementSize) {
        return uploadMapped(sources, alignment, minimumAllocation, elementSize);
    }

    GpuBufferSlice uploadStaging(ByteBuffer source, long alignment) {
        GpuBufferSlice.MappedView allocation = allocateMapped(source.remaining(), alignment, source.remaining(), 1);
        // Absolute bulk copy accepts heap, direct and read-only sources without advancing them.
        allocation.data().put(0, source, source.position(), source.remaining());
        return allocation.slice();
    }

    @Override public GpuBufferSlice uploadGpu(List<ByteBuffer> sources, long alignment, int usage,
                                              long minimumAllocation, long elementSize) {
        GpuBufferSlice staging = uploadMapped(sources, alignment, minimumAllocation, elementSize);
        GpuBufferSlice destination = allocateDeviceLocal(staging.length(), alignment);
        encoder.copyToBuffer(staging, destination);
        return destination;
    }

    @Override public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> sources, long alignment, int usage) {
        List<GpuBufferSlice> result = new ArrayList<>(sources.size());
        for (ByteBuffer source : sources) result.add(uploadStaging(source, alignment));
        return result;
    }

    @Override public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> sources, long alignment, int usage) {
        List<GpuBufferSlice> result = new ArrayList<>(sources.size());
        for (ByteBuffer source : sources) {
            GpuBufferSlice staging = uploadStaging(source, alignment);
            GpuBufferSlice destination = allocateDeviceLocal(staging.length(), alignment);
            encoder.copyToBuffer(staging, destination);
            result.add(destination);
        }
        return result;
    }

    // Only the unused suffix is eligible. A large upload must not strand smaller blocks
    // or allocate another oversized block every time the same submit slot is recycled.
    private interface Block {
        long capacity();
    }

    private static <B extends Block> B takeBlock(List<B> blocks, int next, long size) {
        for (int i = next; i < blocks.size(); i++) {
            B block = blocks.get(i);
            if (block.capacity() < size) continue;
            if (i != next) Collections.swap(blocks, next, i);
            return block;
        }
        return null;
    }

    // 26.2 may use the tail of a block for fewer whole elements when the caller
    // permits a partial allocation. A full-size request is never truncated.
    private static long fitAllocation(long size, long minimumAllocation, long elementSize, long available) {
        if (available >= size || available <= 0 || available < minimumAllocation || elementSize <= 0) return size;
        long whole = available - available % elementSize;
        return whole > 0 && whole >= minimumAllocation ? whole : size;
    }

    private GpuBufferSlice.MappedView allocateMapped(long size, long alignment, long minimumAllocation, long elementSize) {
        if (size <= 0 || size > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid mapped allocation size");
        long requiredAlignment = Math.max(1, alignment);
        MappedBlock block = mappedBlockIndex < 0 ? null : mappedBlocks.get(mappedBlockIndex);
        long offset = block == null ? 0 : alignUp(block.offset, requiredAlignment);
        if (block != null && size <= BLOCK_SIZE) {
            size = fitAllocation(size, minimumAllocation, elementSize, block.buffer.size() - offset);
        }
        if (block == null || size > block.buffer.size() - offset) {
            int nextIndex = mappedBlockIndex + 1;
            block = takeBlock(mappedBlocks, nextIndex, size);
            if (block == null) {
                long capacity = Math.max(BLOCK_SIZE, alignUp(size, requiredAlignment));
                VkLibraryGpuBuffer buffer = (VkLibraryGpuBuffer)device.createBuffer(
                        () -> "VkLibrary transient mapped block",
                        ALL_GPU_USAGES | GpuBuffer.USAGE_MAP_WRITE, capacity);
                try {
                    block = new MappedBlock(buffer, buffer.map(false, true));
                } catch (RuntimeException | Error failure) {
                    buffer.close();
                    throw failure;
                }
                mappedBlocks.add(nextIndex, block);
            }
            mappedBlockIndex = nextIndex;
            offset = 0;
        }
        block.offset = offset + size;
        ByteBuffer data = MemoryUtil.memByteBuffer(
                MemoryUtil.memAddress(block.mapping.data()) + offset, (int)size);
        return new GpuBufferSlice.MappedView(block.buffer.slice(offset, size), data, NOOP);
    }

    private GpuBufferSlice allocateDeviceLocal(long size, long alignment) {
        return allocateDeviceLocal(size, alignment, size, 1);
    }

    private GpuBufferSlice allocateDeviceLocal(long size, long alignment, long minimumAllocation, long elementSize) {
        if (size <= 0) throw new IllegalArgumentException("Invalid GPU allocation size");
        long requiredAlignment = Math.max(1, alignment);
        GpuBlock block = gpuBlockIndex < 0 ? null : gpuBlocks.get(gpuBlockIndex);
        long offset = block == null ? 0 : alignUp(block.offset, requiredAlignment);
        if (block != null && size <= BLOCK_SIZE) {
            size = fitAllocation(size, minimumAllocation, elementSize, block.buffer.size() - offset);
        }
        if (block == null || size > block.buffer.size() - offset) {
            int nextIndex = gpuBlockIndex + 1;
            block = takeBlock(gpuBlocks, nextIndex, size);
            if (block == null) {
                long capacity = Math.max(BLOCK_SIZE, alignUp(size, requiredAlignment));
                VkLibraryGpuBuffer buffer = (VkLibraryGpuBuffer)device.createBuffer(
                        () -> "VkLibrary transient GPU block", ALL_GPU_USAGES, capacity);
                block = new GpuBlock(buffer);
                gpuBlocks.add(nextIndex, block);
            }
            gpuBlockIndex = nextIndex;
            offset = 0;
        }
        block.offset = offset + size;
        return block.buffer.slice(offset, size);
    }

    private GpuBufferSlice uploadMapped(List<ByteBuffer> sources, long alignment,
                                        long minimumAllocation, long elementSize) {
        long boundary = Math.max(1, alignment);
        long size = 0;
        for (ByteBuffer source : sources) {
            size = alignUp(Math.addExact(size, source.remaining()), boundary);
        }
        GpuBufferSlice.MappedView allocation = allocateMapped(size, boundary, minimumAllocation, elementSize);
        ByteBuffer destination = allocation.data();
        long offset = 0;
        for (ByteBuffer source : sources) {
            if (offset >= destination.capacity()) break;
            int length = Math.min(source.remaining(), destination.capacity() - (int) offset);
            destination.put((int) offset, source, source.position(), length);
            offset = alignUp(offset + length, boundary);
        }
        return allocation.slice();
    }

    Retired retire() {
        if (cpuAllocations.isEmpty()) return null;
        Retired retired = new Retired(cpuAllocations);
        cpuAllocations = new ArrayList<>();
        return retired;
    }

    void recycle() {
        // The owning slot has waited on its fence and completed all deferred callbacks.
        cpuOffset = 0;
        // The first allocation from each selected block starts at zero.
        mappedBlockIndex = gpuBlockIndex = -1;
    }

    void destroy() {
        if (cpuArena != null) {
            MemoryUtil.memFree(cpuArena);
            cpuArena = null;
            cpuOffset = 0;
        }
        Retired retired = retire();
        if (retired != null) retired.close();
        for (MappedBlock block : mappedBlocks) block.mapping.close();
        for (MappedBlock block : mappedBlocks) block.buffer.close();
        for (GpuBlock block : gpuBlocks) block.buffer.close();
        mappedBlocks.clear();
        gpuBlocks.clear();
        mappedBlockIndex = gpuBlockIndex = -1;
    }

    private static long alignUp(long value, long alignment) {
        long remainder = value % alignment;
        return remainder == 0 ? value : Math.addExact(value, alignment - remainder);
    }
}
