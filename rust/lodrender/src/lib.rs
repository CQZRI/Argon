//! liblodrender —— 重写后的 C ABI（cdylib，同进程加载进 JVM）。
//!
//! 设计目标：把每帧 4~8 次同步 downcall + 全量数据搬运，压成
//!   「写共享内存 ring + 1 次 flush 通知 + 1 次异步 submit」。
//!
//! 关键事实：本库加载进 JVM，与 Java 同进程同地址空间，因此
//!   staging ring 用 `Vec`/`Box<[u8]>` 分配后把裸指针交给 Java 直写，
//!   上传路径零拷贝。

use std::ffi::c_void;
use std::os::raw::c_char;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

mod renderer;
mod sync;
mod upload;

/// 跨线程共享的管线状态（Java 侧持有一个不透明 `*mut Pipeline`）。
pub struct Pipeline {
    /// 共享上传环：Java 直写（通过 lr_init 返回的指针），上传线程消费。
    ring: Arc<upload::UploadRing>,
    /// 渲染线程入口（wgpu 渲染 + 提交）。
    renderer: Arc<renderer::Renderer>,
    /// timeline semaphore 当前值（渲染完成的帧号）。
    timeline: Arc<AtomicU64>,
}

static LAST_ERROR: Mutex<String> = Mutex::new(String::new());
static EMPTY_CSTR: &[u8] = b"\0";
static BACKEND_INFO: &[u8] = b"lodrender 0.2 (wgpu 31.0.1 vulkan, dmabuf bridge)\0";

pub(crate) fn set_error(msg: &str) {
    *LAST_ERROR.lock().unwrap_or_else(|e| e.into_inner()) = msg.to_string();
}

fn take_error() -> String {
    let mut guard = LAST_ERROR.lock().unwrap_or_else(|e| e.into_inner());
    std::mem::take(&mut *guard)
}

fn clear_error() {
    LAST_ERROR
        .lock()
        .unwrap_or_else(|e| e.into_inner())
        .clear();
}

/// 初始化：分配 ring、创建渲染线程、导出 timeline semaphore fd。
///
/// `cfg` 为共享配置结构（Java 侧分配并回填），返回 Pipeline 指针；
/// 失败时返回 null，可通过 `lr_last_error` 取错误。
#[no_mangle]
pub unsafe extern "C" fn lr_init(cfg: *mut InitCfg) -> *mut Pipeline {
    if cfg.is_null() {
        set_error("lr_init: cfg is null");
        return std::ptr::null_mut();
    }
    let cfg = &mut *cfg;
    clear_error();

    // 1) 分配上传环（Box 稳定堆内存，指针交给 Java 零拷贝直写）
    let ring = match upload::UploadRing::new(cfg.ring_bytes.max(1 << 20)) {
        Ok(r) => Arc::new(r),
        Err(_) => {
            set_error("lr_init: invalid ring_bytes");
            return std::ptr::null_mut();
        }
    };

    let timeline = Arc::new(AtomicU64::new(0));

    // 2) 创建渲染器（wgpu device + 渲染线程）
    let renderer = match renderer::Renderer::new(ring.clone(), timeline.clone()) {
        Ok(r) => Arc::new(r),
        Err(e) => {
            set_error(&e);
            return std::ptr::null_mut();
        }
    };

    // 3) 导出 timeline semaphore fd，交给 Java 侧 import
    let sem_fd = match sync::export_timeline_semaphore(&renderer) {
        Ok(fd) => fd,
        Err(e) => {
            set_error(&e);
            return std::ptr::null_mut();
        }
    };

    // 3b) 导出「消费完成」timeline 的 fd：Java 在 blit 提交里 signal，Rust 写纹理前轮询它。
    let consumed_fd = match sync::export_consumed_semaphore(&renderer) {
        Ok(fd) => fd,
        Err(e) => {
            set_error(&e);
            return std::ptr::null_mut();
        }
    };

    // 回填 Java 侧所需句柄
    cfg.ring_ptr = ring.data_ptr() as u64;
    cfg.semaphore_fd = sem_fd;
    cfg.consumed_semaphore_fd = consumed_fd;

    Box::into_raw(Box::new(Pipeline {
        ring,
        renderer,
        timeline,
    }))
}

/// 把一块 DMA-BUF 图像导入为渲染目标（wgpu-hal `texture_from_dmabuf_fd`）。
///
/// fd 由 VkLibrary 创建外部内存 VkImage 后 `vkGetMemoryFdKHR` 导出；
/// 成功后 fd 所有权归 Vulkan。失败返回 -1，错误见 `lr_last_error`。
#[no_mangle]
pub unsafe extern "C" fn lr_shared_image(
    p: *mut Pipeline,
    fd: i32,
    drm_modifier: u64,
    stride: u64,
    offset: u64,
    w: u32,
    h: u32,
) -> i32 {
    let Some(p) = p.as_ref() else {
        set_error("lr_shared_image: pipeline is null");
        return -1;
    };
    match p
        .renderer
        .set_shared_image(fd, drm_modifier, stride, offset, w, h)
    {
        Ok(()) => {
            clear_error();
            0
        }
        Err(e) => {
            set_error(&e);
            -1
        }
    }
}

/// 通知上传线程消费 `[offset, offset+len)` 的脏 section 数据（非阻塞）。
/// 返回已被消费到的游标（供 Java 复用 ring 空间）。
#[no_mangle]
pub unsafe extern "C" fn lr_flush(p: *mut Pipeline, offset: u64, len: u64) -> u64 {
    let p = match p.as_ref() {
        Some(p) => p,
        None => return 0,
    };
    p.ring.publish(offset as usize, len as usize);
    p.ring.consumed_cursor()
}

/// 异步提交一帧：把帧参数与「等待的 timeline 值」交给渲染线程，立即返回。
///
/// Rust 渲染线程完成渲染后 signal timeline（值 = frame_id 单调递增），
/// Java 主 pass 合成前 wait 该值 —— 全程 GPU-GPU，CPU 零等待。
#[no_mangle]
pub unsafe extern "C" fn lr_submit(
    p: *mut Pipeline,
    w: u32,
    h: u32,
    x: f32,
    y: f32,
    z: f32,
    yaw: f32,
    pitch: f32,
    frame_id: u64,
) {
    let p = match p.as_ref() {
        Some(p) => p,
        None => return,
    };
    // 渲染线程只保存最新一帧参数（丢帧而非排队，保证低延迟）
    p.renderer.submit(renderer::FrameParams {
        w,
        h,
        x,
        y,
        z,
        yaw,
        pitch,
        frame_id,
    });
}

/// 返回当前已 signal 的 timeline 值（Java 用于判断落后程度 / 动态降 LOD）。
#[no_mangle]
pub unsafe extern "C" fn lr_timeline_value(p: *mut Pipeline) -> u64 {
    p.as_ref()
        .map(|p| p.timeline.load(Ordering::Acquire))
        .unwrap_or(0)
}

/// 窗口尺寸变化（共享纹理/swapchain 重建由渲染线程内部处理）。
#[no_mangle]
pub unsafe extern "C" fn lr_resize(p: *mut Pipeline, w: u32, h: u32) {
    if let Some(p) = p.as_ref() {
        p.renderer.resize(w, h);
    }
}

/// 释放管线（等待线程 join、释放 ring、销毁 semaphore 与 device）。
#[no_mangle]
pub unsafe extern "C" fn lr_free(p: *mut Pipeline) {
    if !p.is_null() {
        drop(Box::from_raw(p));
    }
}

#[no_mangle]
pub extern "C" fn lr_backend_info() -> *const c_char {
    BACKEND_INFO.as_ptr() as *const c_char
}

#[no_mangle]
pub extern "C" fn lr_last_error() -> *const c_char {
    let msg = take_error();
    if msg.is_empty() {
        return EMPTY_CSTR.as_ptr() as *const c_char;
    }
    // 每次错误泄漏一个 CString（错误很少，JVM 会立刻读走字符串）。
    std::ffi::CString::new(msg)
        .map(|c| c.into_raw() as *const c_char)
        .unwrap_or(EMPTY_CSTR.as_ptr() as *const c_char)
}

/// 配置结构（Java 侧分配，lr_init 回填）。
///
/// C 布局（x86_64/aarch64）：
///   offset 0:  ring_bytes (u64)
///   offset 8:  ring_ptr (u64)           回填：共享 ring 裸指针
///   offset 16: semaphore_fd (i32)       回填：导出的 timeline semaphore fd
///   offset 20: offscreen (bool, 1 字节)
///   offset 24: max_sections (u32)
///   offset 28: consumed_semaphore_fd (i32) 回填：Java 消费完成 timeline 的 fd
///   size 32（8 字节对齐）
#[repr(C)]
pub struct InitCfg {
    pub ring_bytes: u64,
    pub ring_ptr: u64,
    pub semaphore_fd: i32,
    pub offscreen: bool,
    pub max_sections: u32,
    /// 回填：Java 在 blit 提交里 signal 的「消费完成」timeline semaphore fd。
    pub consumed_semaphore_fd: i32,
}

// 防止 Java 侧布局对不上：这些是 C 结构体在目标上的真实偏移。
const _: () = {
    assert!(std::mem::offset_of!(InitCfg, ring_bytes) == 0);
    assert!(std::mem::offset_of!(InitCfg, ring_ptr) == 8);
    assert!(std::mem::offset_of!(InitCfg, semaphore_fd) == 16);
    assert!(std::mem::offset_of!(InitCfg, offscreen) == 20);
    assert!(std::mem::offset_of!(InitCfg, max_sections) == 24);
    assert!(std::mem::offset_of!(InitCfg, consumed_semaphore_fd) == 28);
    assert!(std::mem::size_of::<InitCfg>() == 32);
};

// 让 c_void 的导入不报 unused（FFI 指针语义上保留在 ABI 里）。
const _: fn() = || {
    let _p: *mut c_void = std::ptr::null_mut();
};
