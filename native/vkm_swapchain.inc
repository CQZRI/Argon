// 交换链：创建、获取图像、呈现
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

// ==================== C++ 侧完整 swapchain ====================
static VkDevice g_swapchainDevice = VK_NULL_HANDLE;
static VkInstance g_vkInstance = VK_NULL_HANDLE;
static VkSwapchainKHR g_swapchain = VK_NULL_HANDLE;
static uint32_t g_swapchainFormat = 0;
static uint32_t g_swapchainWidth = 0;
static uint32_t g_swapchainHeight = 0;
static uint32_t g_swapchainImageCount = 0;
static VkImage g_swapchainImages[8];
static VkQueue g_presentQueue = VK_NULL_HANDLE;
static PFN_vkCreateSwapchainKHR g_createSwapchain = nullptr;
static PFN_vkGetSwapchainImagesKHR g_getSwapchainImages = nullptr;
static PFN_vkAcquireNextImageKHR g_acquireNextImage = nullptr;
static PFN_vkQueuePresentKHR g_presentQueueFn = nullptr;
static PFN_vkDestroySwapchainKHR g_destroySwapchain = nullptr;

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createSwapchain(
        JNIEnv* env, jclass, jlong instance, jlong surface, jint width, jint height, jlong device) {
    if (g_gipa == nullptr) {
        g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
        if (g_loader != nullptr) {
            g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
        }
        LOGI("createSwapchain: gipa lazily loaded %p", (void*) g_gipa);
    }
    if (g_gipa == nullptr) {
        LOGE("createSwapchain: gipa unavailable");
        return env->NewStringUTF("gipa unavailable");
    }

    g_swapchainDevice = (VkDevice) (uintptr_t) device;
    g_swapchainWidth = (uint32_t) width;
    g_swapchainHeight = (uint32_t) height;

    VkInstance vkInstance = (VkInstance) (uintptr_t) instance;
    g_vkInstance = vkInstance;
    VkSurfaceKHR vkSurface = (VkSurfaceKHR) (uintptr_t) surface;

    g_createSwapchain = (PFN_vkCreateSwapchainKHR) g_gipa(vkInstance, "vkCreateSwapchainKHR");
    g_getSwapchainImages = (PFN_vkGetSwapchainImagesKHR) g_gipa(vkInstance, "vkGetSwapchainImagesKHR");
    g_acquireNextImage = (PFN_vkAcquireNextImageKHR) g_gipa(vkInstance, "vkAcquireNextImageKHR");
    g_presentQueueFn = (PFN_vkQueuePresentKHR) g_gipa(vkInstance, "vkQueuePresentKHR");
    g_destroySwapchain = (PFN_vkDestroySwapchainKHR) g_gipa(vkInstance, "vkDestroySwapchainKHR");

    if (!g_createSwapchain || !g_getSwapchainImages || !g_acquireNextImage || !g_presentQueueFn) {
        LOGE("missing swapchain fns");
        return env->NewStringUTF("missing swapchain fns");
    }

    // 查询 surface 能力
    auto getCaps = (PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR)
            g_gipa(vkInstance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR");
    auto getFormats = (PFN_vkGetPhysicalDeviceSurfaceFormatsKHR)
            g_gipa(vkInstance, "vkGetPhysicalDeviceSurfaceFormatsKHR");
    auto getModes = (PFN_vkGetPhysicalDeviceSurfacePresentModesKHR)
            g_gipa(vkInstance, "vkGetPhysicalDeviceSurfacePresentModesKHR");

    VkPhysicalDevice phys = nullptr;
    {
        uint32_t count = 0;
        auto enumDevices = (PFN_vkEnumeratePhysicalDevices) g_gipa(vkInstance, "vkEnumeratePhysicalDevices");
        enumDevices(vkInstance, &count, nullptr);
        if (count > 0) {
            VkPhysicalDevice devs[4]{};
            enumDevices(vkInstance, &count, devs);
            phys = devs[0];
        }
    }
    if (!phys) return env->NewStringUTF("no physical device");

    VkSurfaceCapabilitiesKHR caps{};
    getCaps(phys, vkSurface, &caps);

    uint32_t formatCount = 0;
    getFormats(phys, vkSurface, &formatCount, nullptr);
    VkSurfaceFormatKHR formats[32]{};
    if (formatCount > 32) formatCount = 32;
    getFormats(phys, vkSurface, &formatCount, formats);

    uint32_t modeCount = 0;
    getModes(phys, vkSurface, &modeCount, nullptr);
    VkPresentModeKHR modes[16]{};
    if (modeCount > 16) modeCount = 16;
    getModes(phys, vkSurface, &modeCount, modes);

    // 优先 BGRA8888/SRGB，否则第一个
    VkSurfaceFormatKHR chosen = formats[0];
    for (uint32_t i = 0; i < formatCount; i++) {
        if (formats[i].format == VK_FORMAT_B8G8R8A8_UNORM) {
            chosen = formats[i];
            break;
        }
    }
    g_swapchainFormat = chosen.format;

    // 优先 FIFO
    VkPresentModeKHR chosenMode = VK_PRESENT_MODE_FIFO_KHR;
    for (uint32_t i = 0; i < modeCount; i++) {
        if (modes[i] == VK_PRESENT_MODE_MAILBOX_KHR) {
            chosenMode = VK_PRESENT_MODE_MAILBOX_KHR;
            break;
        }
    }

    VkExtent2D extent;
    extent.width = (uint32_t) width;
    extent.height = (uint32_t) height;
    if (caps.currentExtent.width != UINT32_MAX) {
        extent = caps.currentExtent;
    }

    uint32_t imageCount = caps.minImageCount + 1;
    if (caps.maxImageCount > 0 && imageCount > caps.maxImageCount) {
        imageCount = caps.maxImageCount;
    }

    VkSwapchainCreateInfoKHR ci{};
    ci.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
    ci.surface = vkSurface;
    ci.minImageCount = imageCount;
    ci.imageFormat = chosen.format;
    ci.imageColorSpace = chosen.colorSpace;
    ci.imageExtent = extent;
    ci.imageArrayLayers = 1;
    ci.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_SAMPLED_BIT;
    ci.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ci.preTransform = VK_SURFACE_TRANSFORM_IDENTITY_BIT_KHR;
    ci.compositeAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
    ci.presentMode = chosenMode;
    ci.clipped = VK_TRUE;

    // 重建时先等设备空闲并销毁旧 swapchain，否则 Mali 会拒绝创建新的
    auto waitIdle = (PFN_vkDeviceWaitIdle) g_gipa(vkInstance, "vkDeviceWaitIdle");
    if (waitIdle != nullptr) waitIdle(g_swapchainDevice);
    if (g_swapchain != VK_NULL_HANDLE && g_destroySwapchain != nullptr) {
        g_destroySwapchain(g_swapchainDevice, g_swapchain, nullptr);
        g_swapchain = VK_NULL_HANDLE;
        LOGI("createSwapchain: destroyed old swapchain");
    }

    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkResult r = g_createSwapchain(g_swapchainDevice, &ci, nullptr, &swapchain);
    if (r != VK_SUCCESS) {
        char out[256];
        snprintf(out, sizeof(out), "vkCreateSwapchainKHR=%d (extent=%ux%u)", r, extent.width, extent.height);
        return env->NewStringUTF(out);
    }

    g_swapchain = swapchain;
    g_swapchainImageCount = 0;
    g_getSwapchainImages(g_swapchainDevice, g_swapchain, &g_swapchainImageCount, nullptr);
    if (g_swapchainImageCount > 8) g_swapchainImageCount = 8;
    g_getSwapchainImages(g_swapchainDevice, g_swapchain, &g_swapchainImageCount, g_swapchainImages);

    char out[256];
    snprintf(out, sizeof(out), "swapchain ok: %ux%u, %u images, format=%u, mode=%d",
             extent.width, extent.height, g_swapchainImageCount, g_swapchainFormat, (int) chosenMode);
    LOGI("%s", out);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_acquireNextImage(JNIEnv* env, jclass, jlong semaphore) {
    if (!g_swapchain || !g_acquireNextImage) return -1;
    uint32_t index = 0;
    VkResult r = g_acquireNextImage(g_swapchainDevice, g_swapchain, UINT64_MAX,
                                    (VkSemaphore) (uintptr_t) semaphore, VK_NULL_HANDLE, &index);
    if (r == VK_SUCCESS || r == VK_SUBOPTIMAL_KHR) {
        return (jint) index;
    }
    LOGE("acquireNextImage result=%d", r);
    return -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_presentImage(JNIEnv* env, jclass, jint imageIndex, jlong semaphore) {
    if (!g_swapchain || !g_presentQueueFn || !g_presentQueue) return -1;
    VkPresentInfoKHR info{};
    info.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
    info.waitSemaphoreCount = semaphore != 0 ? 1 : 0;
    VkSemaphore sem = (VkSemaphore) (uintptr_t) semaphore;
    info.pWaitSemaphores = semaphore != 0 ? &sem : nullptr;
    info.swapchainCount = 1;
    info.pSwapchains = &g_swapchain;
    uint32_t idx = (uint32_t) imageIndex;
    info.pImageIndices = &idx;
    VkResult r = g_presentQueueFn(g_presentQueue, &info);
    if (r != VK_SUCCESS) {
        LOGE("presentImage result=%d", r);
    }
    return (jint) r;
}

extern "C" JNIEXPORT void JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_setPresentQueue(JNIEnv* env, jclass, jlong queue) {
    g_presentQueue = (VkQueue) (uintptr_t) queue;
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getSwapchainImages(JNIEnv* env, jclass) {
    jlongArray arr = env->NewLongArray((jsize) g_swapchainImageCount);
    if (arr == nullptr) return nullptr;
    jlong values[8];
    for (uint32_t i = 0; i < g_swapchainImageCount; i++) {
        values[i] = (jlong) (uintptr_t) g_swapchainImages[i];
    }
    env->SetLongArrayRegion(arr, 0, (jsize) g_swapchainImageCount, values);
    return arr;
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getSwapchainFormat(JNIEnv* env, jclass) {
    return (jint) g_swapchainFormat;
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getSwapchainWidth(JNIEnv* env, jclass) {
    return (jint) g_swapchainWidth;
}

extern "C" JNIEXPORT jint JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_getSwapchainHeight(JNIEnv* env, jclass) {
    return (jint) g_swapchainHeight;
}

// ==================== C++ 侧 buffer ====================
#include <map>