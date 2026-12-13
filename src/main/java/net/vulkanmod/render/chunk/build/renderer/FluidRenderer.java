package net.vulkanmod.render.chunk.build.renderer;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderHandler;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRenderingRegistry;
import net.fabricmc.fabric.api.client.render.fluid.v1.FluidRendering;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.FluidTags;
import net.minecraft.util.Mth;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import net.vulkanmod.render.chunk.build.light.LightPipeline;
import net.vulkanmod.render.chunk.build.light.data.QuadLightData;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import net.vulkanmod.render.chunk.cull.QuadFacing;
import net.vulkanmod.render.chunk.util.Util;
import net.vulkanmod.render.model.quad.ModelQuad;
import net.vulkanmod.render.model.quad.ModelQuadFlags;
import net.vulkanmod.render.model.quad.QuadUtils;
import net.vulkanmod.render.vertex.TerrainBufferBuilder;
import net.vulkanmod.render.vertex.TerrainRenderType;
import net.vulkanmod.render.vertex.format.I32_SNorm;
import net.vulkanmod.vulkan.util.ColorUtil;
import org.joml.Vector3f;

public class FluidRenderer implements FluidRendering.DefaultRenderer {
    private static final float MAX_FLUID_HEIGHT = 0.8888889F;

    private final BlockPos.MutableBlockPos mBlockPos = new BlockPos.MutableBlockPos();

    private final ModelQuad modelQuad = new ModelQuad();

    BuilderResources resources;

    private final LightPipeline smoothLightPipeline;
    private final LightPipeline flatLightPipeline;

    private final int[] quadColors = new int[4];

    public FluidRenderer(LightPipeline flatLightPipeline, LightPipeline smoothLightPipeline) {
        this.smoothLightPipeline = smoothLightPipeline;
        this.flatLightPipeline = flatLightPipeline;
    }

    public void setResources(BuilderResources resources) {
        this.resources = resources;
    }

    public void renderLiquid(BlockState blockState, FluidState fluidState, BlockPos blockPos) {
        FluidRenderHandler handler = FluidRenderingRegistry.get(fluidState.getType());

        TerrainRenderType renderType = TerrainRenderType.getRemapped(TerrainRenderType.TRANSLUCENT);
        TerrainBufferBuilder bufferBuilder = this.resources.builderPack.builder(renderType).getBufferBuilder(QuadFacing.UNDEFINED.ordinal());

        // Fallback to water/lava in case there's no handler
        if (handler == null) {
            boolean isLava = fluidState.is(FluidTags.LAVA);
            handler = FluidRenderingRegistry.get(isLava ? Fluids.LAVA : Fluids.WATER);
        }

        net.minecraft.client.renderer.block.FluidRenderer mcFluidRenderer = new net.minecraft.client.renderer.block.FluidRenderer(Minecraft.getInstance().getModelManager().getFluidStateModelSet());
        net.minecraft.client.renderer.block.FluidRenderer.Output output = layer -> this.resources.builderPack.builder(TerrainRenderType.getRemapped(TerrainRenderType.TRANSLUCENT)).getBufferBuilder(QuadFacing.UNDEFINED.ordinal());
        FluidRendering.render(mcFluidRenderer, handler, this.resources.getRegion(), blockPos, output, blockState, fluidState, this);
    }

    private boolean isFaceOccludedByState(BlockGetter blockGetter, float h, Direction direction, BlockPos blockPos, BlockState blockState) {
        mBlockPos.set(blockPos).offset(Direction.DOWN.getUnitVec3i());

        if (blockState.canOcclude()) {
            VoxelShape occlusionShape = blockState.getOcclusionShape();

            if (occlusionShape == Shapes.block()) {
                return direction != Direction.UP;
            } else if (occlusionShape.isEmpty()) {
                return false;
            }

            VoxelShape voxelShape = Shapes.box(0.0, 0.0, 0.0, 1.0, h, 1.0);
            return Shapes.blockOccludes(voxelShape, occlusionShape, direction);
        } else {
            return false;
        }
    }

    public static boolean shouldRenderFace(BlockAndTintGetter blockAndTintGetter, BlockPos blockPos, FluidState fluidState, BlockState blockState, Direction direction, BlockState adjBlockState) {

        if (adjBlockState.getFluidState().getType().isSame(fluidState.getType()))
            return false;

        // self-occlusion by waterlogging
        if (blockState.canOcclude()) {
            return !blockState.isFaceSturdy(blockAndTintGetter, blockPos, direction);
        }

        return true;
    }

    public BlockState getAdjBlockState(BlockAndTintGetter blockAndTintGetter, int x, int y, int z, Direction dir) {
        mBlockPos.set(x + dir.getStepX(), y + dir.getStepY(), z + dir.getStepZ());
        return blockAndTintGetter.getBlockState(mBlockPos);
    }

    @Override
    public void render(net.minecraft.client.renderer.block.FluidRenderer mcFluidRenderer, FluidRenderHandler handler, BlockAndTintGetter world, BlockPos pos, net.minecraft.client.renderer.block.FluidRenderer.Output output, BlockState blockState, FluidState fluidState) {
        mcFluidRenderer.tesselate(world, pos, output, blockState, fluidState);
    }

    private float calculateAverageHeight(BlockAndTintGetter blockAndTintGetter, Fluid fluid, float f, float g, float h, BlockPos blockPos) {
        if (!(h >= 1.0F) && !(g >= 1.0F)) {
            float[] fs = new float[2];
            if (h > 0.0F || g > 0.0F) {
                float i = this.getHeight(blockAndTintGetter, fluid, blockPos);
                if (i >= 1.0F) {
                    return 1.0F;
                }

                this.addWeightedHeight(fs, i);
            }

            this.addWeightedHeight(fs, f);
            this.addWeightedHeight(fs, h);
            this.addWeightedHeight(fs, g);
            return fs[0] / fs[1];
        } else {
            return 1.0F;
        }
    }

    private void addWeightedHeight(float[] fs, float f) {
        if (f >= 0.8F) {
            fs[0] += f * 10.0F;
            fs[1] += 10.0F;
        } else if (f >= 0.0F) {
            fs[0] += f;
            fs[1]++;
        }

    }

    private float getHeight(BlockAndTintGetter blockAndTintGetter, Fluid fluid, BlockPos blockPos) {
        BlockState blockState = blockAndTintGetter.getBlockState(blockPos);
        return this.getHeight(blockAndTintGetter, fluid, blockPos, blockState);
    }

    private float getHeight(BlockAndTintGetter blockAndTintGetter, Fluid fluid, BlockPos blockPos, BlockState adjBlockState) {
        FluidState adjFluidState = adjBlockState.getFluidState();
        if (fluid.isSame(adjFluidState.getType())) {
            BlockState blockState2 = blockAndTintGetter.getBlockState(blockPos.offset(Direction.UP.getUnitVec3i()));
            return fluid.isSame(blockState2.getFluidState().getType()) ? 1.0F : adjFluidState.getOwnHeight();
        } else {
            return !adjBlockState.isSolid() ? 0.0F : -1.0f;
        }
    }

    private int calculateNormal(ModelQuad quad) {
        // TODO
        Vector3f normal = new Vector3f(quad.getX(1), quad.getY(1), quad.getZ(1))
                .cross(quad.getX(3), quad.getY(3), quad.getZ(3));
        normal.normalize();

        return I32_SNorm.packNormal(normal.x(), normal.y(), normal.z());
    }

    private void putQuad(ModelQuad quad, TerrainBufferBuilder bufferBuilder, float xOffset, float yOffset, float zOffset, boolean flip) {
        QuadLightData quadLightData = resources.quadLightData;

        // Rotate triangles if needed to fix AO anisotropy
        int k = QuadUtils.getIterationStartIdx(quadLightData.br);

        bufferBuilder.ensureCapacity();

        int i;
        for (int j = 0; j < 4; j++) {
            i = k;

            final float x = xOffset + quad.getX(i);
            final float y = yOffset + quad.getY(i);
            final float z = zOffset + quad.getZ(i);

            bufferBuilder.vertex(x, y, z, this.quadColors[i], quad.getU(i), quad.getV(i), quadLightData.lm[i], 0);

            k += (flip ? -1 : +1);
            k &= 0b11;
        }

    }

    private void setVertex(ModelQuad quad, int i, float x, float y, float z, float u, float v) {
        quad.setX(i, x);
        quad.setY(i, y);
        quad.setZ(i, z);
        quad.setU(i, u);
        quad.setV(i, v);
    }

    private void updateQuad(ModelQuad quad, BlockPos blockPos, LightPipeline lightPipeline, Direction dir) {
        lightPipeline.calculate(quad, blockPos, resources.quadLightData, null, dir, false);
    }

    private void updateColor(float r, float g, float b, float brightness) {
        QuadLightData quadLightData = resources.quadLightData;

        for (int i = 0; i < 4; i++) {
            float br = quadLightData.br[i] * brightness;
            float r1 = r * br;
            float g1 = g * br;
            float b1 = b * br;

            this.quadColors[i] = ColorUtil.RGBA.pack(r1, g1, b1, 1.0f);
        }
    }
}
