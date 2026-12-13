package net.vulkanmod.malivk;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * MaliVk's own version string, generated at build time into {@code malivk-version.txt} by
 * {@code build.gradle.kts} (the {@code generateMaliVkVersion} task). Read as a classpath resource
 * rather than a jar manifest attribute: {@code Package.getImplementationVersion()} depends on the
 * classloader populating package version info from the manifest, which FML's transforming
 * classloader does not do, so it always returns null for a mod's own classes.
 */
final class MaliVkVersion {
    private static final String VALUE = load();

    private MaliVkVersion() {}

    static String get() { return VALUE; }

    private static String load() {
        try (InputStream in = MaliVkVersion.class.getResourceAsStream("/malivk-version.txt")) {
            if (in == null) return "dev";
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        } catch (IOException e) {
            return "dev";
        }
    }
}
