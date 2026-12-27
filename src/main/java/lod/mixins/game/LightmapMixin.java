package lod.mixins.game;

import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.renderer.Lightmap;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** vr 模式跳过原版光照贴图生成（Rust 用世界光照字节）。 */
@Mixin(Lightmap.class)
public class LightmapMixin {
    @Inject(method = "render(Lnet/minecraft/client/renderer/state/LightmapRenderState;)V",
            at = @At("HEAD"), cancellable = true)
    private void vr$skipLightmap(LightmapRenderState state, CallbackInfo ci) {
        if (VrHost.enabled() && VrOptions.skipLightmap()) {
            ci.cancel();
        }
    }
}
