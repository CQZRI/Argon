/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadTransform
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.ShadeMode
 *  net.fabricmc.fabric.api.client.renderer.v1.render.AltModelBlockRenderer
 *  net.minecraft.client.color.block.BlockColors
 *  net.minecraft.client.renderer.block.BlockAndTintGetter
 *  net.minecraft.client.renderer.block.dispatch.BlockStateModel
 *  net.minecraft.core.BlockPos
 *  net.minecraft.core.Direction
 *  net.minecraft.util.RandomSource
 *  net.minecraft.world.level.block.state.BlockState
 *  net.minecraft.world.phys.Vec3
 *  org.joml.Vector3f
 *  org.jspecify.annotations.Nullable
 */
package net.vulkanmod.render.chunk.build.frapi.render;

import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadTransform;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.ShadeMode;
import net.fabricmc.fabric.api.client.renderer.v1.render.AltModelBlockRenderer;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.render.chunk.build.frapi.mesh.MutableQuadViewImpl;
import net.vulkanmod.render.chunk.build.light.LightPipeline;
import net.vulkanmod.render.chunk.build.light.data.ArrayLightDataCache;
import net.vulkanmod.render.chunk.build.light.flat.FlatLightPipeline;
import net.vulkanmod.render.chunk.build.light.smooth.SmoothLightPipeline;
import net.vulkanmod.render.chunk.build.renderer.AbstractBlockRenderContext;
import org.joml.Vector3f;
import org.jspecify.annotations.Nullable;

public class AltModelBlockRendererImpl
extends AbstractBlockRenderContext
implements AltModelBlockRenderer,
QuadTransform {
    private boolean ambientOcclusion;
    private boolean cull;
    private final Predicate<@Nullable Direction> cullTest = face -> !this.shouldRenderFace((Direction)face);
    private final RandomSource random = RandomSource.createThreadLocalInstance((long)0L);
    private final Vector3f offset = new Vector3f();
    private final ArrayLightDataCache lightDataCache = new ArrayLightDataCache();

    public AltModelBlockRendererImpl(boolean ambientOcclusion, boolean cull, BlockColors blockColors) {
        this.ambientOcclusion = ambientOcclusion;
        this.cull = cull;
        FlatLightPipeline flatLightPipeline = new FlatLightPipeline(this.lightDataCache);
        SmoothLightPipeline smoothLightPipeline = new SmoothLightPipeline(this.lightDataCache);
        this.setupLightPipelines(flatLightPipeline, smoothLightPipeline);
    }

    public void setup(boolean ambientOcclusion, boolean cull) {
        this.ambientOcclusion = ambientOcclusion;
        this.cull = cull;
    }

    /*
     * WARNING - Removed try catching itself - possible behaviour change.
     */
    public void tesselateBlock(QuadEmitter output, float x, float y, float z, BlockAndTintGetter level, BlockPos pos, BlockState blockState, BlockStateModel model, long seed) {
        Vec3 offset = blockState.getOffset(pos);
        this.offset.set((double)x + offset.x, (double)y + offset.y, (double)z + offset.z);
        this.blockPos = pos;
        this.blockState = blockState;
        this.defaultAO = this.ambientOcclusion && blockState.getLightEmission() == 0;
        this.prepareForWorld(level, false);
        this.resetTintCache();
        this.lightDataCache.reset(level, pos);
        this.random.setSeed(seed);
        output.clear();
        output.pushTransform((QuadTransform)this);
        try {
            java.util.List<net.minecraft.client.renderer.block.dispatch.BlockStateModelPart> parts = new java.util.ArrayList<>();
            model.collectParts(this.random, parts);
            java.util.function.Predicate<net.minecraft.core.Direction> cullTest = this.cull ? this.cullTest : direction -> false;
            for (net.minecraft.client.renderer.block.dispatch.BlockStateModelPart part : parts) {
                for (int i = 0; i <= 6; i++) {
                    net.minecraft.core.Direction cullFace = net.fabricmc.fabric.api.client.renderer.v1.model.ModelHelper.faceFromIndex(i);
                    if (cullTest.test(cullFace)) continue;
                    for (net.minecraft.client.resources.model.geometry.BakedQuad bakedQuad : part.getQuads(cullFace)) {
                        output.fromBakedQuad(bakedQuad);
                        output.emit();
                    }
                }
            }
        }
        finally {
            output.popTransform();
        }
    }

    public boolean transform(MutableQuadView quad) {
        if (this.cull && !this.shouldRenderFace(quad.cullFace())) {
            return false;
        }
        boolean ao = this.ambientOcclusion && quad.ambientOcclusion().orElse(this.defaultAO);
        boolean emissive = quad.emissive();
        boolean vanillaShade = quad.shadeMode() == ShadeMode.VANILLA;
        LightPipeline lightPipeline = ao ? this.smoothLightPipeline : this.flatLightPipeline;
        this.shadeQuad((MutableQuadViewImpl)quad, lightPipeline, emissive, vanillaShade);
        this.tintQuad(quad);
        quad.translate(this.offset.x, this.offset.y, this.offset.z);
        return true;
    }
}

