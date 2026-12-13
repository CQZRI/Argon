package net.vulkanmod.mixin.compat;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Indigo (Fabric's FRAPI renderer) registers itself as the active rendering
 * plug-in during client init, which collides with VulkanMod's own renderer.
 * VulkanMod owns rendering, so cancel Indigo's initialization entirely.
 * targets = the class name, so the mixin is inert when Indigo is absent.
 */
@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.Indigo")
public class IndigoDisableMixin {

    @Inject(method = "onInitializeClient", at = @At("HEAD"), cancellable = true)
    private void vulkanmod$disableIndigo(CallbackInfo ci) {
        System.out.println("[VulkanMod] Indigo (FRAPI renderer) detected -> disabled; VulkanMod owns rendering");
        ci.cancel();
    }
}
