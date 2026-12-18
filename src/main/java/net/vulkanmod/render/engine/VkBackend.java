package net.vulkanmod.render.engine;

import com.mojang.blaze3d.GLFWErrorCapture;
import com.mojang.blaze3d.shaders.GpuDebugOptions;
import com.mojang.blaze3d.shaders.ShaderSource;
import com.mojang.blaze3d.systems.BackendCreationException;
import com.mojang.blaze3d.systems.GpuBackend;
import com.mojang.blaze3d.systems.GpuDevice;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.lwjgl.glfw.GLFW;

public class VkBackend implements GpuBackend {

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
            com.mojang.blaze3d.systems.GpuDeviceBackend backend =
                    new net.vulkanmod.render.engine.VkGpuDevice(handle, shaderSource, debugOptions);
            net.vulkanmod.vulkan.Renderer.ensureMainPass();
            return new com.mojang.blaze3d.systems.GpuDevice(backend, criticalShaderLoader);
        } catch (Throwable t) {
            throw new BackendCreationException("Failed to create Vulkan device: " + t.getMessage(),
                                               BackendCreationException.Reason.OTHER);
        }
    }
}
