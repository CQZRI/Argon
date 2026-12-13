package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanInstance;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * FCL 的 GLFW 不支持 Vulkan，glfwGetRequiredInstanceExtensions 返回 null。
 * 换成 Android 原生 surface 扩展（一次性堆分配，不释放）。
 */
@Mixin(VulkanInstance.class)
public abstract class AndroidVulkanInstanceMixin {

    @Redirect(
            method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lorg/lwjgl/glfw/GLFWVulkan;glfwGetRequiredInstanceExtensions()Lorg/lwjgl/PointerBuffer;")
    )
    private static PointerBuffer vkmod$androidInstanceExtensions() {
        PointerBuffer buf = MemoryUtil.memAllocPointer(2);
        buf.put(0, MemoryUtil.memUTF8("VK_KHR_surface"));
        buf.put(1, MemoryUtil.memUTF8("VK_KHR_android_surface"));
        return buf;
    }
}
