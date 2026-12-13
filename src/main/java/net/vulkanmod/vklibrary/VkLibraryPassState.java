package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.systems.RenderPass;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/** One pass owns its state. Before begin, setters only replace pending values. */
final class VkLibraryPassState {
    private int scissorX, scissorY, scissorWidth, scissorHeight;
    private int viewportX, viewportY, viewportWidth, viewportHeight;
    private long[] vertexBindings;
    private int vertexMask;
    private long indexBuffer;
    private int indexType = -1;
    private VkCommandBuffer commandBuffer;
    private boolean externalCommands;

    VkLibraryPassState(RenderPass.RenderArea area, int width, int height) {
        viewportWidth = width;
        viewportHeight = height;
        scissorX = area.x();
        scissorY = area.y();
        scissorWidth = area.width();
        scissorHeight = area.height();
    }

    void begin(VkCommandBuffer command, MemoryStack stack) {
        commandBuffer = command;
        recordViewport(stack);
        recordScissor(stack);
        for (int mask = vertexMask; mask != 0; mask &= mask - 1) {
            int slot = Integer.numberOfTrailingZeros(mask);
            recordVertexBuffer(stack, slot);
        }
        if (indexType >= 0) vkCmdBindIndexBuffer(command, indexBuffer, 0, indexType);
    }

    // A mod can keep the raw handle and record state changes at any time after exposure.
    void allowExternalCommands() {
        externalCommands = true;
    }

    void viewport(int x, int y, int width, int height) {
        if (!externalCommands && viewportX == x && viewportY == y
                && viewportWidth == width && viewportHeight == height) return;
        viewportX = x;
        viewportY = y;
        viewportWidth = width;
        viewportHeight = height;
        if (commandBuffer != null) {
            try (MemoryStack stack = stackPush()) { recordViewport(stack); }
        }
    }

    void scissor(int x, int y, int width, int height) {
        if (!externalCommands && scissorX == x && scissorY == y
                && scissorWidth == width && scissorHeight == height) return;
        scissorX = x;
        scissorY = y;
        scissorWidth = width;
        scissorHeight = height;
        if (commandBuffer != null) {
            try (MemoryStack stack = stackPush()) { recordScissor(stack); }
        }
    }

    void vertexBuffer(int slot, long handle, long offset) {
        if (slot < 0 || slot >= RenderPass.MAX_VERTEX_BUFFERS) {
            throw new IllegalArgumentException("Vertex buffer slot " + slot + " out of range");
        }
        if (vertexBindings == null) vertexBindings = new long[RenderPass.MAX_VERTEX_BUFFERS * 2];
        int at = slot * 2;
        if (!externalCommands && (vertexMask & (1 << slot)) != 0
                && vertexBindings[at] == handle && vertexBindings[at + 1] == offset) return;
        vertexBindings[at] = handle;
        vertexBindings[at + 1] = offset;
        vertexMask |= 1 << slot;
        if (commandBuffer != null) {
            try (MemoryStack stack = stackPush()) { recordVertexBuffer(stack, slot); }
        }
    }

    void indexBuffer(long handle, int type) {
        if (!externalCommands && indexBuffer == handle && indexType == type) return;
        indexBuffer = handle;
        indexType = type;
        if (commandBuffer != null) vkCmdBindIndexBuffer(commandBuffer, handle, 0, type);
    }

    private void recordVertexBuffer(MemoryStack stack, int slot) {
        int at = slot * 2;
        vkCmdBindVertexBuffers(commandBuffer, slot, stack.longs(vertexBindings[at]), stack.longs(vertexBindings[at + 1]));
    }

    private void recordViewport(MemoryStack stack) {
        var viewport = org.lwjgl.vulkan.VkViewport.calloc(1, stack).x(viewportX).y(viewportY)
                .width(viewportWidth).height(viewportHeight).minDepth(0).maxDepth(1);
        vkCmdSetViewport(commandBuffer, 0, viewport);
    }

    private void recordScissor(MemoryStack stack) {
        var rect = org.lwjgl.vulkan.VkRect2D.calloc(1, stack);
        rect.offset().set(scissorX, scissorY);
        rect.extent().set(scissorWidth, scissorHeight);
        vkCmdSetScissor(commandBuffer, 0, rect);
    }
}
