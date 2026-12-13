// Surface：Android surface 创建与 EGL 冲突检查
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

#ifdef __ANDROID__
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createSurfaceFromAndroid(
        JNIEnv* env, jclass, jlong instance, jobject surface) {
    ANativeWindow* nativeWindow = getPojavWindow();
    if (nativeWindow == nullptr && surface != nullptr) {
        void* android = dlopen("libandroid.so", RTLD_NOW);
        if (android != nullptr) {
            typedef ANativeWindow* (*PFN_fromSurface)(JNIEnv*, jobject);
            auto fromSurface = (PFN_fromSurface) dlsym(android, "ANativeWindow_fromSurface");
            if (fromSurface != nullptr) {
                nativeWindow = fromSurface(env, surface);
            }
        }
    }
    LOGI("createSurfaceFromAndroid window=%p", nativeWindow);
    if (nativeWindow == nullptr) {
        return 0;
    }

    if (g_gipa == nullptr) {
        g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
        if (g_loader != nullptr) {
            g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
        }
    }
    if (g_gipa == nullptr) {
        LOGI("gipa unavailable");
        return 0;
    }

    auto createSurface = (PFN_vkCreateAndroidSurfaceKHR)
            g_gipa((VkInstance) (uintptr_t) instance, "vkCreateAndroidSurfaceKHR");
    LOGI("createSurfaceFromAndroid fn=%p instance=%p", (void*) createSurface, (void*) (uintptr_t) instance);
    if (createSurface == nullptr) {
        return 0;
    }

    VkAndroidSurfaceCreateInfoKHR surfaceInfo{};
    surfaceInfo.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
    surfaceInfo.window = nativeWindow;

    g_lastSurfaceFn = (void*) createSurface;
    g_lastWindow = nativeWindow;

    VkSurfaceKHR createdSurface = VK_NULL_HANDLE;
    VkResult result = createSurface((VkInstance) (uintptr_t) instance, &surfaceInfo, nullptr, &createdSurface);
    g_lastSurfaceResult = result;
    LOGI("createSurfaceFromAndroid result=%d surface=%p", result, (void*) createdSurface);

    return (jlong) (uintptr_t) createdSurface;
}
#endif

extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_dlsymHandle(JNIEnv* env, jclass, jlong handle, jstring name) {
    if (handle == 0 || name == nullptr) {
        return 0;
    }
    const char* symbol = env->GetStringUTFChars(name, nullptr);
    void* address = dlsym((void*) (uintptr_t) handle, symbol);
    env->ReleaseStringUTFChars(name, symbol);
    return (jlong) (uintptr_t) address;
}

#ifdef __ANDROID__
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getPojavWindowHandle(JNIEnv* env, jclass) {
    ANativeWindow* window = getPojavWindow();
    return (jlong) (uintptr_t) window;
}
#endif

#ifdef __ANDROID__
extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeEglConflict(JNIEnv* env, jclass) {
    char out[1024];
    out[0] = 0;

    void* egl = dlopen("libEGL.so", RTLD_NOW);
    if (egl == nullptr) {
        appendf(out, sizeof(out), "libEGL load failed: %s\n", dlerror());
        return env->NewStringUTF(out);
    }

    auto getCurrentDisplay = (EGLDisplay (*)()) dlsym(egl, "eglGetCurrentDisplay");
    auto getCurrentSurface = (EGLSurface (*)(EGLint)) dlsym(egl, "eglGetCurrentSurface");
    auto querySurface = (EGLBoolean (*)(EGLDisplay, EGLSurface, EGLint, EGLint*))
            dlsym(egl, "eglQuerySurface");

    if (getCurrentDisplay == nullptr || getCurrentSurface == nullptr || querySurface == nullptr) {
        appendf(out, sizeof(out), "egl fns missing\n");
        return env->NewStringUTF(out);
    }

    EGLDisplay display = getCurrentDisplay();
    EGLSurface surface = getCurrentSurface(EGL_DRAW);
    appendf(out, sizeof(out), "eglDisplay=%p eglSurface=%p\n", (void*) display, (void*) surface);

    ANativeWindow* pojavWindow = getPojavWindow();
    appendf(out, sizeof(out), "pojavWindow=%p\n", (void*) pojavWindow);

    if (display != EGL_NO_DISPLAY && surface != EGL_NO_SURFACE) {
        EGLint value = 0;
        querySurface(display, surface, EGL_NATIVE_WINDOW, &value);
        appendf(out, sizeof(out), "eglNativeWindow=%p same=%d\n",
                (void*) (uintptr_t) value,
                value != 0 && (uintptr_t) value == (uintptr_t) pojavWindow ? 1 : 0);
    }

    LOGI("%s", out);
    return env->NewStringUTF(out);
}
#endif
