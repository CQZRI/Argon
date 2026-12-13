package net.vulkanmod.mixin.window;

import com.mojang.blaze3d.platform.DisplayData;
import com.mojang.blaze3d.platform.MonitorManager;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.platform.WindowEventHandler;
import com.mojang.blaze3d.systems.GpuBackend;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.lwjgl.glfw.GLFW;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Window.class)
public abstract class WindowMixin {
    @Final
    @Shadow
    private long handle;

    static {
        GLFW.glfwWindowHint(GLFW.GLFW_CLIENT_API, GLFW.GLFW_NO_API);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vulkanmod$getHandle(WindowEventHandler handler, DisplayData displayData, String string,
                                     boolean bl, String string2, MonitorManager monitorManager,
                                     GpuBackend backend, CallbackInfo ci) {
        VRenderSystem.setWindow(this.handle);


        VRenderSystem.initRenderer();
    }

    @Inject(method = "setWindowed", at = @At("HEAD"))
    private void vulkanmod$setWindowedHead(int width, int height, CallbackInfo ci) {
        Initializer.LOGGER.info("Window.setWindowed {}x{}", width, height);
    }

    @Inject(method = "setWindowed", at = @At("RETURN"))
    private void vulkanmod$setWindowedReturn(int width, int height, CallbackInfo ci) {
        Initializer.LOGGER.info("Window.setWindowed done");
    }

    @Inject(method = "refreshFramebufferSize", at = @At("HEAD"))
    private void vulkanmod$refreshFramebufferSizeHead(CallbackInfo ci) {
        Initializer.LOGGER.info("Window.refreshFramebufferSize");
    }

    @Inject(method = "refreshFramebufferSize", at = @At("RETURN"))
    private void vulkanmod$refreshFramebufferSizeReturn(CallbackInfo ci) {
        Initializer.LOGGER.info("Window.refreshFramebufferSize done");
    }

    @Inject(method = "onFramebufferResize", at = @At("HEAD"))
    private void vulkanmod$onFramebufferResizeHead(long window, int width, int height, CallbackInfo ci) {
        Initializer.LOGGER.info("Window.onFramebufferResize {}x{}", width, height);
    }

    @Inject(method = "onFramebufferResize", at = @At("RETURN"))
    private void vulkanmod$onFramebufferResizeReturn(long window, int width, int height, CallbackInfo ci) {
        Initializer.LOGGER.info("Window.onFramebufferResize done");
    }
}
