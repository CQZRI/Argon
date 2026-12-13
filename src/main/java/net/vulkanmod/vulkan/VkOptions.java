package net.vulkanmod.vulkan;

/**
 * 全部诊断 / 覆盖开关的唯一入口。默认值保持正常游玩行为，任何非常规路径都必须显式打开。
 */
public final class VkOptions {

    private static boolean enabled(String name) {
        String value = System.getProperty(name);
        return "".equals(value) || "1".equals(value) || Boolean.parseBoolean(value);
    }

    private VkOptions() {}

    /** 原生探针（窗口缓冲、native 交换链自检），默认关闭。 */
    public static boolean probes() {
        return enabled("vulkanmod.probes");
    }

    /** 呈现链路自检：窗口缓冲清成纯绿，默认关闭。 */
    public static boolean testFill() {
        return enabled("vulkanmod.testFill");
    }

    /** CPU 回读上屏（WSI 不可用时的兜底），默认关闭。 */
    public static boolean cpuPresent() {
        return enabled("vulkanmod.cpuPresent");
    }

    public static boolean forceStandardSwapchain() {
        return enabled("vulkanmod.stdSwapchain");
    }

    public static boolean forceCNativeSwapchain() {
        return enabled("vulkanmod.cSwapchain");
    }

    public static boolean offscreenRequested() {
        return enabled("vulkanmod.offscreen");
    }

    /** 帧导出目标帧号；0 表示关闭。 */
    public static int dumpFrame() {
        try {
            String value = System.getenv("VULKANMOD_DUMP_FRAME");
            return value == null ? 0 : Math.max(0, Integer.parseInt(value.trim()));
        } catch (NumberFormatException | SecurityException ignored) {
            return 0;
        }
    }
}
