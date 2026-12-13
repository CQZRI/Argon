package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.systems.BackendCreationException;
import com.mojang.blaze3d.vulkan.VulkanBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * 官方后端只当外壳：可用性检查直接放行（设备能力由 VulkanMod 自建路径负责）。
 */
@Mixin(VulkanBackend.class)
public abstract class AndroidVulkanBackendMixin {

    @Overwrite
    public static BackendCreationException checkBackendAvailable() {
        return null;
    }
}
