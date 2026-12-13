/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.client.renderer.block.BlockModelLighter
 *  net.minecraft.client.renderer.block.BlockModelLighter$Cache
 *  org.spongepowered.asm.mixin.Mixin
 *  org.spongepowered.asm.mixin.gen.Accessor
 */
package net.vulkanmod.mixin.render.frapi;

import net.minecraft.client.renderer.block.BlockModelLighter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value={BlockModelLighter.class})
public interface BlockModelLighterAccessor {
    @Accessor(value="CACHE")
    public static ThreadLocal<BlockModelLighter.Cache> fabric_getCACHE() {
        throw new AssertionError();
    }
}

