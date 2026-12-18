package net.vulkanmod.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.vulkanmod.config.video.VideoModeSet;

import java.io.FileReader;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.StandardCopyOption;

public class Config {
    public VideoModeSet.VideoMode videoMode = VideoModeSet.getDummy().getVideoMode();
    public int windowMode = 0;

    public int advCulling = 2;
    public boolean indirectDraw = true;

    public boolean uniqueOpaqueLayer = true;
    public boolean entityCulling = true;
    public int device = -1;
    public boolean useWayland = false;

    public int ambientOcclusion = 1;
    public int frameQueueSize = 2;
    public int builderThreads = 0;

    public boolean backFaceCulling = true;
    public boolean textureAnimations = true;

    public boolean frameStats = false;

    /** Only values edited on the VkLibrary page are committed. */
    public record Graphics(int queueSize, boolean textureAnimations, boolean entityCulling,
                           boolean backFaceCulling, boolean frameStats) {
        public void applyTo(Config config) {
            config.frameQueueSize = queueSize;
            config.textureAnimations = textureAnimations;
            config.entityCulling = entityCulling;
            config.backFaceCulling = backFaceCulling;
            config.frameStats = frameStats;
        }
    }

    public Graphics graphics() {
        return new Graphics(frameQueueSize, textureAnimations, entityCulling, backFaceCulling, frameStats);
    }

    public synchronized void saveGraphics(Graphics options) throws IOException {
        // Keep the live instance (also referenced by the legacy options API) unchanged on failure.
        Config snapshot = GSON.fromJson(GSON.toJsonTree(this), Config.class);
        options.applyTo(snapshot);
        snapshot.save();
        options.applyTo(this);
    }

    public synchronized void write() {
        try {
            save();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException("Cannot write " + CONFIG_PATH, e);
        }
    }

    private void save() throws IOException {
        Path parent = CONFIG_PATH.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        Path pending = Files.createTempFile(parent, "vulkanmod_settings-", ".tmp");
        try {
            Files.writeString(pending, GSON.toJson(this) + System.lineSeparator());
            try {
                Files.move(pending, CONFIG_PATH, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(pending, CONFIG_PATH, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static Path CONFIG_PATH;

    private static final Gson GSON = new GsonBuilder()
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE)
            .create();

    public static Config load(Path path) {
        Config config;
        Config.CONFIG_PATH = path;

        if (Files.exists(path)) {
            try (FileReader fileReader = new FileReader(path.toFile())) {
                config = GSON.fromJson(fileReader, Config.class);
            } catch (IOException exception) {
                throw new RuntimeException(exception.getMessage());
            }
        }
        else {
            config = new Config();
            config.write();
        }

        if (config == null) config = new Config();
        config.frameQueueSize = Math.clamp(config.frameQueueSize, 2, 5);
        return config;
    }
}
