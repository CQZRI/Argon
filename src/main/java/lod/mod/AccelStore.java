/*
 * Decompiled with CFR 0.152.
 */
package lod.mod;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Locale;

public final class AccelStore {
    private static final String FILE_NAME = "lodprobe-accel.txt";

    private AccelStore() {
    }

    public static Path file(Path path) {
        return path.resolve(FILE_NAME);
    }

    public static boolean read(Path path) {
        try {
            Path path2 = AccelStore.file(path);
            if (!Files.isRegularFile(path2, new LinkOption[0])) {
                return !"0".equals(System.getProperty("lodprobe.accel", "1"));
            }
            return "ON".equals(Files.readString(path2, StandardCharsets.UTF_8).trim().toUpperCase(Locale.ROOT));
        }
        catch (Throwable throwable) {
            return false;
        }
    }

    public static void write(Path path, boolean bl) {
        try {
            Files.writeString(AccelStore.file(path), (CharSequence)(bl ? "ON" + System.lineSeparator() : "OFF" + System.lineSeparator()), StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
        }
        catch (Throwable throwable) {
            System.out.println("[lod] could not persist accel switch: " + String.valueOf(throwable));
        }
    }
}

