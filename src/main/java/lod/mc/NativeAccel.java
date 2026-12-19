/*
 * Decompiled with CFR 0.152.
 */
package lod.mc;

import java.nio.file.Path;
import lod.core.Config;
import lod.core.HeightmapMesher;
import lod.core.LodSection;
import lod.mc.RustMesher;
import lod.mod.AccelStore;

public final class NativeAccel {
    private static boolean enabled;
    private static String status;

    private NativeAccel() {
    }

    public static void initialise(Path path) {
        enabled = AccelStore.read(path);
        if (enabled) {
            RustMesher.initialise();
            status = RustMesher.available() ? "ON (mesh)" : "ON but native unavailable, using java";
        } else {
            status = "OFF";
        }
        System.out.println("[lod] native accel " + status);
    }

    public static boolean enabled() {
        return enabled && RustMesher.available();
    }

    public static String status() {
        return status;
    }

    public static HeightmapMesher.Mesh mesh(LodSection lodSection, Config config) {
        return NativeAccel.enabled() ? RustMesher.build(lodSection, config) : HeightmapMesher.build(lodSection, config);
    }

    static {
        status = "not initialised";
    }
}

