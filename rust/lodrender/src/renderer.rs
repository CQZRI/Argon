//! wgpu renderer: headless Vulkan device on its own thread, frames rendered into the
//! DMA-BUF image shared with VkLibrary (import cache), picked up from Java via lr_submit.

use std::os::fd::FromRawFd;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};

use crate::sync::Timeline;
use crate::upload::UploadRing;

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

struct SharedImage {
    inner: Mutex<Option<wgpu::Texture>>,
}

pub struct Renderer {
    device: wgpu::Device,
    ring: Arc<UploadRing>,
    queue: wgpu::Queue,
    timeline: Arc<Timeline>,
    shared: Arc<SharedImage>,
    /// Latest frame parameters only: stale frames are dropped instead of queued.
    latest: Arc<(Mutex<Option<FrameParams>>, Condvar)>,
    shutdown: Arc<AtomicBool>,
    timeline_value: Arc<AtomicU64>,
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
                    )
                })
                .map_err(|e| format!("spawn render thread: {e}"))?
        };

        let upload_thread = {
            let ring = ring.clone();
            let shutdown = shutdown.clone();
            thread::Builder::new()
                .name("lodrender-upload".into())
                .spawn(move || upload_loop(ring, shutdown))
                .map_err(|e| format!("spawn upload thread: {e}"))?
        };

        Ok(Self {
            device,
            ring,
            queue,
            timeline,
            shared,
            latest,
            shutdown,
            timeline_value,
            render_thread: Mutex::new(Some(render_thread)),
            upload_thread: Mutex::new(Some(upload_thread)),
        })
    }

    pub fn timeline(&self) -> &Timeline {
        &self.timeline
    }

    pub fn queue(&self) -> &wgpu::Queue {
        &self.queue
    }

    /// 渲染线程只保存最新一帧参数（丢帧而非排队，保证低延迟）。
    pub fn submit(&self, params: FrameParams) {
        let (lock, cv) = &*self.latest;
        *lock.lock().unwrap_or_else(|e| e.into_inner()) = Some(params);
        cv.notify_one();
    }

    /// 窗口尺寸变化：共享纹理由 Java 侧重建后再次 lr_shared_image。
    pub fn resize(&self, w: u32, h: u32) {
        let _ = (w, h);
    }

    /// Import a DMA-BUF image from VkLibrary as the frame's render target.
    ///
    /// The fd is taken over by Vulkan on success. `drm_modifier`, `stride` and `offset` must
    /// match the buffer layout VkLibrary created the image with.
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

        // SAFETY: the caller passed a DMA-BUF fd matching `hal_desc`.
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

        let mut guard = self.shared.inner.lock().unwrap_or_else(|e| e.into_inner());
        *guard = Some(texture);
        Ok(())
    }

    pub fn timeline_value(&self) -> u64 {
        self.timeline_value.load(Ordering::Acquire)
    }
}

impl Drop for Renderer {
    fn drop(&mut self) {
        self.shutdown.store(true, Ordering::Release);
        let (_, cv) = &*self.latest;
        cv.notify_all();
        // 上传线程阻塞在 ring 的 condvar 上，先 close 把它叫醒再去 join。
        self.ring.close();

        if let Some(handle) = self.render_thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = handle.join();
        }
        if let Some(handle) = self.upload_thread.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = handle.join();
        }
    }
}

fn render_loop(
    device: wgpu::Device,
    queue: wgpu::Queue,
    timeline: Arc<Timeline>,
    shared: Arc<SharedImage>,
    latest: Arc<(Mutex<Option<FrameParams>>, Condvar)>,
    shutdown: Arc<AtomicBool>,
    timeline_value: Arc<AtomicU64>,
) {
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

        let texture = shared
            .inner
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .clone();
        if let Some(texture) = texture {
            let view = texture.create_view(&wgpu::TextureViewDescriptor::default());
            let mut encoder = device.create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("lodrender-frame"),
            });
            {
                // TODO(渲染接入点): 用 Horizon 的 world 渲染在这里替换清屏占位。
                let _pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                    label: Some("lodrender-frame"),
                    color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                        view: &view,
                        depth_slice: None,
                        resolve_target: None,
                        ops: wgpu::Operations {
                            load: wgpu::LoadOp::Clear(wgpu::Color {
                                r: 0.45,
                                g: 0.65,
                                b: 1.0,
                                a: 1.0,
                            }),
                            store: wgpu::StoreOp::Store,
                        },
                    })],
                    depth_stencil_attachment: None,
                    timestamp_writes: None,
                    occlusion_query_set: None,
                    multiview_mask: None,
                });
            }
            let command_buffer = encoder.finish();

            // Signal the timeline semaphore as part of this submission (Java waits on its
            // imported copy before sampling the shared image).
            if let Err(e) = timeline.arm_signal(&queue, params.frame_id) {
                crate::set_error(&e);
            }
            let _ = queue.submit(Some(command_buffer));
        }
        // TODO(渲染接入点): params 的 w/h/camera 喂给 Horizon Renderer::render(&Frame)。
        let _ = (
            params.w,
            params.h,
            params.x,
            params.y,
            params.z,
            params.yaw,
            params.pitch,
        );
        timeline_value.store(params.frame_id, Ordering::Release);
    }
}

fn upload_loop(ring: Arc<UploadRing>, shutdown: Arc<AtomicBool>) {
    loop {
        let segments = ring.take_segments();
        if shutdown.load(Ordering::Acquire) {
            break;
        }
        for (offset, len) in segments {
            // TODO(上传接入点): 解析 ring 里的脏区数据，写进 GPU voxel buffer。
            let _ = ring.read(offset, len);
            ring.advance_consumed(len);
        }
    }
}
