package lod.mixins.accessor;

import net.minecraft.client.particle.SingleQuadParticle;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(SingleQuadParticle.class)
public interface SingleQuadParticleAccessor {
    @Accessor("rCol")
    float vrgui$rCol();

    @Accessor("gCol")
    float vrgui$gCol();

    @Accessor("bCol")
    float vrgui$bCol();
}
