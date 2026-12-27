package lod.mc;

/**
 * Argon vr 模式的渲染所有权与逐项开关（方便原版/混合/Argon 之间的 A/B）。
 *
 * <p>系统属性：{@code argon.vr.ownership=hybrid|argon|vanilla}、{@code argon.vr.compat=hybrid|strict|full}、
 * {@code argon.vr.skip.world|gui|post|lightmap|outline|upload=false} 可单独恢复某个原版 pass（默认都跳过）。
 * 可选独占模式：{@code argon.vr.exclusive=true|false}；未设置时，{@code ownership=argon}
 * 或 {@code compat=full} 会自动启用。启用后 Rust 独占窗口交换链，Java 不再走旧的整帧交换链。
 */
public final class VrOptions {
    public enum RenderOwnership { VANILLA, HYBRID, ARGON }

    public enum CompatibilityMode { STRICT_VANILLA, HYBRID_COMPATIBLE, FULL_OVERRIDE }

    private VrOptions() {
    }

    private static boolean flag(String name, boolean def) {
        String v = System.getProperty(name);
        if (v == null) {
            return def;
        }
        return "".equals(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
    }

    public static RenderOwnership ownership() {
        if (!VrHost.enabled()) {
            return RenderOwnership.VANILLA;
        }
        String v = System.getProperty("argon.vr.ownership", "hybrid");
        if ("argon".equalsIgnoreCase(v)) {
            return RenderOwnership.ARGON;
        }
        if ("vanilla".equalsIgnoreCase(v)) {
            return RenderOwnership.VANILLA;
        }
        return RenderOwnership.HYBRID;
    }

    public static CompatibilityMode compatibility() {
        String v = System.getProperty("argon.vr.compat", "hybrid");
        if ("strict".equalsIgnoreCase(v)) {
            return CompatibilityMode.STRICT_VANILLA;
        }
        if ("full".equalsIgnoreCase(v)) {
            return CompatibilityMode.FULL_OVERRIDE;
        }
        return CompatibilityMode.HYBRID_COMPATIBLE;
    }

    /**
     * 可选 Argon 独占模式：Rust 独占窗口交换链与整帧绘制，Java 只保留 extract 与 GUI 数据捕获。
     * 显式设置 {@code argon.vr.exclusive} 时以它为准；未设置时由 ownership=argon 或 compat=full 启用。
     */
    public static boolean exclusive() {
        if (!VrHost.enabled()) {
            return false;
        }
        String v = System.getProperty("argon.vr.exclusive");
        if (v != null) {
            return "".equals(v) || "1".equals(v) || "true".equalsIgnoreCase(v);
        }
        return ownership() == RenderOwnership.ARGON
                || compatibility() == CompatibilityMode.FULL_OVERRIDE;
    }

    private static boolean skip(String name) {
        if (ownership() == RenderOwnership.VANILLA
                || compatibility() == CompatibilityMode.STRICT_VANILLA) {
            return false;
        }
        if (exclusive()) {
            return true;
        }
        return flag(name, true);
    }

    public static boolean skipWorld() {
        return skip("argon.vr.skip.world");
    }

    public static boolean skipGui() {
        return skip("argon.vr.skip.gui");
    }

    public static boolean skipPost() {
        return skip("argon.vr.skip.post");
    }

    public static boolean skipLightmap() {
        return skip("argon.vr.skip.lightmap");
    }

    public static boolean skipOutline() {
        return skip("argon.vr.skip.outline");
    }

    public static boolean skipUpload() {
        return skip("argon.vr.skip.upload");
    }

    // Rust 的 surface 选择器使用固定半径，且首次接收后不能在同一实例切回旧协议。
    static final boolean SURFACE_LOD = lodEnabled() && flag("argon.vr.lod.surface", true)
            && lodRadius() == 1500.0;

    public static boolean lodEnabled() {
        return flag("argon.vr.lod.enabled", true);
    }

    public static long lodRefreshMs() {
        return Math.max(1000L, Long.getLong("argon.vr.global.refresh.ms", 60_000L));
    }

    public static double lodRadius() {
        return Math.max(64.0, Double.parseDouble(System.getProperty("argon.vr.lod.radius", "1500")));
    }
}
