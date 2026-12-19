package lod.mc;

import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.CommandEncoder;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexConsumer;
import java.util.Optional;
import java.util.OptionalDouble;
import net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/**
 * 把 Rust 渲染的帧贴到 MC 主画面上。
 *
 * <p>采样源是 VkLibrary 的 DMA-BUF 共享图像（{@code VkLibrarySharedImage.view()}），由 Rust 的
 * wgpu 直接渲染进去；这里不再上传 CPU 像素。绘制走 Sodium 的 {@code DrawContext}
 * （{@code DrawBackend.BACKEND} → VK 后端，经 VKDrawContextMixin 拿到 VkLibrary pass 的
 * cmdBuf/layout）。
 */
public final class RustCompositor {
    private static final float GUI_Z_NEAR = 1000.0f;
    private static final float GUI_Z_FAR = 11000.0f;
    private static final float GUI_Z = 0.0f;
    private static final Matrix4f GUI_TRANSFORM = new Matrix4f().setTranslation(0.0f, 0.0f, -11000.0f);

    private static GpuTextureView sharedView;
    private static GpuSampler sampler;
    private static Projection projection;
    private static ProjectionMatrixBuffer projectionBuffer;
    private static StagedVertexBuffer quad;
    private static StagedVertexBuffer.Draw quadDraw;
    private static StagedVertexBuffer solidQuad;
    private static StagedVertexBuffer.Draw solidDraw;
    private static StagedVertexBuffer.ExecuteInfo solidExec;
    private static StagedVertexBuffer.ExecuteInfo quadExec;
    private static int quadWidth;
    private static int quadHeight;
    private static boolean failed;
    private static boolean initialized;
    private static int frameCounter;
    private static DrawContext drawContext;

    private RustCompositor() {
    }

    public static boolean ready() {
        return !failed && initialized && sharedView != null;
    }

    /** 设置要采样的共享纹理视图（由 RustFramePipeline 在共享图像就绪后调用）。 */
    public static void setSharedView(GpuTextureView view) {
        sharedView = view;
        frameCounter = 0;
    }

    public static void ensure() {
        if (failed || initialized) {
            return;
        }
        try {
            GpuDevice gpuDevice = RenderSystem.getDevice();
            sampler = gpuDevice.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
                    FilterMode.LINEAR, FilterMode.NEAREST, 1, OptionalDouble.empty());
            projection = new Projection();
            projectionBuffer = new ProjectionMatrixBuffer("lod-rust-projection");
            if (drawContext != null) {
                drawContext.delete();
                drawContext = null;
            }
            drawContext = DrawContext.create();
            initialized = true;
            System.out.println("[lod] rust frame compositor ready (draw=" + drawContext.getClass().getSimpleName() + ")");
        } catch (Throwable throwable) {
            failed = true;
            System.out.println("[lod] rust frame compositor failed: " + String.valueOf(throwable));
        }
    }

    private static void buildQuad(int n, int n2) {
        if (quad != null) {
            quad.close();
        }
        quad = new StagedVertexBuffer(() -> "lod-blit", 4096);
        quadDraw = quad.appendDraw(DefaultVertexFormat.POSITION_TEX_COLOR, PrimitiveTopology.TRIANGLES);
        VertexConsumer vertexConsumer = quad.getVertexBuilder(quadDraw);
        RustCompositor.corners(vertexConsumer, 0.0f, 0.0f, 0.0f, 0.0f);
        RustCompositor.corners(vertexConsumer, n, n2, 1.0f, 1.0f);
        RustCompositor.corners(vertexConsumer, n, 0.0f, 1.0f, 0.0f);
        RustCompositor.corners(vertexConsumer, 0.0f, 0.0f, 0.0f, 0.0f);
        RustCompositor.corners(vertexConsumer, 0.0f, n2, 0.0f, 1.0f);
        RustCompositor.corners(vertexConsumer, n, n2, 1.0f, 1.0f);
        quad.upload();
        quadExec = quad.getExecuteInfo(quadDraw);
        if (solidQuad != null) {
            solidQuad.close();
        }
        solidQuad = new StagedVertexBuffer(() -> "lod-solid", 4096);
        solidDraw = solidQuad.appendDraw(DefaultVertexFormat.POSITION_COLOR, PrimitiveTopology.TRIANGLES);
        VertexConsumer vertexConsumer2 = solidQuad.getVertexBuilder(solidDraw);
        RustCompositor.solidCorner(vertexConsumer2, 0.0f, 0.0f);
        RustCompositor.solidCorner(vertexConsumer2, n, n2);
        RustCompositor.solidCorner(vertexConsumer2, n, 0.0f);
        RustCompositor.solidCorner(vertexConsumer2, 0.0f, 0.0f);
        RustCompositor.solidCorner(vertexConsumer2, 0.0f, n2);
        RustCompositor.solidCorner(vertexConsumer2, n, n2);
        solidQuad.upload();
        solidExec = solidQuad.getExecuteInfo(solidDraw);
    }

    private static void solidCorner(VertexConsumer vertexConsumer, float f, float f2) {
        vertexConsumer.addVertex(f, f2, 0.0f).setColor(1.0f, 0.0f, 1.0f, 1.0f);
    }

    private static void corners(VertexConsumer vertexConsumer, float f, float f2, float f3, float f4) {
        vertexConsumer.addVertex(f, f2, 0.0f).setUv(f3, f4).setColor(-1);
    }

    public static void blit() {
        if (!RustCompositor.ready()) {
            return;
        }
        try {
            Minecraft minecraft = Minecraft.getInstance();
            int n = minecraft.getWindow().getGuiScaledWidth();
            int n2 = minecraft.getWindow().getGuiScaledHeight();
            if (n <= 0 || n2 <= 0) {
                return;
            }
            if (quadExec == null || n != quadWidth || n2 != quadHeight) {
                RustCompositor.buildQuad(n, n2);
                quadWidth = n;
                quadHeight = n2;
            }
            projection.setupOrtho(1000.0f, 11000.0f, (float) n, (float) n2, true);
            if (frameCounter == 0) {
                Matrix4f matrix4f = projection.getMatrix(new Matrix4f());
                Vector4f vector4f = matrix4f.transform((Vector4fc) new Vector4f(0.0f, 0.0f, 0.0f, 1.0f), new Vector4f());
                System.out.println("[lod] blit proj: ndc=" + vector4f.x / vector4f.w + "," + vector4f.y / vector4f.w
                        + "," + vector4f.z / vector4f.w + " w=" + vector4f.w);
            }
            RenderSystem.setProjectionMatrix((GpuBufferSlice) projectionBuffer.getBuffer(projection), (ProjectionType) ProjectionType.ORTHOGRAPHIC);
            RenderTarget renderTarget = minecraft.gameRenderer.mainRenderTarget();
            GpuTextureView depthView = null;
            CommandEncoder commandEncoder = RenderSystem.getDevice().createCommandEncoder();
            Optional<Vector4fc> optional = Boolean.getBoolean("lod.debug.clearscreen")
                    ? Optional.of(new Vector4f(0.0f, 1.0f, 0.0f, 1.0f)) : Optional.empty();
            try (RenderPass renderPass = commandEncoder.createRenderPass(() -> "lod-rust-blit",
                    renderTarget.getColorTextureView(), optional, depthView, OptionalDouble.empty());) {
                StagedVertexBuffer.ExecuteInfo executeInfo;
                boolean bl = Boolean.getBoolean("lod.debug.solid");
                RenderPipeline pipeline = bl ? RenderPipelines.GUI : RenderPipelines.GUI_TEXTURED;
                renderPass.setPipeline(pipeline);
                drawContext.setContext(renderPass, pipeline);
                RenderPass pass = drawContext.getPass();
                RenderSystem.bindDefaultUniforms(pass);
                pass.setUniform("DynamicTransforms", RenderSystem.getDynamicUniforms().writeTransform(GUI_TRANSFORM));
                if (!bl) {
                    pass.bindTexture("Sampler0", sharedView, sampler);
                }
                StagedVertexBuffer.ExecuteInfo executeInfo2 = executeInfo = bl ? solidExec : quadExec;
                if (frameCounter == 0) {
                    System.out.println("[lod] blit draw: indexCount=" + executeInfo.indexCount() + " firstIndex="
                            + executeInfo.firstIndex() + " baseVertex=" + executeInfo.baseVertex() + " solid=" + bl);
                }
                pass.setVertexBuffer(0, executeInfo.vertexBuffer().slice());
                if (executeInfo.indexCount() > 0) {
                    pass.setIndexBuffer(executeInfo.indexBuffer(), executeInfo.indexType());
                    pass.drawIndexed(executeInfo.indexCount(), 1, executeInfo.firstIndex(), executeInfo.baseVertex(), 0);
                } else {
                    pass.draw(6, 1, 0, 0);
                }
            }
            drawContext.endDraw();
            if (++frameCounter == 1) {
                System.out.println("[lod] rust frame on screen (" + n + "x" + n2 + " gui)");
            }
        } catch (Throwable throwable) {
            failed = true;
            System.out.println("[lod] rust frame blit failed: " + String.valueOf(throwable));
        }
    }

    public static int frames() {
        return frameCounter;
    }
}
