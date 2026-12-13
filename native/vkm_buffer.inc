// 缓冲区：创建、映射、销毁
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。


static VkDevice g_bufferDevice = VK_NULL_HANDLE;
static VkPhysicalDevice g_bufferPhysical = VK_NULL_HANDLE;
static std::map<uint64_t, VkDeviceMemory> g_bufferMemory;

extern "C" JNIEXPORT void JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_setBufferDevice(JNIEnv* env, jclass, jlong device, jlong physicalDevice) {
    g_bufferDevice = (VkDevice) (uintptr_t) device;
    g_bufferPhysical = (VkPhysicalDevice) (uintptr_t) physicalDevice;
}

static uint32_t findMemoryType(uint32_t typeFilter, VkMemoryPropertyFlags properties) {
    if (g_bufferPhysical == nullptr) return 0;
    VkPhysicalDeviceMemoryProperties memProps{};
    auto getProps = (PFN_vkGetPhysicalDeviceMemoryProperties)
            g_gipa(nullptr, "vkGetPhysicalDeviceMemoryProperties");
    if (getProps == nullptr) return 0;
    getProps(g_bufferPhysical, &memProps);
    for (uint32_t i = 0; i < memProps.memoryTypeCount; i++) {
        if ((typeFilter & (1u << i)) &&
            (memProps.memoryTypes[i].propertyFlags & properties) == properties) {
            return i;
        }
    }
    if (typeFilter != 0) return (uint32_t) __builtin_ctz(typeFilter);
    return 0;
}

extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_createBuffer(JNIEnv* env, jclass, jlong size, jint usage, jboolean hostVisible) {
    if (g_bufferDevice == nullptr) {
        LOGE("createBuffer: no device");
        return 0;
    }

    auto createBuffer = (PFN_vkCreateBuffer) g_gipa(nullptr, "vkCreateBuffer");
    auto getReq = (PFN_vkGetBufferMemoryRequirements) g_gipa(nullptr, "vkGetBufferMemoryRequirements");
    auto allocate = (PFN_vkAllocateMemory) g_gipa(nullptr, "vkAllocateMemory");
    auto bind = (PFN_vkBindBufferMemory) g_gipa(nullptr, "vkBindBufferMemory");
    if (!createBuffer || !getReq || !allocate || !bind) {
        LOGE("createBuffer: missing fns");
        return 0;
    }

    VkBufferCreateInfo info{};
    info.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
    info.size = (VkDeviceSize) size;
    info.usage = (VkBufferUsageFlags) usage;
    info.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

    VkBuffer buffer = VK_NULL_HANDLE;
    if (createBuffer(g_bufferDevice, &info, nullptr, &buffer) != VK_SUCCESS) {
        LOGE("vkCreateBuffer failed");
        return 0;
    }

    VkMemoryRequirements req{};
    getReq(g_bufferDevice, buffer, &req);

    VkMemoryPropertyFlags props = hostVisible
            ? (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)
            : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;

    VkMemoryAllocateInfo alloc{};
    alloc.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
    alloc.allocationSize = req.size;
    alloc.memoryTypeIndex = findMemoryType(req.memoryTypeBits, props);

    VkDeviceMemory memory = VK_NULL_HANDLE;
    if (allocate(g_bufferDevice, &alloc, nullptr, &memory) != VK_SUCCESS) {
        LOGE("vkAllocateMemory failed");
        auto destroy = (PFN_vkDestroyBuffer) g_gipa(nullptr, "vkDestroyBuffer");
        if (destroy) destroy(g_bufferDevice, buffer, nullptr);
        return 0;
    }

    bind(g_bufferDevice, buffer, memory, 0);
    g_bufferMemory[(uint64_t) (uintptr_t) buffer] = memory;
    return (jlong) (uintptr_t) buffer;
}

extern "C" JNIEXPORT jlong JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_mapBuffer(JNIEnv* env, jclass, jlong buffer, jlong offset, jlong size, jint flags) {
    auto it = g_bufferMemory.find((uint64_t) (uintptr_t) buffer);
    if (it == g_bufferMemory.end()) return 0;
    auto map = (PFN_vkMapMemory) g_gipa(nullptr, "vkMapMemory");
    if (!map) return 0;
    void* ptr = nullptr;
    VkResult r = map(g_bufferDevice, it->second, (VkDeviceSize) offset, (VkDeviceSize) size, (VkMemoryMapFlags) flags, &ptr);
    if (r != VK_SUCCESS) return 0;
    return (jlong) (uintptr_t) ptr;
}

extern "C" JNIEXPORT void JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_unmapBuffer(JNIEnv* env, jclass, jlong buffer) {
    auto it = g_bufferMemory.find((uint64_t) (uintptr_t) buffer);
    if (it == g_bufferMemory.end()) return;
    auto unmap = (PFN_vkUnmapMemory) g_gipa(nullptr, "vkUnmapMemory");
    if (unmap) unmap(g_bufferDevice, it->second);
}

extern "C" JNIEXPORT void JNICALL
Java_net_vulkanmod_vulkan_jni_VkNativeBridge_destroyBuffer(JNIEnv* env, jclass, jlong buffer) {
    if (g_bufferDevice == nullptr) return;
    auto destroy = (PFN_vkDestroyBuffer) g_gipa(nullptr, "vkDestroyBuffer");
    auto freeMem = (PFN_vkFreeMemory) g_gipa(nullptr, "vkFreeMemory");
    if (destroy) destroy(g_bufferDevice, (VkBuffer) (uintptr_t) buffer, nullptr);
    auto it = g_bufferMemory.find((uint64_t) (uintptr_t) buffer);
    if (it != g_bufferMemory.end()) {
        if (freeMem) freeMem(g_bufferDevice, it->second, nullptr);
        g_bufferMemory.erase(it);
    }
}

// ============ VK_ANDROID_native_buffer WSI（GLES 互操作）============

typedef struct VkNativeBufferANDROID_T {
    VkStructureType sType;
    const void* pNext;
    uint64_t handle;
    int stride;
    int format;
    int usage;
    int usage2;
} VkNativeBufferANDROID_T;
