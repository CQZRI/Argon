package net.vulkanmod.malivk.sodium.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.systems.RenderPass;
import net.vulkanmod.malivk.sodium.MaliVkSodium;
import net.vulkanmod.malivk.MaliVkVulkanPass;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Binds Sodium's Vulkan draw context to MaliVk's command buffer and pipeline layout.
 *
 * <p>Sodium reads both handles out of Minecraft's own Vulkan render pass. When the pass belongs to
 * MaliVk it is a different type, so the handles are taken from MaliVk instead. Sodium binds the
 * pipeline through Blaze3D immediately before calling this, so the layout is already available.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gpu.device.context.VKDrawContext")
abstract class VKDrawContextMixin {
    @Shadow protected VkCommandBuffer cmdBuf;
    @Shadow protected long layout;

    @Inject(method = "setContext", at = @At("HEAD"), cancellable = true)
    private void malivk$bindPass(RenderPass pass, RenderPipeline pipeline, CallbackInfo callback) {
        MaliVkVulkanPass vulkanPass = MaliVkSodium.asMaliVkPass(pass);
        if (vulkanPass == null) return;
        ((DrawContextPassAccessor) this).malivk$setPass(pass);
        this.layout = vulkanPass.malivkPipelineLayout();
        this.cmdBuf = vulkanPass.malivkCommandBuffer();
        callback.cancel();
    }
}
