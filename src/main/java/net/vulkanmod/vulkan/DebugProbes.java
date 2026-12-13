package net.vulkanmod.vulkan;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.jni.VkNativeBridge;
import org.lwjgl.glfw.GLFW;

/**
 * 手动触发的诊断探针（-Dvulkanmod.probes=1）。不属于正常渲染路径。
 */
public final class DebugProbes {

    private static final int FALLBACK_WIDTH = 1280;
    private static final int FALLBACK_HEIGHT = 720;

    private DebugProbes() {}

    public static void runNativeProbes() {
        int[] width = new int[1];
        int[] height = new int[1];
        GLFW.glfwGetFramebufferSize(Vulkan.getWindow(), width, height);
        int w = width[0] > 0 ? width[0] : FALLBACK_WIDTH;
        int h = height[0] > 0 ? height[0] : FALLBACK_HEIGHT;

        try {
            String result = VkNativeBridge.probeNativeBuffer(
                    Vulkan.getInstanceAddress(), Vulkan.getVkDevice().address(), w, h);
            Initializer.LOGGER.info("C native buffer chain:\n{}", result);
        } catch (Throwable t) {
            Initializer.LOGGER.warn("C native buffer chain failed", t);
        }

        try {
            String result = VkNativeBridge.createNativeSwapchain(
                    Vulkan.getInstanceAddress(), Vulkan.getVkDevice().address(), w, h);
            Initializer.LOGGER.info("C native buffer probe:\n{}", result);
        } catch (Throwable t) {
            Initializer.LOGGER.warn("C native buffer probe failed", t);
        }
    }
}
