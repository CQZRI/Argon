/*
 * Decompiled with CFR 0.152.
 */
package lod.mc;

import java.util.Locale;

public final class NativePaths {
    private NativePaths() {
    }

    public static String platform() {
        String string;
        String string2 = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String string3 = string2.startsWith("windows") ? "windows" : (string2.contains("mac") ? "macos" : (string2.contains("linux") ? "linux" : null));
        String string4 = switch (string = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x64";
            case "aarch64", "arm64" -> "arm64";
            default -> null;
        };
        return string3 == null || string4 == null ? null : string3 + "-" + string4;
    }

    public static String resource(String string) {
        String string2 = NativePaths.platform();
        return string2 == null ? null : "/lod/native/" + string2 + "/" + System.mapLibraryName(string);
    }
}

