package net.vulkanmod.malivk.mixin;

import net.vulkanmod.malivk.MaliVkFrameStats;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Samples frame pacing for MaliVk development, enabled with {@code -Dmalivk.frameStats=true}.
 *
 * <p>Hooked here rather than on MaliVk's presentation path so that the same measurement point
 * applies whichever graphics backend is active, which is what makes a comparison between backends
 * meaningful.
 */
@Mixin(Minecraft.class)
abstract class FrameStatsMixin {
    @Inject(method = "renderFrame", at = @At("RETURN"))
    private void malivk$sampleFrame(CallbackInfo callback) {
        MaliVkFrameStats.framePresented();
    }
}
