package net.vulkanmod.mixin.android;

import net.vulkanmod.android.AndroidSwapChain;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.framebuffer.SwapChain;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSurfaceFormatKHR;
import org.lwjgl.vulkan.VkSwapchainCreateInfoKHR;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.LocalCapture;

@Mixin(SwapChain.class)
public class SwapChainMixin {
    @Inject(method = "createSwapChain",
            at = @At(value = "INVOKE",
                     target = "Lnet/vulkanmod/vulkan/framebuffer/SwapChain;getExtent(Lorg/lwjgl/vulkan/VkSurfaceCapabilitiesKHR;)Lorg/lwjgl/vulkan/VkExtent2D;",
                     shift = At.Shift.AFTER),
            locals = LocalCapture.CAPTURE_FAILHARD,
            remap = false)
    private void setupPrerotation(CallbackInfo ci, MemoryStack stack, VkDevice device,
                                  DeviceManager.SurfaceProperties surfaceProperties,
                                  VkSurfaceFormatKHR surfaceFormat, int presentMode) {
        AndroidSwapChain.setupTransform(surfaceProperties.capabilities);
    }

    @Redirect(method = "createSwapChain",
              at = @At(value = "INVOKE",
                       target = "Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;preTransform(I)Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;"),
              remap = false)
    private VkSwapchainCreateInfoKHR injExtent(VkSwapchainCreateInfoKHR instance, int value) {
        return instance.preTransform(1);
    }
}
