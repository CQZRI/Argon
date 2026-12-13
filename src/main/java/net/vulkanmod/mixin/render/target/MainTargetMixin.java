package net.vulkanmod.mixin.render.target;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.pipeline.MainTarget;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.textures.*;
import net.vulkanmod.vulkan.Renderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

@Mixin(MainTarget.class)
public class MainTargetMixin extends RenderTarget {

    public MainTargetMixin(boolean useDepth) {
        super("Main", useDepth, useDepth, com.mojang.blaze3d.GpuFormat.RGBA8_UNORM);
    }

    /**
     * @author
     * @reason
     */
    @Overwrite
    private void createFrameBuffer(int width, int height) {
        this.width = width;
        this.height = height;
    }

    @Override
    public void createBuffers(int i, int j) {
        RenderSystem.assertOnRenderThread();
        GpuDevice gpuDevice = RenderSystem.getDevice();
        int k = gpuDevice.getDeviceInfo().limits().maxTextureSize();
        if (i > 0 && i <= k && j > 0 && j <= k) {
            this.width = i;
            this.height = j;
            if (this.useDepth) {
                this.depthTexture = gpuDevice.createTexture(() -> this.label + " / Depth", 15, GpuFormat.D32_FLOAT, i, j, 1, 1);
                this.depthTextureView = gpuDevice.createTextureView(this.depthTexture);
            }

            this.colorTexture = gpuDevice.createTexture(() -> this.label + " / Color", 15, GpuFormat.RGBA8_UNORM, i, j, 1, 1);
            this.colorTextureView = gpuDevice.createTextureView(this.colorTexture);
        } else {
            throw new IllegalArgumentException("Window " + i + "x" + j + " size out of bounds (max. size: " + k + ")");
        }
    }

    @Override
    public GpuTexture getColorTexture() {
        net.vulkanmod.vklibrary.VkLibraryDevice mali = net.vulkanmod.vklibrary.VkLibraryDevice.instance();
        GpuTexture source = Renderer.getInstance().getMainPass().getColorAttachment();
        return mali != null ? mali.wrapVulkanTexture(source) : source;
    }

    @Override
    public GpuTextureView getColorTextureView() {
        net.vulkanmod.vklibrary.VkLibraryDevice mali = net.vulkanmod.vklibrary.VkLibraryDevice.instance();
        if (mali != null) {
            GpuTextureView wrapped = mali.viewFor(Renderer.getInstance().getMainPass().getColorAttachment());
            if (wrapped != null) return wrapped;
        }
        return Renderer.getInstance().getMainPass().getColorAttachmentView();
    }

    @Override
    public GpuTexture getDepthTexture() {
        net.vulkanmod.vklibrary.VkLibraryDevice mali = net.vulkanmod.vklibrary.VkLibraryDevice.instance();
        GpuTexture source = Renderer.getInstance().getMainPass().getDepthAttachment();
        return mali != null ? mali.wrapVulkanTexture(source) : source;
    }
}
