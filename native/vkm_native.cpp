// VkNativeBridge JNI 实现入口。
//
// 原先的 1535 行单文件按功能拆分到下面的片段文件；它们由本文件统一 include，
// 因此仍是同一个编译单元（无链接/符号变化），只是源码结构可读。

#include "vkm_common.inc"
#include "vkm_probe.inc"
#include "vkm_init.inc"
#include "vkm_probe_ext.inc"
#include "vkm_surface.inc"
#include "vkm_swapchain.inc"
#include "vkm_buffer.inc"
#include "vkm_window_buffer.inc"
