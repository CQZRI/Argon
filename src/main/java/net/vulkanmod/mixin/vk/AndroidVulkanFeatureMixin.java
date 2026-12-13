package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.init.VulkanFeature;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures2;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

/**
 * Mali 驱动缺 multiDrawIndirect 和 vertexAttributeInstanceRateDivisor，
 * 只伪装能力查询、不真正启用特性，避免 vkCreateDevice 报 FEATURE_NOT_PRESENT。
 */
@Mixin(VulkanFeature.class)
public abstract class AndroidVulkanFeatureMixin {

    private static final Set<String> IGNORED = Set.of("multiDrawIndirect", "vertexAttributeInstanceRateDivisor", "fillModeNonSolid");

    private boolean vkmod$ignored() {
        return IGNORED.contains(((VulkanFeature) (Object) this).name());
    }

    @Inject(method = "get(Lorg/lwjgl/vulkan/VkPhysicalDeviceFeatures2;)Z", at = @At("RETURN"), cancellable = true)
    private void forceSupported2(VkPhysicalDeviceFeatures2 features2, CallbackInfoReturnable<Boolean> cir) {
        if (vkmod$ignored()) cir.setReturnValue(true);
    }

    @Inject(method = "get(J)Z", at = @At("RETURN"), cancellable = true)
    private void forceSupported1(long pNextChain, CallbackInfoReturnable<Boolean> cir) {
        if (vkmod$ignored()) cir.setReturnValue(true);
    }

    @Inject(method = "set(Lorg/lwjgl/vulkan/VkPhysicalDeviceFeatures2;Z)Z", at = @At("HEAD"), cancellable = true)
    private void skipSet2(VkPhysicalDeviceFeatures2 features2, boolean value, CallbackInfoReturnable<Boolean> cir) {
        if (vkmod$ignored()) cir.setReturnValue(false);
    }

    @Inject(method = "set(JZ)Z", at = @At("HEAD"), cancellable = true)
    private void skipSet1(long pNextChain, boolean value, CallbackInfoReturnable<Boolean> cir) {
        if (vkmod$ignored()) cir.setReturnValue(false);
    }

    @Inject(method = "set(Lorg/lwjgl/vulkan/VkPhysicalDeviceFeatures2;ZLorg/lwjgl/system/MemoryStack;)V", at = @At("HEAD"), cancellable = true)
    private void skipSetStack2(VkPhysicalDeviceFeatures2 features2, boolean value, MemoryStack stack, CallbackInfo ci) {
        if (vkmod$ignored()) ci.cancel();
    }

    @Inject(method = "set(JZLorg/lwjgl/system/MemoryStack;)V", at = @At("HEAD"), cancellable = true)
    private void skipSetStack1(long pNextChain, boolean value, MemoryStack stack, CallbackInfo ci) {
        if (vkmod$ignored()) ci.cancel();
    }
}
