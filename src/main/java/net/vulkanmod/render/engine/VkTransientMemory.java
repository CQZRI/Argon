package net.vulkanmod.render.engine;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.systems.TransientMemory;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

public class VkTransientMemory implements TransientMemory {
    private final VkGpuDevice device;

    public VkTransientMemory(VkGpuDevice device) {
        this.device = device;
    }

    @Override
    public ByteBuffer allocateCpu(long size, long alignment, long minimumAllocation, long elementSize) {
        return MemoryUtil.memAlloc((int) size);
    }

    @Override
    public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
        return this.allocateMapped(size, usage);
    }

    @Override
    public GpuBufferSlice allocateGpu(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
        return this.device.createBuffer((java.util.function.Supplier<String>) null, usage, size).slice();
    }

    @Override
    public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage, long minimumAllocation, long elementSize) {
        return this.allocateMapped(size, usage);
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment, int usage, long minimumAllocation, long elementSize) {
        long stride = Math.max(1L, alignment);
        long size = 0;
        for (ByteBuffer source : data) {
            size = Math.addExact(size, source.remaining());
            size = Math.addExact(size, (stride - size % stride) % stride);
        }
        try (GpuBufferSlice.MappedView mapped = allocateMapped(size, usage | GpuBuffer.USAGE_COPY_SRC)) {
            long offset = 0;
            for (ByteBuffer source : data) {
                mapped.data().put(Math.toIntExact(offset), source, source.position(), source.remaining());
                offset += source.remaining();
                offset += (stride - offset % stride) % stride;
            }
            return mapped.slice();
        }
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment, int usage, long minimumAllocation, long elementSize) {
        return this.uploadStaging(data, alignment, usage, minimumAllocation, elementSize);
    }

    @Override
    public List<GpuBufferSlice> multiUploadStaging(List<ByteBuffer> data, long alignment, int usage) {
        List<GpuBufferSlice> slices = new ArrayList<>(data.size());
        for (ByteBuffer buffer : data) {
            slices.add(this.uploadStaging(List.of(buffer), alignment, usage, 0L, 0L));
        }
        return slices;
    }

    @Override
    public List<GpuBufferSlice> multiUploadGpu(List<ByteBuffer> data, long alignment, int usage) {
        return this.multiUploadStaging(data, alignment, usage);
    }

    private GpuBufferSlice.MappedView allocateMapped(long size, int usage) {
        GpuBuffer buffer = this.device.createBuffer(null, usage | GpuBuffer.USAGE_MAP_WRITE, size);
        return buffer.map(false, true);
    }
}
