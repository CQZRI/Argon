//! 瓦片（tile）渲染器：headless Vulkan device + 独立渲染线程。
//!
//! 借鉴老主机游戏机的瓦片思路：
//! - **pattern table** = 1024² 块图集（16×16 瓦片，`tile % 64, tile / 64`）
//! - **nametable** = 32³ 体素网格，每个体素是调色板索引，调色板每项给 6 个面各自的瓦片编号 + tint
//! - **按 axis 分开渲染**：面按 `X(EAST/WEST) / Y(UP/DOWN) / Z(SOUTH/NORTH)` 三组分别建网格、
//!   分别 draw（每组有自己的方向光系数），总共 3 次 draw call
//!
//! 面剔除：只画邻居是空气的面。带深度缓冲，图集按最近邻采样。
//! 完成后 signal timeline semaphore，Java 主 pass 合成前等待（GPU-GPU，CPU 零等待）。

use std::os::fd::FromRawFd;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};

use crate::sync::Timeline;
use crate::upload::{parse_record, Record, UploadRing, WorldState, ATLAS_SIZE, GRID};

/// 垂直 FOV（弧度，约 70°）。
const VERTICAL_FOV: f32 = 1.2217;
const NEAR: f32 = 0.05;
const FAR: f32 = 200.0;
/// 网格顶点上限（每次 dirty 重建时截断到此值）：6 顶点/面 × 55555 面 ≈ 333k 顶点。
const MAX_VERTICES: usize = 340_000;
/// 每个顶点的字节数：pos(3 f32) + uv(2 f32) + color(3 f32)。
const VERTEX_BYTES: u32 = 32;
/// 每张面 4 角 → 2 三角形 = 6 顶点。
const VERTS_PER_FACE: usize = 6;
/// 图集中的瓦片边长占比：16 / 1024。
const TILE_UV: f32 = 16.0 / ATLAS_SIZE as f32;
/// 图集每行瓦片数（64），用于 `tile % 64`。
const TILES_PER_ROW: usize = 64;

pub struct FrameParams {
    pub w: u32,
    pub h: u32,
    pub x: f32,
    pub y: f32,
    pub z: f32,
    pub yaw: f32,
    pub pitch: f32,
    pub frame_id: u64,
}

/// 32 字节顶点（`#[repr(C)]`，与 wgpu 顶点布局一致）。
#[repr(C)]
#[derive(Clone, Copy)]
struct TileVertex {
    pos: [f32; 3],
    uv: [f32; 2],
    color: [f32; 3],
}

/// 相机 MVP（列主序 4×4）。
#[repr(C)]
struct Globals {
    mvp: [f32; 16],
}

struct SharedTarget {
    texture: wgpu::Texture,
    depth_view: wgpu::TextureView,
}

struct SharedImage {
    inner: Mutex<Option<SharedTarget>>,
}

pub struct Renderer {
    device: wgpu::Device,
    ring: Arc<UploadRing>,
    timeline: Arc<Timeline>,
    shared: Arc<SharedImage>,
    latest: Arc<(Mutex<Option<FrameParams>>, Condvar)>,
    shutdown: Arc<AtomicBool>,
    render_thread: Mutex<Option<JoinHandle<()>>>,
    upload_thread: Mutex<Option<JoinHandle<()>>>,
}

impl Renderer {
    pub fn new(ring: Arc<UploadRing>, timeline_value: Arc<AtomicU64>) -> Result<Self, String> {
        let instance = wgpu::Instance::new(wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN,
            ..wgpu::InstanceDescriptor::new_without_display_handle()
        });
        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            compatible_surface: None,
            force_fallback_adapter: false,
            apply_limit_buckets: false,
        }))
        .map_err(|e| format!("request_adapter: {e}"))?;

        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("lodrender"),
            required_features: wgpu::Features::empty(),
            required_limits: wgpu::Limits::default(),
            default_queue: wgpu::QueueDescriptor {
                label: Some("lodrender"),
            },
            experimental_features: wgpu::ExperimentalFeatures::disabled(),
            memory_hints: wgpu::MemoryHints::Performance,
            trace: wgpu::Trace::Off,
        }))
        .map_err(|e| format!("request_device: {e}"))?;

        let timeline = Arc::new(Timeline::new(&device)?);
        let world = Arc::new(Mutex::new(WorldState::new()));

        // pattern table：1024² 块图集。
        let atlas = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("lodrender-atlas"),
            size: wgpu::Extent3d {
                width: ATLAS_SIZE,
                height: ATLAS_SIZE,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let atlas_view = atlas.create_view(&wgpu::TextureViewDescriptor::default());
        let atlas_sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("lodrender-atlas-sampler"),
            mag_filter: wgpu::FilterMode::Nearest,
            min_filter: wgpu::FilterMode::Nearest,
            ..Default::default()
        });

        let globals_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("lodrender-globals"),
            size: std::mem::size_of::<Globals>() as u64,
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        let bind_group_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("lodrender-bgl"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::VERTEX,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });

        let bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("lodrender-bg"),
            layout: &bind_group_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: globals_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: wgpu::BindingResource::TextureView(&atlas_view),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::Sampler(&atlas_sampler),
                },
            ],
        });

        let pipeline = create_pipeline(&device, &bind_group_layout);

        let vertex_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("lodrender-vertices"),
            size: MAX_VERTICES as u64 * VERTEX_BYTES as u64,
            usage: wgpu::BufferUsages::VERTEX | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });

        let shared = Arc::new(SharedImage {
            inner: Mutex::new(None),
        });
        let latest = Arc::new((Mutex::new(None), Condvar::new()));
        let shutdown = Arc::new(AtomicBool::new(false));

        let render_thread = {
            let device = device.clone();
            let queue = queue.clone();
            let timeline = timeline.clone();
            let shared = shared.clone();
            let latest = latest.clone();
            let shutdown = shutdown.clone();
            let timeline_value = timeline_value.clone();
            let world = world.clone();
            thread::Builder::new()
                .name("lodrender-render".into())
                .spawn(move || {
                    render_loop(
                        device,
                        queue,
                        timeline,
                        shared,
                        latest,
                        shutdown,
                        timeline_value,
                        world,
                        pipeline,
                        bind_group,
                        globals_buffer,
                        vertex_buffer,
                    )
                })
                .map_err(|e| format!("spawn render thread: {e}"))?
        };

        let upload_thread = {
            let ring = ring.clone();
            let shutdown = shutdown.clone();
            let world = world.clone();
            let queue = queue.clone();
            thread::Builder::new()
                .name("lodrender-upload".into())
                .spawn(move || upload_loop(world, ring, queue, atlas, shutdown))
                .map_err(|e| format!("spawn upload thread: {e}"))?
        };

        Ok(Self {
            device,
            ring,
            timeline,
            shared,
            latest,
            shutdown,
            render_thread: Mutex::new(Some(render_thread)),
            upload_thread: Mutex::new(Some(upload_thread)),
        })
    }

    pub fn timeline(&self) -> &Timeline {
        &self.timeline
    }

    /// 渲染线程只保存最新一帧参数（丢帧而非排队，保证低延迟）。
    pub fn submit(&self, params: FrameParams) {
        let (lock, cv) = &*self.latest;
        *lock.lock().unwrap_or_else(|e| e.into_inner()) = Some(params);
        cv.notify_one();
    }

    /// 窗口尺寸变化：共享纹理由 Java 侧重建后再次 lr_shared_image。
    pub fn resize(&self, _w: u32, _h: u32) {}

    /// Import a DMA-BUF image from VkLibrary as the frame's render target.
    pub fn set_shared_image(
        &self,
        fd: i32,
        drm_modifier: u64,
        stride: u64,
        offset: u64,
        w: u32,
        h: u32,
    ) -> Result<(), String> {
        if fd < 0 || w == 0 || h == 0 {
            return Err("invalid shared image arguments".to_string());
        }
        let hal_device = unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu device is not Vulkan".to_string())?;

        let size = wgpu::Extent3d {
            width: w,
            height: h,
            depth_or_array_layers: 1,
        };
        let hal_desc = wgpu::hal::TextureDescriptor {
            label: Some("lodrender-shared"),
            size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUses::COLOR_TARGET
                | wgpu::TextureUses::COPY_DST
                | wgpu::TextureUses::COPY_SRC,
            memory_flags: wgpu::hal::MemoryFlags::empty(),
            texture_binding_view_dimension: None,
            view_formats: Vec::new(),
        };

        // SAFETY: caller passed a DMA-BUF fd matching `hal_desc`.
        let owned = unsafe { std::os::fd::OwnedFd::from_raw_fd(fd) };
        let hal_texture = unsafe {
            hal_device.texture_from_dmabuf_fd(owned, &hal_desc, drm_modifier, stride, offset)
        }
        .map_err(|e| format!("texture_from_dmabuf_fd failed: {e}"))?;

        let desc = wgpu::TextureDescriptor {
            label: Some("lodrender-shared"),
            size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Rgba8Unorm,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT
                | wgpu::TextureUsages::COPY_DST
                | wgpu::TextureUsages::COPY_SRC,
            view_formats: &[],
            texture_binding_view_dimension: None,
        };
        let texture = unsafe {
            self.device.create_texture_from_hal::<wgpu::hal::api::Vulkan>(
                hal_texture,
                &desc,
                wgpu::TextureUses::UNINITIALIZED,
                false,
            )
        };

        // 深度缓冲与共享纹理同尺寸（瓦片网格需要深度测试）。
        let depth = self.device.create_texture(&wgpu::TextureDescriptor {
            label: Some("lodrender-depth"),
            size,
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::Depth32Float,
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            view_formats: &[],
            texture_binding_view_dimension: None,
        });
        let depth_view = depth.create_view(&wgpu::TextureViewDescriptor::default());

        let mut guard = self.shared.inner.lock().unwrap_or_else(|e| e.into_inner());
        *guard = Some(SharedTarget { texture, depth_view });
        Ok(())
    }
}

impl Drop for Renderer {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Release);
        let (_, cv) = &*self.latest;
        cv.notify_all();
        self.ring.close();

        if let Some(handle) = self.render_thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = handle.join();
        }
        if let Some(handle) = self.upload_thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = handle.join();
        }
    }
}

fn create_pipeline(device: &wgpu::Device, bind_group_layout: &wgpu::BindGroupLayout) -> wgpu::RenderPipeline {
    let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
        label: Some("lodrender-tile-shader"),
        source: wgpu::ShaderSource::Wgsl(SHADER.into()),
    });

    let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
        label: Some("lodrender-pl"),
        bind_group_layouts: &[Some(bind_group_layout)],
        immediate_size: 0,
    });

    let vertex_layout = wgpu::VertexBufferLayout {
        array_stride: VERTEX_BYTES as u64,
        step_mode: wgpu::VertexStepMode::Vertex,
        attributes: &[
            wgpu::VertexAttribute {
                format: wgpu::VertexFormat::Float32x3,
                offset: 0,
                shader_location: 0,
            },
            wgpu::VertexAttribute {
                format: wgpu::VertexFormat::Float32x2,
                offset: 12,
                shader_location: 1,
            },
            wgpu::VertexAttribute {
                format: wgpu::VertexFormat::Float32x3,
                offset: 20,
                shader_location: 2,
            },
        ],
    };

    device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
        label: Some("lodrender-tile-pipeline"),
        layout: Some(&pipeline_layout),
        vertex: wgpu::VertexState {
            module: &shader,
            entry_point: Some("vs_main"),
            compilation_options: Default::default(),
            buffers: &[Some(vertex_layout)],
        },
        primitive: wgpu::PrimitiveState {
            topology: wgpu::PrimitiveTopology::TriangleList,
            strip_index_format: None,
            front_face: wgpu::FrontFace::Ccw,
            cull_mode: None,
            unclipped_depth: false,
            polygon_mode: wgpu::PolygonMode::Fill,
            conservative: false,
        },
        depth_stencil: Some(wgpu::DepthStencilState {
            format: wgpu::TextureFormat::Depth32Float,
            depth_write_enabled: Some(true),
            depth_compare: Some(wgpu::CompareFunction::Less),
            stencil: wgpu::StencilState::default(),
            bias: wgpu::DepthBiasState::default(),
        }),
        multisample: wgpu::MultisampleState::default(),
        fragment: Some(wgpu::FragmentState {
            module: &shader,
            entry_point: Some("fs_main"),
            compilation_options: Default::default(),
            targets: &[Some(wgpu::ColorTargetState {
                format: wgpu::TextureFormat::Rgba8Unorm,
                blend: None,
                write_mask: wgpu::ColorWrites::ALL,
            })],
        }),
        multiview_mask: None,
        cache: None,
    })
}

// ---------------------------------------------------------------------------
// 瓦片网格构建
// ---------------------------------------------------------------------------

/// 6 个面方向（与 `WorldFrame.faceIndex` 一致）：
/// 0 EAST(+X), 1 WEST(-X), 2 UP(+Y), 3 DOWN(-Y), 4 SOUTH(+Z), 5 NORTH(-Z)。
const FACE_OFFSET: [[i32; 3]; 6] = [
    [1, 0, 0],
    [-1, 0, 0],
    [0, 1, 0],
    [0, -1, 0],
    [0, 0, 1],
    [0, 0, -1],
];

/// 每个方向的方向光系数（MC 风格）。
const FACE_SHADE: [f32; 6] = [0.6, 0.6, 1.0, 0.5, 0.8, 0.8];

/// 按 x / y / z 分组：X 轴面 = EAST/WEST，Y = UP/DOWN，Z = SOUTH/NORTH。
const AXIS_FACES: [[usize; 2]; 3] = [[0, 1], [2, 3], [4, 5]];

/// 每个面 4 个角（局部坐标偏移 0/1 与 uv 0/1）。
const FACE_CORNERS: [[([i32; 3], [f32; 2]); 4]; 6] = [
    // EAST (+X)
    [([1, 0, 1], [0.0, 1.0]), ([1, 0, 0], [1.0, 1.0]), ([1, 1, 0], [1.0, 0.0]), ([1, 1, 1], [0.0, 0.0])],
    // WEST (-X)
    [([0, 0, 0], [0.0, 1.0]), ([0, 1, 0], [0.0, 0.0]), ([0, 1, 1], [1.0, 0.0]), ([0, 0, 1], [1.0, 1.0])],
    // UP (+Y)
    [([0, 1, 0], [0.0, 0.0]), ([0, 1, 1], [0.0, 1.0]), ([1, 1, 1], [1.0, 1.0]), ([1, 1, 0], [1.0, 0.0])],
    // DOWN (-Y)
    [([0, 0, 0], [0.0, 0.0]), ([1, 0, 0], [1.0, 0.0]), ([1, 0, 1], [1.0, 1.0]), ([0, 0, 1], [0.0, 1.0])],
    // SOUTH (+Z)
    [([0, 0, 1], [0.0, 1.0]), ([1, 0, 1], [1.0, 1.0]), ([1, 1, 1], [1.0, 0.0]), ([0, 1, 1], [0.0, 0.0])],
    // NORTH (-Z)
    [([1, 0, 0], [0.0, 1.0]), ([0, 0, 0], [1.0, 1.0]), ([0, 1, 0], [1.0, 0.0]), ([1, 1, 0], [0.0, 0.0])],
];

/// 从 `WorldState` 构建按 x/y/z 三组排列的瓦片网格；返回每组 `[起始顶点, 顶点数]`。
fn build_tile_mesh(state: &WorldState, out: &mut Vec<TileVertex>) -> [[u32; 2]; 3] {
    out.clear();
    out.reserve(GRID as usize * GRID as usize * 8);
    let mut ranges = [[0u32; 2]; 3];

    for (axis, faces) in AXIS_FACES.iter().enumerate() {
        let start = out.len();
        for &face in faces {
            let off = FACE_OFFSET[face];
            let shade = FACE_SHADE[face];
            for idx in 0..(GRID as usize * GRID as usize * GRID as usize) {
                let v = state.voxels[idx];
                let id = (v & 0xFFFF) as usize;
                if id == 0 {
                    continue;
                }
                let x = (idx % GRID as usize) as i32;
                let z = ((idx / GRID as usize) % GRID as usize) as i32;
                let y = (idx / (GRID as usize * GRID as usize)) as i32;
                // 面剔除：邻居是固体就不画
                if state.solid(x + off[0], y + off[1], z + off[2]) {
                    continue;
                }
                let Some(entry) = state.palette_entry(id) else {
                    continue;
                };
                let tile = i16::from_le_bytes([entry[face * 2], entry[face * 2 + 1]]);
                if tile < 0 {
                    continue;
                }
                let tile = tile as usize;
                let u0 = (tile % TILES_PER_ROW) as f32 * TILE_UV;
                let v0 = (tile / TILES_PER_ROW) as f32 * TILE_UV;

                // tint（0xRRGGBB，-1 或 0 表示无染色）
                let tint = u32::from_le_bytes([
                    entry[12], entry[13], entry[14], entry[15],
                ]);
                let (tr, tg, tb) = if tint == 0 || tint == 0xFFFF_FFFF {
                    (1.0f32, 1.0f32, 1.0f32)
                } else {
                    (
                        ((tint >> 16) & 0xFF) as f32 / 255.0,
                        ((tint >> 8) & 0xFF) as f32 / 255.0,
                        (tint & 0xFF) as f32 / 255.0,
                    )
                };

                // 光照：light byte = sky << 4 | block
                let light = ((v >> 16) & 0xFF) as u8;
                let sky = ((light >> 4) & 0xF) as f32 / 15.0;
                let block = (light & 0xF) as f32 / 15.0;
                let bright = (0.05 + 0.95 * sky.max(block)) * shade;
                let color = [tr * bright, tg * bright, tb * bright];

                if out.len() + VERTS_PER_FACE > MAX_VERTICES {
                    break;
                }
                let corners = &FACE_CORNERS[face];
                let verts: [TileVertex; 4] = std::array::from_fn(|i| {
                    let (local, uv) = corners[i];
                    TileVertex {
                        pos: [(x + local[0]) as f32, (y + local[1]) as f32, (z + local[2]) as f32],
                        uv: [u0 + uv[0] * TILE_UV, v0 + uv[1] * TILE_UV],
                        color,
                    }
                });
                out.push(verts[0]);
                out.push(verts[1]);
                out.push(verts[2]);
                out.push(verts[0]);
                out.push(verts[2]);
                out.push(verts[3]);
            }
        }
        ranges[axis] = [start as u32, (out.len() - start) as u32];
    }

    ranges
}

// ---------------------------------------------------------------------------
// 相机矩阵
// ---------------------------------------------------------------------------

/// 列主序 4×4 相乘：`a * b`。
fn mul4(a: &[f32; 16], b: &[f32; 16]) -> [f32; 16] {
    let mut out = [0f32; 16];
    for c in 0..4 {
        for r in 0..4 {
            let mut s = 0.0f32;
            for k in 0..4 {
                s += a[k * 4 + r] * b[c * 4 + k];
            }
            out[c * 4 + r] = s;
        }
    }
    out
}

/// 由相机参数构建 wgpu 风格的 view-projection（列主序，NDC z ∈ [0,1]）。
fn view_projection(params: &FrameParams) -> [f32; 16] {
    let (sy, cy) = params.yaw.sin_cos();
    let (sp, cp) = params.pitch.sin_cos();
    // 与旧 ray 着色器一致：yaw 0 朝 +Z，yaw 90 朝 -X；pitch 正为抬头。
    let f = [-sy * cp, sp, cy * cp];
    // right = normalize(cross(f, up(0,1,0))) = normalize((f.z, 0, -f.x)) ... 取 (-f.z, 0, f.x)
    let r_raw = [-f[2], 0.0, f[0]];
    let rl = (r_raw[0] * r_raw[0] + r_raw[2] * r_raw[2]).sqrt().max(1e-6);
    let r = [r_raw[0] / rl, 0.0, r_raw[2] / rl];
    // up = cross(r, f)
    let u = [
        r[1] * f[2] - r[2] * f[1],
        r[2] * f[0] - r[0] * f[2],
        r[0] * f[1] - r[1] * f[0],
    ];
    let eye = [params.x, params.y, params.z];
    let dot = |a: [f32; 3], b: [f32; 3]| a[0] * b[0] + a[1] * b[1] + a[2] * b[2];

    // 视图矩阵（列主序）：x_v = r·(p-eye), y_v = u·(p-eye), z_v = -f·(p-eye)
    let v: [f32; 16] = [
        r[0], u[0], -f[0], 0.0,
        r[1], u[1], -f[1], 0.0,
        r[2], u[2], -f[2], 0.0,
        -dot(r, eye), -dot(u, eye), dot(f, eye), 1.0,
    ];

    let aspect = if params.h > 0 { params.w as f32 / params.h as f32 } else { 1.0 };
    let t = (VERTICAL_FOV * 0.5).tan();
    let ff = 1.0 / t;
    // 透视投影（RH，NDC z 0..1）
    let p: [f32; 16] = [
        ff / aspect, 0.0, 0.0, 0.0,
        0.0, ff, 0.0, 0.0,
        0.0, 0.0, FAR / (NEAR - FAR), -1.0,
        0.0, 0.0, (NEAR * FAR) / (NEAR - FAR), 0.0,
    ];

    mul4(&p, &v)
}

// ---------------------------------------------------------------------------
// 渲染 / 上传线程
// ---------------------------------------------------------------------------

#[allow(clippy::too_many_arguments)]
fn render_loop(
    device: wgpu::Device,
    queue: wgpu::Queue,
    timeline: Arc<Timeline>,
    shared: Arc<SharedImage>,
    latest: Arc<(Mutex<Option<FrameParams>>, Condvar)>,
    shutdown: Arc<AtomicBool>,
    timeline_value: Arc<AtomicU64>,
    world: Arc<Mutex<WorldState>>,
    pipeline: wgpu::RenderPipeline,
    bind_group: wgpu::BindGroup,
    globals_buffer: wgpu::Buffer,
    vertex_buffer: wgpu::Buffer,
) {
    let mut last_rendered: u64 = 0;
    let mut busy_logged = false;
    let mut ranges = [[0u32; 2]; 3];
    let mut mesh_built = false;
    let mut scratch: Vec<TileVertex> = Vec::new();

    loop {
        let params = {
            let (lock, cv) = &*latest;
            let mut guard = lock.lock().unwrap_or_else(|e| e.into_inner());
            while guard.is_none() && !shutdown.load(Ordering::Acquire) {
                guard = cv.wait(guard).unwrap_or_else(|e| e.into_inner());
            }
            if shutdown.load(Ordering::Acquire) {
                break;
            }
            guard.take()
        };
        let Some(params) = params else {
            continue;
        };

        let target = shared.inner.lock().unwrap_or_else(|e| e.into_inner()).take();
        let Some(target) = target else {
            timeline_value.store(params.frame_id, Ordering::Release);
            continue;
        };

        // 共享纹理复用保护：Java 还没消费完上一帧（其 GPU blit 未完成）时不覆盖同一块纹理。
        // 仍提交一次空命令缓冲只为 signal timeline，让 Java 对该 frame_id 的 GPU wait 满足。
        let busy = last_rendered > 0 && timeline.consumed_counter() < last_rendered;
        if busy {
            if !busy_logged {
                busy_logged = true;
                eprintln!(
                    "[lodrender] shared texture still in use by Java (consumed < {}), skipping frame {}",
                    last_rendered, params.frame_id
                );
            }
            let encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("lodrender-skip"),
            });
            let command_buffer = encoder.finish();
            if let Err(e) = timeline.arm_signal(&queue, params.frame_id) {
                crate::set_error(&e);
            }
            let _ = queue.submit(Some(command_buffer));
            last_rendered = params.frame_id;
            timeline_value.store(params.frame_id, Ordering::Release);
            // 放回共享目标
            let mut guard = shared.inner.lock().unwrap_or_else(|e| e.into_inner());
            if guard.is_none() {
                *guard = Some(target);
            }
            continue;
        }
        busy_logged = false;

        // 有脏数据时重建瓦片网格（按 x/y/z 三组）。
        {
            let mut st = world.lock().unwrap_or_else(|e| e.into_inner());
            if st.dirty || !mesh_built {
                ranges = build_tile_mesh(&st, &mut scratch);
                st.dirty = false;
                mesh_built = true;
                if !scratch.is_empty() {
                    let bytes = unsafe {
                        std::slice::from_raw_parts(
                            scratch.as_ptr() as *const u8,
                            scratch.len() * std::mem::size_of::<TileVertex>(),
                        )
                    };
                    queue.write_buffer(&vertex_buffer, 0, bytes);
                }
            }
        }

        // 相机 MVP
        let globals = Globals {
            mvp: view_projection(&params),
        };
        let gbytes = unsafe {
            std::slice::from_raw_parts(
                &globals as *const Globals as *const u8,
                std::mem::size_of::<Globals>(),
            )
        };
        queue.write_buffer(&globals_buffer, 0, gbytes);

        let view = target.texture.create_view(&wgpu::TextureViewDescriptor::default());
        let mut encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor {
            label: Some("lodrender-frame"),
        });
        {
            let mut pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("lodrender-tiles"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    depth_slice: None,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color {
                            r: 0.53,
                            g: 0.81,
                            b: 0.92,
                            a: 1.0,
                        }),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: Some(wgpu::RenderPassDepthStencilAttachment {
                    view: &target.depth_view,
                    depth_ops: Some(wgpu::Operations {
                        load: wgpu::LoadOp::Clear(1.0),
                        store: wgpu::StoreOp::Store,
                    }),
                    stencil_ops: None,
                }),
                timestamp_writes: None,
                occlusion_query_set: None,
                multiview_mask: None,
            });
            pass.set_pipeline(&pipeline);
            pass.set_bind_group(0, &bind_group, &[]);
            pass.set_vertex_buffer(0, vertex_buffer.slice(..));
            // 按 X / Y / Z 三组分别 draw
            for r in &ranges {
                if r[1] > 0 {
                    pass.draw(r[0]..r[0] + r[1], 0..1);
                }
            }
        }
        let command_buffer = encoder.finish();

        if let Err(e) = timeline.arm_signal(&queue, params.frame_id) {
            crate::set_error(&e);
        }
        let _ = queue.submit(Some(command_buffer));
        last_rendered = params.frame_id;
        timeline_value.store(params.frame_id, Ordering::Release);

        // 放回共享目标（下一个 tick 再用）
        {
            let mut guard = shared.inner.lock().unwrap_or_else(|e| e.into_inner());
            if guard.is_none() {
                *guard = Some(target);
            }
        }
    }
}

fn upload_loop(
    world: Arc<Mutex<WorldState>>,
    ring: Arc<UploadRing>,
    queue: wgpu::Queue,
    atlas: wgpu::Texture,
    shutdown: Arc<AtomicBool>,
) {
    loop {
        let segments = ring.take_segments();
        if shutdown.load(Ordering::Acquire) {
            break;
        }
        for (offset, len) in segments {
            let data = ring.read(offset, len);
            match parse_record(data) {
                Some(Record::Section { index, payload }) => {
                    let mut st = world.lock().unwrap_or_else(|e| e.into_inner());
                    st.apply_section(index, payload);
                }
                Some(Record::Palette(payload)) => {
                    let mut st = world.lock().unwrap_or_else(|e| e.into_inner());
                    st.apply_palette(payload);
                }
                Some(Record::Atlas(payload)) => {
                    queue.write_texture(
                        wgpu::TexelCopyTextureInfo {
                            texture: &atlas,
                            mip_level: 0,
                            origin: wgpu::Origin3d::ZERO,
                            aspect: wgpu::TextureAspect::All,
                        },
                        payload,
                        wgpu::TexelCopyBufferLayout {
                            offset: 0,
                            bytes_per_row: Some(ATLAS_SIZE * 4),
                            rows_per_image: Some(ATLAS_SIZE),
                        },
                        wgpu::Extent3d {
                            width: ATLAS_SIZE,
                            height: ATLAS_SIZE,
                            depth_or_array_layers: 1,
                        },
                    );
                }
                None => {}
            }
            ring.advance_consumed(len);
        }
    }
}

/// 瓦片着色器：MVP 变换 + 图集采样（alpha cutout 丢弃）。
const SHADER: &str = r#"
struct Globals { mvp: mat4x4<f32> };
@group(0) @binding(0) var<uniform> globals: Globals;
@group(0) @binding(1) var atlas_tex: texture_2d<f32>;
@group(0) @binding(2) var atlas_sampler: sampler;

struct Vin {
    @location(0) pos: vec3<f32>,
    @location(1) uv: vec2<f32>,
    @location(2) color: vec3<f32>,
};

struct Vout {
    @builtin(position) clip: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) color: vec3<f32>,
};

@vertex
fn vs_main(in: Vin) -> Vout {
    var out: Vout;
    out.clip = globals.mvp * vec4<f32>(in.pos, 1.0);
    out.uv = in.uv;
    out.color = in.color;
    return out;
}

@fragment
fn fs_main(in: Vout) -> @location(0) vec4<f32> {
    let c = textureSample(atlas_tex, atlas_sampler, in.uv);
    if (c.a < 0.1) {
        discard;
    }
    return vec4<f32>(c.rgb * in.color, 1.0);
}
"#;
