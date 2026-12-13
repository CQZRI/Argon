// JNI init：创建实例与设备并探测呈现能力
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_init(JNIEnv* env, jclass, jlong window) {
    char out[4096];
    out[0] = 0;

    g_loader = dlopen("/system/lib64/libvulkan.so", RTLD_NOW);
    appendf(out, sizeof(out), "loader=%p\n", g_loader);
    if (g_loader == nullptr) {
        appendf(out, sizeof(out), "dlopen error=%s\n", dlerror());
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    auto createInstance = (PFN_vkCreateInstance) dlsym(g_loader, "vkCreateInstance");
    g_gipa = (PFN_vkGetInstanceProcAddr) dlsym(g_loader, "vkGetInstanceProcAddr");
    if (createInstance == nullptr || g_gipa == nullptr) {
        appendf(out, sizeof(out), "missing global commands\n");
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    uint32_t loaderVersion = 0;
    auto enumerateVersion = (PFN_vkEnumerateInstanceVersion)
            dlsym(g_loader, "vkEnumerateInstanceVersion");
    if (enumerateVersion != nullptr) {
        enumerateVersion(&loaderVersion);
    }
    appendf(out, sizeof(out), "loaderVersion=0x%x\n", loaderVersion);
    LOGI("loaderVersion=0x%x", loaderVersion);

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "VulkanMod";
    appInfo.applicationVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.pEngineName = "VulkanMod";
    appInfo.engineVersion = VK_MAKE_VERSION(1, 0, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    const char* extensions[] = {
            VK_KHR_SURFACE_EXTENSION_NAME,
            VK_KHR_ANDROID_SURFACE_EXTENSION_NAME
    };

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;
    createInfo.enabledExtensionCount = 2;
    createInfo.ppEnabledExtensionNames = extensions;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult result = createInstance(&createInfo, nullptr, &instance);
    appendf(out, sizeof(out), "instance result=%d handle=%p\n", result, (void*) instance);
    LOGI("instance result=%d handle=%p", result, (void*) instance);
    if (result != VK_SUCCESS) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    auto enumerateDevices = (PFN_vkEnumeratePhysicalDevices)
            g_gipa(instance, "vkEnumeratePhysicalDevices");
    uint32_t deviceCount = 0;
    if (enumerateDevices != nullptr) {
        enumerateDevices(instance, &deviceCount, nullptr);
    }
    appendf(out, sizeof(out), "physicalDevices=%u\n", deviceCount);
    LOGI("physicalDevices=%u", deviceCount);
    if (deviceCount == 0 || enumerateDevices == nullptr) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    VkPhysicalDevice physicalDevice = VK_NULL_HANDLE;
    enumerateDevices(instance, &deviceCount, &physicalDevice);

    auto getProperties = (PFN_vkGetPhysicalDeviceProperties)
            g_gipa(instance, "vkGetPhysicalDeviceProperties");
    if (getProperties != nullptr) {
        VkPhysicalDeviceProperties properties{};
        getProperties(physicalDevice, &properties);
        appendf(out, sizeof(out), "device=%s api=0x%x\n", properties.deviceName, properties.apiVersion);
        LOGI("device=%s api=0x%x", properties.deviceName, properties.apiVersion);
    }

    auto createSurface = (PFN_vkCreateAndroidSurfaceKHR)
            g_gipa(instance, "vkCreateAndroidSurfaceKHR");
    appendf(out, sizeof(out), "createAndroidSurfaceFn=%p window=%p\n",
            (void*) createSurface, (void*) window);
    LOGI("createAndroidSurfaceFn=%p window=%p", (void*) createSurface, (void*) window);

    auto enumDeviceExt = (PFN_vkEnumerateDeviceExtensionProperties)
            g_gipa(instance, "vkEnumerateDeviceExtensionProperties");
    if (enumDeviceExt != nullptr) {
        uint32_t extCount = 0;
        enumDeviceExt(physicalDevice, nullptr, &extCount, nullptr);
        VkExtensionProperties exts[256]{};
        uint32_t extLimit = extCount > 256 ? 256 : extCount;
        enumDeviceExt(physicalDevice, nullptr, &extLimit, exts);

        bool hasSwapchain = false;
        appendf(out, sizeof(out), "deviceExtensions=%u\n", extCount);
        for (uint32_t i = 0; i < extLimit; i++) {
            if (strcmp(exts[i].extensionName, "VK_KHR_swapchain") == 0) {
                hasSwapchain = true;
            }
            if (strstr(exts[i].extensionName, "swap") != nullptr
                || strstr(exts[i].extensionName, "surface") != nullptr
                || strstr(exts[i].extensionName, "android") != nullptr) {
                appendf(out, sizeof(out), "  ext: %s\n", exts[i].extensionName);
            }
        }
        appendf(out, sizeof(out), "hasSwapchain=%d\n", hasSwapchain);
        LOGI("deviceExtensions=%u hasSwapchain=%d", extCount, hasSwapchain);
    }

    VkSurfaceKHR surface = VK_NULL_HANDLE;
    if (createSurface != nullptr && window != 0) {
        VkAndroidSurfaceCreateInfoKHR surfaceInfo{};
        surfaceInfo.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
        surfaceInfo.window = (ANativeWindow*) window;

        LOGI("calling createSurface with window=%p", (void*) window);
        result = createSurface(instance, &surfaceInfo, nullptr, &surface);
        appendf(out, sizeof(out), "createSurface result=%d surface=%p\n", result, (void*) surface);
        LOGI("createSurface result=%d surface=%p", result, (void*) surface);
    }

    if (surface != VK_NULL_HANDLE) {
        auto getQueueFamilyProperties = (PFN_vkGetPhysicalDeviceQueueFamilyProperties)
                g_gipa(instance, "vkGetPhysicalDeviceQueueFamilyProperties");
        auto getSurfaceSupport = (PFN_vkGetPhysicalDeviceSurfaceSupportKHR)
                g_gipa(instance, "vkGetPhysicalDeviceSurfaceSupportKHR");

        uint32_t familyCount = 0;
        getQueueFamilyProperties(physicalDevice, &familyCount, nullptr);

        VkQueueFamilyProperties families[16]{};
        uint32_t limit = familyCount > 16 ? 16 : familyCount;
        getQueueFamilyProperties(physicalDevice, &familyCount, families);

        int32_t graphicsFamily = -1;
        for (uint32_t i = 0; i < limit; i++) {
            VkBool32 presentSupport = VK_FALSE;
            if (getSurfaceSupport != nullptr) {
                getSurfaceSupport(physicalDevice, i, surface, &presentSupport);
            }
            if ((families[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) && presentSupport) {
                graphicsFamily = (int32_t) i;
                break;
            }
        }
        appendf(out, sizeof(out), "queueFamilies=%u graphicsPresentFamily=%d\n",
                familyCount, graphicsFamily);
        LOGI("queueFamilies=%u graphicsPresentFamily=%d", familyCount, graphicsFamily);

        if (graphicsFamily >= 0) {
            float priority = 1.0f;
            VkDeviceQueueCreateInfo queueInfo{};
            queueInfo.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
            queueInfo.queueFamilyIndex = (uint32_t) graphicsFamily;
            queueInfo.queueCount = 1;
            queueInfo.pQueuePriorities = &priority;

            VkPhysicalDeviceFeatures features{};
            features.samplerAnisotropy = VK_TRUE;

            VkDeviceCreateInfo deviceInfo{};
            deviceInfo.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
            deviceInfo.queueCreateInfoCount = 1;
            deviceInfo.pQueueCreateInfos = &queueInfo;
            deviceInfo.pEnabledFeatures = &features;

            auto createDevice = (PFN_vkCreateDevice)
                    g_gipa(instance, "vkCreateDevice");
            VkDevice device = VK_NULL_HANDLE;
            result = createDevice(physicalDevice, &deviceInfo, nullptr, &device);
            appendf(out, sizeof(out), "createDevice result=%d device=%p\n",
                    result, (void*) device);
            LOGI("createDevice result=%d device=%p", result, (void*) device);
        }
    }

    LOGI("%s", out);

    auto destroySurface = (PFN_vkDestroySurfaceKHR) g_gipa(instance, "vkDestroySurfaceKHR");
    if (destroySurface != nullptr && surface != VK_NULL_HANDLE) {
        destroySurface(instance, surface, nullptr);
    }

    auto destroyInstance = (PFN_vkDestroyInstance) g_gipa(instance, "vkDestroyInstance");
    if (destroyInstance != nullptr) {
        destroyInstance(instance, nullptr);
    }

    return env->NewStringUTF(out);
}
