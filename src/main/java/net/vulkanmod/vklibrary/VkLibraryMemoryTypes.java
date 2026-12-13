package net.vulkanmod.vklibrary;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties;

/**
 * 内存类型选择。从 {@link VkLibraryVulkanContext} 剥离出来的单一职责类。
 *
 * <p>{@code VkPhysicalDeviceMemoryProperties} 在设备生命周期内不变，旧实现却每次分配都
 * 重新查询一次（每个纹理、每个缓冲各一次 {@code vkGetPhysicalDeviceMemoryProperties}
 * 加一次栈分配）。这里查询一次并缓存，命中率是 100%。
 *
 * <p>选择策略保持不变：优先满足 {@code preferredFlags} 的类型，否则退回第一个满足
 * {@code requiredFlags} 的类型。
 */
final class VkLibraryMemoryTypes {
    private final VkPhysicalDeviceMemoryProperties properties;

    VkLibraryMemoryTypes(org.lwjgl.vulkan.VkPhysicalDevice physicalDevice) {
        this.properties = VkPhysicalDeviceMemoryProperties.calloc();
        vkGetPhysicalDeviceMemoryProperties(physicalDevice, this.properties);
    }

    int find(int typeBits, int requiredFlags) {
        return find(typeBits, requiredFlags, 0);
    }

    /**
     * Selects a memory type, preferring one that also carries {@code preferredFlags}.
     *
     * <p>Several required-flag combinations match more than one heap. Host-visible memory in
     * particular is commonly exposed both uncached, where the CPU writes are write-combined and
     * reads are very slow, and host-cached. Which one a buffer wants depends on whether anything
     * reads it back, so the caller states a preference and falls back to any match.
     */
    int find(int typeBits, int requiredFlags, int preferredFlags) {
        int fallback = -1;
        for (int i = 0; i < properties.memoryTypeCount(); i++) {
            if ((typeBits & (1 << i)) == 0) continue;
            int flags = properties.memoryTypes(i).propertyFlags();
            if ((flags & requiredFlags) != requiredFlags) continue;
            if (preferredFlags != 0 && (flags & preferredFlags) == preferredFlags) return i;
            if (fallback < 0) fallback = i;
        }
        if (fallback >= 0) return fallback;
        throw new IllegalStateException("No compatible Vulkan memory type for flags 0x"
                + Integer.toHexString(requiredFlags));
    }

    void destroy() {
        if (properties != null) properties.free();
    }
}
