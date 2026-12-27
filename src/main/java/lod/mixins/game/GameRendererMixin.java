/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.client.renderer.GameRenderer
 *  org.spongepowered.asm.mixin.Mixin
 *  org.spongepowered.asm.mixin.injection.At
 *  org.spongepowered.asm.mixin.injection.At$Shift
 *  org.spongepowered.asm.mixin.injection.Inject
 *  org.spongepowered.asm.mixin.injection.callback.CallbackInfo
 */
package lod.mixins.game;

import lod.mc.RustFramePipeline;
import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value={GameRenderer.class})
public class GameRendererMixin {
    private static boolean vr$exclusiveAnnounced;

    @Inject(method={"render(Lnet/minecraft/client/DeltaTracker;Z)V"}, at={@At(value="INVOKE", target="Lnet/minecraft/client/gui/render/GuiRenderer;render()V", shift=At.Shift.BEFORE)})
    private void lod$rustFrame(CallbackInfo callbackInfo) {
        if (VrHost.enabled()) {
            VrHost.tick();
            return;
        }
        RustFramePipeline.tick();
    }

    @Inject(method={"renderLevel(Lnet/minecraft/client/DeltaTracker;)V"}, at={@At(value="HEAD")}, cancellable=true)
    private void vr$skipRenderLevel(DeltaTracker deltaTracker, CallbackInfo callbackInfo) {
        if (VrHost.enabled() && VrHost.active() && VrOptions.exclusive()) {
            if (!vr$exclusiveAnnounced) {
                vr$exclusiveAnnounced = true;
                System.out.println("[vr] exclusive: skipping vanilla GameRenderer.renderLevel (hand/screen effects)");
            }
            callbackInfo.cancel();
        }
    }
}

