package net.vulkanmod.mixin.render.tex;

import com.mojang.blaze3d.systems.RenderPass;
import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Mali 拒绝为无顶点输入的 animate_sprite_blit 建管线；失败时跳过动画帧上传，
 * 避免整个资源加载流程被 FATAL 打断（动画贴图退化为静态首帧）。
 */
@Mixin(targets = "net.minecraft.client.renderer.texture.SpriteContents$AnimationState")
public class AnimationStateDrawGuardMixin {

    @Unique
    private static boolean vkmod$warned = false;

    @Redirect(
            method = "drawToAtlas",
            at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/systems/RenderPass;draw(IIII)V")
    )
    private void vkmod$safeDraw(RenderPass pass, int a, int b, int c, int d) {
        try {
            pass.draw(a, b, c, d);
        } catch (Throwable t) {
            if (!vkmod$warned) {
                vkmod$warned = true;
                Initializer.LOGGER.warn("[vkguard] skipping animated sprite frame upload: {}", t.toString());
            }
        }
    }
}
