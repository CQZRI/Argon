package net.vulkanmod.render.engine;

import com.mojang.blaze3d.IndexType;

import com.mojang.blaze3d.buffers.GpuBuffer;
import com.mojang.blaze3d.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.GpuQueryPool;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.ScissorState;
import com.mojang.blaze3d.textures.GpuSampler;
import com.mojang.blaze3d.textures.GpuTextureView;
import com.mojang.blaze3d.vertex.VertexFormat;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Supplier;

import net.minecraft.SharedConstants;
import net.vulkanmod.interfaces.shader.ExtendedRenderPipeline;
import org.jetbrains.annotations.Nullable;

public class VkRenderPass implements RenderPassBackend {
    protected static final int MAX_VERTEX_BUFFERS = RenderPass.MAX_VERTEX_BUFFERS;
    public static final boolean VALIDATION = SharedConstants.IS_RUNNING_IN_IDE;
    private final VkCommandEncoder encoder;
    private final boolean hasDepthTexture;
    private boolean closed;
    @Nullable
    protected RenderPipeline pipeline;
    protected final GpuBuffer[] vertexBuffers = new GpuBuffer[MAX_VERTEX_BUFFERS];
    final long[] vertexOffsets = new long[MAX_VERTEX_BUFFERS];
    @Nullable
    protected GpuBuffer indexBuffer;
    protected IndexType indexType = IndexType.INT;
    private final ScissorState scissorState = new ScissorState();
    protected final HashMap<String, GpuBufferSlice> uniforms = new HashMap<>();
    protected final HashMap<String, TextureViewAndSampler> samplers = new HashMap<>();
    protected final Set<String> dirtyUniforms = new HashSet<>();
    protected int pushedDebugGroups;

    private final boolean autoManaged;

    public VkRenderPass(VkCommandEncoder commandEncoder, boolean hasDepthTexture, boolean autoManaged) {
        this.encoder = commandEncoder;
        this.hasDepthTexture = hasDepthTexture;
        this.autoManaged = autoManaged;
    }

    public boolean hasDepthTexture() {
        return this.hasDepthTexture;
    }

    @Override
    public void pushDebugGroup(Supplier<String> supplier) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        } else {
            this.pushedDebugGroups++;
//            this.encoder.getDevice().debugLabels().pushDebugGroup(supplier);
        }
    }

    @Override
    public void popDebugGroup() {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        } else if (this.pushedDebugGroups == 0) {
            throw new IllegalStateException("Can't pop more debug groups than was pushed!");
        } else {
            this.pushedDebugGroups--;
//            this.encoder.getDevice().debugLabels().popDebugGroup();
        }
    }

    public static int vkmod$curColorFmt = 0;
    public static int vkmod$curDepthFmt = 0;

    public boolean vkmod$skipDraws = false;
    private static boolean vkmod$warnedSkip = false;

    @Override
    public void setPipeline(RenderPipeline renderPipeline) {
        if (this.pipeline == null || this.pipeline != renderPipeline) {
            this.dirtyUniforms.addAll(this.uniforms.keySet());
        }


        this.pipeline = renderPipeline;

        // Mali 在 vkCreateGraphicsPipelines 里对"无顶点输入的 animate_sprite 管线"会直接崩溃，
        // 跳过该管线的绘制（动画贴图退化为静态首帧）
        String vkmod$path = renderPipeline.getLocation() != null ? renderPipeline.getLocation().getPath() : "";
        this.vkmod$skipDraws = vkmod$path.startsWith("pipeline/animate_sprite");
        if (this.vkmod$skipDraws && !vkmod$warnedSkip) {
            vkmod$warnedSkip = true;
            net.vulkanmod.Initializer.LOGGER.warn("[vkguard] skipping draws of {} (Mali pipeline creation crashes)", vkmod$path);
        }

        if (!this.vkmod$skipDraws && ExtendedRenderPipeline.of(renderPipeline).getPipeline() == null) {
            this.encoder.getDevice().compilePipeline(renderPipeline);
        }
    }

    @Override
    public void bindTexture(String string, @Nullable GpuTextureView gpuTextureView,
                            @Nullable GpuSampler gpuSampler) {
        if (gpuSampler == null) {
            this.samplers.remove(string);
        } else {
            this.samplers.put(string, new TextureViewAndSampler((VkTextureView)gpuTextureView, (VkSampler)gpuSampler));
        }

        this.dirtyUniforms.add(string);
    }

    @Override
    public void setUniform(String string, GpuBuffer gpuBuffer) {
        this.uniforms.put(string, gpuBuffer.slice());
        this.dirtyUniforms.add(string);
    }

    @Override
    public void setUniform(String string, GpuBufferSlice gpuBufferSlice) {
        int i = this.encoder.getDevice().getUniformOffsetAlignment();
        if (gpuBufferSlice.offset() % i > 0) {
            throw new IllegalArgumentException("Uniform buffer offset must be aligned to " + i);
        } else {
            this.uniforms.put(string, gpuBufferSlice);
            this.dirtyUniforms.add(string);
        }
    }

    @Override
    public void enableScissor(int i, int j, int k, int l) {
        this.scissorState.enable(i, j, k, l);
    }

    @Override
    public void disableScissor() {
        this.scissorState.disable();
    }

    public boolean isScissorEnabled() {
        return this.scissorState.enabled();
    }

    public int getScissorX() {
        return this.scissorState.x();
    }

    public int getScissorY() {
        return this.scissorState.y();
    }

    public int getScissorWidth() {
        return this.scissorState.width();
    }

    public int getScissorHeight() {
        return this.scissorState.height();
    }

    public ScissorState getScissorState() { return this.scissorState; }

    @Override
    public void setVertexBuffer(int i, GpuBufferSlice gpuBufferSlice) {
        if (i >= 0 && i < MAX_VERTEX_BUFFERS) {
            this.vertexBuffers[i] = gpuBufferSlice == null ? null : gpuBufferSlice.buffer();
            this.vertexOffsets[i] = gpuBufferSlice == null ? 0L : gpuBufferSlice.offset();
        } else {
            throw new IllegalArgumentException("Vertex buffer slot is out of range: " + i);
        }
    }

    @Override
    public void setIndexBuffer(@Nullable GpuBuffer gpuBuffer, IndexType indexType) {
        this.indexBuffer = gpuBuffer;
        this.indexType = indexType;
    }

    @Override
    public void drawIndexed(int indexCount, int instanceCount, int firstIndex, int vertexOffset, int firstInstance) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        } else {
            this.encoder.executeDraw(this, vertexOffset, firstIndex, indexCount, this.indexType, instanceCount, firstInstance);
        }
    }

    @Override
    public void multiDrawIndexed(java.nio.IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount > drawParameters.remaining() / 3) throw new IllegalArgumentException("Incomplete indexed draws");
        for (int i = 0; i < drawCount; i++) {
            int record = drawParameters.position() + i * 3;
            int firstIndex = drawParameters.get(record);
            int indexCount = drawParameters.get(record + 1);
            int vertexOffset = drawParameters.get(record + 2);
            this.encoder.executeDraw(this, vertexOffset, firstIndex, indexCount, this.indexType, instanceCount, firstInstance);
        }
    }

    @Override
    public void multiDrawIndexed(org.lwjgl.PointerBuffer firstIndexByteOffsets, java.nio.IntBuffer indexCounts, java.nio.IntBuffer vertexOffsets, int drawCount) {
        // GL 批处理语义：firstIndexByteOffsets[i] 是索引缓冲的字节偏移（Sodium GLDrawBatch 使用）
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        for (int i = 0; i < drawCount; i++) {
            long byteOffset = firstIndexByteOffsets.get(firstIndexByteOffsets.position() + i);
            int firstIndex = Math.toIntExact(byteOffset / indexType.bytes);
            int indexCount = indexCounts.get(indexCounts.position() + i);
            int vertexOffset = vertexOffsets.get(vertexOffsets.position() + i);
            this.encoder.executeDraw(this, vertexOffset, firstIndex, indexCount, this.indexType, 1, 0);
        }
    }

    @Override
    public void drawIndexedIndirect(GpuBufferSlice commands, int drawCount) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount > 0) {
            this.encoder.executeIndirectDraw(this, commands, drawCount, true);
        }
    }

    @Override
    public <T> void drawMultipleIndexed(
            Collection<RenderPass.Draw<T>> collection,
            @Nullable GpuBuffer gpuBuffer,
            @Nullable IndexType indexType,
            Collection<String> collection2,
            T object
    ) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        } else {
            this.encoder.executeDrawMultiple(this, collection, gpuBuffer, indexType, collection2, object);
        }
    }

    @Override
    public void draw(int vertexCount, int instanceCount, int firstVertex, int firstInstance) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        } else {
            this.encoder.executeDraw(this, firstVertex, 0, vertexCount, null, instanceCount, firstInstance);
        }
    }

    @Override
    public void multiDraw(java.nio.IntBuffer drawParameters, int instanceCount, int firstInstance, int drawCount) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount > drawParameters.remaining() / 2) throw new IllegalArgumentException("Incomplete draws");
        for (int i = 0; i < drawCount; i++) {
            int record = drawParameters.position() + i * 2;
            int firstVertex = drawParameters.get(record);
            int vertexCount = drawParameters.get(record + 1);
            this.encoder.executeDraw(this, firstVertex, 0, vertexCount, null, instanceCount, firstInstance);
        }
    }

    @Override
    public void multiDraw(java.nio.IntBuffer firstVertices, java.nio.IntBuffer vertexCounts, int drawCount) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        for (int i = 0; i < drawCount; i++) {
            this.encoder.executeDraw(this, firstVertices.get(firstVertices.position() + i), 0, vertexCounts.get(vertexCounts.position() + i), null, 1, 0);
        }
    }

    @Override
    public void drawIndirect(GpuBufferSlice commands, int drawCount) {
        if (this.closed) {
            throw new IllegalStateException("Can't use a closed render pass");
        }
        if (drawCount > 0) {
            this.encoder.executeIndirectDraw(this, commands, drawCount, false);
        }
    }

    @Override
    public void writeTimestamp(GpuQueryPool gpuQueryPool, int i) {
    }

    // Added to RenderPassBackend by NeoForge 26.2.
    public void setViewport(int x, int y, int width, int height) {
        if (closed) throw new IllegalStateException("Can't use a closed render pass");
        net.vulkanmod.vulkan.Renderer.setViewport(x, y, width, height);
    }

    public void close() {
        if (!this.closed) {
            if (this.pushedDebugGroups > 0) {
                throw new IllegalStateException("Render pass had debug groups left open!");
            }

            this.closed = true;
            this.encoder.finishRenderPass(!this.autoManaged);
        }
    }

    public @Nullable RenderPipeline getPipeline() {
        return pipeline;
    }

    protected record TextureViewAndSampler(VkTextureView view, VkSampler sampler) {
    }
}

