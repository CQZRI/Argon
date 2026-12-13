package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanGpuSurface;
import net.vulkanmod.vulkan.jni.VkNativeBridge;
import org.lwjgl.vulkan.VkAllocationCallbacks;
import org.lwjgl.vulkan.VkInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.nio.LongBuffer;

/**
 * 用 vkCreateAndroidSurfaceKHR（经 JNI）替代 GLFW 的 glfwCreateWindowSurface。
 */
@Mixin(VulkanGpuSurface.class)
public abstract class AndroidVulkanGpuSurfaceMixin {

    @Redirect(
            method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFWVulkan;glfwCreateWindowSurface(Lorg/lwjgl/vulkan/VkInstance;JLorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I")
    )
    private static int vkmod$androidSurface(VkInstance instance, long window, VkAllocationCallbacks allocator, LongBuffer handlePtr) {
        long surface = VkNativeBridge.createAndroidSurface(instance.address());
        if (surface == 0L) return -1;
        handlePtr.put(0, surface);
        return 0;
    }
}
