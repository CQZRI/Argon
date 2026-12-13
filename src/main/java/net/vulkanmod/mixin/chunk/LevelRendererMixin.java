package net.vulkanmod.mixin.chunk;

import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.RenderBuffers;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.client.resources.model.sprite.AtlasManager;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.vulkan.Renderer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class LevelRendererMixin {
    @Final
    @Shadow
    private EntityRenderDispatcher entityRenderDispatcher;

    @Final
    @Shadow
    private BlockEntityRenderDispatcher blockEntityRenderDispatcher;

    @Final
    @Shadow
    private RenderBuffers renderBuffers;

    @Final
    @Shadow
    private LevelRenderState levelRenderState;

    @Final
    @Shadow
    private FeatureRenderDispatcher featureRenderDispatcher;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vulkanmod$initWorldRenderer(EntityRenderDispatcher entityRenderDispatcher,
                                             BlockEntityRenderDispatcher blockEntityRenderDispatcher,
                                             ModelManager modelManager,
                                             TextureManager textureManager,
                                             AtlasManager atlasManager,
                                             ShaderManager shaderManager,
                                             GameRenderer gameRenderer,
                                             int i, int j,
                                             CallbackInfo ci) {
        if (Renderer.getInstance() == null) {
            return;
        }

        WorldRenderer.init(this.entityRenderDispatcher, this.blockEntityRenderDispatcher,
                           this.renderBuffers, this.levelRenderState, this.featureRenderDispatcher);
    }
}
