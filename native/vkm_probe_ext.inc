// 扩展探针：ICD / GLFW / EGL / maps / Pojav 环境 / surface 诊断
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeIcd(JNIEnv* env, jclass) {
    char out[4096];
    out[0] = 0;

    void* mali = dlopen("libGLES_mali.so", RTLD_NOW | RTLD_NOLOAD);
    appendf(out, sizeof(out), "noload libGLES_mali=%p\n", mali);
    if (mali == nullptr) {
        mali = dlopen("/vendor/lib64/egl/libGLES_mali.so", RTLD_NOW);
        appendf(out, sizeof(out), "direct libGLES_mali=%p err=%s\n", mali, mali ? "-" : dlerror());
    }
    if (mali == nullptr) {
        mali = dlopen("/vendor/lib64/hw/mt6835/vulkan.mali.so", RTLD_NOW);
        appendf(out, sizeof(out), "stub=%p err=%s\n", mali, mali ? "-" : dlerror());
    }
    if (mali == nullptr) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    typedef VkResult (VKAPI_PTR *PFN_icdGipa)(VkInstance, const char*, PFN_vkVoidFunction*);
    auto icdGipa = (PFN_icdGipa) dlsym(mali, "vk_icdGetInstanceProcAddr");
    appendf(out, sizeof(out), "vk_icdGetInstanceProcAddr=%p err=%s\n",
            (void*) icdGipa, icdGipa ? "-" : dlerror());
    if (icdGipa == nullptr) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    PFN_vkVoidFunction fn = nullptr;
    VkResult gipaResult = icdGipa(nullptr, "vkCreateInstance", &fn);
    auto icdCreateInstance = (PFN_vkCreateInstance) fn;
    appendf(out, sizeof(out), "icdGipa createInstance result=%d fn=%p\n",
            gipaResult, (void*) icdCreateInstance);

    if (icdCreateInstance != nullptr) {
        VkApplicationInfo appInfo{};
        appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
        appInfo.apiVersion = VK_API_VERSION_1_1;

        VkInstanceCreateInfo createInfo{};
        createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
        createInfo.pApplicationInfo = &appInfo;

        VkInstance icdInstance = VK_NULL_HANDLE;
        VkResult r = icdCreateInstance(&createInfo, nullptr, &icdInstance);
        appendf(out, sizeof(out), "icdCreateInstance result=%d inst=%p\n", r, (void*) icdInstance);

        if (r == VK_SUCCESS) {
            PFN_vkVoidFunction surfaceFn = nullptr;
            VkResult surfaceResult = icdGipa(icdInstance, "vkCreateAndroidSurfaceKHR", &surfaceFn);
            auto icdCreateSurface = (PFN_vkCreateAndroidSurfaceKHR) surfaceFn;
            appendf(out, sizeof(out), "icdCreateAndroidSurfaceKHR result=%d fn=%p\n",
                    surfaceResult, (void*) icdCreateSurface);

            PFN_vkVoidFunction enumFn = nullptr;
            icdGipa(icdInstance, "vkEnumeratePhysicalDevices", &enumFn);
            auto icdEnumDevices = (PFN_vkEnumeratePhysicalDevices) enumFn;
            if (icdEnumDevices != nullptr) {
                uint32_t count = 0;
                icdEnumDevices(icdInstance, &count, nullptr);
                appendf(out, sizeof(out), "icdDevices=%u\n", count);
            }

            PFN_vkVoidFunction destroyFn = nullptr;
            icdGipa(icdInstance, "vkDestroyInstance", &destroyFn);
            auto destroyInstance = (PFN_vkDestroyInstance) destroyFn;
            if (destroyInstance != nullptr) {
                destroyInstance(icdInstance, nullptr);
            }
        }
    }

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeGlfw(JNIEnv* env, jclass, jlong window) {
    char out[4096];
    out[0] = 0;

    void* glfw = dlopen("libglfw.so", RTLD_NOW | RTLD_NOLOAD);
    appendf(out, sizeof(out), "noload libglfw=%p\n", glfw);
    if (glfw == nullptr) {
        const char* paths[] = {
                "/data/user/0/com.tungsten.fcl/app_runtime/lwjgl/3.4.1/natives/arm64-v8a/libglfw.so",
                "/data/user/0/com.tungsten.fcl/app_runtime/lwjgl/3.4.1/natives/arm64-v8a/libglfw.so"
        };
        for (const char* path : paths) {
            glfw = dlopen(path, RTLD_NOW);
            appendf(out, sizeof(out), "direct %s=%p err=%s\n", path, glfw, glfw ? "-" : dlerror());
            if (glfw != nullptr) break;
        }
    }
    if (glfw == nullptr) {
        LOGI("%s", out);
        return env->NewStringUTF(out);
    }

    void* getAndroidWindow = dlsym(glfw, "glfwGetAndroidWindow");
    appendf(out, sizeof(out), "glfwGetAndroidWindow=%p err=%s\n",
            getAndroidWindow, getAndroidWindow ? "-" : dlerror());

    if (getAndroidWindow != nullptr && window != 0) {
        typedef void* (*PFN_GetAndroidWindow)(void*);
        auto fn = (PFN_GetAndroidWindow) getAndroidWindow;
        void* anativeWindow = fn((void*) window);
        appendf(out, sizeof(out), "ANativeWindow=%p\n", anativeWindow);
    }

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

#include <EGL/egl.h>

#ifndef EGL_NATIVE_WINDOW
#define EGL_NATIVE_WINDOW 0x3055
#endif

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeEgl(JNIEnv* env, jclass) {
    char out[4096];
    out[0] = 0;

    void* egl = dlopen("libEGL.so", RTLD_NOW);
    appendf(out, sizeof(out), "libEGL=%p err=%s\n", egl, egl ? "-" : dlerror());
    if (egl == nullptr) {
        LOGI("%s", out);
        return env->NewStringUTF(out);
    }

    auto getCurrentDisplay = (EGLDisplay (*)()) dlsym(egl, "eglGetCurrentDisplay");
    auto getCurrentSurface = (EGLSurface (*)(EGLint)) dlsym(egl, "eglGetCurrentSurface");
    auto querySurface = (EGLBoolean (*)(EGLDisplay, EGLSurface, EGLint, EGLint*))
            dlsym(egl, "eglQuerySurface");
    appendf(out, sizeof(out), "fns: display=%p surface=%p query=%p\n",
            (void*) getCurrentDisplay, (void*) getCurrentSurface, (void*) querySurface);

    if (getCurrentDisplay == nullptr || getCurrentSurface == nullptr) {
        LOGI("%s", out);
        return env->NewStringUTF(out);
    }

    EGLDisplay display = getCurrentDisplay();
    EGLSurface surface = getCurrentSurface(EGL_DRAW);
    appendf(out, sizeof(out), "display=%p surface=%p\n", (void*) display, (void*) surface);

    if (display != EGL_NO_DISPLAY && surface != EGL_NO_SURFACE && querySurface != nullptr) {
        EGLint value = 0;
        EGLBoolean ok = querySurface(display, surface, EGL_NATIVE_WINDOW, &value);
        appendf(out, sizeof(out), "query=%d ANativeWindow=%p\n", ok, (void*) (uintptr_t) value);
    }

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeMaps(JNIEnv* env, jclass) {
    char out[8192];
    out[0] = 0;

    FILE* file = fopen("/proc/self/maps", "r");
    if (file == nullptr) {
        appendf(out, sizeof(out), "cannot open maps\n");
        return env->NewStringUTF(out);
    }

    char line[512];
    bool seenVulkan = false;
    bool seenMali = false;
    bool seenMobileGl = false;
    bool seenEgl = false;

    while (fgets(line, sizeof(line), file) != nullptr) {
        bool interesting = false;
        if (!seenVulkan && strstr(line, "libvulkan")) { seenVulkan = true; interesting = true; }
        else if (!seenMali && strstr(line, "libGLES_mali")) { seenMali = true; interesting = true; }
        else if (!seenMobileGl && strstr(line, "libMobileGL")) { seenMobileGl = true; interesting = true; }
        else if (!seenEgl && strstr(line, "libEGL")) { seenEgl = true; interesting = true; }

        if (interesting) {
            appendf(out, sizeof(out), "%.120s\n", line);
        }
    }
    fclose(file);

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

#ifdef __ANDROID__
static ANativeWindow* getPojavWindow() {
    const char* env = getenv("POJAV_ENVIRON");
    if (env == nullptr || *env == 0) {
        return nullptr;
    }
    void* envPtr = (void*) strtoul(env, nullptr, 16);
    if (envPtr == nullptr) {
        return nullptr;
    }
    return *(ANativeWindow**) envPtr;
}
#endif

#ifdef __ANDROID__
extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probePojavEnv(JNIEnv* env, jclass) {
    char out[4096];
    out[0] = 0;

    const char* envValue = getenv("POJAV_ENVIRON");
    appendf(out, sizeof(out), "POJAV_ENVIRON=%s\n", envValue ? envValue : "(null)");

    ANativeWindow* window = getPojavWindow();
    appendf(out, sizeof(out), "pojavWindow=%p\n", window);

    if (window != nullptr) {
        void* android = dlopen("libandroid.so", RTLD_NOW);
        if (android != nullptr) {
            auto getWidth = (int (*)(ANativeWindow*)) dlsym(android, "ANativeWindow_getWidth");
            auto getHeight = (int (*)(ANativeWindow*)) dlsym(android, "ANativeWindow_getHeight");
            if (getWidth != nullptr && getHeight != nullptr) {
                appendf(out, sizeof(out), "size=%dx%d\n", getWidth(window), getHeight(window));
            }
        }
    }

    LOGI("%s", out);
    return env->NewStringUTF(out);
}
#endif

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getSurfaceDiagnosis(JNIEnv* env, jclass) {
    char out[512];
    snprintf(out, sizeof(out), "fn=%p window=%p result=%d",
             g_lastSurfaceFn, g_lastWindow, (int) g_lastSurfaceResult);
    return env->NewStringUTF(out);
}
