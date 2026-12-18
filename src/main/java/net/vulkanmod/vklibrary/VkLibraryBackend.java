package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.GLFWErrorCapture;
import com.mojang.blaze3d.shaders.GpuDebugOptions;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.BackendCreationException;
import com.mojang.blaze3d.systems.GpuBackend;
import com.mojang.blaze3d.systems.GpuDevice;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.engine.VkGpuDevice;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.lwjgl.glfw.GLFW;

/**
 * 默认入口：独立渲染器（VulkanMod）负责渲染，C 层负责上屏。
 * LavaFlow 风格的纯接口后端保留在 {@link VkLibraryStandaloneBackend}，作为可选实现。
 */
public class VkLibraryBackend implements GpuBackend {

    @Override
    public String getName() {
        return "Vulkan";
    }

    @Override
    public void setWindowHints() {
        GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
    }

    @Override
    public void handleWindowCreationErrors(GLFWErrorCapture.Error error) throws BackendCreationException {
        throw new BackendCreationException("Failed to create window for Vulkan", BackendCreationException.Reason.GLFW_ERROR);
    }

    @Override
    public GpuDevice createDevice(long handle, ShaderSource shaderSource, GpuDebugOptions debugOptions,
                                  Runnable criticalShaderLoader) throws BackendCreationException {
        try {
            VRenderSystem.setWindow(handle);
            VRenderSystem.initRenderer();

            if (net.vulkanmod.vulkan.VkOptions.probes()) {
                net.vulkanmod.vulkan.DebugProbes.runNativeProbes();
            }

            // 渲染器内部资源工厂（DefaultMainPass / VkGpuTexture 等）依赖这个单例
            new VkGpuDevice(handle, shaderSource, debugOptions);
            GpuDevice device = new GpuDevice(new VkLibraryDevice(shaderSource), criticalShaderLoader);
            Renderer.ensureMainPass();
            if (Renderer.getInstance() != null && Renderer.getInstance().getMainPass() == null) {
                Renderer.getInstance().setMainPass(net.vulkanmod.vulkan.pass.DefaultMainPass.create());
                Initializer.LOGGER.info("Renderer: DefaultMainPass created with VkGpuDevice factory");
            }
            return device;
        } catch (Throwable t) {
            throw new BackendCreationException("Failed to create Vulkan device: " + t.getMessage(),
                                               BackendCreationException.Reason.OTHER);
        }
    }
}
