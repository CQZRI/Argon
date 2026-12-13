package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VK12;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 设备实际低于 Vulkan 1.2 时（如 Mali 1.1.177），把 apiVersion 字段改写为 1.2，
 * 让 26.2 的版本门槛检查通过（行为仍由各 Emu 兜底）。
 */
@Mixin(VulkanPhysicalDevice.class)
public abstract class AndroidVulkanPhysicalDeviceVersionMixin {

    @Shadow @Final private VkPhysicalDeviceProperties2 vkPhysicalDeviceProperties;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vkmod$spoofApiVersion(VkPhysicalDevice physicalDevice, CallbackInfo ci) {
        try {
            VkPhysicalDeviceProperties props = this.vkPhysicalDeviceProperties.properties();
            if (props.apiVersion() < VK12.VK_API_VERSION_1_2) {
                MemoryUtil.memPutInt(props.address() + VkPhysicalDeviceProperties.APIVERSION, VK12.VK_API_VERSION_1_2);
            }
        } catch (Throwable t) {
            net.vulkanmod.vulkan.util.SilentFailure.log("物理设备版本伪装", t);
        }
    }
}
