package lod.mixins.game;

import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** vr 模式不上传区块网格（LevelRenderer.render 已跳过，compileSections 不再跑）。 */
@Mixin(SectionRenderDispatcher.class)
public class SectionRenderDispatcherMixin {
    @Inject(method = "uploadTerrainBuffersToGpu", at = @At("HEAD"), cancellable = true)
    private void vr$skipUpload(CallbackInfo ci) {
        if (VrHost.enabled() && VrOptions.skipUpload()) {
            ci.cancel();
        }
    }
}
