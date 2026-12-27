package lod.mixins.game;

import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** vr 模式下跳过原版 GUI 重放（元素由 VrGui 在 render 之前抓走，Rust 画）。 */
@Mixin(GuiRenderer.class)
public class GuiRendererMixin {
    private static boolean vr$announced;

    @Inject(method = "render", at = @At("HEAD"), cancellable = true)
    private void vr$skipGuiRender(CallbackInfo ci) {
        if (VrHost.enabled() && VrHost.active() && lod.mc.VrGui.active() && VrOptions.skipGui()) {
            if (!vr$announced) {
                vr$announced = true;
                System.out.println("[vr] skipping vanilla GuiRenderer.render (GUI drawn by libvr)");
            }
            ci.cancel();
        }
    }
}
