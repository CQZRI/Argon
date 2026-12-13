package net.vulkanmod.mixin.sodium;

import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Sodium 的 VK 批处理后端强依赖官方 VulkanRenderPass/VulkanRenderPipeline（accessor 强转），
 * 我们内核不是官方类；因此当设备是我们的 VkGpuDevice 时，让 Sodium 走 GL 批处理接口，
 * 由 VkRenderPass.multiDrawIndexed(PointerBuffer,...) 循环实现。
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend", remap = false)
public class SodiumDrawBackendMixin {

    @Inject(method = "chooseBackend", at = @At("RETURN"), cancellable = true, remap = false)
    private static void vkmod$forceGlBatch(CallbackInfoReturnable<Object> cir) {
        try {
            Object device = com.mojang.blaze3d.systems.RenderSystem.getDevice();
            if (device instanceof net.vulkanmod.render.engine.VkGpuDevice) {
                Object current = cir.getReturnValue();
                if (current != null && current.getClass().isEnum()) {
                    @SuppressWarnings({"unchecked", "rawtypes"})
                    Object gl = Enum.valueOf((Class) current.getClass(), "OPENGL");
                    cir.setReturnValue(gl);
                }
            }
        } catch (Throwable t) {
            Initializer.LOGGER.warn("[vksodium] force GL batch failed: {}", t.toString());
        }
    }
}
