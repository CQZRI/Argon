package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.GpuFormat;
import com.mojang.blaze3d.vulkan.VulkanConst;
import com.mojang.blaze3d.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.ColorTargetState;
import com.mojang.blaze3d.platform.BlendFactor;
import com.mojang.blaze3d.platform.BlendOp;
import com.mojang.blaze3d.platform.CompareOp;
import com.mojang.blaze3d.platform.PolygonMode;
import com.mojang.blaze3d.textures.AddressMode;
import com.mojang.blaze3d.textures.FilterMode;

import static org.lwjgl.vulkan.VK10.*;

final class VkLibraryVk {
    private VkLibraryVk() {}

    static int format(GpuFormat format) {
        return VulkanConst.toVk(format);
    }

    static boolean hasStencil(int format) {
        return format == VK_FORMAT_D24_UNORM_S8_UINT || format == VK_FORMAT_D32_SFLOAT_S8_UINT
                || format == VK_FORMAT_D16_UNORM_S8_UINT || format == VK_FORMAT_S8_UINT;
    }

    static int aspect(GpuFormat format) {
        return VulkanConst.formatAspectMask(format);
    }

    static int textureUsage(int usage, GpuFormat format) {
        return VulkanConst.textureUsageToVk(usage, format);
    }

    static int bufferUsage(int usage) {
        int flags = VulkanConst.bufferUsageToVk(usage);
        return flags == 0 ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT : flags;
    }

    static int addressMode(AddressMode mode) {
        return VulkanConst.toVk(mode);
    }

    static int filter(FilterMode mode) {
        return VulkanConst.toVk(mode);
    }

    static int blendFactor(BlendFactor factor) {
        return VulkanConst.toVk(factor);
    }

    static int blendOp(BlendOp op) {
        return VulkanConst.toVk(op);
    }

    static int compareOp(CompareOp op) {
        return VulkanConst.toVk(op);
    }

    static int polygonMode(PolygonMode mode) {
        return VulkanConst.toVk(mode);
    }

    static int topology(PrimitiveTopology topology) {
        return VulkanConst.toVk(topology);
    }

    static int colorWriteMask(ColorTargetState state) {
        return VulkanConst.toVk(state);
    }
}
