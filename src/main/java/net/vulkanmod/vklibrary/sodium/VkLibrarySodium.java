package net.vulkanmod.vklibrary.sodium;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.RenderPass;
import com.mojang.blaze3d.systems.RenderPassBackend;
import com.mojang.blaze3d.systems.RenderSystem;
import net.vulkanmod.vklibrary.sodium.mixin.GpuDeviceBackendAccessor;
import net.vulkanmod.vklibrary.sodium.mixin.RenderPassBackendAccessor;
import net.vulkanmod.vklibrary.VkLibraryDevice;
import net.vulkanmod.vklibrary.VkLibraryPushConstants;
import net.vulkanmod.vklibrary.VkLibraryVulkanPass;

/**
 * Sodium compatibility support.
 *
 * <p>Sodium already has a Vulkan terrain path, but selects it by testing the Blaze3D device backend
 * against Minecraft's own {@code VulkanDevice}. VkLibrary is a different backend, so Sodium would
 * otherwise fall back to its OpenGL path. This class supplies the two facts Sodium's Vulkan path
 * needs from a foreign backend: whether the current device is VkLibrary, and the Vulkan handles of a
 * VkLibrary render pass.
 */
public final class VkLibrarySodium {
    private static final System.Logger LOGGER = System.getLogger(VkLibrarySodium.class.getName());
    private static volatile boolean installed;

    private VkLibrarySodium() {}

    /** Returns whether Blaze3D is currently driving the VkLibrary backend. */
    public static boolean isVkLibraryDevice() {
        GpuDevice device = RenderSystem.getDevice();
        if (device == null) return false;
        return ((GpuDeviceBackendAccessor) device).vklibrary$backend() instanceof VkLibraryDevice;
    }

    /**
     * Reserves the push-constant range Sodium's terrain shaders declare.
     *
     * <p>Sodium's chunk shaders take the region offset, section time, and region id through a
     * {@code push_constant} block when compiled for Vulkan. Minecraft's own backend reserves that
     * range with a mixin on its pipeline compiler; VkLibrary reserves it through its push-constant
     * provider instead. Called during Sodium's backend selection, which happens when the chunk
     * renderer is constructed and therefore before any Sodium pipeline is compiled.
     */
    public static synchronized void install() {
        if (installed) return;
        installed = true;
        int range = drawContextPushConstantRange();
        VkLibraryPushConstants.setProvider(pipeline ->
                pipeline.getLocation().getNamespace().contains("sodium") ? range : 0);
        LOGGER.log(System.Logger.Level.INFO,
                "Sodium compatibility active: reserving {0} push-constant bytes for Sodium pipelines", range);
    }

    /**
     * Picks the Sodium draw path for VkLibrary.
     *
     * <p>Prefers the interleaved multi-draw path, which packs draws into a plain CPU array. The
     * indirect path would instead route them through a mapped indirect-parameter buffer, costing a
     * per-region copy into host-visible memory and a GPU parameter fetch per draw. Falls back to the
     * indirect path if VkLibrary reports the interleaved capability as unavailable.
     */
    public static Object drawBackend() {
        GpuDevice device = RenderSystem.getDevice();
        boolean interleaved = device != null && device.getDeviceInfo().features().multiDrawDirectInterleaved();
        Object backend = drawBackendConstant(interleaved ? "VK_MULTIDRAW" : "VK_INDIRECT");
        LOGGER.log(System.Logger.Level.INFO, "Sodium draw path: {0}", backend);
        return backend;
    }

    /** Sodium 未安装时返回 0；用反射避免在类加载阶段解析 Sodium 类型。 */
    private static int drawContextPushConstantRange() {
        try {
            return Class.forName("net.caffeinemc.mods.sodium.client.gpu.device.context.DrawContext")
                    .getField("PUSH_CONSTANT_RANGE").getInt(null);
        } catch (Throwable missing) {
            return 0;
        }
    }

    private static Object drawBackendConstant(String name) {
        try {
            Class<?> type = Class.forName("net.caffeinemc.mods.sodium.client.gpu.device.backend.DrawBackend");
            @SuppressWarnings({"unchecked", "rawtypes"})
            Object constant = Enum.valueOf((Class<? extends Enum>) type, name);
            return constant;
        } catch (Throwable missing) {
            return null;
        }
    }

    /**
     * Returns the Vulkan handles of {@code pass}, or {@code null} when it is not a VkLibrary pass.
     */
    public static VkLibraryVulkanPass asVkLibraryPass(RenderPass pass) {
        if (pass == null) return null;
        RenderPassBackend backend = ((RenderPassBackendAccessor) pass).vklibrary$backend();
        return backend instanceof VkLibraryVulkanPass vulkanPass ? vulkanPass : null;
    }
}
