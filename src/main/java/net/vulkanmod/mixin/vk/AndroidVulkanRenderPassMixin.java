package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuBuffer;
import com.mojang.blaze3d.vulkan.VulkanRenderPass;
import com.mojang.blaze3d.vulkan.VulkanRenderPipeline;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkDescriptorPoolCreateInfo;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.lwjgl.vulkan.VkDescriptorSetAllocateInfo;
import org.lwjgl.vulkan.VkDrawIndexedIndirectCommand;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.LongBuffer;
import java.util.HashMap;
import java.util.Map;

/**
 * Mali 无 VK_KHR_push_descriptor / multiDrawIndirect：
 * - push descriptor 转成描述符池分配 + vkUpdateDescriptorSets + vkCmdBindDescriptorSets
 * - drawIndexedIndirect 的 drawCount>1 拆成单次调用循环
 */
@Mixin(VulkanRenderPass.class)
public abstract class AndroidVulkanRenderPassMixin {

    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private VkCommandBuffer commandBuffer;
    @Shadow protected VulkanRenderPipeline pipeline;

    private long vkmod$pool = 0L;
    private long vkmod$set = 0L;

    @Redirect(
            method = "pushDescriptors",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/KHRPushDescriptor;vkCmdPushDescriptorSetKHR(Lorg/lwjgl/vulkan/VkCommandBuffer;IJLorg/lwjgl/vulkan/VkWriteDescriptorSet$Buffer;)V")
    )
    private void vkmod$emuPush(VkCommandBuffer cmd, int bindPoint, long pipelineLayout, int set, VkWriteDescriptorSet.Buffer writes) {
        VkDevice vkDevice = this.device.vkDevice();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (vkmod$set == 0L) {
                Map<Integer, Integer> counts = new HashMap<>();
                for (int i = 0; i < writes.limit(); i++) {
                    VkWriteDescriptorSet w = writes.get(i);
                    counts.merge(w.descriptorType(), w.descriptorCount(), Integer::sum);
                }
                VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(counts.size(), stack);
                int idx = 0;
                for (Map.Entry<Integer, Integer> e : counts.entrySet()) {
                    sizes.get(idx++).type(e.getKey()).descriptorCount(e.getValue());
                }

                VkDescriptorPoolCreateInfo poolInfo = VkDescriptorPoolCreateInfo.calloc(stack).sType$Default();
                poolInfo.maxSets(1);
                poolInfo.pPoolSizes(sizes);
                LongBuffer pPool = stack.callocLong(1);
                VK12.vkCreateDescriptorPool(vkDevice, poolInfo, null, pPool);
                vkmod$pool = pPool.get(0);

                VkDescriptorSetAllocateInfo allocInfo = VkDescriptorSetAllocateInfo.calloc(stack).sType$Default();
                allocInfo.descriptorPool(vkmod$pool);
                allocInfo.pSetLayouts(stack.longs(this.pipeline.layout().handle()));
                LongBuffer pSet = stack.callocLong(1);
                VK12.vkAllocateDescriptorSets(vkDevice, allocInfo, pSet);
                vkmod$set = pSet.get(0);
            }

            VK12.vkUpdateDescriptorSets(vkDevice, writes, null);
            VK12.vkCmdBindDescriptorSets(cmd, bindPoint, pipelineLayout, set, stack.longs(vkmod$set), null);
        }
    }

    @Inject(method = "drawIndexedIndirect", at = @At("HEAD"), cancellable = true)
    private void vkmod$splitIndirect(GpuBufferSlice commands, int drawCount, CallbackInfo ci) {
        if (drawCount <= 1) return;
        long buffer = ((VulkanGpuBuffer) commands.buffer()).vkBuffer();
        long offset = commands.offset();
        int stride = VkDrawIndexedIndirectCommand.SIZEOF;
        for (int i = 0; i < drawCount; i++) {
            VK12.vkCmdDrawIndexedIndirect(this.commandBuffer, buffer, offset + (long) i * stride, 1, stride);
        }
        ci.cancel();
    }
}
