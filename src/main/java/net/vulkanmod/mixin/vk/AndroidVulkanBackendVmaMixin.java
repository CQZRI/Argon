package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanBackend;
import org.lwjgl.vulkan.VK11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/**
 * VMA 用 1.2 语义在 1.1 设备上会创建失败，降到 1.1（1.2+ 设备上同样正常工作）。
 */
@Mixin(VulkanBackend.class)
public abstract class AndroidVulkanBackendVmaMixin {

    @ModifyArg(
            method = "createVma",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;vulkanApiVersion(I)Lorg/lwjgl/util/vma/VmaAllocatorCreateInfo;"),
            index = 0
    )
    private static int vkmod$downgradeVmaApi(int apiVersion) {
        return VK11.VK_API_VERSION_1_1;
    }
}
