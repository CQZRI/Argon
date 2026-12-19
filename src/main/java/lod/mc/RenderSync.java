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
 * Rust 渲染线程与 Java VkLibrary 之间的 timeline semaphore 握手（双向）。
 *
 * <p>Rust 侧 {@code lr_init} 导出两个可导出的 timeline semaphore fd：
 * <ul>
 *   <li>{@code semaphore_fd}（渲染完成）：Java 用 {@code vkImportSemaphoreFdKHR(OPAQUE_FD)} 导入
 *       VkLibrary 设备，在采样共享纹理之前等待该值（{@link #waitForGpu(long)} 挂 GPU 侧等待）；</li>
 *   <li>{@code consumed_semaphore_fd}（消费完成）：Java 在自己的 blit 提交里 signal，
 *       Rust 写共享纹理前轮询它（{@link #armConsumedSignal(long)}），防止覆盖正在被采样的纹理。</li>
 * </ul>
 *
 * <p>{@link #waitFor(long)} 保留为 CPU 侧 {@code vkWaitSemaphoresKHR} 兜底/调试用。
 */
public final class RenderSync {
    /** 连续多少帧 Rust timeline 没有推进就判定卡死、跳过 GPU wait（防 VkLibrary 队列死等）。 */
    private static final int STALL_FRAMES = 120;

    private static long semaphore = VK_NULL_HANDLE;
    private static long consumedSemaphore = VK_NULL_HANDLE;
    private static VkDevice vkDevice;
    private static long lastWaited;
    private static boolean failed;
    private static boolean logged;
    private static long lastSeenProduced;
    private static int stalledFrames;
    private static boolean stallWarned;

    private RenderSync() {
    }

    public static boolean ready() {
        return semaphore != VK_NULL_HANDLE;
    }

    /** 把 Rust 导出的渲染完成 timeline semaphore fd 导入 VkLibrary 设备。 */
    public static boolean importFd(int fd) {
        if (semaphore != VK_NULL_HANDLE) {
            return true;
        }
        long sem = importTimelineFd(fd);
        if (sem == VK_NULL_HANDLE) {
            return false;
        }
        semaphore = sem;
        System.out.println("[lod] timeline semaphore imported (fd=" + fd + ")");
        return true;
    }

    /** 把 Rust 导出的「消费完成」timeline semaphore fd 导入 VkLibrary 设备。 */
    public static boolean importConsumedFd(int fd) {
        if (consumedSemaphore != VK_NULL_HANDLE) {
            return true;
        }
        long sem = importTimelineFd(fd);
        if (sem == VK_NULL_HANDLE) {
            return false;
        }
        consumedSemaphore = sem;
        System.out.println("[lod] consumed timeline semaphore imported (fd=" + fd + ")");
        return true;
    }

    private static long importTimelineFd(int fd) {
        if (failed || fd < 0) {
            return VK_NULL_HANDLE;
        }
        VkLibraryDevice device = VkLibraryDevice.instance();
        if (device == null) {
            return VK_NULL_HANDLE;
        }
        VkLibraryVulkanContext context = device.context();
        if (context == null) {
            return VK_NULL_HANDLE;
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
                fail("vkCreateSemaphore(timeline)", result);
                return VK_NULL_HANDLE;
            }
            long sem = out.get(0);
            VkImportSemaphoreFdInfoKHR importInfo = VkImportSemaphoreFdInfoKHR.calloc(stack).sType$Default()
                    .semaphore(sem)
                    .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_FD_BIT)
                    .fd(fd);
            result = KHRExternalSemaphoreFd.vkImportSemaphoreFdKHR(vk, importInfo);
            if (result != VK_SUCCESS) {
                vkDestroySemaphore(vk, sem, null);
                fail("vkImportSemaphoreFdKHR", result);
                return VK_NULL_HANDLE;
            }
            vkDevice = vk;
            return sem;
        }
    }

    /**
     * 等待 Rust 的 timeline 达到 {@code value}（CPU 阻塞 wait，兜底/调试用）。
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

    /** 已导入的渲染完成 timeline semaphore 句柄。 */
    public static long semaphoreHandle() {
        return semaphore;
    }

    /** 让 VkLibrary 的下一次提交 signal「消费完成」timeline 到 {@code value}（blit 之后的同一提交）。 */
    public static boolean armConsumedSignal(long value) {
        if (consumedSemaphore == VK_NULL_HANDLE || value <= 0) {
            return false;
        }
        VkLibraryDevice.signalLodConsumed(consumedSemaphore, value);
        return true;
    }

    /**
     * GPU 侧等待：把「等 Rust timeline 到 {@code value}」挂到 VkLibrary 的下一次提交，
     * 立即返回、不阻塞 CPU。
     *
     * <p>防死锁 watchdog：若 Rust 的 {@code lr_timeline_value} 连续 {@link #STALL_FRAMES} 帧
     * 没有任何推进（渲染线程 panic / device lost），就不再挂 GPU wait 并告警，
     * 避免 VkLibrary 队列永久等一个不会到来的信号。
     *
     * @return 是否已挂载 GPU wait
     */
    public static boolean waitForGpu(long value) {
        if (semaphore == VK_NULL_HANDLE || value <= 0) {
            return true;
        }
        long produced = RustFrame.timelineValue();
        if (produced >= value) {
            if (produced > lastSeenProduced) {
                lastSeenProduced = produced;
            }
            stalledFrames = 0;
            stallWarned = false;
            VkLibraryDevice.waitForLodFrame(semaphore, value);
            return true;
        }
        if (produced > lastSeenProduced) {
            lastSeenProduced = produced;
            stalledFrames = 0;
        } else if (++stalledFrames >= STALL_FRAMES) {
            stalledFrames = 0;
            if (!stallWarned) {
                stallWarned = true;
                System.out.println("[lod] rust timeline stalled at " + produced + " (waiting " + value
                        + "), skipping GPU wait until it recovers");
            }
            return false;
        }
        VkLibraryDevice.waitForLodFrame(semaphore, value);
        return true;
    }

    /** 设备销毁前释放导入的信号量。 */
    public static void close() {
        if (vkDevice != null) {
            if (semaphore != VK_NULL_HANDLE) {
                vkDestroySemaphore(vkDevice, semaphore, null);
            }
            if (consumedSemaphore != VK_NULL_HANDLE) {
                vkDestroySemaphore(vkDevice, consumedSemaphore, null);
            }
        }
        semaphore = VK_NULL_HANDLE;
        consumedSemaphore = VK_NULL_HANDLE;
        vkDevice = null;
        lastWaited = 0L;
        failed = false;
        lastSeenProduced = 0L;
        stalledFrames = 0;
        stallWarned = false;
    }

    private static void fail(String what, int result) {
        failed = true;
        System.out.println("[lod] " + what + " failed with VkResult " + result
                + " (需要 VK_KHR_external_semaphore_fd / timelineSemaphore)");
    }
}
