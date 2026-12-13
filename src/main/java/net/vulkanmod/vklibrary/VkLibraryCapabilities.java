package net.vulkanmod.vklibrary;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.util.Set;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.EXTVertexAttributeDivisor.VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME;
import static org.lwjgl.vulkan.VK10.*;

/**
 * 设备能力查询的唯一来源。
 *
 * <p>架构约束：能力的探测与裁剪只允许发生在这里。{@link VkLibraryVulkanContext} 只持有它，
 * 一切 {@code pushDescriptors()} / {@code dynamicRendering()} 之类的判断都读这里，
 * 不允许在构造路径上写死 {@code false}。
 *
 * <p>两种探测来源：
 * <ul>
 *   <li>独立模式：自己枚举扩展、链式查询 feature。</li>
 *   <li>共享模式：设备由 VulkanMod 渲染器创建并已启用一组扩展，能力必须从
 *       {@code DeviceManager}/{@code Device} 读回，而不是假设全无。</li>
 * </ul>
 *
 * <p>两者的结果都会再经过一次 {@code force*} 覆盖，用于在桌面 GPU 上强制走移动端降级路径。
 */
final class VkLibraryCapabilities {
    private final boolean swapchain;
    private final boolean pushDescriptors;
    private final boolean dynamicRendering;
    private final boolean fillModeNonSolid;
    private final boolean multiDrawIndirect;
    private final boolean vertexAttributeDivisor;
    private final Set<String> extensions;
    private final String source;

    private VkLibraryCapabilities(boolean swapchain, boolean pushDescriptors, boolean dynamicRendering,
                               boolean fillModeNonSolid, boolean multiDrawIndirect,
                               boolean vertexAttributeDivisor, Set<String> extensions, String source) {
        this.swapchain = swapchain;
        this.pushDescriptors = pushDescriptors;
        this.dynamicRendering = dynamicRendering;
        this.fillModeNonSolid = fillModeNonSolid;
        this.multiDrawIndirect = multiDrawIndirect;
        this.vertexAttributeDivisor = vertexAttributeDivisor;
        this.extensions = extensions;
        this.source = source;
    }

    /** 独立模式：枚举扩展并链式查询 1.1 feature。 */
    static VkLibraryCapabilities probe(VkPhysicalDevice candidate, Set<String> extensionNames) {
        boolean dynamicExtension = extensionNames.contains(VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME)
                && extensionNames.contains("VK_KHR_depth_stencil_resolve")
                && extensionNames.contains("VK_KHR_create_renderpass2");
        boolean divisorExtension = extensionNames.contains(VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME);
        boolean dynamicRendering = false;
        boolean divisor = false;
        VkPhysicalDeviceFeatures core = VkPhysicalDeviceFeatures.calloc();
        try (MemoryStack stack = stackPush()) {
            // 从根到叶子逐个 pNext，避免覆盖（同一个坑在 Device 构造函数里也出现过）。
            long chain = org.lwjgl.system.MemoryUtil.NULL;
            VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT divisorFeatures = null;
            VkPhysicalDeviceDynamicRenderingFeaturesKHR dynamicFeatures = null;
            if (divisorExtension) {
                divisorFeatures = VkPhysicalDeviceVertexAttributeDivisorFeaturesEXT.calloc(stack).sType$Default();
                divisorFeatures.pNext(chain);
                chain = divisorFeatures.address();
            }
            if (dynamicExtension) {
                dynamicFeatures = VkPhysicalDeviceDynamicRenderingFeaturesKHR.calloc(stack).sType$Default();
                dynamicFeatures.pNext(chain);
                chain = dynamicFeatures.address();
            }
            if (chain != org.lwjgl.system.MemoryUtil.NULL) {
                VkPhysicalDeviceFeatures2 features2 = VkPhysicalDeviceFeatures2.calloc(stack)
                        .sType$Default().pNext(chain);
                org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceFeatures2(candidate, features2);
            }
            if (dynamicFeatures != null) dynamicRendering = dynamicFeatures.dynamicRendering();
            if (divisorFeatures != null) divisor = divisorFeatures.vertexAttributeInstanceRateDivisor();
            vkGetPhysicalDeviceFeatures(candidate, core);
            VkLibraryCapabilities capabilities = new VkLibraryCapabilities(
                    extensionNames.contains("VK_KHR_swapchain"),
                    extensionNames.contains(VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME),
                    dynamicRendering, core.fillModeNonSolid(), core.multiDrawIndirect(), divisor,
                    Set.copyOf(extensionNames), "probe");
            return capabilities.applyOverrides();
        } finally {
            core.free();
        }
    }

    /**
     * 共享模式：设备与扩展由 VulkanMod 渲染器创建，能力必须从已创建的设备读回。
     *
     * <p>旧实现把四项能力全部写死 false，等于共享模式下永远走最慢的降级路径
     * （push descriptor 可用却分配 descriptor set，multiDrawIndirect 可用却逐 draw 循环）。
     */
    static VkLibraryCapabilities fromRenderer() {
        net.vulkanmod.vulkan.device.Device device = net.vulkanmod.vulkan.device.DeviceManager.device;
        Set<String> extensions = java.util.Set.of();
        try {
            Set<String> enabled = net.vulkanmod.vulkan.device.DeviceManager.enabledExtensions();
            if (enabled != null) extensions = Set.copyOf(enabled);
        } catch (RuntimeException ignored) {
            // 设备尚未创建时保持空集；能力查询随后会全部走降级路径。
        }
        boolean pushDescriptors = false;
        boolean dynamicRendering = net.vulkanmod.vulkan.Vulkan.DYNAMIC_RENDERING;
        boolean vertexAttributeDivisor = false;
        boolean fillModeNonSolid = false;
        boolean multiDrawIndirect = false;
        if (device != null) {
            pushDescriptors = device.hasExtension(VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME);
            vertexAttributeDivisor = device.hasExtension(VK_EXT_VERTEX_ATTRIBUTE_DIVISOR_EXTENSION_NAME);
            fillModeNonSolid = device.availableFeatures.features().fillModeNonSolid();
            multiDrawIndirect = device.availableFeatures.features().multiDrawIndirect();
        }
        return new VkLibraryCapabilities(true, pushDescriptors, dynamicRendering, fillModeNonSolid,
                multiDrawIndirect, vertexAttributeDivisor, extensions, "renderer").applyOverrides();
    }

    /**
     * 强制降级开关。{@code vklibrary.baselineDevice} 模拟只暴露 {@code VK_KHR_swapchain} 的
     * ARM64 Android 设备，用来在桌面 GPU 上验证降级路径。
     */
    private VkLibraryCapabilities applyOverrides() {
        boolean baseline = Boolean.getBoolean("vklibrary.baselineDevice");
        return new VkLibraryCapabilities(swapchain,
                baseline || Boolean.getBoolean("vklibrary.forceDescriptorSets") ? false : pushDescriptors,
                baseline || Boolean.getBoolean("vklibrary.forceLegacyRenderPass") ? false : dynamicRendering,
                baseline || Boolean.getBoolean("vklibrary.forceNoFillModeNonSolid") ? false : fillModeNonSolid,
                baseline || Boolean.getBoolean("vklibrary.forceNoMultiDrawIndirect") ? false : multiDrawIndirect,
                baseline || Boolean.getBoolean("vklibrary.forceNoVertexAttributeDivisor") ? false : vertexAttributeDivisor,
                extensions, baseline ? source + "+baseline" : source);
    }

    boolean swapchain() { return swapchain; }
    boolean pushDescriptors() { return pushDescriptors; }
    boolean dynamicRendering() { return dynamicRendering; }
    boolean fillModeNonSolid() { return fillModeNonSolid; }
    boolean multiDrawIndirect() { return multiDrawIndirect; }
    boolean vertexAttributeDivisor() { return vertexAttributeDivisor; }
    /** 设备已启用的扩展集合；独立模式下用于创建 device，共享模式下只读。 */
    Set<String> extensions() { return extensions; }
    String source() { return source; }

    void log() {
        System.getLogger(VkLibraryCapabilities.class.getName()).log(System.Logger.Level.INFO,
                "Vulkan capabilities ({0}): dynamicRendering={1}, pushDescriptors={2}, multiDrawIndirect={3}, "
                        + "fillModeNonSolid={4}, vertexAttributeDivisor={5}, extensions={6}",
                source, dynamicRendering, pushDescriptors, multiDrawIndirect, fillModeNonSolid,
                vertexAttributeDivisor, extensions.size());
    }
}
