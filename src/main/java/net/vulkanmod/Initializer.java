package net.vulkanmod;

import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLPaths;
import net.vulkanmod.config.Config;
import net.vulkanmod.config.Platform;
import net.vulkanmod.config.UpdateChecker;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

@Mod("vulkanmod")
public class Initializer {
    public static final Logger LOGGER = LogManager.getLogger("VulkanMod");


    private static void installVulkanFunctionProvider() {
        try {
            Class<?> vkClass = Class.forName("org.lwjgl.vulkan.VK");

            try {
                vkClass.getMethod("destroy").invoke(null);
            } catch (Throwable t) {
                net.vulkanmod.vulkan.util.SilentFailure.log("VK.destroy 反射", t);
            }

            Object provider = Class.forName("net.vulkanmod.vulkan.ffm.VulkanFunctionProvider")
                                   .getConstructor()
                                   .newInstance();

            vkClass.getMethod("create", Class.forName("org.lwjgl.system.FunctionProvider"))
                   .invoke(null, provider);

            LOGGER.info("Installed custom Vulkan function provider");
        } catch (Throwable t) {
            LOGGER.warn("Failed to install custom Vulkan function provider", t);
        }
    }

    private static String VERSION;
    public static Config CONFIG;

    static {
        if (System.getenv("ANDROID_ROOT") != null || "Dalvik".equals(System.getProperty("java.vm.name"))) {
            setupNative("shaderc", "libshaderc.so");
            setupNative("vma", "liblwjgl_vma.so");
            loadVkNative();
            installVulkanFunctionProvider();
        }
    }


    private static void loadVkNative() {
        String arch = System.getProperty("os.arch", "");
        String dir = (arch.equals("aarch64") || arch.equals("arm64")) ? "arm64" : null;
        if (dir == null) {
            return;
        }

        String resource = "/linux/" + dir + "/libvulkanmod_native.so";
        try (InputStream in = Initializer.class.getResourceAsStream(resource)) {
            if (in == null) {
                LOGGER.warn("Bundled VkNative library was not found");
                return;
            }

            Path tmp = Files.createTempDirectory("vulkanmod-native").resolve("libvulkanmod_native.so");
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            tmp.toFile().deleteOnExit();

            net.vulkanmod.vulkan.jni.VkNativeBridge.loadFrom(tmp);
            LOGGER.info("Loaded VkNative library (no probe)");
        } catch (Throwable t) {
            LOGGER.warn("VkNative load failed", t);
        }
    }

    private static void setupNative(String module, String fileName) {
        if (System.getProperty("org.lwjgl." + module + ".libname") != null) {
            return;
        }

        String arch = System.getProperty("os.arch", "");
        String dir;
        if (arch.equals("aarch64") || arch.equals("arm64")) {
            dir = "arm64";
        } else if (arch.startsWith("arm")) {
            dir = "arm32";
        } else {
            return;
        }

        String resource = "/linux/" + dir + "/org/lwjgl/" + module + "/" + fileName;
        try (InputStream in = Initializer.class.getResourceAsStream(resource)) {
            if (in == null) {
                return;
            }

            Path tmp = Files.createTempDirectory("vulkanmod-android-natives").resolve(fileName);
            Files.copy(in, tmp, StandardCopyOption.REPLACE_EXISTING);
            tmp.toFile().deleteOnExit();

            System.setProperty("org.lwjgl." + module + ".libname", tmp.toAbsolutePath().toString());
            LOGGER.info("Using bundled {} native: {}", module, tmp);
        } catch (Throwable t) {
            LOGGER.warn("Failed to unpack bundled {} native", module, t);
        }
    }

    public Initializer(IEventBus modEventBus) {
        VERSION = ModList.get()
                        .getModContainerById("vulkanmod")
                        .map(container -> container.getModInfo().getVersion().toString())
                        .orElse("unknown");

        LOGGER.info("== VulkanMod ==");

        var configPath = FMLPaths.CONFIGDIR.get().resolve("vulkanmod_settings.json");

        CONFIG = loadConfig(configPath);
        net.vulkanmod.vklibrary.VkLibraryFrameStats.setEnabled(
                CONFIG.frameStats || Boolean.getBoolean("vklibrary.frameStats"));
        Platform.init();

        try {
            Class.forName("net.vulkanmod.compat.FrapiCompat").getMethod("register").invoke(null);
        } catch (Throwable e) {
            LOGGER.warn("Fabric Renderer API is not available, FRAPI compatibility is disabled");
        }

        UpdateChecker.checkForUpdates();

        try {
            new lod.mod.LodProbeMod();
        } catch (Throwable t) {
            LOGGER.warn("LOD probe init failed", t);
        }
    }

    private static Config loadConfig(Path path) {
        return Config.load(path);
    }

    public static String getVersion() {
        return VERSION;
    }
}
