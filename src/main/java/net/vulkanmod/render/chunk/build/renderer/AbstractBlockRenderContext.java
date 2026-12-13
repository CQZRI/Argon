/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  it.unimi.dsi.fastutil.ints.IntArrayList
 *  it.unimi.dsi.fastutil.ints.IntList
 *  it.unimi.dsi.fastutil.objects.Object2ByteLinkedOpenHashMap
 *  it.unimi.dsi.fastutil.objects.ObjectArrayList
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter
 *  net.fabricmc.fabric.api.client.renderer.v1.model.ModelHelper
 *  net.fabricmc.fabric.api.client.renderer.v1.render.ExtraLightCoordsUtil
 *  net.minecraft.client.Minecraft
 *  net.minecraft.client.color.block.BlockColors
 *  net.minecraft.client.color.block.BlockTintSource
 *  net.minecraft.client.renderer.block.BlockAndTintGetter
 *  net.minecraft.client.renderer.block.dispatch.BlockStateModel
 *  net.minecraft.client.renderer.block.dispatch.BlockStateModelPart
 *  net.minecraft.client.renderer.chunk.ChunkSectionLayer
 *  net.minecraft.core.BlockPos
 *  net.minecraft.core.BlockPos$MutableBlockPos
 *  net.minecraft.core.Direction
 *  net.minecraft.core.Vec3i
 *  net.minecraft.util.ARGB
 *  net.minecraft.util.RandomSource
 *  net.minecraft.world.level.block.state.BlockState
 *  net.minecraft.world.phys.shapes.BooleanOp
 *  net.minecraft.world.phys.shapes.Shapes
 *  net.minecraft.world.phys.shapes.VoxelShape
 *  org.jetbrains.annotations.Nullable
 */
package net.vulkanmod.render.chunk.build.renderer;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import it.unimi.dsi.fastutil.objects.Object2ByteLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.MutableQuadView;
import net.fabricmc.fabric.api.client.renderer.v1.mesh.QuadEmitter;
import net.fabricmc.fabric.api.client.renderer.v1.model.ModelHelper;
import net.fabricmc.fabric.api.client.renderer.v1.render.ExtraLightCoordsUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Vec3i;
import net.minecraft.util.ARGB;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.vulkanmod.interfaces.color.BlockColorsExtended;
import net.vulkanmod.render.chunk.build.color.BlockColorRegistry;
import net.vulkanmod.render.chunk.build.frapi.mesh.EncodingFormat;
import net.vulkanmod.render.chunk.build.frapi.mesh.MutableQuadViewImpl;
import net.vulkanmod.render.chunk.build.light.LightPipeline;
import net.vulkanmod.render.chunk.build.light.data.QuadLightData;
import net.vulkanmod.render.chunk.build.renderer.AbstractRenderContext;
import org.jetbrains.annotations.Nullable;

public abstract class AbstractBlockRenderContext
extends AbstractRenderContext {
    protected final BlockColorRegistry blockColorRegistry;
    private final MutableQuadViewImpl editorQuad = new MutableQuadViewImpl(){
        {
            this.data = new int[EncodingFormat.TOTAL_STRIDE];
            this.clear();
        }

        @Override
        public void emitDirectly() {
            AbstractBlockRenderContext.this.renderQuad(this);
        }
    };
    protected BlockState blockState;
    protected BlockPos blockPos;
    protected BlockPos.MutableBlockPos tempPos = new BlockPos.MutableBlockPos();
    protected ChunkSectionLayer defaultLayer;
    protected BlockAndTintGetter renderRegion;
    private int tintCacheIndex = -1;
    private int tintCacheValue;
    private boolean tintSourcesInitialized;
    private final List<@Nullable BlockTintSource> tintSources = new ObjectArrayList();
    private final IntList computedTintValues = new IntArrayList();
    protected final Object2ByteLinkedOpenHashMap<ShapePairKey> occlusionCache = new Object2ByteLinkedOpenHashMap<ShapePairKey>(2048, 0.25f){
        protected void rehash(int i) {
        }
    };
    protected final QuadLightData quadLightData = new QuadLightData();
    protected LightPipeline smoothLightPipeline;
    protected LightPipeline flatLightPipeline;
    protected boolean useAO;
    protected boolean defaultAO;
    protected RandomSource random;
    protected boolean enableCulling = true;
    protected int cullCompletionFlags;
    protected int cullResultFlags;

    protected AbstractBlockRenderContext() {
        this.occlusionCache.defaultReturnValue((byte)127);
        BlockColors blockColors = Minecraft.getInstance().getBlockColors();
        this.blockColorRegistry = BlockColorsExtended.from(blockColors).getColorResolverMap();
        this.useAO = Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState.ambientOcclusion;
    }

    protected void setupLightPipelines(LightPipeline flatLightPipeline, LightPipeline smoothLightPipeline) {
        this.flatLightPipeline = flatLightPipeline;
        this.smoothLightPipeline = smoothLightPipeline;
    }

    public void prepareForWorld(BlockAndTintGetter blockView, boolean enableCulling) {
        this.renderRegion = blockView;
        this.enableCulling = enableCulling;
    }

    public void prepareForBlock(BlockState blockState, BlockPos blockPos, boolean modelAo) {
        this.blockPos = blockPos;
        this.blockState = blockState;
        this.defaultAO = this.useAO && modelAo && blockState.getLightEmission() == 0;
        this.cullCompletionFlags = 0;
        this.cullResultFlags = 0;
    }

    public boolean isFaceCulled(@Nullable Direction face) {
        return !this.shouldRenderFace(face);
    }

    public boolean shouldRenderFace(Direction face) {
        if (face == null || !this.enableCulling) {
            return true;
        }
        int mask = 1 << face.get3DDataValue();
        if ((this.cullCompletionFlags & mask) == 0) {
            this.cullCompletionFlags |= mask;
            if (this.faceNotOccluded(this.blockState, face)) {
                this.cullResultFlags |= mask;
                return true;
            }
            return false;
        }
        return (this.cullResultFlags & mask) != 0;
    }

    public boolean faceNotOccluded(BlockState blockState, Direction face) {
        BlockAndTintGetter blockGetter = this.renderRegion;
        BlockPos.MutableBlockPos adjPos = this.tempPos.setWithOffset((Vec3i)this.blockPos, face);
        BlockState adjBlockState = blockGetter.getBlockState((BlockPos)adjPos);
        if (blockState.skipRendering(adjBlockState, face)) {
            return false;
        }
        if (adjBlockState.canOcclude()) {
            VoxelShape shape = blockState.getFaceOcclusionShape(face);
            if (shape.isEmpty()) {
                return true;
            }
            VoxelShape adjShape = adjBlockState.getFaceOcclusionShape(face.getOpposite());
            if (adjShape.isEmpty()) {
                return true;
            }
            if (shape == Shapes.block() && adjShape == Shapes.block()) {
                return false;
            }
            ShapePairKey blockStatePairKey = new ShapePairKey(shape, adjShape);
            byte b = this.occlusionCache.getAndMoveToFirst(blockStatePairKey);
            if (b != 127) {
                return b != 0;
            }
            boolean bl = Shapes.joinIsNotEmpty((VoxelShape)shape, (VoxelShape)adjShape, (BooleanOp)BooleanOp.ONLY_FIRST);
            if (this.occlusionCache.size() == 2048) {
                this.occlusionCache.removeLastByte();
            }
            this.occlusionCache.putAndMoveToFirst(blockStatePairKey, (byte)(bl ? 1 : 0));
            return bl;
        }
        return true;
    }

    public QuadEmitter getEmitter() {
        this.editorQuad.clear();
        return this.editorQuad;
    }

    @Override
    protected void bufferQuad(MutableQuadViewImpl quadView) {
        this.renderQuad(quadView);
    }

    private void renderQuad(MutableQuadViewImpl quad) {
        if (this.isFaceCulled(quad.cullFace())) {
            return;
        }
        this.endRenderQuad(quad);
    }

    protected void endRenderQuad(MutableQuadViewImpl quad) {
    }

    protected void tintQuad(MutableQuadView quad) {
        int tintIndex = quad.tintIndex();
        if (tintIndex != -1) {
            int color = 0xFF000000 | this.getTintColor(this.renderRegion, this.blockState, this.blockPos, tintIndex);
            quad.multiplyColor(color);
        }
    }

    private void configureTintCache(BlockState blockState) {
        List<BlockTintSource> tintSources = Minecraft.getInstance().getBlockColors().getTintSources(blockState);
        int tintSourceCount = tintSources.size();
        if (tintSourceCount > 0) {
            this.tintSources.addAll(tintSources);
            for (int i = 0; i < tintSourceCount; ++i) {
                this.computedTintValues.add(-1);
            }
        }
    }

    private int computeTintColor(BlockAndTintGetter level, BlockState state, BlockPos pos, int tintIndex) {
        if (!this.tintSourcesInitialized) {
            this.configureTintCache(state);
            this.tintSourcesInitialized = true;
        }
        if (tintIndex >= this.tintSources.size()) {
            return -1;
        }
        BlockTintSource tintSource = this.tintSources.set(tintIndex, null);
        if (tintSource != null) {
            int computedTintValue = tintSource.colorInWorld(state, level, pos);
            this.computedTintValues.set(tintIndex, computedTintValue);
            return computedTintValue;
        }
        return this.computedTintValues.getInt(tintIndex);
    }

    private int getTintColor(BlockAndTintGetter level, BlockState state, BlockPos pos, int tintIndex) {
        if (this.tintCacheIndex == tintIndex) {
            return this.tintCacheValue;
        }
        int tintColor = this.computeTintColor(level, state, pos, tintIndex);
        this.tintCacheIndex = tintIndex;
        this.tintCacheValue = tintColor;
        return tintColor;
    }

    protected void resetTintCache() {
        this.tintCacheIndex = -1;
        if (this.tintSourcesInitialized) {
            this.tintSources.clear();
            this.computedTintValues.clear();
            this.tintSourcesInitialized = false;
        }
    }

    protected void shadeQuad(MutableQuadViewImpl quad, LightPipeline lightPipeline, boolean emissive, boolean vanillaShade) {
        QuadLightData data = this.quadLightData;
        lightPipeline.calculate(quad, this.blockPos, data, quad.cullFace(), quad.lightFace(), quad.diffuseShade());
        if (emissive) {
            for (int i = 0; i < 4; ++i) {
                quad.color(i, ARGB.scaleRGB((int)quad.color(i), (float)data.br[i]));
                quad.lightmap(i, 0xF000F0);
                data.lm[i] = 0xF000F0;
            }
        } else {
            for (int i = 0; i < 4; ++i) {
                quad.color(i, ARGB.scaleRGB((int)quad.color(i), (float)data.br[i]));
                quad.lightmap(i, ExtraLightCoordsUtil.smoothMax((int)quad.lightmap(i), (int)data.lm[i]));
                data.lm[i] = ExtraLightCoordsUtil.smoothMax((int)quad.lightmap(i), (int)data.lm[i]);
            }
        }
    }

    public ChunkSectionLayer effectiveRenderLayer(@Nullable ChunkSectionLayer quadRenderLayer) {
        return quadRenderLayer == null ? this.defaultLayer : quadRenderLayer;
    }

    public void emitVanillaBlockQuads(BlockStateModel model, Predicate<Direction> cullTest) {
        MutableQuadViewImpl quad = this.editorQuad;
        ArrayList<BlockStateModelPart> parts = new ArrayList<>();
        model.collectParts(this.random, parts);
        for (int j = 0; j < parts.size(); ++j) {
            BlockStateModelPart part = parts.get(j);
            for (int i = 0; i <= 6; ++i) {
                Direction cullFace = ModelHelper.faceFromIndex(i);
                if (cullTest.test(cullFace)) continue;
                for (BakedQuad bakedQuad : part.getQuads(cullFace)) {
                    quad.fromBakedQuad(bakedQuad);
                    quad.emit();
                }
            }
        }
    }

    record ShapePairKey(VoxelShape first, VoxelShape second) {
        @Override
        public boolean equals(Object object) {
            if (object instanceof ShapePairKey) {
                ShapePairKey shapePairKey = (ShapePairKey)object;
                if (this.first == shapePairKey.first && this.second == shapePairKey.second) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this.first) * 31 + System.identityHashCode(this.second);
        }
    }
}

