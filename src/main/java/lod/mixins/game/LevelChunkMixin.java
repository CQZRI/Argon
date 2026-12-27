package lod.mixins.game;

import lod.mc.VrHost;
import lod.mc.VrSections;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** 客户端方块变更：把受影响的 16³ section 标脏（VrSections 的脏队列会立刻重发）。 */
@Mixin(LevelChunk.class)
public class LevelChunkMixin {
    @Inject(method = "setBlockState(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;I)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"))
    private void vr$markSectionDirty(BlockPos pos, BlockState state, int flags,
                                     CallbackInfoReturnable<BlockState> cir) {
        if (cir.getReturnValue() != null && ((LevelChunk) (Object) this).getLevel().isClientSide()
                && VrHost.enabled()) {
            VrSections.markDirty(pos.getX() >> 4, pos.getY() >> 4, pos.getZ() >> 4);
        }
    }
}
