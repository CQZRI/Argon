package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.shaders.GpuDebugOptions;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.BackendCreationException;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.vulkan.VulkanBackend;
import net.vulkanmod.render.engine.VkBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * 官方后端的外壳下，设备创建直接委托 VulkanMod 自建实现（instance/device/surface/swapchain 全走自建）。
 */
@Mixin(VulkanBackend.class)
public abstract class AndroidVulkanBackendCreateMixin {

    @Overwrite
    public GpuDevice createDevice(long handle, ShaderSource shaderSource, GpuDebugOptions debugOptions,
                                  Runnable criticalShaderLoader) throws BackendCreationException {
        return new VkBackend().createDevice(handle, shaderSource, debugOptions, criticalShaderLoader);
    }
}
