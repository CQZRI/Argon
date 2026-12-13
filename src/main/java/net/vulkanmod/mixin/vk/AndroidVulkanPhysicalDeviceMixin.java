package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanPhysicalDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * Mali 驱动不暴露 VK_EXT_vertex_attribute_divisor / VK_KHR_push_descriptor，
 * 从缺失列表里滤掉，让设备检查通过。
 */
@Mixin(VulkanPhysicalDevice.class)
public abstract class AndroidVulkanPhysicalDeviceMixin {

    @Inject(method = "getMissingExtensions", at = @At("RETURN"), cancellable = true)
    private void filterMissing(Collection<String> required, CallbackInfoReturnable<Set<String>> cir) {
        Set<String> missing = cir.getReturnValue();
        if (missing != null && !missing.isEmpty()) {
            HashSet<String> filtered = new HashSet<>(missing);
            filtered.remove("VK_EXT_vertex_attribute_divisor");
            filtered.remove("VK_KHR_push_descriptor");
            cir.setReturnValue(filtered);
        }
    }
}
