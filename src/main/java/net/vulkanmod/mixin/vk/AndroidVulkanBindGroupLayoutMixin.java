package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanBindGroupLayout;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;


/**
 * 官方用 PUSH_DESCRIPTOR 标志创建 layout（flags=1），Mali 无 VK_KHR_push_descriptor。
 * 改成普通 layout（flags=0），才能用 vkAllocateDescriptorSets 绑定。
 */
@Mixin(VulkanBindGroupLayout.class)
public abstract class AndroidVulkanBindGroupLayoutMixin {

    @Redirect(
            method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutCreateInfo;flags(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutCreateInfo;")
    )
    private VkDescriptorSetLayoutCreateInfo vkmod$zeroFlags(VkDescriptorSetLayoutCreateInfo info, int flags) {
        return info.flags(0);
    }
}
