package net.vulkanmod.mixin.vk;

import com.mojang.blaze3d.vulkan.VulkanDevice;
import com.mojang.blaze3d.vulkan.VulkanGpuSurface;
import it.unimi.dsi.fastutil.longs.LongList;
import net.vulkanmod.vulkan.AndroidPresent;
import org.lwjgl.vulkan.VkQueue;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 用窗口缓冲零拷贝替代 vkQueuePresentKHR（本机 WSI present 报 SURFACE_LOST）。
 */
@Mixin(VulkanGpuSurface.class)
public abstract class AndroidVulkanPresentMixin {

    @Shadow @Final private VulkanDevice device;
    @Shadow @Final private VkQueue presentQueue;
    @Shadow private LongList swapchainImages;
    @Shadow private int currentImageIndex;
    @Shadow private boolean swapchainOutOfDate;
    @Shadow private int swapchainWidth;
    @Shadow private int swapchainHeight;
    @Shadow private long[] presentSemaphores;

    @Inject(method = "present", at = @At("HEAD"), cancellable = true)
    private void vkmod$presentViaWindow(CallbackInfo ci) {
        if (this.swapchainOutOfDate) {
            throw new IllegalStateException("Attempt to use out of date swapchain");
        }
        if (this.currentImageIndex < 0) {
            ci.cancel();
            return;
        }

        if (!AndroidPresent.isReady()) {
            AndroidPresent.init(this.device.vkDevice(),
                    this.device.instance().vkInstance().address(),
                    this.device.graphicsQueue().queueFamilyIndex(),
                    this.presentQueue);
        }

        long image = this.swapchainImages.getLong(this.currentImageIndex);
        long semaphore = this.currentImageIndex < this.presentSemaphores.length
                ? this.presentSemaphores[this.currentImageIndex] : 0L;
        AndroidPresent.present(image, this.swapchainWidth, this.swapchainHeight, semaphore);
        this.currentImageIndex = -1;
        ci.cancel();
    }
}
