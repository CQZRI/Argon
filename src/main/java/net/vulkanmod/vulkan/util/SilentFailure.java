package net.vulkanmod.vulkan.util;

import net.vulkanmod.Initializer;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 预期内的降级失败：不抛出，但每个调用点只记录一次，避免问题被完全吞掉。
 */
public final class SilentFailure {

    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();

    private SilentFailure() {}

    public static void log(String context, Throwable t) {
        if (SEEN.add(context)) {
            Initializer.LOGGER.debug("[vkdiag] {} 降级: {}", context, t.toString());
        }
    }
}
