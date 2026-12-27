package lod.mixins.game;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import lod.mc.VrHost;
import lod.mc.VrOptions;
import net.minecraft.client.renderer.PostChain;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** vr 模式跳过后处理链（Rust 未接）。 */
@Mixin(PostChain.class)
public class PostChainMixin {
    @Inject(method = "process(Lcom/mojang/blaze3d/pipeline/RenderTarget;Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;)V",
            at = @At("HEAD"), cancellable = true)
    private void vr$skipPostChain(RenderTarget target, GraphicsResourceAllocator allocator, CallbackInfo ci) {
        if (VrHost.enabled() && VrOptions.skipPost()) {
            ci.cancel();
        }
    }
}
