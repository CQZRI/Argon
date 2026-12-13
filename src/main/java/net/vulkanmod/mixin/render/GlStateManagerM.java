package net.vulkanmod.mixin.render;

import com.mojang.blaze3d.opengl.GlStateManager;
import net.vulkanmod.gl.VkGlTexture;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.VRenderSystem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.nio.ByteBuffer;

@Mixin(GlStateManager.class)
public abstract class GlStateManagerM {
    @Overwrite
    public static void _disableScissorTest() {
        Renderer.resetScissor();
    }

    @Overwrite
    public static void _enableScissorTest() {
    }

    @Overwrite
    public static void _scissorBox(int x, int y, int width, int height) {
        Renderer.setScissor(x, y, width, height);
    }

    @Overwrite
    public static void _disableDepthTest() {
        VRenderSystem.disableDepthTest();
    }

    @Overwrite
    public static void _enableDepthTest() {
        VRenderSystem.enableDepthTest();
    }

    @Overwrite
    public static void _depthFunc(int glFunc) {
        VRenderSystem.depthFunc(glFunc);
    }

    @Overwrite
    public static void _depthMask(boolean flag) {
        VRenderSystem.depthMask(flag);
    }

    @Overwrite
    public static void _disableBlend(int i) {
        VRenderSystem.disableBlend();
    }

    @Overwrite
    public static void _enableBlend(int i) {
        VRenderSystem.enableBlend();
    }

    @Overwrite
    public static void _blendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        VRenderSystem.blendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
    }

    @Overwrite
    public static void glBlendFuncSeparate(int srcColor, int dstColor, int srcAlpha, int dstAlpha) {
        VRenderSystem.blendFuncSeparate(srcColor, dstColor, srcAlpha, dstAlpha);
    }

    @Overwrite
    public static void _enableCull() {
        VRenderSystem.enableCull();
    }

    @Overwrite
    public static void _disableCull() {
        VRenderSystem.disableCull();
    }

    @Overwrite
    public static void _polygonMode(int face, int mode) {
        VRenderSystem.setPolygonModeGL(mode);
    }

    @Overwrite
    public static void _enablePolygonOffset() {
        VRenderSystem.enablePolygonOffset();
    }

    @Overwrite
    public static void _disablePolygonOffset() {
        VRenderSystem.disablePolygonOffset();
    }

    @Overwrite
    public static void _polygonOffset(float slope, float bias) {
        VRenderSystem.polygonOffset(slope, bias);
    }

    @Overwrite
    public static void _enableColorLogicOp() {
        VRenderSystem.enableColorLogicOp();
    }

    @Overwrite
    public static void _disableColorLogicOp() {
        VRenderSystem.disableColorLogicOp();
    }

    @Overwrite
    public static void _logicOp(int op) {
        VRenderSystem.logicOp(op);
    }

    @Overwrite
    public static void _activeTexture(int i) {
        VkGlTexture.activeTexture(i);
    }

    @Overwrite
    public static void _texParameter(int target, int pname, int param) {
        VkGlTexture.texParameteri(target, pname, param);
    }

    @Overwrite
    public static int _getTexLevelParameter(int target, int level, int pname) {
        return VkGlTexture.getTexLevelParameter(target, level, pname);
    }

    @Overwrite
    public static int _genTexture() {
        return VkGlTexture.genTextureId();
    }

    @Overwrite
    public static void _deleteTexture(int id) {
        VkGlTexture.glDeleteTextures(id);
    }

    @Overwrite
    public static void _bindTexture(int id) {
        VkGlTexture.bindTexture(id);
    }

    @Overwrite
    public static void _pixelStore(int pname, int param) {
        VkGlTexture.pixelStoreI(pname, param);
    }

    @Overwrite
    public static void _viewport(int x, int y, int width, int height) {
        Renderer.setViewport(x, y, width, height);
    }

    @Overwrite
    public static void _colorMask(int mask) {
        VRenderSystem.colorMask(mask);
    }

    @Overwrite
    public static void _clear(int mask) {
        VRenderSystem.clear(mask);
    }

    @Overwrite
    public static void _texSubImage2D(int target, int level, int xOffset, int yOffset, int width, int height,
                                      int format, int type, long pixels) {
        VkGlTexture.texSubImage2D(target, level, xOffset, yOffset, width, height, format, type, pixels);
    }

    @Overwrite
    public static void _texImage2D(int target, int level, int internalFormat, int width, int height, int border,
                                   int format, int type, ByteBuffer pixels) {
        VkGlTexture.texImage2D(target, level, internalFormat, width, height, border, format, type, pixels);
    }
}
