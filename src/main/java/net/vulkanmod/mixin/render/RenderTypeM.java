package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.IndexType;
import com.mojang.blaze3d.buffers.GpuBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.vulkanmod.interfaces.shader.ExtendedRenderPipeline;
import net.vulkanmod.render.engine.VkGpuBuffer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.shader.GraphicsPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * 26.2 moved immediate drawing from RenderType.draw(MeshData) to
 * PreparedRenderType.drawFromBuffer(...). Keep VulkanMod's approach: bind the
 * Vulkan pipeline built from the MC RenderPipeline and issue the draw through
 * VulkanMod's Drawer using the already uploaded VkGpuBuffers.
 */
@Mixin(PreparedRenderType.class)
public class RenderTypeM {

    @Overwrite
    public void drawFromBuffer(GpuBuffer vertexBuffer, GpuBuffer indexBuffer, IndexType indexType,
                               int firstIndex, int vertexCount, int instanceCount) {
        PreparedRenderType self = (PreparedRenderType) (Object) this;
        GraphicsPipeline pipeline = ExtendedRenderPipeline.of(self.pipeline()).getPipeline();

        if (pipeline == null) {
            return;
        }

        Renderer.getInstance().bindGraphicsPipeline(pipeline);

        VkGpuBuffer vertex = (VkGpuBuffer) vertexBuffer;

        if (indexBuffer != null) {
            VkGpuBuffer index = (VkGpuBuffer) indexBuffer;
            Renderer.getDrawer().drawIndexed(vertex.getBuffer(), index.getBuffer(), vertexCount,
                                             indexType == IndexType.INT ? 1 : 0);
        } else {
            // Non-indexed immediate draws are rare here; skip for now.
        }
    }
}
