package net.vulkanmod.vklibrary;

/** VkLibrary 的 GpuTextureView 暴露底层 VkImageView 句柄（给 Rust GUI 采样用，免反射）。 */
public interface VkImageViewHandle {
    long vkImageViewHandle();
}
