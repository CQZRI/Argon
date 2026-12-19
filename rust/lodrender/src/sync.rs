//! Timeline semaphores shared with VkLibrary's Vulkan device.
//!
//! Rust renders into a DMA-BUF image shared with the Java VkLibrary device. Two exportable
//! timeline semaphores (both `VkExportSemaphoreCreateInfo(OPAQUE_FD)`, imported by Java by fd):
//! - `semaphore`: signaled by the renderer after each frame's submission; Java waits on it
//!   (GPU-side) before its main pass samples the shared image.
//! - `consumed`: signaled by Java after its blit submission finished reading the shared image.
//!   The renderer polls its counter before writing the texture again, so a slow Java frame can
//!   never have its texture overwritten while the GPU is still sampling it.

use ash::vk;

pub struct Timeline {
    device: wgpu::Device,
    semaphore: vk::Semaphore,
    consumed: vk::Semaphore,
}

impl Timeline {
    pub fn new(device: &wgpu::Device) -> Result<Self, String> {
        let hal = unsafe { device.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu device is not Vulkan".to_string())?;
        let raw = hal.raw_device();

        let semaphore = unsafe { create_exportable_timeline(raw) }?;
        let consumed = match unsafe { create_exportable_timeline(raw) } {
            Ok(s) => s,
            Err(e) => {
                unsafe { raw.destroy_semaphore(semaphore, None) };
                return Err(e);
            }
        };
        Ok(Self {
            device: device.clone(),
            semaphore,
            consumed,
        })
    }

    /// Export the render-done semaphore as a file descriptor (`VK_KHR_external_semaphore_fd`).
    pub fn export_fd(&self) -> Result<i32, String> {
        self.export_semaphore_fd(self.semaphore)
    }

    /// Export the consumed-back semaphore as a file descriptor (Java imports it, signals it
    /// after its blit submission finished reading the shared image).
    pub fn export_consumed_fd(&self) -> Result<i32, String> {
        self.export_semaphore_fd(self.consumed)
    }

    fn export_semaphore_fd(&self, sem: vk::Semaphore) -> Result<i32, String> {
        let hal = unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu device is not Vulkan".to_string())?;
        let shared = hal.shared_instance();
        let ext = ash::khr::external_semaphore_fd::Device::new(
            shared.raw_instance(),
            hal.raw_device(),
        );
        let info = vk::SemaphoreGetFdInfoKHR::default()
            .semaphore(sem)
            .handle_type(vk::ExternalSemaphoreHandleTypeFlags::OPAQUE_FD);
        unsafe { ext.get_semaphore_fd(&info) }
            .map_err(|e| format!("vkGetSemaphoreFdKHR failed: {e}"))
    }

    /// Signal `value` on the next wgpu queue submission of `queue`.
    ///
    /// Must be called right before `queue.submit(..)`: the hook applies to the next hal
    /// submission on that queue (housekeeping submissions of wgpu-core in between would
    /// consume it; none is queued between this call and the submit that follows).
    pub fn arm_signal(&self, queue: &wgpu::Queue, value: u64) -> Result<(), String> {
        let hal = unsafe { queue.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu queue is not Vulkan".to_string())?;
        hal.add_signal_semaphore(self.semaphore, Some(value));
        Ok(())
    }

    /// Current counter value of the Java-signaled "consumed" timeline (CPU poll, non-blocking).
    pub fn consumed_counter(&self) -> u64 {
        let Some(hal) = (unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() }) else {
            return 0;
        };
        let shared = hal.shared_instance();
        let ext = ash::khr::timeline_semaphore::Device::new(
            shared.raw_instance(),
            hal.raw_device(),
        );
        unsafe { ext.get_semaphore_counter_value(self.consumed) }.unwrap_or(0)
    }
}

impl Drop for Timeline {
    fn drop(&mut self) {
        if let Some(hal) = unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() } {
            unsafe {
                hal.raw_device().destroy_semaphore(self.semaphore, None);
                hal.raw_device().destroy_semaphore(self.consumed, None);
            }
        }
    }
}

unsafe fn create_exportable_timeline(raw: &ash::Device) -> Result<vk::Semaphore, String> {
    let mut export = vk::ExportSemaphoreCreateInfo::default()
        .handle_types(vk::ExternalSemaphoreHandleTypeFlags::OPAQUE_FD);
    let mut timeline = vk::SemaphoreTypeCreateInfo::default()
        .semaphore_type(vk::SemaphoreType::TIMELINE)
        .initial_value(0);
    let info = vk::SemaphoreCreateInfo::default()
        .push_next(&mut timeline)
        .push_next(&mut export);
    raw.create_semaphore(&info, None)
        .map_err(|e| format!("vkCreateSemaphore(timeline) failed: {e}"))
}

/// Exports the renderer's timeline semaphore fd for Java (VkLibrary imports it).
pub fn export_timeline_semaphore(renderer: &crate::renderer::Renderer) -> Result<i32, String> {
    renderer.timeline().export_fd()
}

/// Exports the "consumed" timeline semaphore fd for Java (it signals it after the blit).
pub fn export_consumed_semaphore(renderer: &crate::renderer::Renderer) -> Result<i32, String> {
    renderer.timeline().export_consumed_fd()
}
