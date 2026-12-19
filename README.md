# 氩（Argon）

**现有的性能优化已触及瓶颈，于是我们的模组决定开发硬件的全部潜能——在与其他模组良好兼容的同时，达到极致的帧率。**

VkLibrary 不是 VulkanMod 的分叉，也不是它的续作或替代品。它针对的是一类被官方 Vulkan 后端**直接排除**的设备：显卡和驱动能跑 Vulkan，但缺少官方后端要求的 push descriptors、dynamic rendering 等能力——例如大量 Android 中端 GPU（Mali、Adreno、PowerVR）与 PC 老显卡。

> 官方后端：Vulkan 1.2 + dynamic rendering + push descriptors，不满足就退回 OpenGL。
> VkLibrary：把这些能力变成可降级项，让同一批设备重新获得原生 Vulkan 渲染。

## 目标设备

| 平台 | 典型设备 | 现状 |
|---|---|---|
| Android | 不支持 push descriptor 的 Mali / Adreno / PowerVR | 官方后端不可用，VkLibrary 提供降级路径 |
| PC | 老一代显卡、旧驱动、旧 Mesa 环境 | 官方后端可能判定不可用，VkLibrary 同样适用 |

## 架构

```
Minecraft 26.2 / NeoForge
        │
        ├─ 接口层 VkLibrary：实现 GpuDevice / CommandEncoder / RenderPass / GpuSurface
        │     缺失能力时自动降级：描述符集替代 push、legacy render pass 替代 dynamic rendering、
        │     逐 draw 回退替代 multi-draw、普通实例化替代 vertex attribute divisor
        │
        ├─ 渲染器：VulkanMod 渲染器代码的 26.2 移植（区块 / 实体 / GUI / 主通道 / 离屏交换链）
        │
        └─ 呈现层：Android 用 ANativeWindow 缓冲区零拷贝（dequeue → VkImage → blit → queueBuffer）；
               PC 走标准交换链
```

渲染器与接口层共用同一个 Vulkan 设备；主目标纹理以 VkLibrary 类型暴露给 MC，清屏等操作由渲染器负责。

## 与 VulkanMod 的关系

本项目基于 VulkanMod 的渲染器代码，完成了 26.2 / NeoForge 移植，并重写了整个图形接口层（VkLibrary）。它不是 VulkanMod 的分支方向：VulkanMod 关注桌面高端设备上的性能，VkLibrary 关注「被官方能力门槛挡住的设备」如何跑起来。

## 状态

开发中。已在 Mali-G57 真机上跑通：Vulkan 设备创建、管线编译、命令提交、零拷贝呈现链路；渲染循环仍在调试驱动级问题，Sodium 兼容层同步推进。

## 构建

```sh
# 依赖：JDK 25、Android NDK、MC 26.2 依赖库
./build.sh
```

环境变量可覆盖默认路径：`ANDROID_NDK`、`MC_LIBS`、`MC_JAR`、`NATIVE_DIR`、`OUT_JAR`。

## 调试与覆盖开关

所有非常规路径默认关闭，需要显式打开：

| 开关 | 作用 |
|---|---|
| `-Dvulkanmod.probes=1` | 运行原生探针（窗口缓冲 / native 交换链自检），仅诊断用 |
| `-Dvulkanmod.testFill=1` | 呈现链路自检：把窗口缓冲清成纯绿，验证「离屏 → C 层 → 屏幕」链路 |
| `-Dvulkanmod.cpuPresent=1` | CPU 回读上屏（WSI 完全不可用时的兜底） |
| `-Dvulkanmod.stdSwapchain=1` | 强制标准 Java 交换链（WSI） |
| `-Dvulkanmod.cSwapchain=1` | 强制 C 层 native 交换链 |
| `-Dvulkanmod.offscreen=1` | 强制离屏模式（Android 默认就是离屏） |
| `VULKANMOD_DUMP_FRAME=<n>` | 第 n 帧导出 `vmframe.png` |
| `-Dvklibrary.forceNoMultiDrawDirect=true` | 禁止声明 interleaved multi-draw（Sodium 改走 indirect 路径） |

未指定任何开关时：Android 上走「离屏渲染 + C 层零拷贝呈现」，桌面走标准交换链。

## 致谢

渲染器与部分基础设施源自 [VulkanMod](https://github.com/xCollateral/VulkanMod)（LGPL-3.0）。接口层的降级设计参考了 [LavaFlow](https://github.com/BZLZHH/LavaFlow) 与 Metallum 的接口实现思路。

## 许可证

LGPL-3.0，详见 [LICENSE](LICENSE)。
