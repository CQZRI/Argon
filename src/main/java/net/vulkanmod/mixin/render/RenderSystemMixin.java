package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import net.vulkanmod.vulkan.Vulkan;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(RenderSystem.class)
public abstract class RenderSystemMixin {
    @Shadow
    private static @Nullable Thread renderThread;

    @Inject(method = "initRenderer", at = @At("HEAD"))
    private static void initRenderer(GpuDevice device, CallbackInfo ci) {
        if (renderThread != null) {
            renderThread.setPriority(Thread.NORM_PRIORITY + 2);
        }
    }

    // Minecraft closes the surface and then releases its device in shutdownRenderer.
    // The shared Vulkan device must outlive the encoder, image views and query pools.
    @Inject(method = "shutdownRenderer", at = @At("RETURN"))
    private static void vulkanmod$shutdown(CallbackInfo ci) {
        if (Vulkan.getVkDevice() != null) Vulkan.cleanUp();
    }
}
