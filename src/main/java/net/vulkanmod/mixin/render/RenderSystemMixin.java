package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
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
}
