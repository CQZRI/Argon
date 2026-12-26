# 氩（Argon）

**现有的性能优化已触及瓶颈，于是我们的模组决定开发硬件的全部潜能——在与其他模组良好兼容的同时，达到极致的帧率。**

Argon（氩）是 Minecraft 26.2 / NeoForge 的 Vulkan 渲染模组，仓库旧名 VkLibrary。它由三层构成：底层是自研的 Blaze3D 图形接口层（VkLibrary）与 26.2 移植的 VulkanMod 渲染器，中间整体并入 Sodium 的区块优化，最上层是 lod / Rust 渲染外包（wgpu 渲染线程 + 零拷贝上传环 + DMA-BUF 共享图像）。三层共用同一套 Vulkan 设备与同一套绘制接口（Sodium 的 26.2 渲染接口 `DrawContext`）。

---

## About Argon / 关于氩

**中文**

氩（Argon）是为买不起好硬件的玩家做的开源 Vulkan 渲染模组。Minecraft 卖了 4.25 亿份、月活 1.55 亿；仅网易中国版就有约 9 亿注册账号。这些玩家中有很大一部分——尤其是用 FCL、PojavLauncher 在安卓手机上玩 Java 版的——靠低端硬件、GLES 驱动和转译层撑着；装上模组，帧数常常掉到 20 帧以下，甚至根本进不去。Argon 就是为了让这个庞大的模组社区通起来。

它跨三种语言共用同一个 Vulkan 设备：Java 负责 Mixin 钩子、渲染状态提取与数据喂送；C++ 原生层负责探测/加载 Vulkan 驱动、创建 Android surface；Rust 渲染器负责地形（16³ section 流式）、天空、雾、选中框、实体、粒子、GUI 图元与上屏。跨 ABI 的结构体、GPU 资源生命周期、驱动坑（比如 Mali r38 的 timeline semaphore）意味着任何一环坏掉都会拖垮整条链。能同时驾驭这三种语言的 AI 代理不多；Argon 从设计、实现、构建、测试到迁移，是一路由 AI 编程代理端到端带下来的。

**进度：** Rust 渲染器已端到端实现——地形（16³ section 流式）、天空/雾、选中框、实体、粒子、GUI 与上屏——与 VkLibrary 共用一个 Vulkan 设备。模组在 Mali-G57 手机上可以加载并启动；Rust 核心 8 个宿主侧单元测试全部通过。渲染路径的真机验证仍在进行中，项目尚未完成。

**English**

Argon (氩) is an open-source Vulkan rendering mod for players who cannot afford good hardware. Minecraft has sold 425 million copies with 155 million monthly active players; NetEase China alone has roughly 900 million registered accounts. A large share of these players—especially those running Java Edition on Android phones via FCL and PojavLauncher—rely on low-end hardware, GLES drivers, and translation layers. With mods, frame rates often drop below 20 FPS or fail to launch. Argon exists to unblock this vast modding community.

It uses a single Vulkan device across three languages: Java handles Mixin hooks, render-state extraction, and data feeding; the C++ native layer probes/loads Vulkan drivers and creates the Android surface; the Rust renderer handles terrain (16³ section streaming), sky, fog, selection boxes, entities, particles, GUI primitives, and presentation. Cross-ABI structs, GPU resource lifetimes, and driver pitfalls (e.g., Mali r38 timeline semaphores) mean any broken link can break the entire chain. Few AI agents can work across all three languages; Argon has been carried end-to-end by an AI coding agent through design, implementation, build, testing, and migration.

**Progress:** The Rust renderer is implemented end-to-end — terrain (16³ section streaming), sky/fog, selection boxes, entities, particles, GUI and presentation — on one Vulkan device shared with VkLibrary. The mod loads and boots on a Mali-G57 phone; all 8 host-side Rust core unit tests pass. Real-device validation of the renderer path is still in progress; the project is unfinished.

---

## 一、分层总览

```
Minecraft 26.2 / NeoForge（JVM）
│
├─ 启动入口
│    net.vulkanmod.Initializer（@Mod("vulkanmod")）
│      ├─ 加载 native（libvulkanmod_native.so）与 FFM Vulkan 函数提供者
│      ├─ lod.mod.LodProbeMod（由 Initializer 构造：native 加速、AI、/lodaccel 命令）
│      └─ 配置界面 / 更新检查
│
├─ 接口层：net.vulkanmod.vklibrary（39 个类）
│    VkLibraryBackend（Blaze3D GpuBackend 入口）
│      ├─ VkLibraryDevice / VkLibraryCommandEncoder / VkLibraryRenderPass
│      ├─ VkLibraryGpuTexture / View / Sampler / Buffer / Surface
│      ├─ VkLibraryVulkanContext（设备/队列/surface；自建或 shared() 复用 VulkanMod 设备）
│      ├─ VkLibraryCapabilities（能力探测唯一来源）+ VkLibraryPushConstants（push constant 预留）
│      ├─ VkLibrarySharedImage（DMA-BUF 可导出共享 VkImage，见 §四）
│      └─ VkLibrarySodium（Sodium 兼容层，见 §三）
│
├─ 渲染器：net.vulkanmod.vulkan + render（26.2 版 VulkanMod 渲染器）
│    Renderer / VkGpuDevice / DefaultMainPass / 区块、实体、GUI、主通道、离屏交换链
│    render/engine（VkGpuDevice…26.2 Blaze3D 桥）、render/model、render/shader、render/sky、
│    render/texture、render/vertex、vulkan/device、vulkan/pass、vulkan/queue、vulkan/present
│
├─ Sodium 0.9.2+mc26.2（已整体并入本 jar，第二个 modId = sodium，733 个类）
│    sodium-common / sodium-neoforge / sodium-frapi 三个 mixin 配置
│    SodiumForgeMod @Mod("sodium")；assets、META-INF/services、access transformer 一并合并
│
├─ lod / Rust 渲染外包（src/main/java/lod，25 个类；lodprobe 结构）
│    RustFramePipeline → WorldSectionDirty → ZeroCopyUploadRing → RustFrame(FFM)
│    RenderSync（timeline semaphore）→ RustCompositor（Sodium DrawContext 采样共享纹理）
│    mixins：GameRendererMixin / LevelRendererMixin / PathFinderMixin
│
└─ native/ + rust/lodrender（见 §四、§五）
     libvulkanmod_native.so（C++ JNI：swapchain / EGL / ANativeWindow 零拷贝呈现）
     liblodrender.so（Rust cdylib：wgpu 31 Vulkan 渲染线程 + 共享内存环 + timeline semaphore）
     liblodlogic.so / liblodmesh.so（lodprobe 的逻辑/网格 native）
```

各包文件数：`net/vulkanmod/vklibrary` 39、`net/vulkanmod/vulkan` 71、`net/vulkanmod/render` 108、`net/vulkanmod/mixin` 81、`lod` 21。

---

## 二、VkLibrary 接口层

**目标**：给不支持官方 Vulkan 能力要求的设备（缺 push descriptors / dynamic rendering 的设备：Mali、Adreno、PowerVR、PC 老显卡）提供可降级的原生 Vulkan 渲染路径。

- **入口**：`VkLibraryBackend implements GpuBackend`，`createDevice` 里初始化 `VRenderSystem` / `VkGpuDevice`（渲染器内部资源工厂）/ `GpuDevice(new VkLibraryDevice(shaderSource))`（接口层）。
  `VkLibraryStandaloneBackend` 是 LavaFlow 风格的纯接口后端，保留为可选实现。
- **能力降级**（`VkLibraryCapabilities` 统一探测，`VkLibraryVulkanContext` 只持有）：
  - `pushDescriptors()` → 缺失时用描述符集替代
  - `dynamicRendering()` → 缺失时用 legacy render pass（`LegacyPassCache` / `VkLibraryRenderPipeline`）
  - `multiDrawIndirect()` → 缺失时逐 draw 回退
  - `vertexAttributeDivisor()` → 缺失时普通实例化
  - 覆盖开关：`vklibrary.baselineDevice`、`vklibrary.forceDescriptorSets`、`vklibrary.forceLegacyRenderPass`、`vklibrary.forceNoMultiDrawIndirect`、`vklibrary.forceNoVertexAttributeDivisor`、`vklibrary.forceNoFillModeNonSolid`
- **两种上下文模式**：`new VkLibraryVulkanContext(window)` 自建 instance/device/queue/surface；`VkLibraryVulkanContext.shared()` 复用 VulkanMod 渲染器 `DeviceManager` 已建好的设备（真实运行默认走这条，能力与扩展集合从 `DeviceManager` 读回）。
- **呈现层**：Android 走 `android.AndroidSwapChain` / `vulkan.present.AndroidPresenter` / `VkNativeBridge`（`libvulkanmod_native.so`：ANativeWindow 缓冲区零拷贝 dequeue → VkImage → blit → queueBuffer，JNI 实现分布在 `native/vkm_*.inc`）；PC 走标准交换链（GLFW）。
- **帧统计/调试**：`VkLibraryFrameStats`、`VkLibraryQueryPool`、`VkLibraryDebugLabel`。
- **与 VulkanMod 的关系**：渲染器基于 VulkanMod 的渲染器代码并完成 26.2 / NeoForge 移植，图形接口层（VkLibrary）为自研重写。VulkanMod 关注桌面高端设备性能，VkLibrary 关注「被官方能力门槛挡住的设备」如何跑起来；现在在此基础上又进一步并入了 Sodium 与 Rust 渲染外包。

---

## 三、Sodium 整合

Sodium 不再是外部前置模组，而是**摊平进本 jar**：

- `META-INF/neoforge.mods.toml` 声明两个 `[[mods]]`：`vulkanmod`（0.6.8+26.2-dev.2）与 `sodium`（0.9.2+mc26.2，含 `[modproperties.sodium]`、neoforge 依赖、logo/作者/描述）。FML 因此能构造 `SodiumForgeMod @Mod("sodium")`，`ModList.isLoaded("sodium")` 等判断原样成立。
- 类与资源来自 `libs/sodium-prebuilt/`（733 个 `net.caffeinemc.mods.sodium.*` 类；`assets/sodium`、`assets/minecraft/models/block`、着色器、语言、图标、`LICENSE.md`；9 个 `META-INF/services` 平台服务文件）。`accesstransformer.cfg` 合并了 Sodium 的 19 条访问转换。
- 三条 mixin 配置在 `mods.toml` 注册：`sodium-common.mixins.json`、`sodium-neoforge.mixins.json`、`sodium-frapi.mixins.json`（`requiredMods = ["fabric_renderer_api_v1"]`，无 Fabric API 自动跳过）。
- **VkLibrary ⇄ Sodium 兼容层**（`net.vulkanmod.vklibrary.sodium`，`vklibrary-sodium.mixins.json`，插件检测到 `DrawBackend` 类才启用）：
  - `DrawBackendMixin`：`DrawBackend.chooseBackend` 改选 VkLibrary 的 Vulkan 路径——报告支持 `multiDrawDirectInterleaved` 时选 `VK_MULTIDRAW`，否则 `VK_INDIRECT`（绝不会落到 OpenGL 分支）。
  - `VKDrawContextMixin`：`VKDrawContext.setContext` 在 `pass` 属于 `VkLibraryVulkanPass` 时，直接取它的 `vklibraryCommandBuffer()` / `vklibraryPipelineLayout()` 填入 Sodium 的 `cmdBuf` / `layout`，绕过对 Minecraft 自建 Vulkan pass 的强转。
  - `VkLibrarySodium.install()`：给 Sodium 命名空间的管线预留 20 字节 push-constant 范围（`VkLibraryPushConstants.setProvider`），其余管线为 0。
  - 访问器：`GpuDeviceBackendAccessor`、`RenderPassBackendAccessor`、`DrawContextPassAccessor`。

---

## 四、lod / Rust 渲染外包

### Java 侧（`src/main/java/lod/mc/`）

| 类 | 职责 |
|---|---|
| `RustFrame` | FFM（`java.lang.foreign.Linker.downcallHandle`）绑定 `liblodrender.so` 的 C ABI；`InitCfg` 用 `MemoryLayout.structLayout` 按 Rust 偏移（0/8/16/20/24，size 32）分配；加载资源 `/lod/native/linux-arm64/liblodrender.so`（或 `-Dlod.render.lib`） |
| `ZeroCopyUploadRing` | `MemorySegment.ofAddress(ring_ptr)` 直写 Rust 分配的共享内存环：`claim/slice/publish`，消费游标来自 `lr_flush` 返回值 |
| `WorldSectionDirty` | 16³ section 脏区跟踪：`diff(prev, next)` 只标变化的 section，索引 `(sy*per+sz)*per+sx` |
| `RustFramePipeline` | 帧管线：捕获（`lod.capture.frames` 帧一次）→ 发调色板 kind=2 / 图集 kind=3（尺寸/首次变化时）→ 脏区 diff → 写 section 记录 kind=1（`id \| light<<16`）进 ring → `lr_submit` → `RenderSync.waitForGpu(frameId)` → `RenderSync.armConsumedSignal(frameId)` → `RustCompositor.blit()`；负责共享图像的建立/重建 |
| `RenderSync` | 双向 timeline semaphore：导入 Rust 导出的「渲染完成」与「消费完成」两个 fd（`vkCreateSemaphore(TIMELINE)` + `vkImportSemaphoreFdKHR(OPAQUE_FD)`）；`waitForGpu(value)` 把等待挂到 VkLibrary 下一次提交（带 120 帧无进展看门狗，防 GPU 队列死等）；`armConsumedSignal(value)` 在 blit 提交里 signal 消费完成；`waitFor(value)` 为 CPU 兜底 |
| `RustCompositor` | 采样共享纹理并画到 MC 主画面：`RenderPass` → `DrawContext.create()` → `drawContext.setContext(pass, pipeline)`（VkLibrary pass）→ `bindTexture("Sampler0", sharedView)` → `drawIndexed` → `endDraw()` |
| `WorldFrame` / `BlockAtlas` | 世界快照：32³ 体素 + light（sky<<4\|block）+ 调色板（20 字节/项）；方块图集 1024² RGBA |
| `RustLogic` / `RustMesher` / `HeightmapMesher` / `BlockModels` | lodprobe 原生辅助（liblodlogic.so / liblodmesh.so） |
| `NativeAccel` / `NativePaths` | native 库定位与加载；`lodprobe.accel` 总开关 |
| `AiGoals` | 寻路 AI 精简（`lod.ai.strip`） |

Mixins（`vklibrary-lod.mixins.json`）：
- `GameRendererMixin`：`GuiRenderer.render()` 调用前 → `RustFramePipeline.tick()`
- `LevelRendererMixin`：`RustFramePipeline.showing()` 时取消 `LevelRenderer.render(...)`（整帧由 Rust 画面接管）
- `PathFinderMixin`：`lodprobe` 的路径查找 native 化

### Rust 侧（`rust/lodrender`，cdylib，`aarch64-linux-android`）

新 C ABI（`src/lib.rs`）：

| 符号 | 说明 |
|---|---|
| `lr_init(cfg: *mut InitCfg) -> *mut Pipeline` | 分配上传环、起 wgpu 渲染线程、导出两个 timeline semaphore fd；回填 `cfg.ring_ptr`、`cfg.semaphore_fd`（渲染完成）、`cfg.consumed_semaphore_fd`（消费完成） |
| `lr_flush(p, offset, len) -> u64` | 通知上传线程消费 ring 的 `[offset, offset+len)`，返回已消费游标 |
| `lr_submit(p, w, h, x, y, z, yaw, pitch, frame_id)` | 异步提交一帧（只保存最新参数，丢帧不排队） |
| `lr_timeline_value(p) -> u64` | 当前已完成的帧号 |
| `lr_resize(p, w, h)` | 尺寸变化通知 |
| `lr_shared_image(p, fd, drm_modifier, stride, offset, w, h) -> i32` | 导入 VkLibrary 的 DMA-BUF 作为渲染目标（成功后 fd 归 Vulkan） |
| `lr_free(p)` | 释放管线（关线程、销毁 semaphore/device/ring） |
| `lr_backend_info()` / `lr_last_error()` | 诊断 |

`InitCfg`（`#[repr(C)]`，编译期 `offset_of!`/`size_of` 断言）：`ring_bytes u64 @0`、`ring_ptr u64 @8`（输出）、`semaphore_fd i32 @16`（输出）、`offscreen bool @20`、`max_sections u32 @24`、`consumed_semaphore_fd i32 @28`（输出），总长 32。

模块：
- `upload.rs` — `UploadRing`（`Box<[u8]>` 稳定堆内存交给 Java 直写）+ `parse_record`（kind 1 体素 section / kind 2 调色板 / kind 3 图集）+ `WorldState`（32³ 体素网格 + 调色板 + dirty；`apply_section` 把 section 载荷散列进全局 `(y*32+z)*32+x`）；4 个单测
- `sync.rs` — `Timeline`：两个可导出 timeline semaphore（`VkExportSemaphoreCreateInfo(OPAQUE_FD)`）——`semaphore`（渲染完成，`export_fd` / `arm_signal`）与 `consumed`（消费完成，`export_consumed_fd` / `consumed_counter`）；Java 导入后双向同步
- `renderer.rs` — 无窗口 wgpu Vulkan 设备（`Instance::new(backends = VULKAN)`，无 surface）；**瓦片渲染器**：`build_tile_mesh` 从 `WorldState` 建面剔除后的四边形（顶点 32B = pos3+uv2+color3，color = tint×光照×方向光），按 **X / Y / Z 三组轴范围** 做 3 次 `pass.draw`；1024² 图集纹理 nearest 采样（alpha<0.1 discard）+ Depth32Float 深度缓冲；手算 MVP（`view_projection`）；上传线程 `queue.write_texture` 更新图集；保留 busy-skip（consumed timeline）；`set_shared_image` 用 `wgpu-hal::vulkan::Device::texture_from_dmabuf_fd` + `wgpu::Device::create_texture_from_hal::<Vulkan>` 包装导入纹理
- 依赖：`wgpu 31.0.1`（`std`,`vulkan`,`wgsl`）、`ash 0.38`、`pollster 0.4`；`[patch.crates-io] wgpu-hal = ../vendor/wgpu-hal`（upstream 31.0.1 + 一处补丁：设备扩展启用 `VK_KHR_external_semaphore_fd`）
- `.cargo/config.toml`：NDK `aarch64-linux-android24-clang` 链接器 + USTC crates 源

### 跨层共享（DMA-BUF 桥）

1. `VkLibrarySharedImage.create(w, h)`（`net.vulkanmod.vklibrary`）建 `VK_FORMAT_R8G8B8A8_UNORM` 线性 `VkImage`：`VkExternalMemoryImageCreateInfo(DMA_BUF)` + `VkExportMemoryAllocateInfo` 专用分配 → `vkGetMemoryFdKHR` 导出 fd → `vkGetImageSubresourceLayout` 取 stride/offset（modifier = `DRM_FORMAT_MOD_LINEAR` = 0）；包成 `VkLibraryGpuTexture`（不拥有 image/memory，初始 layout 记作 `SHADER_READ_ONLY_OPTIMAL`）与 view。
2. `RenderSync.importFd(RustFrame.semaphoreFd())` / `importConsumedFd(RustFrame.consumedSemaphoreFd())` 导入 Rust 的「渲染完成」与「消费完成」两个 timeline；`RustFrame.sharedImage(fd, modifier, stride, offset, w, h)` 让 Rust 把同一块 dmabuf 导入为 wgpu 渲染目标。
3. 每帧：Rust 渲染 → signal「渲染完成」timeline → Java `waitForGpu(frameId)`（GPU 侧等待）→ blit 采样同一块显存 → 同一提交 signal「消费完成」timeline；Rust 写下一帧前轮询它（`vkGetSemaphoreCounterValue`），未消费完则跳过内容只发空 signal，绝不覆盖正在被采样的纹理，也不会任何一边永久阻塞。
4. 设备扩展：`DeviceManager.createLogicalDevice` 按设备支持启用 `VK_KHR_external_memory_fd`、`VK_EXT_external_memory_dma_buf`、`VK_KHR_external_semaphore_fd`、`VK_KHR_timeline_semaphore`，并打开 `VkPhysicalDeviceVulkan12Features.timelineSemaphore`。

---

## 五、每帧数据流

```
WorldFrame.capture（32³ 快照：voxels / light / palette）
      │  (每 lod.capture.frames 帧一次)
      ▼
WorldSectionDirty.diff(prev, next) ──► 脏 16³ section 列表
      ▼
ZeroCopyUploadRing：直写 ring 记录（16 字节头 [kind u32][index u32][payloadBytes u32][reserved u32]）
      · kind=1 section 体素：16³ 个 u32 = palette_id | (light<<16)（0=空气），16384 B
      · kind=2 调色板：paletteSize×20 B（每项 = 6 个面的 u16 瓦片编号 + u32 tint + u8 layer）
      · kind=3 图集：1024² RGBA = 4 MiB（pattern table，tile%64 / tile/64 定位 16×16 瓦片）
      每张 record 一次 lr_flush
      ▼
Rust：上传线程 parse_record → WorldState（section 散列）/ 调色板 / queue.write_texture(图集)
Rust：渲染线程 dirty 时 build_tile_mesh（面剔除 → 顶点缓冲，按 X/Y/Z 三组）→
      3 次 draw（Depth32Float）到导入的共享纹理 → queue.submit（signal timeline = frame_id）
      ▼
Java：RenderSync.waitForGpu(frame_id) ─► armConsumedSignal(frame_id) ─► RustCompositor.blit()
      RenderPass(mainRenderTarget) → setPipeline(GUI_TEXTURED)
      → DrawContext.setContext(pass, pipeline)  [Sodium VK 后端 → VkLibrary pass 的 cmdBuf/layout]
      → bindTexture("Sampler0", sharedView, sampler) → drawIndexed → endDraw
```

`showing() == true`（管线就绪 + 共享图像就绪 + compositor 就绪）时，`LevelRendererMixin` 取消 `LevelRenderer.render(...)`，世界不再由 MC/Sodium 区块渲染器绘制。

---

## 六、构建

```sh
# 依赖：JDK 25（javac --release 25）、Android NDK（默认 /opt/android-ndk-r27d）、
#       Rust 1.95（默认 /opt/rust195，含 aarch64-linux-android std）、
#       MC 26.2 依赖库（默认 /tmp/fc1/libraries + /tmp/fc1/versions/26.2/26.2.jar）、zip/unzip
./build.sh              # native + rust + java + 打包 + 校验
./build.sh --rust-only  # 只编 Rust（cargo build --release --target aarch64-linux-android）→ 复制 liblodrender.so 到 resources
./build.sh --jar-only   # 只编 Java 并打包（使用 resources 里已有的 .so）
./build.sh --native-only# 只编 libvulkanmod_native.so
```

- 环境变量：`JAVA_RELEASE`、`ANDROID_NDK` / `ANDROID_NDK_HOME` / `ANDROID_NDK_ROOT`、`MC_LIBS`、`MC_JAR`、`NATIVE_DIR`、`OUT_JAR`（默认 `/tmp/vulkanmod-new.jar`）、`RUST_BIN`、`CARGO_TARGET_DIR`（默认 `/tmp/lodrender-target`）
- 编译 classpath：MC 依赖库 jar + MC 26.2 jar + `libs/ffapi/*.jar` + `libs/annotations-24.1.0.jar` + `libs/lod-prebuilt`（9 个无法从源码重编的 lodprobe 类）+ `libs/sodium-prebuilt`（Sodium 全部类）
- 打包内容：`net/`、`lod/` 编译产物 + `libs/lod-prebuilt/lod` + `libs/sodium-prebuilt`（`net assets META-INF LICENSE.md` 图标 + 3 个 mixin json）+ `src/main/resources`（`assets linux lod META-INF` + mixin json + accesswidener）
- 当前 README 对应版本：`0.6.8+26.2-dev.2`（`mods.toml`），`sodium 0.9.2+mc26.2`

## 七、目录结构

```
src/main/java/net/vulkanmod/
  Initializer.java            启动入口（@Mod("vulkanmod")）
  vklibrary/                  Blaze3D 接口层（含 sodium/ 兼容层、VkLibrarySharedImage）
  vulkan/                     渲染器核心（device/pass/queue/present/texture/shader/jni/ffm）
  render/                     渲染器各模块（chunk/model/shader/sky/texture/vertex）+ engine/（26.2 桥）
  mixin/                      81 个 mixin（chunk/render/vertex/texture/screen/debug/fix/...）
  config/                     VkLibrary 设置界面 / 选项 API / 视频选项
  android/ compat/ gl/        呈现 / FRAPI 兼容 / GL 符号
src/main/java/lod/            lod/Rust 渲染外包（mc/ core/ mod/ mixins/）
src/main/resources/           vulkanmod.mixins.json / vklibrary-lod.mixins.json / vklibrary-sodium.mixins.json /
                              vulkanmod.accesswidener / META-INF（mods.toml、accesstransformer.cfg）/
                              assets/ linux/（native .so）lod/（liblod*.so）
native/                       vkm_native.cpp + vkm_*.inc（JNI：swapchain/EGL/window buffer/probe）
rust/lodrender/               cdylib 源码（lib/upload/sync/renderer.rs）+ .cargo + Cargo.lock
rust/vendor/wgpu-hal/         upstream wgpu-hal 31.0.1（+ external_semaphore_fd 补丁）
libs/                         ffapi/ lod-prebuilt/ sodium-prebuilt/ annotations-24.1.0.jar
build.sh gradle/ ...         构建脚本
```

## 八、运行时开关

`VkOptions`（`-D` 系统属性，默认全部关闭）：
| 开关 | 作用 |
|---|---|
| `vulkanmod.probes` | 原生探针（窗口缓冲 / native 交换链自检） |
| `vulkanmod.testFill` | 呈现链路自检：窗口缓冲清纯绿 |
| `vulkanmod.cpuPresent` | CPU 回读上屏（WSI 不可用兜底） |
| `vulkanmod.stdSwapchain` / `cSwapchain` | 强制标准 Java 交换链 / C 层 native 交换链 |
| `vulkanmod.offscreen` | 强制离屏模式（Android 默认） |
| `VULKANMOD_DUMP_FRAME=<n>`（环境变量） | 第 n 帧导出 `vmframe.png` |

`vklibrary.*`：`vklibrary.baselineDevice`、`vklibrary.forceDescriptorSets`、`vklibrary.forceLegacyRenderPass`、`vklibrary.forceNoMultiDrawIndirect`、`vklibrary.forceNoVertexAttributeDivisor`、`vklibrary.forceNoFillModeNonSolid`、`vklibrary.forceNoMultiDrawDirect`（Sodium 改走 indirect 路径）。

`lod.*`：`lodprobe.enabled`（0 关闭）、`lodprobe.accel`（0 关闭）、`lodprobe.radius`（默认 1500）、`lod.ai.strip`、`lod.capture.frames`（快照间隔，默认 20）、`lod.ring.bytes`（默认 8 MiB）、`lod.render.lib`（覆盖 lodrender 路径）、`lod.debug.clearscreen`、`lod.debug.solid`。

## 九、当前状态

- VkLibrary 接口层与 26.2 渲染器移植：已在 Mali-G57 真机跑通设备创建、管线编译、命令提交、零拷贝呈现链路（历史记录）。
- Sodium：已整体并入（第二 modId），兼容层（Vulkan 路径选择 + VkDrawContext 绑定 + push constant 预留）；合并后**尚未真机回归**。
- Rust 渲染外包：新 C ABI、上传环、双向 timeline semaphore、DMA-BUF 共享图像、Sodium DrawContext 合成链路已接好；渲染器已从 ray-march 换成**瓦片（tile）渲染**：调色板给每面瓦片编号 + 1024² 图集采样、面剔除、按 X/Y/Z 三组 3 次 draw、深度缓冲；同步为双向 GPU timeline（Java 等渲染完成、Rust 轮询消费完成）+ 看门狗；**瓦片版已编译但尚未真机验证**；blit 仍是独立 pass（待并入主 pass）。
- 线性 dmabuf 作为颜色附件需要设备支持（`VK_FORMAT_R8G8B8A8_UNORM` 的 linear tiling 支持 COLOR_ATTACHMENT）；不支持时自动回退（`showing()` 保持 false，MC 原渲染照常）。
- `liblodrender.so` 已随 jar 发布（`aarch64-linux-android`，wgpu 31 Vulkan 设备，无窗口离屏）。

## 致谢

渲染器与部分基础设施源自 [VulkanMod](https://github.com/xCollateral/VulkanMod)（LGPL-3.0）；Sodium 来自 CaffeineMC（Polyform Shield 1.0.0，见 jar 内 `LICENSE.md`）；lodprobe 结构来自 lodprobe（MIT）；接口层降级设计参考 [LavaFlow](https://github.com/BZLZHH/LavaFlow)。

## 许可证

LGPL-3.0，详见 [LICENSE](LICENSE)。
