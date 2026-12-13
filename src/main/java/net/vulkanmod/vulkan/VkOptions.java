package net.vulkanmod.vulkan;

/**
 * 全部诊断 / 覆盖开关的唯一入口。默认值保持正常游玩行为，任何非常规路径都必须显式打开。
 */
public final class VkOptions {

    private static final int DEFAULT_DUMP_FRAME = 300;

    private VkOptions() {}

    /** 原生探针（窗口缓冲、native 交换链自检），默认关闭。 */
    public static boolean probes() {
        return Boolean.getBoolean("vulkanmod.probes");
    }

    /** 呈现链路自检：窗口缓冲清成纯绿，默认关闭。 */
    public static boolean testFill() {
        return System.getProperty("vulkanmod.testFill") != null;
    }

    /** CPU 回读上屏（WSI 不可用时的兜底），默认关闭。 */
    public static boolean cpuPresent() {
        return "1".equals(System.getProperty("vulkanmod.cpuPresent", "0"));
    }

    public static boolean forceStandardSwapchain() {
        return System.getProperty("vulkanmod.stdSwapchain") != null;
    }

    public static boolean forceCNativeSwapchain() {
        return System.getProperty("vulkanmod.cSwapchain") != null;
    }

    public static boolean offscreenRequested() {
        return System.getProperty("vulkanmod.offscreen") != null;
    }

    /** 帧导出目标帧号；0 表示关闭。 */
    public static int dumpFrame() {
        try {
            String value = System.getenv("VULKANMOD_DUMP_FRAME");
            return value == null ? DEFAULT_DUMP_FRAME : Integer.parseInt(value.trim());
        } catch (Throwable t) {
            return DEFAULT_DUMP_FRAME;
        }
    }
}
