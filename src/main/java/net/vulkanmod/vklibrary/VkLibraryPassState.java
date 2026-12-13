package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.systems.RenderPass;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * render pass 的固定管线状态。
 *
 * <p>旧实现把同一份状态存了两遍：pass 未开始时写进 {@code pending*} 字段、开始后直接调
 * {@code vkCmd*}，于是每个 setter 都是 {@code if (begun) {...} else {...}} 的双路径，
 * 两条路径的字段和命令必须人工保持同步，漏一处就是画错。
 *
 * <p>这里只保留一份状态：setter 永远只写字段，{@link #begin} 时统一回放一次，
 * 之后每次 setter 立即下发。录制状态由 {@code commandBuffer != null} 表示，
 * 不再需要调用方判断 {@code begun}。
 */
final class VkLibraryPassState {
    private final int[] scissor = new int[4];
    private final long[] vertexBuffers = new long[RenderPass.MAX_VERTEX_BUFFERS];
    private final long[] vertexOffsets = new long[RenderPass.MAX_VERTEX_BUFFERS];
    private int vertexMask;
    private long indexBuffer;
    private int indexType = -1;
    private VkCommandBuffer commandBuffer;

    VkLibraryPassState(int x, int y, int width, int height) {
        scissor[0] = x;
        scissor[1] = y;
        scissor[2] = width;
        scissor[3] = height;
    }

    /** 命令缓冲区已进入 render pass：回放积压状态，之后的 setter 立即下发。 */
    void begin(VkCommandBuffer commandBuffer) {
        this.commandBuffer = commandBuffer;
        recordScissor();
        if (vertexMask != 0) {
            try (MemoryStack stack = stackPush()) {
                for (int slot = 0; slot < vertexBuffers.length; slot++) {
                    if ((vertexMask & (1 << slot)) == 0) continue;
                    vkCmdBindVertexBuffers(commandBuffer, slot,
                            stack.longs(vertexBuffers[slot]), stack.longs(vertexOffsets[slot]));
                }
            }
            vertexMask = 0;
        }
        if (indexType >= 0) {
            vkCmdBindIndexBuffer(commandBuffer, indexBuffer, 0, indexType);
            indexType = -1;
        }
    }

    /** pass 结束：停止下发，但保留状态字段（同一 pass 对象不会被复用，保留便于诊断）。 */
    void end() {
        commandBuffer = null;
    }

    void viewport(int width, int height) {
        if (commandBuffer == null) return;
        try (MemoryStack stack = stackPush()) {
            org.lwjgl.vulkan.VkViewport.Buffer viewports = org.lwjgl.vulkan.VkViewport.calloc(1, stack)
                    .x(0).y(0).width(width).height(height).minDepth(0).maxDepth(1);
            vkCmdSetViewport(commandBuffer, 0, viewports);
        }
    }

    void scissor(int x, int y, int width, int height) {
        scissor[0] = x;
        scissor[1] = y;
        scissor[2] = width;
        scissor[3] = height;
        recordScissor();
    }

    void vertexBuffer(int slot, long handle, long offset) {
        if (slot < 0 || slot >= vertexBuffers.length) {
            throw new IllegalArgumentException("Vertex buffer slot " + slot + " out of range");
        }
        vertexBuffers[slot] = handle;
        vertexOffsets[slot] = offset;
        if (commandBuffer == null) {
            vertexMask |= 1 << slot;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            vkCmdBindVertexBuffers(commandBuffer, slot, stack.longs(handle), stack.longs(offset));
        }
    }

    void indexBuffer(long handle, int type) {
        indexBuffer = handle;
        indexType = type;
        if (commandBuffer != null) {
            vkCmdBindIndexBuffer(commandBuffer, handle, 0, type);
            indexType = -1;
        }
    }

    private void recordScissor() {
        if (commandBuffer == null) return;
        try (MemoryStack stack = stackPush()) {
            org.lwjgl.vulkan.VkRect2D.Buffer rect = org.lwjgl.vulkan.VkRect2D.calloc(1, stack);
            rect.offset().set(scissor[0], scissor[1]);
            rect.extent().set(scissor[2], scissor[3]);
            vkCmdSetScissor(commandBuffer, 0, rect);
        }
    }
}
