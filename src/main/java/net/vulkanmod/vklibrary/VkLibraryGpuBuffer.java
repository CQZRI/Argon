package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;

import java.nio.ByteBuffer;
import java.nio.LongBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.vulkan.VK10.*;

/** A directly mappable VkLibrary buffer with explicit Vulkan memory ownership. */
final class VkLibraryGpuBuffer extends GpuBuffer {
    private final VkLibraryDevice device;
    private final VkLibraryVulkanContext context;
    private final long buffer;
    private final long memory;
    private int mappingCount;
    private long mappedAddress;
    private long mappedOffset;
    private long mappedLength;
    private boolean closed;

    VkLibraryGpuBuffer(VkLibraryDevice device, int usage, long size) {
        super(usage, size);
        if (size <= 0) throw new IllegalArgumentException("Buffer size must be positive");
        this.device = device;
        this.context = device.context();
        long createdBuffer = NULL;
        long allocatedMemory = NULL;
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack).sType$Default()
                    .size(size).usage(VkLibraryVk.bufferUsage(usage)).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer out = stack.mallocLong(1);
            check(vkCreateBuffer(context.device(), info, null, out), "vkCreateBuffer");
            createdBuffer = out.get(0);
            VkMemoryRequirements requirements = VkMemoryRequirements.malloc(stack);
            vkGetBufferMemoryRequirements(context.device(), createdBuffer, requirements);
            boolean mapped = (usage & (USAGE_MAP_READ | USAGE_MAP_WRITE)) != 0;
            int requiredMemory = mapped
                    ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                    : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
            // Indirect parameters may be read back by the backend when the device cannot batch indirect
            // draws, and mapped buffers requesting reads obviously are. Uncached host memory makes those
            // reads cost orders of magnitude more than cached memory, so ask for cached in both cases.
            int preferredMemory = mapped && (usage & (USAGE_MAP_READ | USAGE_INDIRECT_PARAMETERS)) != 0
                    ? VK_MEMORY_PROPERTY_HOST_CACHED_BIT : 0;
            VkMemoryAllocateInfo allocation = VkMemoryAllocateInfo.calloc(stack).sType$Default()
                    .allocationSize(requirements.size())
                    .memoryTypeIndex(context.findMemoryType(requirements.memoryTypeBits(), requiredMemory,
                            preferredMemory));
            check(vkAllocateMemory(context.device(), allocation, null, out), "vkAllocateMemory(buffer)");
            allocatedMemory = out.get(0);
            check(vkBindBufferMemory(context.device(), createdBuffer, allocatedMemory, 0), "vkBindBufferMemory");
        } catch (Throwable failure) {
            if (allocatedMemory != NULL) vkFreeMemory(context.device(), allocatedMemory, null);
            if (createdBuffer != NULL) vkDestroyBuffer(context.device(), createdBuffer, null);
            throw failure;
        }
        buffer = createdBuffer;
        memory = allocatedMemory;
    }

    private static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed with VkResult " + result);
    }

    long handle() { return buffer; }
    long memory() { return memory; }

    synchronized void write(long offset, ByteBuffer source) {
        if (closed) throw new IllegalStateException("Buffer is closed");
        if ((usage() & USAGE_MAP_WRITE) == 0) throw new IllegalStateException("Buffer is not host writable");
        int length = source.remaining();
        if (offset < 0 || offset > size() - length) throw new IllegalArgumentException("Write exceeds buffer");
        if (length == 0) return;
        try (GpuBufferSlice.MappedView mapping = map(offset, length, false, true)) {
            mapping.data().put(0, source, source.position(), length);
        }
    }

    @Override public synchronized GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) {
        if (closed) throw new IllegalStateException("Buffer is closed");
        if (!read && !write) throw new IllegalArgumentException("At least read or write must be requested");
        if (read && (usage() & USAGE_MAP_READ) == 0) throw new IllegalStateException("Buffer is not readable");
        if (write && (usage() & USAGE_MAP_WRITE) == 0) throw new IllegalStateException("Buffer is not writable");
        if (offset < 0 || length <= 0 || offset > size() - length) throw new IllegalArgumentException("Invalid mapped range");
        if (length > Integer.MAX_VALUE) throw new IllegalArgumentException("Mappings larger than 2 GiB are unsupported");
        if (mappingCount != 0) throw new IllegalStateException("Concurrent mappings of one buffer are unsupported");
        try (MemoryStack stack = stackPush()) {
            PointerBuffer pointer = stack.mallocPointer(1);
            check(vkMapMemory(context.device(), memory, offset, length, 0, pointer), "vkMapMemory");
            mappingCount = 1;
            mappedAddress = pointer.get(0);
            mappedOffset = offset;
            mappedLength = length;
            ByteBuffer data = MemoryUtil.memByteBuffer(pointer.get(0), (int)length);
            AtomicBoolean released = new AtomicBoolean();
            return new GpuBufferSlice.MappedView(new GpuBufferSlice(this, offset, length), data, () -> {
                if (released.compareAndSet(false, true)) unmap();
            });
        }
    }

    // A mapped subrange may not cover the indirect parameters. Keep unmap out of the copy.
    synchronized long copyMapped(long offset, long bytes, VkLibraryCommandEncoder encoder) {
        long relative = offset - mappedOffset;
        if (mappingCount == 0 || relative < 0 || bytes <= 0 || bytes > Integer.MAX_VALUE || relative > mappedLength - bytes) {
            return 0L;
        }
        long destination = encoder.readbackScratch((int) bytes);
        MemoryUtil.memCopy(mappedAddress + relative, destination, bytes);
        return destination;
    }

    private synchronized void unmap() {
        if (mappingCount == 0) return;
        mappedAddress = mappedOffset = mappedLength = 0;
        vkUnmapMemory(context.device(), memory);
        mappingCount = 0;
    }

    @Override public synchronized boolean isClosed() { return closed; }

    @Override public synchronized void close() {
        if (closed) return;
        if (mappingCount != 0) throw new IllegalStateException("Cannot close a mapped buffer");
        closed = true;
        device.invalidateDescriptorCache(buffer);
        device.defer(this::destroyNow);
    }

    private void destroyNow() {
        vkDestroyBuffer(context.device(), buffer, null);
        vkFreeMemory(context.device(), memory, null);
    }
}
