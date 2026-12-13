package net.vulkanmod.mixin.render.frapi;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedItemSubmit;
import net.fabricmc.fabric.impl.client.indigo.renderer.render.ExtendedItemFeatureRenderer;
import net.minecraft.client.renderer.feature.FeatureFrameContext;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.vulkanmod.render.chunk.build.frapi.render.AltItemRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(ExtendedItemFeatureRenderer.class)
abstract class ItemFeatureRendererMixin {
    @Unique
    private final AltItemRenderer altItemRenderer = new AltItemRenderer();

    @Shadow
    protected abstract VertexConsumer getVertexBuilder(RenderType renderType);

    @Inject(method = "buildGroup", at = @At("HEAD"), cancellable = true)
    private void onBuildGroup(FeatureFrameContext context, List<ExtendedItemSubmit> submits, CallbackInfo ci) {
        for (boolean translucent : new boolean[]{ false, true }) {
            this.altItemRenderer.prepare(this::getVertexBuilder, translucent);

            for (ExtendedItemSubmit submit : submits) {
                this.altItemRenderer.renderItem(submit);
            }

            this.altItemRenderer.clear();
        }

        ci.cancel();
    }
}
