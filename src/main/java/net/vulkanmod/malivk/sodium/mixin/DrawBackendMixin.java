package net.vulkanmod.malivk.sodium.mixin;

import net.vulkanmod.malivk.sodium.MaliVkSodium;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Routes Sodium's terrain rendering onto its Vulkan path when MaliVk is the active backend.
 *
 * <p>Sodium selects its backend by testing for Minecraft's own {@code VulkanDevice}, so a foreign
 * Vulkan backend would be treated as OpenGL and Sodium would issue OpenGL calls. MaliVk selects
 * the indirect Vulkan path, which is built on core {@code vkCmdDrawIndexedIndirect} and needs no
 * device extension.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend")
abstract class DrawBackendMixin {
    @Inject(method = "chooseBackend", at = @At("HEAD"), cancellable = true)
    private static void malivk$chooseVulkanBackend(CallbackInfoReturnable<Object> callback) {
        if (!MaliVkSodium.isMaliVkDevice()) return;
        MaliVkSodium.install();
        Object backend = MaliVkSodium.drawBackend();
        if (backend != null) callback.setReturnValue(backend);
    }
}
