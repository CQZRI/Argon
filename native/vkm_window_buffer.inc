// 窗口缓冲零拷贝：native 交换链、dequeue/queue、呈现
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

static const VkStructureType VK_STRUCTURE_TYPE_NATIVE_BUFFER_ANDROID_V = (VkStructureType)1000010000;

typedef struct {
    int fd;
    int magic;          // 'b' = gralloc buffer
    uint32_t width;
    uint32_t height;
    uint32_t stride;
    uint32_t format;
    uint32_t usage;
    uint64_t bufferId;
    uint64_t consumer;
    uint64_t producer;
    uint64_t buffer;    // gralloc handle（老版本 ABI 的 handle 字段）
} native_handle_min_t;

struct ANativeWindowBufferMin {
    void* vtable;       // 或 ANativeWindowBuffer 的公共部分
    int width;
    int height;
    int stride;
    int format;
    int usage;
    void* handle;       // native_handle_t*
    int refcount;
    int reserved[6];
};

typedef VkResult (*PFN_vkGetSwapchainGrallocUsageANDROID_T)(VkDevice, int, int, int*);

static VkDevice g_nativeDevice = nullptr;
static void* g_nativeWindow = nullptr;
static VkSwapchainKHR g_nativeSwapchain = VK_NULL_HANDLE;
static VkImage g_nativeImages[8]{};
static int g_nativeImageCount = 0;
static uint32_t g_nativeWidth = 0, g_nativeHeight = 0;

static int (*g_dequeueBuffer)(void* window, void** buffer, int* fenceFd) = nullptr;
static int (*g_queueBuffer)(void* window, void* buffer, int fenceFd) = nullptr;
static int (*g_setBuffersGeometry)(void* window, int width, int height, int format) = nullptr;

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createNativeSwapchain(
        JNIEnv* env, jclass, jlong instance, jlong device, jint width, jint height) {
    char out[1024];
    out[0] = 0;

    void* egl = dlopen("libEGL.so", RTLD_NOW);
    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) {
        return env->NewStringUTF("libandroid load failed");
    }

    // 取 ANativeWindow 操作（真机 libandroid.so 有这些符号）
    void* dequeue = dlsym(android, "ANativeWindow_dequeueBuffer");
    void* queue = dlsym(android, "ANativeWindow_queueBuffer");
    void* setGeom = dlsym(android, "ANativeWindow_setBuffersGeometry");
    appendf(out, sizeof(out), "ANativeWindow fns: dequeue=%p queue=%p geom=%p\n", dequeue, queue, setGeom);
    if (!dequeue || !queue) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }
    g_dequeueBuffer = (int (*)(void*, void**, int*)) dequeue;
    g_queueBuffer = (int (*)(void*, void*, int)) queue;
    if (setGeom) g_setBuffersGeometry = (int (*)(void*, int, int, int)) setGeom;

    g_nativeWindow = getPojavWindow();
    appendf(out, sizeof(out), "pojavWindow=%p\n", g_nativeWindow);
    if (!g_nativeWindow) return env->NewStringUTF(out);

    g_nativeDevice = (VkDevice) (uintptr_t) device;
    g_nativeWidth = (uint32_t) width;
    g_nativeHeight = (uint32_t) height;

    // 1. 设置 buffer 几何（RGBA_8888=1, RGBX_8888=2; 用 format=1）
    if (g_setBuffersGeometry) {
        int r = g_setBuffersGeometry(g_nativeWindow, width, height, 1);
        appendf(out, sizeof(out), "setBuffersGeometry(%dx%d)=%d\n", width, height, r);
    }

    // 2. dequeue 一个 buffer 看能否拿到
    void* buffer = nullptr;
    int fenceFd = -1;
    int r = g_dequeueBuffer(g_nativeWindow, &buffer, &fenceFd);
    appendf(out, sizeof(out), "dequeueBuffer=%d buffer=%p fence=%d\n", r, buffer, fenceFd);
    if (r != 0 || !buffer) {
        LOGI("%s", out);
        return env->NewStringUTF(out);
    }

    // 3. 释放回去（先不建 image，验证 buffer 可用）
    if (fenceFd >= 0) close(fenceFd);
    g_queueBuffer(g_nativeWindow, buffer, -1);
    appendf(out, sizeof(out), "buffer re-queued\n");

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

// ===== VK_ANDROID_native_buffer 全链路探针 =====
struct android_native_base_lite {
    int magic;
    int version;
    void* reserved[4];
    void (*incRef)(void*);
    void (*decRef)(void*);
};

struct ANativeWindowBuffer_lite {
    android_native_base_lite common;   // 56 bytes on LP64
    int width;
    int height;
    int stride;
    int format;
    int usage_deprecated;
    unsigned int pad;
    uintptr_t layerCount;
    void* reserved1;
    void* handle;                      // native_handle_t*
    uint64_t usage;
};

struct VkNativeBufferANDROID_lite {
    VkStructureType sType;
    const void* pNext;
    const uint32_t* handle;
    int stride;
    int format;
    int usage;
    int usage2;
};

typedef VkResult (*PFN_grallocUsage)(VkDevice, VkFormat, VkImageUsageFlags, int*);
typedef VkResult (*PFN_acquireImage)(VkDevice, VkImage, int, VkSemaphore, VkFence);

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probeNativeBuffer(
        JNIEnv* env, jclass, jlong instance, jlong device, jint width, jint height) {
    char out[3072];
    out[0] = 0;

    ANativeWindow* anw = getPojavWindow();
    appendf(out, sizeof(out), "anw=%p\n", (void*) anw);
    if (anw == nullptr) return env->NewStringUTF(out);

    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) {
        appendf(out, sizeof(out), "libandroid load failed\n");
        return env->NewStringUTF(out);
    }
    auto dequeue = (int (*)(void*, void**, int*)) dlsym(android, "ANativeWindow_dequeueBuffer");
    auto queue = (int (*)(void*, void*, int)) dlsym(android, "ANativeWindow_queueBuffer");
    auto setGeom = (int (*)(void*, int, int, int)) dlsym(android, "ANativeWindow_setBuffersGeometry");
    appendf(out, sizeof(out), "dequeue=%p queue=%p geom=%p\n", dequeue, queue, setGeom);
    if (!dequeue || !queue) return env->NewStringUTF(out);

    if (setGeom) setGeom(anw, width, height, 1);

    if (g_gipa == nullptr) {
        g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
        if (g_loader) g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
    }
    if (g_gipa == nullptr) return env->NewStringUTF(out);
    auto gdpa = (PFN_vkGetDeviceProcAddr) g_gipa((VkInstance) (uintptr_t) instance, "vkGetDeviceProcAddr");
    if (gdpa == nullptr) {
        appendf(out, sizeof(out), "gdpa null\n");
        return env->NewStringUTF(out);
    }
    VkDevice dev = (VkDevice) (uintptr_t) device;
    auto createImage = (PFN_vkCreateImage) gdpa(dev, "vkCreateImage");

    void* mali = nullptr;
    char maliPath[256] = "";
    {
        FILE* maps = fopen("/proc/self/maps", "r");
        if (maps) {
            char line[512];
            while (fgets(line, sizeof(line), maps)) {
                if (strstr(line, "mali") && strstr(line, ".so")) {
                    char* path = strchr(line, '/');
                    if (path) {
                        char* end = strchr(path, '\n');
                        if (end) *end = 0;
                        void* h = dlopen(path, RTLD_NOW);
                        if (h) {
                            void* acq = dlsym(h, "vkAcquireImageANDROID");
                            if (acq) {
                                mali = h;
                                snprintf(maliPath, sizeof(maliPath), "%s", path);
                                break;
                            }
                        }
                    }
                }
            }
            fclose(maps);
        }
    }
    if (mali == nullptr) {
        const char* cands[] = {
            "/vendor/lib64/egl/libGLES_mali.so",
            "/vendor/lib64/libGLES_mali.so",
            "/system/lib64/libGLES_mali.so",
            "/vendor/lib64/hw/mt6835/vulkan.mali.so"
        };
        for (int i = 0; i < 4 && mali == nullptr; i++) {
            void* h = dlopen(cands[i], RTLD_NOW);
            if (h) { mali = h; snprintf(maliPath, sizeof(maliPath), "%s", cands[i]); }
        }
    }
    appendf(out, sizeof(out), "maliPath=%s\n", maliPath);
    auto maliAcquire = mali ? (void*) dlsym(mali, "vkAcquireImageANDROID") : nullptr;
    auto maliGralloc = mali ? (void*) dlsym(mali, "vkGetSwapchainGrallocUsageANDROID") : nullptr;
    auto maliSignal = mali ? (void*) dlsym(mali, "vkQueueSignalReleaseImageANDROID") : nullptr;
    appendf(out, sizeof(out), "mali_so=%p acquire=%p gralloc=%p signal=%p\n",
            mali, maliAcquire, maliGralloc, maliSignal);
    auto grallocUsageFn = (PFN_grallocUsage) gdpa(dev, "vkGetSwapchainGrallocUsageANDROID");
    auto acquireImageFn = (PFN_acquireImage) gdpa(dev, "vkAcquireImageANDROID");
    appendf(out, sizeof(out), "createImage=%p gralloc=%p acquire=%p\n",
            (void*) createImage, (void*) grallocUsageFn, (void*) acquireImageFn);

    int grallocUsage = 0;
    if (grallocUsageFn) {
        VkResult r = grallocUsageFn(dev, VK_FORMAT_R8G8B8A8_UNORM,
                                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT, &grallocUsage);
        appendf(out, sizeof(out), "grallocUsage result=%d usage=0x%x\n", r, grallocUsage);
    }

    void* buf = nullptr;
    int fenceFd = -1;
    int dr = dequeue(anw, &buf, &fenceFd);
    appendf(out, sizeof(out), "dequeue=%d buf=%p fence=%d\n", dr, buf, fenceFd);
    if (dr != 0 || buf == nullptr) return env->NewStringUTF(out);

    auto* b = (ANativeWindowBuffer_lite*) buf;
    appendf(out, sizeof(out), "buf %dx%d stride=%d fmt=%d usage=0x%llx handle=%p\n",
            b->width, b->height, b->stride, b->format,
            (unsigned long long) b->usage, b->handle);

    if (createImage && b->handle) {
        VkNativeBufferANDROID_lite nb{};
        nb.sType = (VkStructureType) 1000010000; // VK_STRUCTURE_TYPE_NATIVE_BUFFER_ANDROID
        nb.handle = (const uint32_t*) b->handle;
        nb.stride = b->stride;
        nb.format = b->format;
        nb.usage = grallocUsage ? grallocUsage : (int) b->usage;
        nb.usage2 = 0;

        VkImageCreateInfo ci{};
        ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
        ci.pNext = &nb;
        ci.imageType = VK_IMAGE_TYPE_2D;
        ci.format = VK_FORMAT_R8G8B8A8_UNORM;
        ci.extent.width = (uint32_t) width;
        ci.extent.height = (uint32_t) height;
        ci.extent.depth = 1;
        ci.mipLevels = 1;
        ci.arrayLayers = 1;
        ci.samples = VK_SAMPLE_COUNT_1_BIT;
        ci.tiling = VK_IMAGE_TILING_LINEAR;
        ci.usage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

        VkImage img = VK_NULL_HANDLE;
        VkResult r = createImage(dev, &ci, nullptr, &img);
        appendf(out, sizeof(out), "createImage result=%d img=%p\n", r, (void*) img);

        if (r == VK_SUCCESS && acquireImageFn) {
            VkResult ar = acquireImageFn(dev, img, fenceFd, VK_NULL_HANDLE, VK_NULL_HANDLE);
            appendf(out, sizeof(out), "acquireImage result=%d\n", ar);
        }
    }

    queue(anw, buf, -1);
    appendf(out, sizeof(out), "requeued\n");

    LOGI("%s", out);
    return env->NewStringUTF(out);
}

// ===== Android 原生 surface（替代 GLFW glfwCreateWindowSurface） =====
#ifdef __ANDROID__
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createAndroidSurface(JNIEnv* env, jclass, jlong instance) {
    ANativeWindow* win = getPojavWindow();
    if (win == nullptr) {
        LOGE("createAndroidSurface: no pojav window");
        return 0;
    }
    if (g_gipa == nullptr) {
        g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
        if (g_loader) g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
    }
    if (g_gipa == nullptr) return 0;
    auto create = (PFN_vkCreateAndroidSurfaceKHR) g_gipa((VkInstance) (uintptr_t) instance, "vkCreateAndroidSurfaceKHR");
    if (create == nullptr) {
        LOGE("createAndroidSurface: vkCreateAndroidSurfaceKHR missing");
        return 0;
    }
    VkAndroidSurfaceCreateInfoKHR ci{};
    ci.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
    ci.window = win;
    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkResult r = create((VkInstance) (uintptr_t) instance, &ci, nullptr, &surface);
    LOGI("createAndroidSurface r=%d surface=%llu", r, (unsigned long long) surface);
    return (jlong) (uintptr_t) surface;
}
#else
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createAndroidSurface(JNIEnv*, jclass, jlong) { return 0; }
#endif

// ===== ANativeWindow buffer 几何同步（swapchain 尺寸变化前必须调） =====
#ifdef __ANDROID__
extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_setBuffersGeometry(JNIEnv*, jclass, jint width, jint height) {
    ANativeWindow* win = getPojavWindow();
    if (win == nullptr) return -1;
    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) return -2;
    auto fn = (int (*)(ANativeWindow*, int, int, int)) dlsym(android, "ANativeWindow_setBuffersGeometry");
    if (fn == nullptr) return -3;
    int r = fn(win, (int) width, (int) height, 1); // WINDOW_FORMAT_RGBA_8888
    LOGI("setBuffersGeometry %dx%d -> %d", (int) width, (int) height, r);
    return r;
}
#else
extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_setBuffersGeometry(JNIEnv*, jclass, jint, jint) { return 0; }
#endif

// ===== 纯 CPU 上屏：把像素直接写进 ANativeWindow 缓冲区（绕开 Vulkan WSI） =====
typedef struct {
    int32_t width;
    int32_t height;
    int32_t stride;
    int32_t format;
    void* bits;
    uint32_t reserved[6];
} ANativeWindow_Buffer_lite;

#ifdef __ANDROID__
extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_blitToWindow(JNIEnv*, jclass, jlong pixels, jint width, jint height) {
    ANativeWindow* win = getPojavWindow();
    if (win == nullptr || pixels == 0) return -1;
    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) return -2;
    auto setGeom = (int (*)(ANativeWindow*, int, int, int)) dlsym(android, "ANativeWindow_setBuffersGeometry");
    auto lock = (int (*)(ANativeWindow*, ANativeWindow_Buffer_lite*, void*)) dlsym(android, "ANativeWindow_lock");
    auto unlockPost = (int (*)(ANativeWindow*)) dlsym(android, "ANativeWindow_unlockAndPost");
    if (!lock || !unlockPost) return -3;

    if (setGeom) setGeom(win, (int) width, (int) height, 1); // RGBA_8888

    ANativeWindow_Buffer_lite buf{};
    int lr = lock(win, &buf, nullptr);
    if (lr != 0 || buf.bits == nullptr) {
        LOGE("blitToWindow lock failed r=%d bits=%p", lr, buf.bits);
        return -4;
    }

    const uint32_t* src = (const uint32_t*) (uintptr_t) pixels;
    uint32_t* dst = (uint32_t*) buf.bits;
    int srcStride = width;
    int dstStride = buf.stride > 0 ? buf.stride : width;
    int rows = (height < buf.height) ? height : buf.height;
    for (int y = 0; y < rows; y++) {
        memcpy(dst + (size_t) y * dstStride, src + (size_t) y * srcStride, (size_t) width * 4);
    }
    int ur = unlockPost(win);
    return ur;
}
#else
extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_blitToWindow(JNIEnv*, jclass, jlong, jint, jint) { return 0; }
#endif

// ===== 零拷贝上屏：dequeue 窗口缓冲 -> gralloc 建 VkImage -> （Java 侧 blit）-> queueBuffer =====
#include <vector>
#include <utility>

static std::vector<std::pair<void*, VkImage>> g_winImageCache;
static void* g_winCurrentHandle = nullptr;
static ANativeWindowBuffer_lite* g_winCurrentBuf = nullptr;

#ifdef __ANDROID__
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_dequeueWindowImage(JNIEnv*, jclass, jint width, jint height) {
    ANativeWindow* win = getPojavWindow();
    if (win == nullptr) return 0;
    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) return 0;
    auto setGeom = (int (*)(ANativeWindow*, int, int, int)) dlsym(android, "ANativeWindow_setBuffersGeometry");
    auto deq = (int (*)(ANativeWindow*, ANativeWindowBuffer_lite**, int*)) dlsym(android, "ANativeWindow_dequeueBuffer");
    if (!deq) return 0;
    if (setGeom) setGeom(win, (int) width, (int) height, 1);

    ANativeWindowBuffer_lite* buf = nullptr;
    int fence = -1;
    int r = deq(win, &buf, &fence);
    if (fence >= 0) close(fence);
    if (r != 0 || buf == nullptr || buf->handle == nullptr) {
        LOGE("dequeueWindowImage failed r=%d buf=%p", r, (void*) buf);
        return 0;
    }
    g_winCurrentBuf = buf;
    g_winCurrentHandle = buf->handle;
    LOGI("dequeueWindowImage: buf=%ux%u stride=%d fmt=%d usage=0x%llx handle=%p",
         buf->width, buf->height, buf->stride, buf->format,
         (unsigned long long) buf->usage, buf->handle);

    for (auto& e : g_winImageCache) {
        if (e.first == buf->handle) return (jlong) e.second;
    }

    if (g_gipa == nullptr) {
        g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
        if (g_loader != nullptr) {
            g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
        }
    }
    if (g_gipa == nullptr || g_vkInstance == nullptr || g_swapchainDevice == nullptr) {
        LOGE("dequeueWindowImage: incomplete runtime gipa=%p inst=%p dev=%p",
             (void*) g_gipa, (void*) g_vkInstance, (void*) g_swapchainDevice);
        return 0;
    }
    auto gdpa = (PFN_vkGetDeviceProcAddr) g_gipa(g_vkInstance, "vkGetDeviceProcAddr");
    if (gdpa == nullptr) {
        LOGE("dequeueWindowImage: vkGetDeviceProcAddr missing");
        return 0;
    }
    auto createImage = (PFN_vkCreateImage) gdpa(g_swapchainDevice, "vkCreateImage");
    if (createImage == nullptr) {
        LOGE("dequeueWindowImage: vkCreateImage missing");
        return 0;
    }

    VkNativeBufferANDROID_lite nb{};
    nb.sType = (VkStructureType) 1000010000;
    nb.handle = (const uint32_t*) buf->handle;
    nb.stride = buf->stride;
    nb.format = buf->format;
    nb.usage = (int) buf->usage;
    nb.usage2 = 0;

    VkImageCreateInfo ci{};
    ci.sType = VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO;
    ci.pNext = &nb;
    ci.imageType = VK_IMAGE_TYPE_2D;
    ci.format = VK_FORMAT_R8G8B8A8_UNORM;
    ci.extent = { (uint32_t) width, (uint32_t) height, 1 };
    ci.mipLevels = 1;
    ci.arrayLayers = 1;
    ci.samples = VK_SAMPLE_COUNT_1_BIT;
    ci.tiling = VK_IMAGE_TILING_LINEAR;
    ci.usage = VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
    ci.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ci.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;

    VkImage img = VK_NULL_HANDLE;
    VkResult cr = createImage(g_swapchainDevice, &ci, nullptr, &img);
    LOGI("dequeueWindowImage createImage r=%d img=%llu stride=%d fmt=%d", cr, (unsigned long long) img,
         buf->stride, buf->format);
    if (cr != VK_SUCCESS) return 0;
    g_winImageCache.emplace_back(buf->handle, img);
    return (jlong) img;
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_queueWindowBuffer(JNIEnv*, jclass) {
    ANativeWindow* win = getPojavWindow();
    if (win == nullptr || g_winCurrentBuf == nullptr) return -1;
    void* android = dlopen("libandroid.so", RTLD_NOW);
    if (android == nullptr) return -2;
    auto queueFn = (int (*)(ANativeWindow*, ANativeWindowBuffer_lite*, int)) dlsym(android, "ANativeWindow_queueBuffer");
    if (!queueFn) return -3;
    int r = queueFn(win, g_winCurrentBuf, -1);
    if (r != 0) LOGE("queueWindowBuffer r=%d", r);
    return r;
}
#else
extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_dequeueWindowImage(JNIEnv*, jclass, jint, jint) { return 0; }
extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_queueWindowBuffer(JNIEnv*, jclass) { return 0; }
#endif

// ===== 离屏模式下把 instance/device 告知 C 层（供 dequeueWindowImage 建 gralloc 图像） =====
extern "C" JNIEXPORT void JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_setWindowVulkan(JNIEnv*, jclass, jlong instance, jlong device) {
    g_vkInstance = (VkInstance) (uintptr_t) instance;
    g_swapchainDevice = (VkDevice) (uintptr_t) device;
    LOGI("setWindowVulkan instance=%p device=%p", (void*) g_vkInstance, (void*) g_swapchainDevice);
}
