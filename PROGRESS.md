# VulkanMod 26.2 Argon FastPath 进度总结

更新时间：2026-12-27

## 地址

- 工作区地址：`~/workspace`
- 项目地址：`~/workspace/vk26-session/projects/vulkanmod-262`
- 文档地址：`~/workspace/vk26-session/projects/vulkanmod-262/PROGRESS.md`

## 项目目标

针对 Minecraft 26.2 + Argon/VulkanMod 移动端版本：

- 修复方块发黑、世界加载异常、相机穿入地下等第一轮问题。
- 提升渲染性能：在相同设备、相同场景下，目标相对原版平均帧时间达到 **5×**，同时记录相对当前 Argon 的数据。
- 区分“显示帧率”和“真实吞吐”，避免只看表面 FPS。
- 保留 `hybrid` / `vanilla` 回退路径，不破坏旧的 `vr_ring_record` 和旧 Rust 帧管线。
- 新增 ring 记录只追加协议编号，不重排已有 `kind`。

## 当前状态

Kotlin/Java 与 Rust 两侧已经有一套可工作的 Argon Vulkan 渲染骨架，并完成了第一轮稳定性优化。最新工作中，**Rust 侧 LOD surface 缓存与四叉树选择链路已经实现并通过 Rust 单测**；但 Java 还没有开始发送新的 surface 记录，因此新链路目前尚未进入游戏内实际消费阶段。

当前尚未完成完整 Android native 构建、jar 重新打包和真机性能验证。

## 已完成

### 1. 第一轮缺陷修复

- `VrHost.java`：修复 `vrSubmit.invokeExact` 返回类型不匹配导致的 `WrongMethodTypeException`。
- `VrSections.java`：section 哈希纳入天空光和方块光，光照变化后自动重发。
- `vk.rs`：atlas 重传时维护真实 `ImageLayout`，避免非法布局转换。
- 历史验证：Rust 单测通过；Java 打包和 jar 校验通过。
- 历史产物 `argon-26.2-fixed.jar` 已生成，但真机结果尚未确认。

### 2. Java 版本化 section + 时间预算

文件：`src/main/java/lod/mc/VrSections.java`

- 使用 `PalettedContainer$Data`、`BitStorage.getRaw()`、palette 身份/大小、光照 `DataLayer` 原始字节计算 section 签名。
- 反射失败时返回 `Long.MIN_VALUE`，回退为每次重发。
- `stream()` 使用 `argon.vr.budget.ms` 做时间预算控制，默认 3ms。
- `process()` 优先直接读取 `DataLayer` 光照，失败回退 `level.getBrightness()`。
- 历史验证：`bash build.sh --jar-only` 通过；运行时反射和真机行为尚未验证。

### 3. Rust 贪心网格

文件：`rust/vr/src/tile.rs`

- `VERTEX_BYTES` 从 32 改为 40。
- `TileVertex` 增加 `tile: [f32; 2]`，表示图集瓦片原点。
- `build_section_mesh` 按 6 个面、每 16 层进行 16×16 mask 贪心合并；同方块、同光照、同材质才合并。
- WGSL 顶点格式增加 `tile` location，片元使用 `tile + fract(uv) * TILE_UV` 采样，避免合并后纹理拉伸。
- `vk.rs` 顶点属性改为 4 个、stride 40 字节：pos、uv、tile、color。
- 单测中完整 16³ 方块 section 顶点数从旧路径 `6 * 256 * 6` 降为 `6 * 6`。

### 4. 持久化 GPU 区域缓存

文件：`rust/vr/src/vk.rs`

- 新增 `SectionGpu`：独立 `buffer/memory/mapped/capacity/vertex_count/ranges`。
- `VkState` 使用 `section_gpus: HashMap<[i32; 3], SectionGpu>` 管理每个 section 的持久 GPU buffer。
- 删除旧的 3 份全局 terrain `vertex_buffers`，不再每帧全量复制 terrain mesh。
- 新增 `rebuild_section_gpu()`：section 删除时销毁 buffer，需要时按 `next_power_of_two` 扩容，只复制当前 section 顶点。
- 绘制流程按视锥筛选 `section_gpus`，每个可见 section 绑定自己的 buffer 绘制不透明/半透明 ranges。
- `SectionRemove` 触发 GPU 清理；`Palette` 更新时标记所有 section 重建。
- `Drop` 销毁全部持久 section GPU buffer。
- `STATS` 扩展为 section、GPU buffer、range、draw、visible、dirty 等计数。

### 5. 可选 Argon 独占模式

相关文件：

- `src/main/java/lod/mc/VrOptions.java`
- `src/main/java/lod/mc/VrHost.java`
- `src/main/java/lod/mixins/game/GameRendererMixin.java`
- `src/main/java/net/vulkanmod/vklibrary/VkLibraryGpuSurface.java`

实现内容：

- `VrOptions.exclusive()` 支持显式 `argon.vr.exclusive`；未设置时由 `ownership=argon` 或 `compat=full` 自动启用。
- 独占模式下 `skip.*` 强制为 true，跳过原版 `GameRenderer.renderLevel`，Rust 独占窗口交换链。
- Java 仍保留 extract、`VrGui` 数据捕获和必要 Blaze3D 状态提取。
- 回退方式：`-Dargon.vr.exclusive=false`，或使用默认 `ownership=hybrid` / `compat=hybrid`。

### 6. Java 侧 LOD 状态与旧版 LOD 协议

相关文件：

- `src/main/java/lod/mc/VrSections.java`
- `src/main/java/lod/core/LodQuadTree.java`
- `src/main/java/lod/mc/VrWorld.java`
- `src/main/java/lod/mc/VrOptions.java`
- `src/main/java/net/vulkanmod/mixin/chunk/ClientChunkCacheM.java`

已完成：

- `VrSections` 增加 LOD 待失效集合、chunk 加载/卸载标记和 section key 解码。
- `LodQuadTree.invalidateChunk()` 支持按 chunk 删除相交的 LOD 缓存节点。
- `VrOptions` 增加 LOD 开关、刷新周期、LOD 半径设置。
- `VrWorld` 增加旧版 `kind 9/10` LOD 节点发送/删除逻辑。
- `ClientChunkCacheM` 在区块加载/卸载时通知 `VrSections`。
- Rust 已支持旧版 `KIND_LOD` / `KIND_LOD_REMOVE` 解析、LOD 网格生成、持久 GPU buffer 和绘制。

### 7. Rust 侧 surface cache 与新 LOD 选择链路（本轮最新完成）

相关文件：

- `rust/vr/src/tile.rs`
- `rust/vr/src/vk.rs`
- `rust/vr/src/lib.rs`

已完成：

- 协议新增：
  - `kind 11 = KIND_SURFACE`
  - `kind 12 = KIND_SURFACE_REMOVE`
- `kind 11` 传输每个 chunk 的：
  - `chunk_x` / `chunk_z`
  - `min_y`
  - `16×16` 高度图（`i16`）
  - `16×16` 表面颜色（`u32`）
- `tile.rs` 新增：
  - `SurfaceChunk`
  - `surface_sample`
  - `sample_lod_from_surface`
  - `select_lod_keys`
  - `lod_node_intersects_chunk`
- Rust 侧现在可以根据 surface cache：
  - 维护 chunk 表面数据；
  - 执行 LOD 四叉树选择；
  - 按相机位置采样 LOD 高度和颜色；
  - 按脏 chunk 失效相交 LOD 节点；
  - 在相机跨 chunk 时重新选择可见节点；
  - 将新 LOD 节点加入 dirty 队列，重建持久 GPU buffer；
  - 销毁已不可见或已失效的 LOD GPU buffer。
- `vk.rs` 新增：
  - `surfaces: HashMap<[i32; 2], SurfaceChunk>`
  - `surface_dirty`
  - `surface_mode`
  - `surface_min_y`
  - `last_lod_chunk`
  - `sync_surface_lods(cam_x, cam_z)`
- `STATS` 扩展到 16 项：新增 `STATS[14] = surfaces`、`STATS[15] = surface_dirty`。
- 远裁剪面 `FAR` 从 `200.0` 调整为 `2048.0`，与默认 `1500` LOD 半径匹配。
- 保留旧 `kind 9/10` 解析路径；首次收到 surface 记录时会清空旧版 Java LOD 缓存并重建 GPU 状态，避免两套数据混用。
- 已补充测试 `parses_surface_and_samples_lod`，覆盖 surface 解析、采样和 LOD 选择。

## 验证记录

### 已通过

Rust 单测：

```bash
cd ~/workspace/vk26-session/projects/vulkanmod-262/rust/vr
PATH=/opt/rust195/bin:$PATH CARGO_TARGET_DIR=/tmp/vr-target cargo test
```

结果：

```text
10 passed; 0 failed
```

当前仍有 2 个非阻塞 warning：

- `FrameParams.frame_id` 未读取；
- `SectionData::solid` 未使用。

Java 打包：

```bash
cd ~/workspace/vk26-session/projects/vulkanmod-262
bash build.sh --jar-only
```

历史记录显示通过；本轮只修改 Rust，Java 构建尚未重新执行。

### 尚未验证

- 尚未执行完整 Android native 构建：
  ```bash
  bash build.sh --vr-only
  ```
- 尚未重新生成包含最新 Rust 改动的完整 jar。
- 尚未进行 Minecraft/Android 真机验证。
- 尚未确认新 surface LOD 路径在游戏内是否正常显示、更新和销毁。
- 尚未确认 LOD 绘制复用 `pipeline_particle` 时的拓扑、顶点布局和视觉效果是否完全正确。
- 尚未完成 5× 性能目标测量，也没有确认相对原版与当前 Argon 的对比数据。
- 尚未在真机验证 `hybrid` / `vanilla` / `argon.vr.lod.enabled=false` 等回退路径无回归。

## 未完成

1. **Java 接入 kind 11/12**
   - 将 Java 侧 LOD 采样从“逐 LOD 节点发送”改为“按 chunk 发送 `16×16` 高度图和表面颜色”。
   - 移除或停用 Java 侧 `LodQuadTree`、`LodSection.sample` 参与当前新链路的部分。
   - 保持旧的 `kind 9/10` 兼容代码不被破坏。

2. **完整构建与打包**
   - 运行 `bash build.sh --vr-only` 生成最新 Android aarch64 `libvr.so`。
   - 运行 `bash build.sh --jar-only` 生成包含最新 Java 与 Rust 的完整 jar。
   - 确认新 `libvr.so` 被正确放入 jar 资源路径。

3. **真机功能验证**
   - 验证方块发黑、世界加载、相机穿入地下等历史问题是否仍存在。
   - 验证 section 贪心网格 UV、透明度、光照和边界剔除。
   - 验证 LOD 高度网格的显示范围、更新延迟和消失行为。
   - 验证独占模式下 `VrGui` 物品图标、PiP 等是否正常。

4. **性能基线与优化验证**
   - 记录原版 VulkanMod/Argon 基线数据。
   - 记录当前 Argon FastPath 数据。
   - 使用 `VrHost` 输出的 `world`、`gui`、`rust` 计时和 Rust `STATS` 分析瓶颈。
   - 区分 CPU 帧时间、GPU 帧时间、显示 FPS 和真实吞吐。

## 后续计划

### 第一阶段：完成 Java surface 批量输入

- Java 在区块加载、卸载和方块修改时批量提取 `16×16` 高度图与表面颜色。
- 通过 `kind 11` 发送，卸载时通过 `kind 12` 删除。
- Rust 承担 surface cache、LOD 四叉树、采样、节点缓存和 GPU 更新。
- 完成后运行 Rust 单测、Java 打包和完整 native 构建。

### 第二阶段：真机修正与性能测量

- 先验证 LOD 是否真正绘制，避免只通过静态编译却没有画面。
- 重点检查：
  - `FAR=2048` 是否影响近景深度精度；
  - `pipeline_particle` 是否适合 LOD 三角形；
  - LOD GPU buffer 是否会频繁重建；
  - surface dirty 与 LOD dirty 是否需要每帧预算限制。
- 测量同设备、同场景下原版、当前 Argon 和改造后三个基线。

### 第三阶段：继续把可批量的计算下沉 Rust

优先级建议：

1. 批量 section 数据提取后，把 hash、diff、体素重排和网格调度放到 Rust。
2. 减少 Java 逐体素 `MemorySegment.set` 和逐记录 FFM 调用。
3. 视性能数据决定是否接入寻路等纯数组算法；小规模零碎调用不搬 Rust，避免被 FFM 开销吃掉。
4. 只有在 CPU 热点已经被压低后，再投入 GPU 侧优化，例如：
   - LOD 索引网格/批量绘制；
   - GPU arena；
   - 更合理的 dirty 预算；
   - 动态 LOD 半径/缩放。

## 关键路径与命令

- 工作区：`~/workspace`
- 项目根目录：`~/workspace/vk26-session/projects/vulkanmod-262`
- 进度文档：`~/workspace/vk26-session/projects/vulkanmod-262/PROGRESS.md`
- Rust 源码：`~/workspace/vk26-session/projects/vulkanmod-262/rust/vr/src`
- Java 渲染桥：`~/workspace/vk26-session/projects/vulkanmod-262/src/main/java/lod/mc`
- MC 反编译参考：`/tmp/fc1/versions/26.2/26.2.jar`
- Rust target：`/tmp/vr-target`

Rust 单测：

```bash
cd ~/workspace/vk26-session/projects/vulkanmod-262/rust/vr
PATH=/opt/rust195/bin:$PATH CARGO_TARGET_DIR=/tmp/vr-target cargo test
```

Java 打包：

```bash
cd ~/workspace/vk26-session/projects/vulkanmod-262
bash build.sh --jar-only
```

Rust Android release：

```bash
cd ~/workspace/vk26-session/projects/vulkanmod-262
bash build.sh --vr-only
```

## 约束

- 遵守 `~/workspace/AGENTS.md`：先查逻辑再改，未验证就明说，不编造。
- 用户偏好：称呼「主人」、中文、关键节点简短汇报。
- 静态编译/单测通过不等于真机画面验证通过，汇报时必须区分。
