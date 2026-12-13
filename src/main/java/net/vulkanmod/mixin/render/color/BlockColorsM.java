package net.vulkanmod.mixin.render.color;

import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.world.level.block.Block;
import net.vulkanmod.interfaces.color.BlockColorsExtended;
import net.vulkanmod.render.chunk.build.color.BlockColorRegistry;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

@Mixin(BlockColors.class)
public class BlockColorsM implements BlockColorsExtended {

	@Unique
	private BlockColorRegistry colorResolvers = new BlockColorRegistry();

	@Inject(method = "register", at = @At("RETURN"))
	private void onRegister(List<BlockTintSource> sources, Block[] blocks, CallbackInfo ci) {
		for (BlockTintSource source : sources) {
			this.colorResolvers.register(source, blocks);
		}
	}

	@Override
	public BlockColorRegistry getColorResolverMap() {
		return this.colorResolvers;
	}
}
