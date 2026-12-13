package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.textures.GpuTexture;

/**
 * 主目标所有权判定——共享模式架构的唯一事实来源。
 *
 * <p>项目里同时存在三套"世界"：{@code vulkan/} 的渲染器、{@code render/engine/} 的 MC
 * 适配层、{@code vklibrary/} 的独立后端。共享模式下三者共用同一个 {@code VkDevice} 与同一张
 * 主目标图像，如果不把"谁拥有这张图"写死在一处，就会出现：接口层给它做 layout 转换、
 * 接口层给它开 render pass、接口层把它再 blit 一次——三种都在真实驱动上致命。
 *
 * <p>归属规则（不可协商）：
 * <ol>
 *   <li>主目标图像（swapchain image / main pass 的 color+depth）只归渲染器所有。</li>
 *   <li>接口层只能<b>以只读包装</b>的身份引用它：可以读 layout，不可以写 layout。</li>
 *   <li>接口层不得为主目标开启 render pass；主 pass 的开关与 layout 由渲染器决定。</li>
 *   <li>接口层不得把主目标再次呈现或 blit 到自身。</li>
 * </ol>
 *
 * <p>{@code -Dvklibrary.forceOwnPass=true} 用于在独立路径上做反向验证：强制接口层把外部纹理
 * 当成自有纹理处理（会触发 validation 错误，正常情况下不应打开）。
 */
final class VkLibraryOwnership {
    private VkLibraryOwnership() {}

    /** 外部纹理即渲染器持有的图像。 */
    static boolean isRendererTarget(GpuTexture texture) {
        if (texture == null) return false;
        if (texture instanceof net.vulkanmod.render.engine.VkGpuTexture) return true;
        return texture instanceof VkLibraryGpuTexture mali && mali.isExternal();
    }

    /**
     * 是否禁止接口层改动这张图的 layout。
     * 独立模式（自建 context）下不存在外部纹理，恒为 false。
     */
    static boolean layoutOwnedByRenderer(GpuTexture texture) {
        return isRendererTarget(texture);
    }

    /**
     * 是否禁止接口层为主目标开启 pass。
     *
     * <p>主 pass 由渲染器的 legacy render pass 持有，并且在整帧内保持打开；
     * 同一个 command buffer 里再开一个动态渲染 pass 属于非法嵌套。
     * 因此接口层对主目标的 pass 必须退化为"只记录绑定状态"。
     */
    static boolean passOwnedByRenderer(GpuTexture texture) {
        if (!isRendererTarget(texture)) return false;
        return !Boolean.getBoolean("vklibrary.forceOwnPass");
    }
}
