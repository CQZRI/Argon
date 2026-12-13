package net.vulkanmod.vklibrary.sodium.mixin;

import net.vulkanmod.vklibrary.sodium.VkLibrarySodium;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Routes Sodium's terrain rendering onto its Vulkan path when VkLibrary is the active backend.
 *
 * <p>Sodium selects its backend by testing for Minecraft's own {@code VulkanDevice}, so a foreign
 * Vulkan backend would be treated as OpenGL and Sodium would issue OpenGL calls. VkLibrary selects
 * the indirect Vulkan path, which is built on core {@code vkCmdDrawIndexedIndirect} and needs no
 * device extension.
 */
@Mixin(targets = "net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend")
abstract class DrawBackendMixin {
    @Inject(method = "chooseBackend", at = @At("HEAD"), cancellable = true)
    private static void vklibrary$chooseVulkanBackend(CallbackInfoReturnable<Object> callback) {
        if (!VkLibrarySodium.isVkLibraryDevice()) return;
        VkLibrarySodium.install();
        Object backend = VkLibrarySodium.drawBackend();
        if (backend != null) callback.setReturnValue(backend);
    }
}
