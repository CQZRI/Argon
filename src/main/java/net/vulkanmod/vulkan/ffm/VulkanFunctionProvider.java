package net.vulkanmod.vulkan.ffm;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import net.vulkanmod.Initializer;
import org.lwjgl.system.FunctionProvider;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

public class VulkanFunctionProvider implements FunctionProvider {
    private static final String ANDROID_LOADER = "/system/lib64/libvulkan.so";
    private static final int RTLD_NOW = 2;

    private final Pointer handle;
    private final Function dlsym;

    public VulkanFunctionProvider() {
        INSTANCE = this;
        NativeLibrary libdl = NativeLibrary.getInstance("dl");
        NativeLibrary libc = NativeLibrary.getInstance("c");

        Function setenv = libc.getFunction("setenv");
        Function dlopen = libdl.getFunction("dlopen");
        Function dlsym = libdl.getFunction("dlsym");

        probeVulkanEntries(dlopen, dlsym);

        String launcherDriverPath = System.getenv("DRIVER_PATH");
        File panvk = launcherDriverPath != null ? new File(launcherDriverPath, "libvulkan_panfrost.so") : null;

        if (panvk != null && panvk.exists()) {
            setenv.invokeInt(new Object[]{"DRIVER_LIB", panvk.getName(), 1});
            setenv.invokeInt(new Object[]{"DRIVER_PATH", launcherDriverPath, 1});
            Initializer.LOGGER.info("Using PanVK driver from launcher: {} ({} bytes)",
                                    panvk.getAbsolutePath(), panvk.length());
        } else {
            String driver = findMaliDriver();
            if (driver != null) {
                File driverFile = new File(driver);
                String driverDir = driverFile.getParent();
                String driverName = driverFile.getName();

                Initializer.LOGGER.info("Mali driver: {} ({} bytes)", driver, driverFile.length());

                setenv.invokeInt(new Object[]{"DRIVER_LIB", driverName, 1});
                setenv.invokeInt(new Object[]{"DRIVER_PATH", driverDir, 1});
                setenv.invokeInt(new Object[]{"VK_ICD_FILENAMES", driver, 1});
                setenv.invokeInt(new Object[]{"VK_DRIVER_FILES", driver, 1});

                Initializer.LOGGER.info("Forcing Vulkan driver: DRIVER_LIB={} DRIVER_PATH={}", driverName, driverDir);
            } else {
                Initializer.LOGGER.warn("No Mali Vulkan driver found under /vendor/lib64/hw");
            }
        }

        String loaderPath = ANDROID_LOADER;
        try {
            File source = new File(ANDROID_LOADER);
            if (source.exists()) {
                File copy = new File(System.getProperty("java.io.tmpdir"), "libvulkan_vmod.so");
                java.nio.file.Files.copy(source.toPath(), copy.toPath(),
                                         java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                loaderPath = copy.getAbsolutePath();
            }
        } catch (Throwable t) {
            Initializer.LOGGER.warn("Failed to copy the Vulkan loader, using original path", t);
        }

        Pointer loaded = null;
        for (String path : new String[]{loaderPath, ANDROID_LOADER, "libvulkan.so", "libvulkan.so.1"}) {
            Pointer candidate = dlopen.invokePointer(new Object[]{path, RTLD_NOW});
            if (candidate != null) {
                loaded = candidate;
                Initializer.LOGGER.info("Loaded Vulkan loader: {}", path);
                break;
            }
        }

        if (loaded == null) {
            throw new IllegalStateException("Failed to load the Vulkan loader");
        }

        this.handle = loaded;
        this.dlsym = dlsym;

        try {
            java.lang.reflect.Method method = org.lwjgl.vulkan.VK.class.getMethod("getVulkanDriverHandle");
            fclHandle = (Long) method.invoke(null);
            Initializer.LOGGER.info("FCL Vulkan handle: 0x{}", Long.toHexString(fclHandle));
        } catch (Throwable t) {
            Initializer.LOGGER.warn("FCL Vulkan handle unavailable", t);
        }
    }

    private static long fclHandle = 0;
    private static VulkanFunctionProvider INSTANCE;

    /** 当前 LWJGL 使用的函数解析器（libvr 需要拿到同一个 vkGetInstanceProcAddr）。 */
    public static VulkanFunctionProvider instance() {
        return INSTANCE;
    }

    private static void probeVulkanEntries(Function dlopen, Function dlsym) {
        String[] libs = {
                "/system/lib64/libvulkan.so",
                "/vendor/lib64/hw/mt6835/vulkan.mali.so",
                "/vendor/lib64/egl/libGLES_mali.so",
                "/vendor/lib64/libGLES_mali.so"
        };
        String[] syms = {"vk_icdGetInstanceProcAddr", "vkCreateInstance", "vkCreateAndroidSurfaceKHR"};

        for (String lib : libs) {
            if (!new File(lib).exists()) {
                continue;
            }

            Pointer h = dlopen.invokePointer(new Object[]{lib, RTLD_NOW});
            if (h == null) {
                Initializer.LOGGER.warn("Probe: failed to load {}", lib);
                continue;
            }

            StringBuilder sb = new StringBuilder();
            for (String sym : syms) {
                long addr = dlsym.invokeLong(new Object[]{h, sym});
                sb.append(' ').append(sym).append("=0x").append(Long.toHexString(addr));
            }
            Initializer.LOGGER.info("Probe {}:{}", lib, sb);
        }
    }

    private static String findMaliDriver() {
        File hw = new File("/vendor/lib64/hw");
        File[] dirs = hw.listFiles();
        if (dirs != null) {
            for (File dir : dirs) {
                File candidate = new File(dir, "vulkan.mali.so");
                if (candidate.exists()) {
                    return candidate.getAbsolutePath();
                }
            }
        }

        File direct = new File("/vendor/lib64/hw/vulkan.mali.so");
        return direct.exists() ? direct.getAbsolutePath() : null;
    }

    @Override
    public long getFunctionAddress(CharSequence functionName) {
        if (fclHandle != 0) {
            long address = net.vulkanmod.vulkan.jni.VkNativeBridge.dlsymHandle(fclHandle, functionName.toString());
            if (address != 0) {
                return address;
            }
        }
        return dlsym.invokeLong(new Object[]{handle, functionName.toString()});
    }

    @Override
    public long getFunctionAddress(ByteBuffer functionName) {
        ByteBuffer view = functionName.duplicate();
        byte[] bytes = new byte[view.remaining()];
        view.get(bytes);

        int length = 0;
        while (length < bytes.length && bytes[length] != 0) {
            length++;
        }

        return getFunctionAddress(new String(bytes, 0, length, StandardCharsets.UTF_8));
    }
}
