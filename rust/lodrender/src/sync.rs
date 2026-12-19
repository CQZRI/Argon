//! Timeline semaphore shared with VkLibrary's Vulkan device.
//!
//! Rust renders into a DMA-BUF image shared with the Java VkLibrary device. Synchronisation is
//! GPU-GPU: the renderer signals this timeline semaphore after the frame's submission and Java
//! waits on the same semaphore (imported by fd) before its main pass samples the image.
//! The semaphore lives on wgpu's Vulkan device but is created with
//! `VkExportSemaphoreCreateInfo(OPAQUE_FD)`; `export_fd` hands the fd to Java.

use ash::vk;

pub struct Timeline {
    device: wgpu::Device,
    semaphore: vk::Semaphore,
}

impl Timeline {
    pub fn new(device: &wgpu::Device) -> Result<Self, String> {
        let hal = unsafe { device.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu device is not Vulkan".to_string())?;
        let raw = hal.raw_device();

        let mut export = vk::ExportSemaphoreCreateInfo::default()
            .handle_types(vk::ExternalSemaphoreHandleTypeFlags::OPAQUE_FD);
        let mut timeline = vk::SemaphoreTypeCreateInfo::default()
            .semaphore_type(vk::SemaphoreType::TIMELINE)
            .initial_value(0);
        let info = vk::SemaphoreCreateInfo::default()
            .push_next(&mut timeline)
            .push_next(&mut export);

        let semaphore = unsafe { raw.create_semaphore(&info, None) }
            .map_err(|e| format!("vkCreateSemaphore(timeline) failed: {e}"))?;
        Ok(Self {
            device: device.clone(),
            semaphore,
        })
    }

    pub fn handle(&self) -> vk::Semaphore {
        self.semaphore
    }

    /// Export the semaphore as a file descriptor (`VK_KHR_external_semaphore_fd`).
    pub fn export_fd(&self) -> Result<i32, String> {
        let hal = unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() }
            .ok_or_else(|| "lodrender: wgpu device is not Vulkan".to_string())?;
        let shared = hal.shared_instance();
        let ext = ash::khr::external_semaphore_fd::Device::new(
            shared.raw_instance(),
            hal.raw_device(),
        );
        let info = vk::SemaphoreGetFdInfoKHR::default()
            .semaphore(self.semaphore)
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
}

impl Drop for Timeline {
    fn drop(&mut self) {
        if let Some(hal) = unsafe { self.device.as_hal::<wgpu::hal::api::Vulkan>() } {
            unsafe { hal.raw_device().destroy_semaphore(self.semaphore, None) };
        }
    }
}

/// Exports the renderer's timeline semaphore fd for Java (VkLibrary imports it).
pub fn export_timeline_semaphore(renderer: &crate::renderer::Renderer) -> Result<i32, String> {
    renderer.timeline().export_fd()
}
