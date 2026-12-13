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
    public ByteBuffer allocateCpu(long size, long alignment, long lifetime, long flags) {
        return MemoryUtil.memAlloc((int) size);
    }

    @Override
    public GpuBufferSlice.MappedView allocateStaging(long size, long alignment, int usage, long lifetime, long flags) {
        return this.allocateMapped(size, usage);
    }

    @Override
    public GpuBufferSlice allocateGpu(long size, long alignment, int usage, long lifetime, long flags) {
        return this.device.createBuffer((java.util.function.Supplier<String>) null, usage, size).slice();
    }

    @Override
    public GpuBufferSlice.MappedView allocateGpuMapped(long size, long alignment, int usage, long lifetime, long flags) {
        return this.allocateMapped(size, usage);
    }

    @Override
    public GpuBufferSlice uploadStaging(List<ByteBuffer> data, long alignment, int usage, long lifetime, long flags) {
        GpuBuffer buffer = this.device.createBuffer((java.util.function.Supplier<String>) null, usage, data.get(0).remaining());
        ByteBuffer dst = buffer.map(true, false).data();
        data.forEach(dst::put);
        dst.flip();
        return buffer.slice();
    }

    @Override
    public GpuBufferSlice uploadGpu(List<ByteBuffer> data, long alignment, int usage, long lifetime, long flags) {
        return this.uploadStaging(data, alignment, usage, lifetime, flags);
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
        GpuBuffer buffer = this.device.createBuffer((java.util.function.Supplier<String>) null, usage, size);
        return buffer.map(true, false);
    }
}
