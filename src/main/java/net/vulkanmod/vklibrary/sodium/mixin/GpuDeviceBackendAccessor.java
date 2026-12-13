package net.vulkanmod.vklibrary.sodium.mixin;

import com.mojang.blaze3d.systems.GpuDevice;
import com.mojang.blaze3d.systems.GpuDeviceBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Reads the backend behind the Blaze3D device facade so VkLibrary can recognize its own device. */
@Mixin(GpuDevice.class)
public interface GpuDeviceBackendAccessor {
    @Accessor("backend")
    GpuDeviceBackend vklibrary$backend();
}
