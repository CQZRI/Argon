//! libvr —— Argon 的独立 Vulkan 渲染器。
//!
//! 单设备：自建 instance / device / surface / swapchain，渲染 32³ 体素世界的瓦片网格。
//! Java 侧把体素 section / 调色板 / 图集写进共享 ring，再调用 `vr_ring_record`。

mod tile;
mod vk;

use std::ffi::c_char;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::sync::Mutex;

/// 初始化描述：VkLibrary（Java）拥有 instance/device/queue/surface，libvr 接管它们渲染。
#[repr(C)]
pub struct VrInitDesc {
    pub struct_size: u32,
    pub version: u32,
    pub width: i32,
    pub height: i32,
    pub instance: u64,
    pub physical_device: u64,
    pub device: u64,
    pub queue: u64,
    pub surface: u64,
    pub queue_family: u32,
    pub reserved: u32,
    /// 输出：共享上传 ring 的地址。
    pub ring_ptr: u64,
    /// 输出：共享上传 ring 的字节数。
    pub ring_bytes: u64,
    /// Java 侧 LWJGL 解析出的 vkGetInstanceProcAddr 地址（0 表示让 Rust 自己 dlopen）。
    pub gipa: u64,
}

static STATE: Mutex<Option<vk::VkState>> = Mutex::new(None);
static LAST_ERROR: Mutex<String> = Mutex::new(String::new());
static mut LAST_ERROR_C: [u8; 512] = [0; 512];

fn set_error(message: impl Into<String>) -> i32 {
    let message = message.into();
    eprintln!("[vr] {message}");
    *LAST_ERROR.lock().unwrap_or_else(|e| e.into_inner()) = message;
    -1
}

#[no_mangle]
pub unsafe extern "C" fn vr_init(desc: *mut VrInitDesc) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        if desc.is_null() {
            return set_error("vr_init: desc is null");
        }
        let desc = &mut *desc;
        if (desc.struct_size as usize) < std::mem::size_of::<VrInitDesc>() {
            return set_error("vr_init: struct_size too small");
        }
        if desc.instance == 0 || desc.device == 0 || desc.queue == 0 || desc.surface == 0 {
            return set_error("vr_init: missing VkLibrary handles (instance/device/queue/surface)");
        }
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if guard.is_some() {
            return 0;
        }
        let width = desc.width.max(1) as u32;
        let height = desc.height.max(1) as u32;
        match vk::VkState::new(
            desc.instance,
            desc.physical_device,
            desc.device,
            desc.queue,
            desc.surface,
            desc.queue_family,
            width,
            height,
            desc.gipa,
        ) {
            Ok(state) => {
                desc.ring_ptr = state.ring_ptr();
                desc.ring_bytes = state.ring_bytes();
                *guard = Some(state);
                0
            }
            Err(e) => set_error(e),
        }
    }))
    .unwrap_or_else(|_| set_error("vr_init: panic"))
}

#[no_mangle]
pub unsafe extern "C" fn vr_frame() -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let start = std::time::Instant::now();
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        let result = match guard.as_mut() {
            Some(state) => match state.frame() {
                Ok(()) => 0,
                Err(e) => set_error(e),
            },
            None => set_error("vr_frame: not initialised"),
        };
        vk::STATS[6].store(start.elapsed().as_nanos() as u64, std::sync::atomic::Ordering::Relaxed);
        result
    }))
    .unwrap_or_else(|_| set_error("vr_frame: panic"))
}

/// 读运行期计数器（i：0 sections / 1 section_gpus / 2 mesh_verts / 3 opaque_ranges /
/// 4 translucent_ranges / 5 gui_draws / 6 last_vr_frame_cpu_ns / 7 dirty_sections /
/// 8 visible_sections / 9 nonempty_sections / 10 lods / 11 lod_gpus / 12 dirty_lods /
/// 13 lod_vertices / 14 surfaces / 15 surface_dirty）。
#[no_mangle]
pub unsafe extern "C" fn vr_stat(which: i32) -> u64 {
    if which < 0 || which as usize >= vk::STATS.len() {
        return 0;
    }
    vk::STATS[which as usize].load(std::sync::atomic::Ordering::Relaxed)
}

#[no_mangle]
pub unsafe extern "C" fn vr_resize(width: i32, height: i32) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.request_resize(width.max(1) as u32, height.max(1) as u32);
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_resize: panic"))
}

/// 解析并应用 Java 写入 ring 的一条记录（16 字节头 + payload）。
#[no_mangle]
pub unsafe extern "C" fn vr_ring_record(offset: u32, len: u32) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        match guard.as_mut() {
            Some(state) => match state.apply_record(offset, len) {
                Ok(()) => 0,
                Err(e) => set_error(e),
            },
            None => set_error("vr_ring_record: not initialised"),
        }
    }))
    .unwrap_or_else(|_| set_error("vr_ring_record: panic"))
}

/// 提交本帧相机参数（坐标相对快照 origin；yaw=toRadians(yRot)、pitch=-toRadians(xRot)）。
#[no_mangle]
pub unsafe extern "C" fn vr_submit(
    w: i32,
    h: i32,
    x: f32,
    y: f32,
    z: f32,
    yaw: f32,
    pitch: f32,
    frame_id: u64,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.set_params(tile::FrameParams {
                w: w.max(1) as u32,
                h: h.max(1) as u32,
                x,
                y,
                z,
                yaw,
                pitch,
                frame_id,
            });
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_submit: panic"))
}

/// GUI 贴图登记：传入 VkLibrary 的 VkImageView 句柄，返回描述符槽位。
#[no_mangle]
pub unsafe extern "C" fn vr_gui_texture(view: u64) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        match guard.as_mut() {
            Some(state) => state.gui_texture(view),
            None => -1,
        }
    }))
    .unwrap_or_else(|_| set_error("vr_gui_texture: panic"))
}

/// GUI 逻辑尺寸（GUI 像素）。
#[no_mangle]
pub unsafe extern "C" fn vr_gui_size(w: f32, h: f32) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.set_gui_size(w, h);
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_gui_size: panic"))
}

/// 天空天顶颜色（地平线用雾色）。
#[no_mangle]
pub unsafe extern "C" fn vr_sky(r: f32, g: f32, b: f32) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.set_sky(r, g, b);
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_sky: panic"))
}

/// 选中方块框线（坐标相对快照 origin；enabled=0 表示没有选中）。
#[no_mangle]
pub unsafe extern "C" fn vr_outline(x: i32, y: i32, z: i32, enabled: i32) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.set_outline(x, y, z, enabled != 0);
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_outline: panic"))
}

/// 每帧环境参数：雾色 + 雾起止距离（同时作为清屏色）。
#[no_mangle]
pub unsafe extern "C" fn vr_env(
    r: f32,
    g: f32,
    b: f32,
    fog_start: f32,
    fog_end: f32,
) -> i32 {
    catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        if let Some(state) = guard.as_mut() {
            state.set_env(r, g, b, fog_start, fog_end);
        }
        0
    }))
    .unwrap_or_else(|_| set_error("vr_env: panic"))
}

#[no_mangle]
pub unsafe extern "C" fn vr_shutdown() {
    let _ = catch_unwind(AssertUnwindSafe(|| {
        let mut guard = STATE.lock().unwrap_or_else(|e| e.into_inner());
        *guard = None;
        eprintln!("[vr] shutdown");
    }));
}

#[no_mangle]
pub unsafe extern "C" fn vr_last_error() -> *const c_char {
    let message = LAST_ERROR.lock().unwrap_or_else(|e| e.into_inner());
    let bytes = message.as_bytes();
    let n = bytes.len().min(511);
    let buf = std::ptr::addr_of_mut!(LAST_ERROR_C) as *mut u8;
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), buf, n);
    *buf.add(n) = 0;
    buf as *const c_char
}
