package net.vulkanmod.vklibrary.mixin;

import net.vulkanmod.vklibrary.VkLibraryFrameStats;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Samples frame pacing for VkLibrary development, enabled with {@code -Dvklibrary.frameStats=true}.
 *
 * <p>Hooked here rather than on VkLibrary's presentation path so that the same measurement point
 * applies whichever graphics backend is active, which is what makes a comparison between backends
 * meaningful.
 */
@Mixin(Minecraft.class)
abstract class FrameStatsMixin {
    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void vklibrary$sampleFrame(CallbackInfo callback) {
        VkLibraryFrameStats.framePresented();
    }
}
