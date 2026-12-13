package net.vulkanmod.vulkan.jni;

import java.nio.file.Path;

public final class VkNativeBridge {
    private static boolean loaded;

    private VkNativeBridge() {}

    public static void loadFrom(Path path) {
        if (loaded) {
            return;
        }
        System.load(path.toAbsolutePath().toString());
        loaded = true;
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static native String probe();

    public static native String init(long window);

    public static native String probeIcd();

    public static native String probeGlfw(long window);

    public static native String probeEgl();

    public static native String probeMaps();

    public static native String probePojavEnv();

    public static native String getSurfaceDiagnosis();

    public static native long getPojavWindowHandle();

    public static native String probeEglConflict();

    public static native String createNativeSwapchain(long instance, long device, int width, int height);

    public static native String probeNativeBuffer(long instance, long device, int width, int height);

    public static native long createAndroidSurface(long instance);

    public static native int setBuffersGeometry(int width, int height);

    public static native int blitToWindow(long pixels, int width, int height);

    public static native long dequeueWindowImage(int width, int height);

    public static native int queueWindowBuffer();

    public static native void setWindowVulkan(long instance, long device);

    public static native String createSwapchain(long instance, long surface, int width, int height, long device);

    public static native int acquireNextImage(long semaphore);

    public static native int presentImage(int imageIndex, long semaphore);

    public static native void setPresentQueue(long queue);

    public static native long[] getSwapchainImages();

    public static native int getSwapchainFormat();

    public static native int getSwapchainWidth();

    public static native int getSwapchainHeight();

    public static native void setBufferDevice(long device, long physicalDevice);

    public static native long createBuffer(long size, int usage, boolean hostVisible);

    public static native long mapBuffer(long buffer, long offset, long size, int flags);

    public static native void unmapBuffer(long buffer);

    public static native void destroyBuffer(long buffer);

    public static native long dlsymHandle(long handle, String name);

    public static native long createSurfaceFromAndroid(long instance, Object surface);

    public static Object findAndroidSurface() {
        try {
            Class<?> activityThreadClass = Class.forName("android.app.ActivityThread");
            Object activityThread = activityThreadClass.getMethod("currentActivityThread").invoke(null);
            java.lang.reflect.Field activitiesField = activityThreadClass.getDeclaredField("mActivities");
            activitiesField.setAccessible(true);
            java.util.Map<?, ?> activities = (java.util.Map<?, ?>) activitiesField.get(activityThread);

            for (Object record : activities.values()) {
                Object activity = record.getClass().getField("activity").get(record);
                if (activity == null) {
                    continue;
                }
                Object window = activity.getClass().getMethod("getWindow").invoke(activity);
                Object decorView = window.getClass().getMethod("getDecorView").invoke(window);
                Object surface = findSurfaceInView(decorView);
                if (surface != null) {
                    return surface;
                }
            }
        } catch (Throwable t) {
            System.err.println("findAndroidSurface failed: " + t);
        }
        return null;
    }

    private static Object findSurfaceInView(Object view) throws Exception {
        if (view == null) {
            return null;
        }
        Class<?> surfaceViewClass = Class.forName("android.view.SurfaceView");
        if (surfaceViewClass.isInstance(view)) {
            Object holder = surfaceViewClass.getMethod("getHolder").invoke(view);
            Object surface = holder.getClass().getMethod("getSurface").invoke(holder);
            if (surface != null) {
                return surface;
            }
        }
        Class<?> viewGroupClass = Class.forName("android.view.ViewGroup");
        if (viewGroupClass.isInstance(view)) {
            int count = (Integer) viewGroupClass.getMethod("getChildCount").invoke(view);
            for (int i = 0; i < count; i++) {
                Object child = viewGroupClass.getMethod("getChildAt", int.class).invoke(view, i);
                Object surface = findSurfaceInView(child);
                if (surface != null) {
                    return surface;
                }
            }
        }
        return null;
    }
}
