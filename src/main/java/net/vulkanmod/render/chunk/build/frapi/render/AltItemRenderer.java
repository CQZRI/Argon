/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  com.mojang.blaze3d.vertex.PoseStack$Pose
 *  com.mojang.blaze3d.vertex.VertexConsumer
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter
 *  net.fabricmc.fabric.api.client.renderer.v1.render.FabricSubmitNodeCollection$ExtendedItemSubmit
 *  net.minecraft.client.renderer.MultiBufferSource
 *  net.minecraft.client.renderer.MultiBufferSource$BufferSource
 *  net.minecraft.client.renderer.OutlineBufferSource
 *  net.minecraft.client.renderer.item.ItemStackRenderState$FoilType
 *  net.minecraft.client.renderer.rendertype.RenderType
 *  net.minecraft.client.resources.model.geometry.BakedQuad
 *  org.jspecify.annotations.Nullable
 */
package net.vulkanmod.render.chunk.build.frapi.render;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.List;
import java.util.Objects;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MeshView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedItemSubmit;
import net.fabricmc.fabric.mixin.client.indigo.renderer.ItemFeatureRendererAccessor;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator;
import net.vulkanmod.render.chunk.build.frapi.mesh.EncodingFormat;
import net.vulkanmod.render.chunk.build.frapi.mesh.MutableQuadViewImpl;
import org.jspecify.annotations.Nullable;

import java.util.function.Function;

public class AltItemRenderer {
    private final MutableQuadViewImpl emitter = new MutableQuadViewImpl(){
        {
            this.data = new int[EncodingFormat.TOTAL_STRIDE];
            this.clear();
        }

        @Override
        protected void emitDirectly() {
            AltItemRenderer.this.bufferQuad(this);
        }
    };
    private Function<RenderType, VertexConsumer> vertexBuilder;
    private boolean translucent;
    private ExtendedItemSubmit submit;
    private // Could not load outer class - annotation placement on inner may be incorrect
     PoseStack.Pose foilDecalPose;

    public void prepare(Function<RenderType, VertexConsumer> vertexBuilder, boolean translucent) {
        this.vertexBuilder = vertexBuilder;
        this.translucent = translucent;
    }

    public void clear() {
        this.vertexBuilder = null;
    }

    public void renderItem(ExtendedItemSubmit submit) {
        this.submit = submit;
        this.bufferQuads(submit.quads(), submit.mesh());
        this.foilDecalPose = null;
    }

    private void bufferQuads(List<BakedQuad> vanillaQuads, MeshView mesh) {
        MutableQuadViewImpl emitter = this.emitter;
        emitter.clear();
        for (int i = 0; i < vanillaQuads.size(); ++i) {
            BakedQuad q = vanillaQuads.get(i);
            emitter.fromBakedQuad(q);
            emitter.emit();
        }
        mesh.outputTo((QuadEmitter)emitter);
    }

    private void bufferQuad(MutableQuadViewImpl quad) {
        ItemStackRenderState.FoilType foilType;
        RenderType renderType = quad.itemRenderType();
        if (renderType.hasBlending() != this.translucent) {
            return;
        }
        this.shadeQuad(quad, quad.emissive());
        this.tintQuad(quad);
        ExtendedItemSubmit submit = this.submit;
        ItemStackRenderState.FoilType foilType2 = foilType = quad.foilType() == null ? submit.foilType() : quad.foilType();
        if (foilType != ItemStackRenderState.FoilType.NONE) {
            PoseStack.Pose foilDecalPose;
            if (foilType == ItemStackRenderState.FoilType.SPECIAL) {
                if (this.foilDecalPose == null) {
                    this.foilDecalPose = ItemFeatureRendererAccessor.fabric_computeFoilDecalPose(submit.displayContext(), submit.pose());
                }
                foilDecalPose = this.foilDecalPose;
            } else {
                foilDecalPose = null;
            }
            VertexConsumer foilBuffer;
            if (ItemFeatureRendererAccessor.fabric_useTransparentGlint(renderType)) {
                foilBuffer = this.vertexBuilder.apply(RenderTypes.glintTranslucent());
            } else {
                foilBuffer = this.vertexBuilder.apply(RenderTypes.glint());
            }
            if (foilDecalPose != null) {
                foilBuffer = new SheetedDecalTextureGenerator(foilBuffer, foilDecalPose, 0.0078125f);
            }
            quad.buffer(submit.overlayCoords(), submit.pose(), foilBuffer);
        }
        if (submit.outlineColor() != 0) {
            quad.buffer(submit.overlayCoords(), submit.pose(), this.vertexBuilder.apply(renderType));
        }
        quad.buffer(submit.overlayCoords(), submit.pose(), this.vertexBuilder.apply(renderType));
    }

    private void shadeQuad(MutableQuadViewImpl quad, boolean emissive) {
        if (emissive) {
            quad.lightmap(0xF000F0, 0xF000F0, 0xF000F0, 0xF000F0);
        } else {
            quad.minLightmap(this.submit.lightCoords());
        }
    }

    private void tintQuad(MutableQuadViewImpl quad) {
        int tintIndex = quad.tintIndex();
        if (tintIndex >= 0 && tintIndex < this.submit.tintLayers().length) {
            quad.multiplyColor(this.submit.tintLayers()[tintIndex]);
        }
    }
}

