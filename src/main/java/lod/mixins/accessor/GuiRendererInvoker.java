package lod.mixins.accessor;

import net.minecraft.client.gui.render.GuiRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(GuiRenderer.class)
public interface GuiRendererInvoker {
    @Invoker("prepareText")
    void vrgui$prepareText();

    @Invoker("prepareItemElements")
    void vrgui$prepareItemElements();

    @Invoker("preparePictureInPicture")
    void vrgui$preparePictureInPicture();
}
