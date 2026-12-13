// 公共头：平台宏、日志、全局状态、字符串拼接工具
// 由 vkm_native.cpp 统一 include，逻辑上仍属同一编译单元。

#include <jni.h>
#include <dlfcn.h>

#ifdef __ANDROID__
#include <android/log.h>
#include <android/native_window.h>
#define VK_USE_PLATFORM_ANDROID_KHR 1
#else
#include <cstdio>
typedef void ANativeWindow;
#endif

#include <vulkan/vulkan.h>

#include <cstdio>
#include <cstring>
#include <cstdarg>
#include <unistd.h>
#include <cstdlib>

#define TAG "VkNative"

#ifdef __ANDROID__
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)
#else
#define LOGI(...) do { fprintf(stdout, "[%s] ", TAG); fprintf(stdout, __VA_ARGS__); fprintf(stdout, "\n"); } while(0)
#define LOGE(...) do { fprintf(stderr, "[%s] ", TAG); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while(0)
#endif

static void* g_loader = nullptr;
static PFN_vkGetInstanceProcAddr g_gipa = nullptr;
static VkResult g_lastSurfaceResult = VK_SUCCESS;
static void* g_lastSurfaceFn = nullptr;
static void* g_lastWindow = nullptr;

static void appendf(char* out, size_t size, const char* fmt, ...) {
    size_t len = strlen(out);
    if (len >= size - 1) return;

    va_list ap;
    va_start(ap, fmt);
    vsnprintf(out + len, size - len, fmt, ap);
    va_end(ap);
}
