// JNI 探针：Vulkan 加载器与实例能力
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

extern "C" JNIEXPORT jstring JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_probe(JNIEnv* env, jclass) {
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
    appendf(out, sizeof(out), "vkCreateInstance=%p\nvkGetInstanceProcAddr=%p\n",
            (void*) createInstance, (void*) g_gipa);
    if (createInstance == nullptr || g_gipa == nullptr) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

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
    appendf(out, sizeof(out), "vkCreateInstance=%d instance=%p\n", result, (void*) instance);
    if (result != VK_SUCCESS) {
        LOGE("%s", out);
        return env->NewStringUTF(out);
    }

    auto enumerateDevices = (PFN_vkEnumeratePhysicalDevices)
            g_gipa(instance, "vkEnumeratePhysicalDevices");
    appendf(out, sizeof(out), "vkEnumeratePhysicalDevices=%p\n", (void*) enumerateDevices);

    if (enumerateDevices != nullptr) {
        uint32_t count = 0;
        VkResult enumResult = enumerateDevices(instance, &count, nullptr);
        appendf(out, sizeof(out), "enumerate result=%d count=%u\n", enumResult, count);

        if (enumResult == VK_SUCCESS && count > 0) {
            VkPhysicalDevice devices[4]{};
            uint32_t limit = count > 4 ? 4 : count;
            enumerateDevices(instance, &limit, devices);

            auto getProperties = (PFN_vkGetPhysicalDeviceProperties)
                    g_gipa(instance, "vkGetPhysicalDeviceProperties");

            for (uint32_t i = 0; i < limit; i++) {
                VkPhysicalDeviceProperties properties{};
                if (getProperties != nullptr) {
                    getProperties(devices[i], &properties);
                }
                appendf(out, sizeof(out), "device[%u]=%s api=0x%x\n",
                        i, properties.deviceName, properties.apiVersion);
            }
        }
    }

    auto createSurface = (PFN_vkCreateAndroidSurfaceKHR)
            g_gipa(instance, "vkCreateAndroidSurfaceKHR");
    appendf(out, sizeof(out), "vkCreateAndroidSurfaceKHR=%p\n", (void*) createSurface);

    LOGI("%s", out);
    return env->NewStringUTF(out);
}
