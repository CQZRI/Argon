package net.vulkanmod.compat;

import net.vulkanmod.render.chunk.build.frapi.VulkanModRenderer;

public final class FrapiCompat {
    private FrapiCompat() {}

    public static void register() {
        try {
            net.fabricmc.fabric.api.client.renderer.v1.Renderer.register(VulkanModRenderer.INSTANCE);
        } catch (LinkageError ignored) {
        }
    }
}
