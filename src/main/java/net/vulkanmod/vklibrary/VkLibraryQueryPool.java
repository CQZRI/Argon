package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.systems.GpuQueryPool;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.LongBuffer;
import java.util.OptionalLong;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

final class VkLibraryQueryPool implements GpuQueryPool {
    private final VkLibraryDevice device;
    private final VkLibraryVulkanContext context;
    private final long[] writes;
    private final int size;
    private long pool;

    VkLibraryQueryPool(VkLibraryDevice device, int size) {
        if (size <= 0) throw new IllegalArgumentException("Query pool size must be positive");
        this.device = device;
        this.context = device.context();
        this.size = size;
        this.writes = new long[size];
        try (MemoryStack stack = stackPush()) {
            VkQueryPoolCreateInfo info = VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                    .queryType(VK_QUERY_TYPE_TIMESTAMP).queryCount(size);
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateQueryPool(context.device(), info, null, out);
            if (result != VK_SUCCESS) throw new IllegalStateException("vkCreateQueryPool failed with VkResult " + result);
            pool = out.get(0);
        }
    }

    void record(VkCommandBuffer command, int index, long serial) {
        checkIndex(index);
        // Keep the 1.1 fallback independent of hostQueryReset. The caller must be outside a pass.
        vkCmdResetQueryPool(command, pool, index, 1);
        vkCmdWriteTimestamp(command, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, pool, index);
        writes[index] = serial;
    }
    @Override public int size() { return size; }
    @Override public OptionalLong getValue(int index) {
        checkIndex(index);
        // A previous value remains visible until the queued reset actually runs.
        if (writes[index] == 0 || !device.encoder().awaitSubmitCompletion(writes[index], 0)) {
            return OptionalLong.empty();
        }
        try (MemoryStack stack = stackPush()) {
            LongBuffer value = stack.mallocLong(1);
            int result = vkGetQueryPoolResults(context.device(), pool, index, 1, value, Long.BYTES,
                    VK_QUERY_RESULT_64_BIT);
            if (result == VK_NOT_READY) return OptionalLong.empty();
            if (result != VK_SUCCESS) throw new IllegalStateException("vkGetQueryPoolResults failed with VkResult " + result);
            return OptionalLong.of(value.get(0));
        }
    }
    @Override public OptionalLong[] getValues(int first, int count) {
        if (first < 0 || count < 0 || first > size - count) throw new IndexOutOfBoundsException();
        OptionalLong[] values = new OptionalLong[count];
        for (int i = 0; i < count; i++) values[i] = getValue(first + i);
        return values;
    }
    private void checkIndex(int index) {
        if (pool == 0) throw new IllegalStateException("Timestamp pool is closed");
        if (index < 0 || index >= size) throw new IndexOutOfBoundsException(index);
    }

    @Override public void close() {
        if (pool == 0) return;
        long retired = pool;
        pool = 0;
        device.defer(() -> vkDestroyQueryPool(context.device(), retired, null));
    }
}
