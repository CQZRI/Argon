/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.client.renderer.LevelRenderer
 *  org.spongepowered.asm.mixin.Mixin
 *  org.spongepowered.asm.mixin.injection.At
 *  org.spongepowered.asm.mixin.injection.Inject
 *  org.spongepowered.asm.mixin.injection.callback.CallbackInfo
 */
package lod.mixins.game;

import lod.mc.RustFramePipeline;
import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.renderer.LevelRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value={LevelRenderer.class})
public class LevelRendererMixin {
    private static boolean lod$announced;

    private static boolean vr$announced;

    @Inject(method={"render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lnet/minecraft/client/DeltaTracker;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lorg/joml/Matrix4fc;Lcom/mojang/blaze3d/buffers/GpuBufferSlice;Lorg/joml/Vector4f;Z)V"}, at={@At(value="HEAD")}, cancellable=true)
    private void lod$skipWorldRender(CallbackInfo callbackInfo) {
        if (RustFramePipeline.showing()) {
            if (!lod$announced) {
                lod$announced = true;
                System.out.println("[lod] skipping minecraft world render, rust frame is on screen");
            }
            callbackInfo.cancel();
            return;
        }
        if (VrHost.enabled() && VrHost.active() && VrOptions.skipWorld()) {
            if (!vr$announced) {
                vr$announced = true;
                System.out.println("[vr] skipping vanilla LevelRenderer.render (world drawn by libvr)");
            }
            callbackInfo.cancel();
        }
    }

    @Inject(method={"doEntityOutline"}, at={@At(value="HEAD")}, cancellable=true)
    private void vr$skipEntityOutline(CallbackInfo callbackInfo) {
        if (VrHost.enabled() && VrOptions.skipOutline()) {
            callbackInfo.cancel();
        }
    }
}

