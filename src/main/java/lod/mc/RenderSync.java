package lod.mc;

import net.vulkanmod.vklibrary.VkLibraryDevice;
import net.vulkanmod.vklibrary.VkLibraryVulkanContext;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.KHRExternalSemaphoreFd;
import org.lwjgl.vulkan.KHRTimelineSemaphore;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImportSemaphoreFdInfoKHR;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreTypeCreateInfo;
import org.lwjgl.vulkan.VkSemaphoreWaitInfo;

import java.nio.LongBuffer;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT;

/**
 * Rust 渲染线程与 Java VkLibrary 之间的 timeline semaphore 握手。
 *
 * <p>Rust 侧 {@code lr_init} 导出它设备上的 timeline semaphore fd（{@code cfg.semaphore_fd}），
 * 每帧提交后 signal 到 {@code frame_id}；Java 这边用
 * {@code vkImportSemaphoreFdKHR(OPAQUE_FD)} 导入到 VkLibrary 的 VkDevice
 * （要求设备启用 {@code VK_KHR_external_semaphore_fd} 与 {@code timelineSemaphore} 特性），
 * 在采样共享纹理之前等待该值。
 *
 * <p>当前 wait 是 CPU 侧 {@code vkWaitSemaphoresKHR}（保证共享纹理内容已完成）。
 * TODO(GPU wait): 把 wait 挂到 VkLibraryCommandEncoder.submit 的 wait 链上
 * （VkTimelineSemaphoreSubmitInfo + 第二 wait semaphore），让等待留在 GPU 侧。
 */
public final class RenderSync {
    private static long semaphore = VK_NULL_HANDLE;
    private static VkDevice vkDevice;
    private static long lastWaited;
    private static boolean failed;
    private static boolean logged;

    private RenderSync() {
    }

    public static boolean ready() {
        return semaphore != VK_NULL_HANDLE;
    }

    /** 把 Rust 导出的 timeline semaphore fd 导入 VkLibrary 设备。 */
    public static boolean importFd(int fd) {
        if (semaphore != VK_NULL_HANDLE) {
            return true;
        }
        if (failed || fd < 0) {
            return false;
        }
        VkLibraryDevice device = VkLibraryDevice.instance();
        if (device == null) {
            return false;
        }
        VkLibraryVulkanContext context = device.context();
        if (context == null) {
            return false;
        }
        VkDevice vk = context.device();
        try (MemoryStack stack = stackPush()) {
            VkSemaphoreTypeCreateInfo typeInfo = VkSemaphoreTypeCreateInfo.calloc(stack).sType$Default()
                    .semaphoreType(KHRTimelineSemaphore.VK_SEMAPHORE_TYPE_TIMELINE_KHR)
                    .initialValue(0L);
            VkSemaphoreCreateInfo createInfo = VkSemaphoreCreateInfo.calloc(stack).sType$Default()
                    .pNext(typeInfo.address());
            LongBuffer out = stack.mallocLong(1);
            int result = vkCreateSemaphore(vk, createInfo, null, out);
            if (result != VK_SUCCESS) {
                return fail("vkCreateSemaphore(timeline)", result);
            }
            long sem = out.get(0);
            VkImportSemaphoreFdInfoKHR importInfo = VkImportSemaphoreFdInfoKHR.calloc(stack).sType$Default()
                    .semaphore(sem)
                    .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT)
                    .fd(fd);
            result = KHRExternalSemaphoreFd.vkImportSemaphoreFdKHR(vk, importInfo);
            if (result != VK_SUCCESS) {
                vkDestroySemaphore(vk, sem, null);
                return fail("vkImportSemaphoreFdKHR", result);
            }
            semaphore = sem;
            vkDevice = vk;
            System.out.println("[lod] timeline semaphore imported (fd=" + fd + ")");
            return true;
        }
    }

    /**
     * 等待 Rust 的 timeline 达到 {@code value}（CPU 阻塞 wait）。
     *
     * @return true 表示已满足（或无需等待）
     */
    public static boolean waitFor(long value) {
        if (semaphore == VK_NULL_HANDLE || value <= lastWaited) {
            return true;
        }
        try (MemoryStack stack = stackPush()) {
            VkSemaphoreWaitInfo waitInfo = VkSemaphoreWaitInfo.calloc(stack).sType$Default()
                    .flags(0)
                    .pSemaphores(stack.longs(semaphore))
                    .pValues(stack.longs(value));
            int result = KHRTimelineSemaphore.vkWaitSemaphoresKHR(vkDevice, waitInfo, 1_000_000_000L);
            if (result == VK_SUCCESS) {
                lastWaited = value;
                return true;
            }
            if (!logged) {
                logged = true;
                System.out.println("[lod] vkWaitSemaphoresKHR(" + value + ") returned " + result);
            }
            return false;
        }
    }

    public static long lastWaited() {
        return lastWaited;
    }

    /** 设备销毁前释放导入的信号量。 */
    public static void close() {
        if (semaphore != VK_NULL_HANDLE && vkDevice != null) {
            vkDestroySemaphore(vkDevice, semaphore, null);
        }
        semaphore = VK_NULL_HANDLE;
        vkDevice = null;
        lastWaited = 0L;
        failed = false;
    }

    private static boolean fail(String what, int result) {
        failed = true;
        System.out.println("[lod] " + what + " failed with VkResult " + result
                + " (需要 VK_KHR_external_semaphore_fd / timelineSemaphore)");
        return false;
    }
}
