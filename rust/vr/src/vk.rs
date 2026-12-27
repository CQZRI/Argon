//! 单设备 Vulkan 渲染器：自有 instance / device / surface / swapchain，
//! 渲染 32³ 体素世界的瓦片网格（X/Y/Z 三轴 = 3 次 draw）。

use ash::vk::Handle;
use ash::{vk, Device, Entry, Instance};
use std::collections::{HashMap, HashSet};
use std::sync::atomic::{AtomicU64, Ordering};

use crate::tile::{
    self, FrameParams, LineVertex, TileVertex, WorldState, ATLAS_BYTES, ATLAS_SIZE, GLOBALS_BYTES,
    GUI_VERTEX_BYTES, LINE_VERTEX_BYTES, MAX_BOXES, MAX_COLORED_BOXES, MAX_GUI_VERTS,
    VERTEX_BYTES,
};

const MAX_LINE_VERTS: usize = (MAX_BOXES + MAX_COLORED_BOXES + 1) * 24;

const FRAMES_IN_FLIGHT: usize = 2;
const RING_BYTES: usize = 8 << 20;

pub struct VkState {
    entry: Entry,
    instance: Instance,
    surface_loader: ash::khr::surface::Instance,
    surface: vk::SurfaceKHR,
    physical_device: vk::PhysicalDevice,
    device: Device,
    queue: vk::Queue,
    queue_family: u32,
    swapchain_loader: ash::khr::swapchain::Device,
    swapchain: vk::SwapchainKHR,
    format: vk::Format,
    extent: vk::Extent2D,
    render_pass: vk::RenderPass,
    image_views: Vec<vk::ImageView>,
    framebuffers: Vec<vk::Framebuffer>,
    depth_images: Vec<vk::Image>,
    depth_memories: Vec<vk::DeviceMemory>,
    depth_views: Vec<vk::ImageView>,
    command_pool: vk::CommandPool,
    command_buffers: Vec<vk::CommandBuffer>,
    image_available: Vec<vk::Semaphore>,
    render_finished: Vec<vk::Semaphore>,
    in_flight: Vec<vk::Fence>,
    frame: usize,
    requested_width: u32,
    requested_height: u32,
    needs_recreate: bool,

    // 瓦片渲染管线
    pipeline_layout: vk::PipelineLayout,
    pipeline: vk::Pipeline,
    pipeline_blend: vk::Pipeline,
    pipeline_line: vk::Pipeline,
    pipeline_sky: vk::Pipeline,
    pipeline_cross: vk::Pipeline,
    pipeline_particle: vk::Pipeline,
    gui_pipeline: vk::Pipeline,
    gui_ubo: vk::Buffer,
    gui_ubo_memory: vk::DeviceMemory,
    gui_ubo_mapped: *mut u8,
    gui_size_written: [f32; 2],
    gui_sampler: vk::Sampler,
    gui_desc_pool: vk::DescriptorPool,
    gui_sets: Vec<vk::DescriptorSet>,
    gui_views: Vec<u64>,
    gui_white_image: vk::Image,
    gui_white_memory: vk::DeviceMemory,
    gui_white_view: vk::ImageView,
    gui_vbuf: vk::Buffer,
    gui_vbuf_memory: vk::DeviceMemory,
    gui_vbuf_mapped: *mut u8,
    gui_vertices: Vec<tile::GuiVertex>,
    gui_draws: Vec<tile::GuiDraw>,
    gui_w: f32,
    gui_h: f32,
    descriptor_set_layout: vk::DescriptorSetLayout,
    descriptor_pool: vk::DescriptorPool,
    descriptor_sets: Vec<vk::DescriptorSet>,
    ubo_buffers: Vec<vk::Buffer>,
    ubo_memories: Vec<vk::DeviceMemory>,
    ubo_mapped: Vec<*mut u8>,
    line_buffers: Vec<vk::Buffer>,
    line_memories: Vec<vk::DeviceMemory>,
    line_mapped: Vec<*mut u8>,
    line_mesh: Vec<LineVertex>,
    ui_mesh: Vec<LineVertex>,
    particle_mesh: Vec<LineVertex>,
    entity_boxes: Vec<[f32; 6]>,
    colored_boxes: Vec<[f32; 9]>,
    outline: Option<[i32; 3]>,
    sky_color: Option<[f32; 3]>,
    atlas_image: vk::Image,
    atlas_memory: vk::DeviceMemory,
    atlas_view: vk::ImageView,
    atlas_sampler: vk::Sampler,
    atlas_staging: vk::Buffer,
    atlas_staging_memory: vk::DeviceMemory,
    atlas_staging_mapped: *mut u8,
    atlas_pending: bool,
    atlas_layout: vk::ImageLayout,
    atlas_cpu: Vec<u8>,

    // 世界数据与网格
    world: WorldState,
    mesh: Vec<TileVertex>,
    sections: HashMap<[i32; 3], tile::SectionData>,
    section_gpus: HashMap<[i32; 3], SectionGpu>,
    lods: HashMap<[i64; 3], tile::LodData>,
    lod_gpus: HashMap<[i64; 3], SectionGpu>,
    surfaces: HashMap<[i32; 2], tile::SurfaceChunk>,
    surface_dirty: HashSet<[i32; 2]>,
    surface_mode: bool,
    surface_min_y: i32,
    last_lod_chunk: Option<(i32, i32)>,
    dirty_sections: HashSet<[i32; 3]>,
    dirty_lods: HashSet<[i64; 3]>,
    mesh_dirty: bool,
    params: Option<FrameParams>,
    ring: Vec<u8>,
    fog_color: [f32; 3],
    fog_start: f32,
    fog_end: f32,
}

// 映射指针只通过 STATE 的 Mutex 单线程访问；句柄本身是 Vulkan 对象。
unsafe impl Send for VkState {}
unsafe impl Sync for VkState {}

/// 运行期计数器（给 Java 侧 `vr_stat(i)` 读）。
/// 0 sections / 1 section_gpus / 2 mesh_verts / 3 opaque_ranges / 4 translucent_ranges
/// 5 gui_draws / 6 last_vr_frame_cpu_ns / 7 dirty_sections / 8 visible_sections / 9 nonempty_sections
/// 10 lods / 11 lod_gpus / 12 dirty_lods / 13 lod_vertices / 14 surfaces / 15 surface_dirty
pub static STATS: [AtomicU64; 16] = [const { AtomicU64::new(0) }; 16];

struct SwapchainBundle {
    swapchain: vk::SwapchainKHR,
    format: vk::Format,
    extent: vk::Extent2D,
    images: Vec<vk::Image>,
}

/// 单个 16³ section 的持久 GPU 顶点缓冲。
struct SectionGpu {
    buffer: vk::Buffer,
    memory: vk::DeviceMemory,
    mapped: *mut u8,
    capacity: usize,
    vertex_count: usize,
    stride: u32,
    ranges: [[u32; 2]; 6],
}

impl SectionGpu {
    unsafe fn destroy(&self, device: &Device) {
        if self.buffer != vk::Buffer::null() {
            device.destroy_buffer(self.buffer, None);
        }
        if self.memory != vk::DeviceMemory::null() {
            device.free_memory(self.memory, None);
        }
    }
}

impl VkState {
    /// 接管 VkLibrary 已创建的 Vulkan 对象（单设备）：不新建 instance/device/surface。
    pub unsafe fn new(
        instance_raw: u64,
        physical_device_raw: u64,
        device_raw: u64,
        queue_raw: u64,
        surface_raw: u64,
        queue_family: u32,
        width: u32,
        height: u32,
        gipa: u64,
    ) -> Result<Self, String> {
        // 优先用 Java（LWJGL VulkanFunctionProvider）给的 vkGetInstanceProcAddr，保证和 VkLibrary 同一函数链；
        // 拿不到才自己 dlopen loader。
        let static_fn = if gipa != 0 {
            let f: ash::vk::PFN_vkGetInstanceProcAddr = std::mem::transmute(gipa);
            ash::StaticFn {
                get_instance_proc_addr: f,
            }
        } else {
            load_entry()?.static_fn().clone()
        };
        let entry = Entry::from_static_fn(static_fn.clone());
        let instance = Instance::load(&static_fn, vk::Instance::from_raw(instance_raw));
        let physical_device = vk::PhysicalDevice::from_raw(physical_device_raw);
        let device = Device::load(instance.fp_v1_0(), vk::Device::from_raw(device_raw));
        eprintln!("[vr] init: instance/device loaded");
        let queue = vk::Queue::from_raw(queue_raw);
        let surface = vk::SurfaceKHR::from_raw(surface_raw);
        let surface_loader = ash::khr::surface::Instance::new(&entry, &instance);
        let swapchain_loader = ash::khr::swapchain::Device::new(&instance, &device);
        if !surface_loader
            .get_physical_device_surface_support(physical_device, queue_family, surface)
            .unwrap_or(false)
        {
            return Err("VkLibrary queue family cannot present to its surface".to_string());
        }
        let props = instance.get_physical_device_properties(physical_device);
        let device_name = props
            .device_name_as_c_str()
            .unwrap_or(c"?")
            .to_string_lossy()
            .into_owned();

        let mut state = VkState {
            entry,
            instance,
            surface_loader,
            surface,
            physical_device,
            device,
            queue,
            queue_family,
            swapchain_loader,
            swapchain: vk::SwapchainKHR::null(),
            format: vk::Format::UNDEFINED,
            extent: vk::Extent2D { width: 0, height: 0 },
            render_pass: vk::RenderPass::null(),
            image_views: Vec::new(),
            framebuffers: Vec::new(),
            depth_images: Vec::new(),
            depth_memories: Vec::new(),
            depth_views: Vec::new(),
            command_pool: vk::CommandPool::null(),
            command_buffers: Vec::new(),
            image_available: Vec::new(),
            render_finished: Vec::new(),
            in_flight: Vec::new(),
            frame: 0,
            requested_width: width,
            requested_height: height,
            needs_recreate: false,
            pipeline_layout: vk::PipelineLayout::null(),
            pipeline: vk::Pipeline::null(),
            pipeline_blend: vk::Pipeline::null(),
            pipeline_line: vk::Pipeline::null(),
            pipeline_sky: vk::Pipeline::null(),
            pipeline_cross: vk::Pipeline::null(),
            pipeline_particle: vk::Pipeline::null(),
            gui_pipeline: vk::Pipeline::null(),
            gui_ubo: vk::Buffer::null(),
            gui_ubo_memory: vk::DeviceMemory::null(),
            gui_ubo_mapped: std::ptr::null_mut(),
            gui_size_written: [0.0, 0.0],
            gui_sampler: vk::Sampler::null(),
            gui_desc_pool: vk::DescriptorPool::null(),
            gui_sets: Vec::new(),
            gui_views: Vec::new(),
            gui_white_image: vk::Image::null(),
            gui_white_memory: vk::DeviceMemory::null(),
            gui_white_view: vk::ImageView::null(),
            gui_vbuf: vk::Buffer::null(),
            gui_vbuf_memory: vk::DeviceMemory::null(),
            gui_vbuf_mapped: std::ptr::null_mut(),
            gui_vertices: Vec::new(),
            gui_draws: Vec::new(),
            gui_w: 1.0,
            gui_h: 1.0,
            descriptor_set_layout: vk::DescriptorSetLayout::null(),
            descriptor_pool: vk::DescriptorPool::null(),
            descriptor_sets: Vec::new(),
            ubo_buffers: Vec::new(),
            ubo_memories: Vec::new(),
            ubo_mapped: Vec::new(),
            line_buffers: Vec::new(),
            line_memories: Vec::new(),
            line_mapped: Vec::new(),
            line_mesh: Vec::new(),
            ui_mesh: Vec::new(),
            particle_mesh: Vec::new(),
            entity_boxes: Vec::new(),
            colored_boxes: Vec::new(),
            outline: None,
            sky_color: None,
            atlas_image: vk::Image::null(),
            atlas_memory: vk::DeviceMemory::null(),
            atlas_view: vk::ImageView::null(),
            atlas_sampler: vk::Sampler::null(),
            atlas_staging: vk::Buffer::null(),
            atlas_staging_memory: vk::DeviceMemory::null(),
            atlas_staging_mapped: std::ptr::null_mut(),
            atlas_pending: false,
            atlas_layout: vk::ImageLayout::UNDEFINED,
            atlas_cpu: Vec::new(),
            world: WorldState::new(),
            mesh: Vec::new(),
            sections: HashMap::new(),
            section_gpus: HashMap::new(),
            lods: HashMap::new(),
            lod_gpus: HashMap::new(),
            surfaces: HashMap::new(),
            surface_dirty: HashSet::new(),
            surface_mode: false,
            surface_min_y: -64,
            last_lod_chunk: None,
            dirty_sections: HashSet::new(),
            dirty_lods: HashSet::new(),
            mesh_dirty: false,
            params: None,
            ring: vec![0u8; RING_BYTES],
            fog_color: [0.06, 0.16, 0.30],
            fog_start: 1.0e9,
            fog_end: 1.0e9 + 1.0,
        };

        let t_init = std::time::Instant::now();
        let bundle = state.create_swapchain(vk::SwapchainKHR::null())?;
        eprintln!("[vr] init: swapchain created ({}ms)", t_init.elapsed().as_millis());
        state.apply_swapchain(bundle)?;
        state.create_render_pass()?;
        state.create_sync_and_commands()?;
        eprintln!("[vr] init: render pass + sync ({}ms)", t_init.elapsed().as_millis());
        state.create_tile_pipeline()?;
        eprintln!("[vr] init: tile pipeline ({}ms)", t_init.elapsed().as_millis());
        state.create_tile_resources()?;
        eprintln!("[vr] init: tile resources ({}ms)", t_init.elapsed().as_millis());
        state.create_gui_resources()?;
        eprintln!("[vr] init: gui resources ({}ms)", t_init.elapsed().as_millis());
        state.create_framebuffers()?;
        eprintln!("[vr] init: framebuffers ({}ms)", t_init.elapsed().as_millis());
        eprintln!(
            "[vr] device: {device_name} (family {queue_family}), {}x{}, {:?}",
            state.extent.width, state.extent.height, state.format
        );
        Ok(state)
    }

    pub fn ring_ptr(&self) -> u64 {
        self.ring.as_ptr() as u64
    }

    pub fn ring_bytes(&self) -> u64 {
        self.ring.len() as u64
    }

    pub fn request_resize(&mut self, width: u32, height: u32) {
        self.requested_width = width;
        self.requested_height = height;
        self.needs_recreate = true;
    }

    pub fn set_params(&mut self, params: FrameParams) {
        self.params = Some(params);
    }

    /// 把某个 section 标脏；`include_self=false` 时只标它的 6 个邻居（用于 section 被删除）。
    fn mark_section_dirty(&mut self, key: [i32; 3], include_self: bool) {
        if include_self {
            self.dirty_sections.insert(key);
        }
        for (dx, dy, dz) in [
            (1, 0, 0), (-1, 0, 0), (0, 1, 0), (0, -1, 0), (0, 0, 1), (0, 0, -1),
        ] {
            let n = [key[0] + dx, key[1] + dy, key[2] + dz];
            if self.sections.contains_key(&n) {
                self.dirty_sections.insert(n);
            }
        }
    }

    pub fn set_gui_size(&mut self, w: f32, h: f32) {
        if w > 0.0 && h > 0.0 {
            self.gui_w = w;
            self.gui_h = h;
        }
    }

    /// 登记一个 GUI 贴图（Java 侧的 VkImageView 句柄），返回描述符槽位；同一句柄只登记一次。
    pub unsafe fn gui_texture(&mut self, view: u64) -> i32 {
        if view == 0 {
            return 0;
        }
        if let Some(index) = self.gui_views.iter().position(|&v| v == view) {
            return index as i32;
        }
        if self.gui_sets.len() >= 64 {
            return 0;
        }
        match self.alloc_gui_set() {
            Ok(set) => {
                self.write_gui_set(set, vk::ImageView::from_raw(view));
                self.gui_sets.push(set);
                self.gui_views.push(view);
                (self.gui_sets.len() - 1) as i32
            }
            Err(e) => {
                eprintln!("[vr] gui_texture: {e}");
                0
            }
        }
    }

    pub fn set_sky(&mut self, r: f32, g: f32, b: f32) {
        self.sky_color = Some([r, g, b]);
    }

    pub fn set_outline(&mut self, x: i32, y: i32, z: i32, enabled: bool) {
        self.outline = if enabled { Some([x, y, z]) } else { None };
    }

    fn sync_surface_lods(&mut self, cam_x: f32, cam_z: f32) {
        if !self.surface_mode {
            return;
        }
        if self.surfaces.is_empty() {
            if !self.lods.is_empty() {
                let keys: Vec<[i64; 3]> = self.lods.keys().copied().collect();
                self.lods.clear();
                self.dirty_lods.extend(keys);
                self.last_lod_chunk = None;
            }
            self.surface_dirty.clear();
            return;
        }
        let chunk = [
            (cam_x.floor() as i32) >> 4,
            (cam_z.floor() as i32) >> 4,
        ];
        let view_changed = self.last_lod_chunk != Some((chunk[0], chunk[1]));
        if !view_changed && self.surface_dirty.is_empty() {
            return;
        }

        let mut affected: HashSet<[i64; 3]> = HashSet::new();
        for dirty in self.surface_dirty.drain() {
            for &key in self.lods.keys() {
                if tile::lod_node_intersects_chunk(key, dirty[0], dirty[1]) {
                    affected.insert(key);
                }
            }
        }
        for key in &affected {
            self.lods.remove(key);
            self.dirty_lods.insert(*key);
        }

        let selected = tile::select_lod_keys(cam_x as f64, cam_z as f64);
        let selected_set: HashSet<[i64; 3]> = selected.iter().copied().collect();
        for &key in &selected {
            if self.lods.contains_key(&key) {
                continue;
            }
            if let Some(lod) = tile::sample_lod_from_surface(
                key[0] as i32,
                key[1],
                key[2],
                &self.surfaces,
                self.surface_min_y,
            ) {
                self.lods.insert(key, lod);
                self.dirty_lods.insert(key);
            }
        }

        let stale: Vec<[i64; 3]> = self
            .lods
            .keys()
            .copied()
            .filter(|key| !selected_set.contains(key))
            .collect();
        for key in stale {
            self.lods.remove(&key);
            self.dirty_lods.insert(key);
        }
        self.last_lod_chunk = Some((chunk[0], chunk[1]));
    }

    pub fn set_env(&mut self, r: f32, g: f32, b: f32, fog_start: f32, fog_end: f32) {
        self.fog_color = [r, g, b];
        self.fog_start = fog_start;
        self.fog_end = fog_end;
    }

    /// 解析 Java 写入 ring 的一条记录并更新世界状态。
    pub fn apply_record(&mut self, offset: u32, len: u32) -> Result<(), String> {
        let start = offset as usize;
        let end = start
            .checked_add(len as usize)
            .ok_or_else(|| "vr_ring_record: overflow".to_string())?;
        if end > self.ring.len() {
            return Err(format!("vr_ring_record: out of range ({start}+{len})"));
        }
        match tile::parse_record(&self.ring[start..end]) {
            Some(tile::Record::Section { index, payload }) => {
                self.world.apply_section(index, payload);
                self.mesh_dirty = true;
                Ok(())
            }
            Some(tile::Record::Palette(payload)) => {
                self.world.apply_palette(payload);
                self.mesh_dirty = true;
                // 调色板变了：所有 section 的网格都要重算（贴图编号可能变）
                let keys: Vec<[i32; 3]> = self.sections.keys().copied().collect();
                self.dirty_sections.extend(keys);
                Ok(())
            }
            Some(tile::Record::SectionAbs { sx, sy, sz, payload }) => {
                let key = [sx, sy, sz];
                self.sections.insert(key, tile::SectionData::from_payload(payload));
                self.mark_section_dirty(key, true);
                Ok(())
            }
            Some(tile::Record::SectionRemove { sx, sy, sz }) => {
                let key = [sx, sy, sz];
                self.sections.remove(&key);
                self.dirty_sections.insert(key);
                // 邻居的边界剔除也会受影响
                self.mark_section_dirty(key, false);
                Ok(())
            }
            Some(tile::Record::Lod { level, origin_x, origin_z, samples, heights, colors }) => {
                let key = [level as i64, origin_x, origin_z];
                self.lods.insert(
                    key,
                    tile::LodData::from_bytes(level, origin_x, origin_z, samples, heights, colors),
                );
                self.dirty_lods.insert(key);
                Ok(())
            }
            Some(tile::Record::LodRemove { level, origin_x, origin_z }) => {
                let key = [level as i64, origin_x, origin_z];
                self.lods.remove(&key);
                self.dirty_lods.insert(key);
                Ok(())
            }
            Some(tile::Record::Surface { chunk_x, chunk_z, min_y, heights, colors }) => {
                if !self.surface_mode {
                    self.surface_mode = true;
                    let legacy: Vec<[i64; 3]> = self.lods.keys().copied().collect();
                    self.lods.clear();
                    self.dirty_lods.extend(legacy);
                }
                self.surface_min_y = min_y;
                let key = [chunk_x, chunk_z];
                self.surfaces.insert(
                    key,
                    tile::SurfaceChunk::from_bytes(chunk_x, chunk_z, min_y, heights, colors),
                );
                self.surface_dirty.insert(key);
                Ok(())
            }
            Some(tile::Record::SurfaceRemove { chunk_x, chunk_z }) => {
                self.surfaces.remove(&[chunk_x, chunk_z]);
                self.surface_dirty.insert([chunk_x, chunk_z]);
                Ok(())
            }
            Some(tile::Record::Atlas(payload)) => {
                self.atlas_cpu.clear();
                self.atlas_cpu.extend_from_slice(payload);
                self.atlas_pending = true;
                Ok(())
            }
            Some(tile::Record::Entities(payload)) => {
                self.entity_boxes = tile::parse_entity_boxes(payload);
                Ok(())
            }
            Some(tile::Record::ColoredBoxes(payload)) => {
                self.colored_boxes = tile::parse_colored_boxes(payload);
                Ok(())
            }
            Some(tile::Record::Gui(payload)) => {
                let (vertices, draws) = tile::parse_gui(payload);
                self.gui_vertices = vertices;
                self.gui_draws = draws;
                Ok(())
            }
            None => Err(format!("vr_ring_record: bad record ({len} bytes)")),
        }
    }

    // -----------------------------------------------------------------------
    // 交换链
    // -----------------------------------------------------------------------

    unsafe fn create_swapchain(
        &self,
        old_swapchain: vk::SwapchainKHR,
    ) -> Result<SwapchainBundle, String> {
        let caps = self
            .surface_loader
            .get_physical_device_surface_capabilities(self.physical_device, self.surface)
            .map_err(|e| format!("vkGetPhysicalDeviceSurfaceCapabilitiesKHR: {e}"))?;
        let formats = self
            .surface_loader
            .get_physical_device_surface_formats(self.physical_device, self.surface)
            .map_err(|e| format!("vkGetPhysicalDeviceSurfaceFormatsKHR: {e}"))?;
        if formats.is_empty() {
            return Err("surface reports no formats".to_string());
        }
        let format = formats
            .iter()
            .copied()
            .find(|f| {
                f.format == vk::Format::B8G8R8A8_UNORM || f.format == vk::Format::R8G8B8A8_UNORM
            })
            .unwrap_or(formats[0]);
        let extent = if caps.current_extent.width != u32::MAX {
            caps.current_extent
        } else {
            vk::Extent2D {
                width: self
                    .requested_width
                    .clamp(caps.min_image_extent.width, caps.max_image_extent.width),
                height: self
                    .requested_height
                    .clamp(caps.min_image_extent.height, caps.max_image_extent.height),
            }
        };
        let mut image_count = caps.min_image_count.max(2);
        if caps.max_image_count > 0 {
            image_count = image_count.min(caps.max_image_count);
        }
        let supported_alpha = caps.supported_composite_alpha;
        let composite = if supported_alpha.contains(vk::CompositeAlphaFlagsKHR::OPAQUE) {
            vk::CompositeAlphaFlagsKHR::OPAQUE
        } else if supported_alpha.contains(vk::CompositeAlphaFlagsKHR::PRE_MULTIPLIED) {
            vk::CompositeAlphaFlagsKHR::PRE_MULTIPLIED
        } else if supported_alpha.contains(vk::CompositeAlphaFlagsKHR::POST_MULTIPLIED) {
            vk::CompositeAlphaFlagsKHR::POST_MULTIPLIED
        } else {
            vk::CompositeAlphaFlagsKHR::INHERIT
        };
        let info = vk::SwapchainCreateInfoKHR::default()
            .surface(self.surface)
            .min_image_count(image_count)
            .image_format(format.format)
            .image_color_space(format.color_space)
            .image_extent(extent)
            .image_array_layers(1)
            .image_usage(vk::ImageUsageFlags::COLOR_ATTACHMENT)
            .image_sharing_mode(vk::SharingMode::EXCLUSIVE)
            .pre_transform(caps.current_transform)
            .composite_alpha(composite)
            .present_mode(vk::PresentModeKHR::FIFO)
            .clipped(true)
            .old_swapchain(old_swapchain);
        let swapchain = self
            .swapchain_loader
            .create_swapchain(&info, None)
            .map_err(|e| format!("vkCreateSwapchainKHR: {e}"))?;
        let images = self
            .swapchain_loader
            .get_swapchain_images(swapchain)
            .map_err(|e| format!("vkGetSwapchainImagesKHR: {e}"))?;
        Ok(SwapchainBundle {
            swapchain,
            format: format.format,
            extent,
            images,
        })
    }

    unsafe fn apply_swapchain(&mut self, bundle: SwapchainBundle) -> Result<(), String> {
        self.swapchain = bundle.swapchain;
        self.format = bundle.format;
        self.extent = bundle.extent;
        for &image in &bundle.images {
            let mut view_info = vk::ImageViewCreateInfo::default();
            view_info.image = image;
            view_info.view_type = vk::ImageViewType::TYPE_2D;
            view_info.format = self.format;
            view_info.subresource_range = vk::ImageSubresourceRange {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0,
                level_count: 1,
                base_array_layer: 0,
                layer_count: 1,
            };
            let view = self
                .device
                .create_image_view(&view_info, None)
                .map_err(|e| format!("vkCreateImageView: {e}"))?;
            self.image_views.push(view);
        }
        Ok(())
    }

    unsafe fn create_render_pass(&mut self) -> Result<(), String> {
        let color = vk::AttachmentDescription::default()
            .format(self.format)
            .samples(vk::SampleCountFlags::TYPE_1)
            .load_op(vk::AttachmentLoadOp::CLEAR)
            .store_op(vk::AttachmentStoreOp::STORE)
            .stencil_load_op(vk::AttachmentLoadOp::DONT_CARE)
            .stencil_store_op(vk::AttachmentStoreOp::DONT_CARE)
            .initial_layout(vk::ImageLayout::UNDEFINED)
            .final_layout(vk::ImageLayout::PRESENT_SRC_KHR);
        let depth = vk::AttachmentDescription::default()
            .format(vk::Format::D32_SFLOAT)
            .samples(vk::SampleCountFlags::TYPE_1)
            .load_op(vk::AttachmentLoadOp::CLEAR)
            .store_op(vk::AttachmentStoreOp::DONT_CARE)
            .stencil_load_op(vk::AttachmentLoadOp::DONT_CARE)
            .stencil_store_op(vk::AttachmentStoreOp::DONT_CARE)
            .initial_layout(vk::ImageLayout::UNDEFINED)
            .final_layout(vk::ImageLayout::DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        let color_ref = vk::AttachmentReference::default()
            .attachment(0)
            .layout(vk::ImageLayout::COLOR_ATTACHMENT_OPTIMAL);
        let depth_ref = vk::AttachmentReference::default()
            .attachment(1)
            .layout(vk::ImageLayout::DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
        let subpass = vk::SubpassDescription::default()
            .pipeline_bind_point(vk::PipelineBindPoint::GRAPHICS)
            .color_attachments(std::slice::from_ref(&color_ref))
            .depth_stencil_attachment(&depth_ref);
        let dependency = vk::SubpassDependency::default()
            .src_subpass(vk::SUBPASS_EXTERNAL)
            .dst_subpass(0)
            .src_stage_mask(
                vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT
                    | vk::PipelineStageFlags::EARLY_FRAGMENT_TESTS,
            )
            .src_access_mask(vk::AccessFlags::empty())
            .dst_stage_mask(
                vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT
                    | vk::PipelineStageFlags::EARLY_FRAGMENT_TESTS,
            )
            .dst_access_mask(
                vk::AccessFlags::COLOR_ATTACHMENT_WRITE
                    | vk::AccessFlags::DEPTH_STENCIL_ATTACHMENT_WRITE,
            );
        let attachments = [color, depth];
        let info = vk::RenderPassCreateInfo::default()
            .attachments(&attachments)
            .subpasses(std::slice::from_ref(&subpass))
            .dependencies(std::slice::from_ref(&dependency));
        self.render_pass = self
            .device
            .create_render_pass(&info, None)
            .map_err(|e| format!("vkCreateRenderPass: {e}"))?;
        Ok(())
    }

    unsafe fn create_framebuffers(&mut self) -> Result<(), String> {
        for &view in &self.image_views {
            // 深度图（每张交换链图像一份）
            let image_info = vk::ImageCreateInfo::default()
                .image_type(vk::ImageType::TYPE_2D)
                .format(vk::Format::D32_SFLOAT)
                .extent(vk::Extent3D {
                    width: self.extent.width,
                    height: self.extent.height,
                    depth: 1,
                })
                .mip_levels(1)
                .array_layers(1)
                .samples(vk::SampleCountFlags::TYPE_1)
                .tiling(vk::ImageTiling::OPTIMAL)
                .usage(vk::ImageUsageFlags::DEPTH_STENCIL_ATTACHMENT)
                .sharing_mode(vk::SharingMode::EXCLUSIVE);
            let depth_image = self
                .device
                .create_image(&image_info, None)
                .map_err(|e| format!("vkCreateImage(depth): {e}"))?;
            let req = self.device.get_image_memory_requirements(depth_image);
            let mem_type = self.find_memory_type(req.memory_type_bits, vk::MemoryPropertyFlags::DEVICE_LOCAL)?;
            let alloc = vk::MemoryAllocateInfo::default()
                .allocation_size(req.size)
                .memory_type_index(mem_type);
            let depth_memory = self
                .device
                .allocate_memory(&alloc, None)
                .map_err(|e| format!("vkAllocateMemory(depth): {e}"))?;
            self.device
                .bind_image_memory(depth_image, depth_memory, 0)
                .map_err(|e| format!("vkBindImageMemory(depth): {e}"))?;
            let view_info = vk::ImageViewCreateInfo {
                image: depth_image,
                view_type: vk::ImageViewType::TYPE_2D,
                format: vk::Format::D32_SFLOAT,
                subresource_range: vk::ImageSubresourceRange {
                    aspect_mask: vk::ImageAspectFlags::DEPTH,
                    base_mip_level: 0,
                    level_count: 1,
                    base_array_layer: 0,
                    layer_count: 1,
                },
                ..Default::default()
            };
            let depth_view = self
                .device
                .create_image_view(&view_info, None)
                .map_err(|e| format!("vkCreateImageView(depth): {e}"))?;
            self.depth_images.push(depth_image);
            self.depth_memories.push(depth_memory);
            self.depth_views.push(depth_view);

            let attachments = [view, depth_view];
            let info = vk::FramebufferCreateInfo::default()
                .render_pass(self.render_pass)
                .attachments(&attachments)
                .width(self.extent.width)
                .height(self.extent.height)
                .layers(1);
            let fb = self
                .device
                .create_framebuffer(&info, None)
                .map_err(|e| format!("vkCreateFramebuffer: {e}"))?;
            self.framebuffers.push(fb);
        }
        Ok(())
    }

    unsafe fn destroy_swapchain_resources(&mut self) {
        for fb in self.framebuffers.drain(..) {
            self.device.destroy_framebuffer(fb, None);
        }
        for view in self.depth_views.drain(..) {
            self.device.destroy_image_view(view, None);
        }
        for image in self.depth_images.drain(..) {
            self.device.destroy_image(image, None);
        }
        for memory in self.depth_memories.drain(..) {
            self.device.free_memory(memory, None);
        }
        for view in self.image_views.drain(..) {
            self.device.destroy_image_view(view, None);
        }
    }

    unsafe fn create_sync_and_commands(&mut self) -> Result<(), String> {
        let pool_info = vk::CommandPoolCreateInfo::default()
            .queue_family_index(self.queue_family)
            .flags(vk::CommandPoolCreateFlags::RESET_COMMAND_BUFFER);
        self.command_pool = self
            .device
            .create_command_pool(&pool_info, None)
            .map_err(|e| format!("vkCreateCommandPool: {e}"))?;
        let alloc = vk::CommandBufferAllocateInfo::default()
            .command_pool(self.command_pool)
            .level(vk::CommandBufferLevel::PRIMARY)
            .command_buffer_count(FRAMES_IN_FLIGHT as u32);
        self.command_buffers = self
            .device
            .allocate_command_buffers(&alloc)
            .map_err(|e| format!("vkAllocateCommandBuffers: {e}"))?;
        let sem_info = vk::SemaphoreCreateInfo::default();
        let fence_info = vk::FenceCreateInfo::default().flags(vk::FenceCreateFlags::SIGNALED);
        for _ in 0..FRAMES_IN_FLIGHT {
            self.image_available.push(
                self.device
                    .create_semaphore(&sem_info, None)
                    .map_err(|e| format!("vkCreateSemaphore: {e}"))?,
            );
            self.render_finished.push(
                self.device
                    .create_semaphore(&sem_info, None)
                    .map_err(|e| format!("vkCreateSemaphore: {e}"))?,
            );
            self.in_flight.push(
                self.device
                    .create_fence(&fence_info, None)
                    .map_err(|e| format!("vkCreateFence: {e}"))?,
            );
        }
        Ok(())
    }

    // -----------------------------------------------------------------------
    // 内存 / 缓冲辅助
    // -----------------------------------------------------------------------

    unsafe fn find_memory_type(
        &self,
        type_bits: u32,
        wanted: vk::MemoryPropertyFlags,
    ) -> Result<u32, String> {
        let props = self
            .instance
            .get_physical_device_memory_properties(self.physical_device);
        for i in 0..props.memory_type_count {
            let ty = props.memory_types[i as usize];
            if (type_bits & (1 << i)) != 0 && ty.property_flags.contains(wanted) {
                return Ok(i);
            }
        }
        Err(format!(
            "no Vulkan memory type matching {wanted:?} (bits {type_bits:#x})"
        ))
    }

    unsafe fn create_buffer(
        &self,
        size: vk::DeviceSize,
        usage: vk::BufferUsageFlags,
        flags: vk::MemoryPropertyFlags,
    ) -> Result<(vk::Buffer, vk::DeviceMemory, *mut u8), String> {
        let info = vk::BufferCreateInfo::default()
            .size(size)
            .usage(usage)
            .sharing_mode(vk::SharingMode::EXCLUSIVE);
        let buffer = self
            .device
            .create_buffer(&info, None)
            .map_err(|e| format!("vkCreateBuffer: {e}"))?;
        let req = self.device.get_buffer_memory_requirements(buffer);
        let mem_type = self.find_memory_type(req.memory_type_bits, flags)?;
        let alloc = vk::MemoryAllocateInfo::default()
            .allocation_size(req.size)
            .memory_type_index(mem_type);
        let memory = self
            .device
            .allocate_memory(&alloc, None)
            .map_err(|e| format!("vkAllocateMemory(buffer): {e}"))?;
        self.device
            .bind_buffer_memory(buffer, memory, 0)
            .map_err(|e| format!("vkBindBufferMemory: {e}"))?;
        let mapped = if flags.contains(vk::MemoryPropertyFlags::HOST_VISIBLE) {
            self.device
                .map_memory(memory, 0, req.size, vk::MemoryMapFlags::empty())
                .map_err(|e| format!("vkMapMemory: {e}"))? as *mut u8
        } else {
            std::ptr::null_mut()
        };
        Ok((buffer, memory, mapped))
    }

    // -----------------------------------------------------------------------
    // 瓦片管线
    // -----------------------------------------------------------------------

    unsafe fn create_tile_pipeline(&mut self) -> Result<(), String> {
        let t_p = std::time::Instant::now();
        let (vs_words, fs_words) = tile::compile_shader()?;
        eprintln!("[vr] pipe: tile shader compiled ({}ms)", t_p.elapsed().as_millis());
        let vs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&vs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(vs): {e}"))?;
        let fs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&fs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(fs): {e}"))?;

        let bindings = [
            vk::DescriptorSetLayoutBinding::default()
                .binding(0)
                .descriptor_type(vk::DescriptorType::UNIFORM_BUFFER)
                .descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::VERTEX | vk::ShaderStageFlags::FRAGMENT),
            vk::DescriptorSetLayoutBinding::default()
                .binding(1)
                .descriptor_type(vk::DescriptorType::SAMPLED_IMAGE)
                .descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::FRAGMENT),
            vk::DescriptorSetLayoutBinding::default()
                .binding(2)
                .descriptor_type(vk::DescriptorType::SAMPLER)
                .descriptor_count(1)
                .stage_flags(vk::ShaderStageFlags::FRAGMENT),
        ];
        self.descriptor_set_layout = self
            .device
            .create_descriptor_set_layout(
                &vk::DescriptorSetLayoutCreateInfo::default().bindings(&bindings),
                None,
            )
            .map_err(|e| format!("vkCreateDescriptorSetLayout: {e}"))?;

        let set_layouts = [self.descriptor_set_layout];
        self.pipeline_layout = self
            .device
            .create_pipeline_layout(
                &vk::PipelineLayoutCreateInfo::default().set_layouts(&set_layouts),
                None,
            )
            .map_err(|e| format!("vkCreatePipelineLayout: {e}"))?;

        let stages = [
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::VERTEX)
                .module(vs_module)
                .name(c"vs_main"),
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::FRAGMENT)
                .module(fs_module)
                .name(c"fs_main"),
        ];
        let vertex_binding = vk::VertexInputBindingDescription {
            binding: 0,
            stride: VERTEX_BYTES,
            input_rate: vk::VertexInputRate::VERTEX,
        };
        let vertex_attributes = [
            vk::VertexInputAttributeDescription {
                location: 0,
                binding: 0,
                format: vk::Format::R32G32B32_SFLOAT,
                offset: 0,
            },
            vk::VertexInputAttributeDescription {
                location: 1,
                binding: 0,
                format: vk::Format::R32G32_SFLOAT,
                offset: 12,
            },
            vk::VertexInputAttributeDescription {
                location: 2,
                binding: 0,
                format: vk::Format::R32G32_SFLOAT,
                offset: 20,
            },
            vk::VertexInputAttributeDescription {
                location: 3,
                binding: 0,
                format: vk::Format::R32G32B32_SFLOAT,
                offset: 28,
            },
        ];
        let vertex_input = vk::PipelineVertexInputStateCreateInfo::default()
            .vertex_binding_descriptions(std::slice::from_ref(&vertex_binding))
            .vertex_attribute_descriptions(&vertex_attributes);
        let input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::TRIANGLE_LIST);
        let viewport_state = vk::PipelineViewportStateCreateInfo::default()
            .viewport_count(1)
            .scissor_count(1);
        let rasterizer = vk::PipelineRasterizationStateCreateInfo::default()
            .polygon_mode(vk::PolygonMode::FILL)
            .cull_mode(vk::CullModeFlags::NONE)
            .front_face(vk::FrontFace::COUNTER_CLOCKWISE)
            .line_width(1.0);
        let multisample = vk::PipelineMultisampleStateCreateInfo::default()
            .rasterization_samples(vk::SampleCountFlags::TYPE_1);
        let dynamic_states = [vk::DynamicState::VIEWPORT, vk::DynamicState::SCISSOR];
        let dynamic_state = vk::PipelineDynamicStateCreateInfo::default()
            .dynamic_states(&dynamic_states);
        let make_pipeline = |blend: bool| -> Result<vk::Pipeline, String> {
            let depth_stencil = vk::PipelineDepthStencilStateCreateInfo::default()
                .depth_test_enable(true)
                .depth_write_enable(!blend)
                .depth_compare_op(vk::CompareOp::LESS);
            let blend_attachment = if blend {
                vk::PipelineColorBlendAttachmentState::default()
                    .blend_enable(true)
                    .src_color_blend_factor(vk::BlendFactor::SRC_ALPHA)
                    .dst_color_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
                    .color_blend_op(vk::BlendOp::ADD)
                    .src_alpha_blend_factor(vk::BlendFactor::ONE)
                    .dst_alpha_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
                    .alpha_blend_op(vk::BlendOp::ADD)
                    .color_write_mask(vk::ColorComponentFlags::RGBA)
            } else {
                vk::PipelineColorBlendAttachmentState::default()
                    .blend_enable(false)
                    .color_write_mask(vk::ColorComponentFlags::RGBA)
            };
            let color_blend = vk::PipelineColorBlendStateCreateInfo::default()
                .attachments(std::slice::from_ref(&blend_attachment));
            let pipeline_info = vk::GraphicsPipelineCreateInfo::default()
                .stages(&stages)
                .vertex_input_state(&vertex_input)
                .input_assembly_state(&input_assembly)
                .viewport_state(&viewport_state)
                .rasterization_state(&rasterizer)
                .multisample_state(&multisample)
                .depth_stencil_state(&depth_stencil)
                .color_blend_state(&color_blend)
                .dynamic_state(&dynamic_state)
                .layout(self.pipeline_layout)
                .render_pass(self.render_pass)
                .subpass(0);
            let pipelines = self
                .device
                .create_graphics_pipelines(vk::PipelineCache::null(), &[pipeline_info], None)
                .map_err(|(_, e)| format!("vkCreateGraphicsPipelines: {e}"))?;
            Ok(pipelines[0])
        };
        let opaque_pipeline = make_pipeline(false)?;
        let blend_pipeline = make_pipeline(true)?;
        self.pipeline = opaque_pipeline;
        self.pipeline_blend = blend_pipeline;
        eprintln!("[vr] pipe: tile pipelines ({}ms)", t_p.elapsed().as_millis());
        self.device.destroy_shader_module(vs_module, None);
        self.device.destroy_shader_module(fs_module, None);

        // 线管线：选中方块框 + 实体包围盒
        let (lvs_words, lfs_words) = tile::compile_line_shader()?;
        let lvs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&lvs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(line vs): {e}"))?;
        let lfs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&lfs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(line fs): {e}"))?;
        let line_stages = [
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::VERTEX)
                .module(lvs_module)
                .name(c"vs_main"),
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::FRAGMENT)
                .module(lfs_module)
                .name(c"fs_main"),
        ];
        let line_binding = vk::VertexInputBindingDescription {
            binding: 0,
            stride: LINE_VERTEX_BYTES,
            input_rate: vk::VertexInputRate::VERTEX,
        };
        let line_attributes = [
            vk::VertexInputAttributeDescription {
                location: 0,
                binding: 0,
                format: vk::Format::R32G32B32_SFLOAT,
                offset: 0,
            },
            vk::VertexInputAttributeDescription {
                location: 1,
                binding: 0,
                format: vk::Format::R32G32B32_SFLOAT,
                offset: 12,
            },
        ];
        let line_vertex_input = vk::PipelineVertexInputStateCreateInfo::default()
            .vertex_binding_descriptions(std::slice::from_ref(&line_binding))
            .vertex_attribute_descriptions(&line_attributes);
        let line_input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::LINE_LIST);
        let line_depth_stencil = vk::PipelineDepthStencilStateCreateInfo::default()
            .depth_test_enable(true)
            .depth_write_enable(false)
            .depth_compare_op(vk::CompareOp::LESS_OR_EQUAL);
        let line_blend_attachment = vk::PipelineColorBlendAttachmentState::default()
            .blend_enable(false)
            .color_write_mask(vk::ColorComponentFlags::RGBA);
        let line_color_blend = vk::PipelineColorBlendStateCreateInfo::default()
            .attachments(std::slice::from_ref(&line_blend_attachment));
        let line_pipeline_info = vk::GraphicsPipelineCreateInfo::default()
            .stages(&line_stages)
            .vertex_input_state(&line_vertex_input)
            .input_assembly_state(&line_input_assembly)
            .viewport_state(&viewport_state)
            .rasterization_state(&rasterizer)
            .multisample_state(&multisample)
            .depth_stencil_state(&line_depth_stencil)
            .color_blend_state(&line_color_blend)
            .dynamic_state(&dynamic_state)
            .layout(self.pipeline_layout)
            .render_pass(self.render_pass)
            .subpass(0);
        let line_pipelines = self
            .device
            .create_graphics_pipelines(
                vk::PipelineCache::null(),
                std::slice::from_ref(&line_pipeline_info),
                None,
            )
            .map_err(|(_, e)| format!("vkCreateGraphicsPipelines(line): {e}"))?;
        self.pipeline_line = line_pipelines[0];
        eprintln!("[vr] pipe: line pipeline ({}ms)", t_p.elapsed().as_millis());
        // 粒子 billboard 管线：三角形、深度测试开、深度写关
        let particle_input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::TRIANGLE_LIST);
        let particle_depth_stencil = vk::PipelineDepthStencilStateCreateInfo::default()
            .depth_test_enable(true)
            .depth_write_enable(false)
            .depth_compare_op(vk::CompareOp::LESS);
        let particle_pipeline_info = vk::GraphicsPipelineCreateInfo::default()
            .stages(&line_stages)
            .vertex_input_state(&line_vertex_input)
            .input_assembly_state(&particle_input_assembly)
            .viewport_state(&viewport_state)
            .rasterization_state(&rasterizer)
            .multisample_state(&multisample)
            .depth_stencil_state(&particle_depth_stencil)
            .color_blend_state(&line_color_blend)
            .dynamic_state(&dynamic_state)
            .layout(self.pipeline_layout)
            .render_pass(self.render_pass)
            .subpass(0);
        let particle_pipelines = self
            .device
            .create_graphics_pipelines(
                vk::PipelineCache::null(),
                std::slice::from_ref(&particle_pipeline_info),
                None,
            )
            .map_err(|(_, e)| format!("vkCreateGraphicsPipelines(particle): {e}"))?;
        self.pipeline_particle = particle_pipelines[0];
        eprintln!("[vr] pipe: particle pipeline ({}ms)", t_p.elapsed().as_millis());
        self.device.destroy_shader_module(lvs_module, None);
        self.device.destroy_shader_module(lfs_module, None);

        // UI 管线：天空渐变（三角形） + 准星（线），顶点已是裁剪空间坐标、不测深度
        let (uvs_words, ufs_words) = tile::compile_ui_shader()?;
        let uvs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&uvs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(ui vs): {e}"))?;
        let ufs_module = self
            .device
            .create_shader_module(
                &vk::ShaderModuleCreateInfo::default().code(&ufs_words),
                None,
            )
            .map_err(|e| format!("vkCreateShaderModule(ui fs): {e}"))?;
        let ui_stages = [
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::VERTEX)
                .module(uvs_module)
                .name(c"vs_main"),
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::FRAGMENT)
                .module(ufs_module)
                .name(c"fs_main"),
        ];
        let ui_depth_stencil = vk::PipelineDepthStencilStateCreateInfo::default()
            .depth_test_enable(false)
            .depth_write_enable(false);
        let make_ui = |topology: vk::PrimitiveTopology| -> Result<vk::Pipeline, String> {
            let input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
                .topology(topology);
            let info = vk::GraphicsPipelineCreateInfo::default()
                .stages(&ui_stages)
                .vertex_input_state(&line_vertex_input)
                .input_assembly_state(&input_assembly)
                .viewport_state(&viewport_state)
                .rasterization_state(&rasterizer)
                .multisample_state(&multisample)
                .depth_stencil_state(&ui_depth_stencil)
                .color_blend_state(&line_color_blend)
                .dynamic_state(&dynamic_state)
                .layout(self.pipeline_layout)
                .render_pass(self.render_pass)
                .subpass(0);
            let pipelines = self
                .device
                .create_graphics_pipelines(
                    vk::PipelineCache::null(),
                    std::slice::from_ref(&info),
                    None,
                )
                .map_err(|(_, e)| format!("vkCreateGraphicsPipelines(ui): {e}"))?;
            Ok(pipelines[0])
        };
        let sky_pipeline = make_ui(vk::PrimitiveTopology::TRIANGLE_LIST)?;
        let cross_pipeline = make_ui(vk::PrimitiveTopology::LINE_LIST)?;
        self.pipeline_sky = sky_pipeline;
        self.pipeline_cross = cross_pipeline;
        eprintln!("[vr] pipe: ui pipelines ({}ms)", t_p.elapsed().as_millis());
        self.device.destroy_shader_module(uvs_module, None);
        self.device.destroy_shader_module(ufs_module, None);

        // GUI 管线：GUI 像素坐标 + 贴图 + alpha 混合，不测深度
        let (gvs_words, gfs_words) = tile::compile_gui_shader()?;
        let gvs_module = self
            .device
            .create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&gvs_words), None)
            .map_err(|e| format!("vkCreateShaderModule(gui vs): {e}"))?;
        let gfs_module = self
            .device
            .create_shader_module(&vk::ShaderModuleCreateInfo::default().code(&gfs_words), None)
            .map_err(|e| format!("vkCreateShaderModule(gui fs): {e}"))?;
        let gui_stages = [
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::VERTEX)
                .module(gvs_module)
                .name(c"vs_main"),
            vk::PipelineShaderStageCreateInfo::default()
                .stage(vk::ShaderStageFlags::FRAGMENT)
                .module(gfs_module)
                .name(c"fs_main"),
        ];
        let gui_binding = vk::VertexInputBindingDescription {
            binding: 0,
            stride: GUI_VERTEX_BYTES,
            input_rate: vk::VertexInputRate::VERTEX,
        };
        let gui_attributes = [
            vk::VertexInputAttributeDescription {
                location: 0,
                binding: 0,
                format: vk::Format::R32G32_SFLOAT,
                offset: 0,
            },
            vk::VertexInputAttributeDescription {
                location: 1,
                binding: 0,
                format: vk::Format::R32G32_SFLOAT,
                offset: 8,
            },
            vk::VertexInputAttributeDescription {
                location: 2,
                binding: 0,
                format: vk::Format::R32G32B32A32_SFLOAT,
                offset: 16,
            },
        ];
        let gui_vertex_input = vk::PipelineVertexInputStateCreateInfo::default()
            .vertex_binding_descriptions(std::slice::from_ref(&gui_binding))
            .vertex_attribute_descriptions(&gui_attributes);
        let gui_input_assembly = vk::PipelineInputAssemblyStateCreateInfo::default()
            .topology(vk::PrimitiveTopology::TRIANGLE_LIST);
        let gui_depth = vk::PipelineDepthStencilStateCreateInfo::default()
            .depth_test_enable(false)
            .depth_write_enable(false);
        let gui_blend_attachment = vk::PipelineColorBlendAttachmentState::default()
            .blend_enable(true)
            .src_color_blend_factor(vk::BlendFactor::SRC_ALPHA)
            .dst_color_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
            .color_blend_op(vk::BlendOp::ADD)
            .src_alpha_blend_factor(vk::BlendFactor::ONE)
            .dst_alpha_blend_factor(vk::BlendFactor::ONE_MINUS_SRC_ALPHA)
            .alpha_blend_op(vk::BlendOp::ADD)
            .color_write_mask(vk::ColorComponentFlags::RGBA);
        let gui_color_blend = vk::PipelineColorBlendStateCreateInfo::default()
            .attachments(std::slice::from_ref(&gui_blend_attachment));
        let gui_pipeline_info = vk::GraphicsPipelineCreateInfo::default()
            .stages(&gui_stages)
            .vertex_input_state(&gui_vertex_input)
            .input_assembly_state(&gui_input_assembly)
            .viewport_state(&viewport_state)
            .rasterization_state(&rasterizer)
            .multisample_state(&multisample)
            .depth_stencil_state(&gui_depth)
            .color_blend_state(&gui_color_blend)
            .dynamic_state(&dynamic_state)
            .layout(self.pipeline_layout)
            .render_pass(self.render_pass)
            .subpass(0);
        let gui_pipelines = self
            .device
            .create_graphics_pipelines(
                vk::PipelineCache::null(),
                std::slice::from_ref(&gui_pipeline_info),
                None,
            )
            .map_err(|(_, e)| format!("vkCreateGraphicsPipelines(gui): {e}"))?;
        self.gui_pipeline = gui_pipelines[0];
        eprintln!("[vr] pipe: gui pipeline ({}ms)", t_p.elapsed().as_millis());
        self.device.destroy_shader_module(gvs_module, None);
        self.device.destroy_shader_module(gfs_module, None);
        Ok(())
    }

    unsafe fn alloc_gui_set(&self) -> Result<vk::DescriptorSet, String> {
        let layouts = [self.descriptor_set_layout];
        let sets = self
            .device
            .allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.gui_desc_pool)
                    .set_layouts(&layouts),
            )
            .map_err(|e| format!("vkAllocateDescriptorSets(gui): {e}"))?;
        Ok(sets[0])
    }

    unsafe fn write_gui_set(&self, set: vk::DescriptorSet, view: vk::ImageView) {
        let ubo_info = vk::DescriptorBufferInfo::default()
            .buffer(self.gui_ubo)
            .offset(0)
            .range(16);
        let image_info = vk::DescriptorImageInfo {
            sampler: vk::Sampler::null(),
            image_view: view,
            image_layout: vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
        };
        let sampler_info = vk::DescriptorImageInfo {
            sampler: self.gui_sampler,
            image_view: vk::ImageView::null(),
            image_layout: vk::ImageLayout::UNDEFINED,
        };
        let writes = [
            vk::WriteDescriptorSet::default()
                .dst_set(set)
                .dst_binding(0)
                .descriptor_type(vk::DescriptorType::UNIFORM_BUFFER)
                .buffer_info(std::slice::from_ref(&ubo_info)),
            vk::WriteDescriptorSet::default()
                .dst_set(set)
                .dst_binding(1)
                .descriptor_type(vk::DescriptorType::SAMPLED_IMAGE)
                .image_info(std::slice::from_ref(&image_info)),
            vk::WriteDescriptorSet::default()
                .dst_set(set)
                .dst_binding(2)
                .descriptor_type(vk::DescriptorType::SAMPLER)
                .image_info(std::slice::from_ref(&sampler_info)),
        ];
        self.device.update_descriptor_sets(&writes, &[]);
    }

    unsafe fn create_gui_resources(&mut self) -> Result<(), String> {
        let host_visible = vk::MemoryPropertyFlags::HOST_VISIBLE
            | vk::MemoryPropertyFlags::HOST_COHERENT;
        let (buffer, memory, mapped) =
            self.create_buffer(16, vk::BufferUsageFlags::UNIFORM_BUFFER, host_visible)?;
        self.gui_ubo = buffer;
        self.gui_ubo_memory = memory;
        self.gui_ubo_mapped = mapped;
        let (buffer, memory, mapped) = self.create_buffer(
            MAX_GUI_VERTS as vk::DeviceSize * GUI_VERTEX_BYTES as vk::DeviceSize,
            vk::BufferUsageFlags::VERTEX_BUFFER,
            host_visible,
        )?;
        self.gui_vbuf = buffer;
        self.gui_vbuf_memory = memory;
        self.gui_vbuf_mapped = mapped;
        self.gui_sampler = self
            .device
            .create_sampler(
                &vk::SamplerCreateInfo::default()
                    .mag_filter(vk::Filter::NEAREST)
                    .min_filter(vk::Filter::NEAREST)
                    .mipmap_mode(vk::SamplerMipmapMode::NEAREST)
                    .address_mode_u(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .address_mode_v(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .address_mode_w(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .min_lod(0.0)
                    .max_lod(0.0),
                None,
            )
            .map_err(|e| format!("vkCreateSampler(gui): {e}"))?;
        let pool_sizes = [
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::UNIFORM_BUFFER,
                descriptor_count: 64,
            },
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::SAMPLED_IMAGE,
                descriptor_count: 64,
            },
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::SAMPLER,
                descriptor_count: 64,
            },
        ];
        self.gui_desc_pool = self
            .device
            .create_descriptor_pool(
                &vk::DescriptorPoolCreateInfo::default()
                    .max_sets(64)
                    .pool_sizes(&pool_sizes),
                None,
            )
            .map_err(|e| format!("vkCreateDescriptorPool(gui): {e}"))?;

        // 1×1 白色占位纹理（没有贴图的元素用）
        let image_info = vk::ImageCreateInfo::default()
            .image_type(vk::ImageType::TYPE_2D)
            .format(vk::Format::R8G8B8A8_UNORM)
            .extent(vk::Extent3D { width: 1, height: 1, depth: 1 })
            .mip_levels(1)
            .array_layers(1)
            .samples(vk::SampleCountFlags::TYPE_1)
            .tiling(vk::ImageTiling::OPTIMAL)
            .usage(vk::ImageUsageFlags::SAMPLED | vk::ImageUsageFlags::TRANSFER_DST)
            .sharing_mode(vk::SharingMode::EXCLUSIVE);
        self.gui_white_image = self
            .device
            .create_image(&image_info, None)
            .map_err(|e| format!("vkCreateImage(gui white): {e}"))?;
        let req = self.device.get_image_memory_requirements(self.gui_white_image);
        let mem_type = self.find_memory_type(req.memory_type_bits, vk::MemoryPropertyFlags::DEVICE_LOCAL)?;
        let alloc = vk::MemoryAllocateInfo::default()
            .allocation_size(req.size)
            .memory_type_index(mem_type);
        self.gui_white_memory = self
            .device
            .allocate_memory(&alloc, None)
            .map_err(|e| format!("vkAllocateMemory(gui white): {e}"))?;
        self.device
            .bind_image_memory(self.gui_white_image, self.gui_white_memory, 0)
            .map_err(|e| format!("vkBindImageMemory(gui white): {e}"))?;
        let full_range = vk::ImageSubresourceRange {
            aspect_mask: vk::ImageAspectFlags::COLOR,
            base_mip_level: 0,
            level_count: 1,
            base_array_layer: 0,
            layer_count: 1,
        };
        let cb = self.command_buffers[0];
        self.device
            .reset_command_buffer(cb, vk::CommandBufferResetFlags::empty())
            .map_err(|e| format!("vkResetCommandBuffer(gui white): {e}"))?;
        self.device
            .begin_command_buffer(
                cb,
                &vk::CommandBufferBeginInfo::default()
                    .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT),
            )
            .map_err(|e| format!("vkBeginCommandBuffer(gui white): {e}"))?;
        let to_dst = vk::ImageMemoryBarrier {
            src_access_mask: vk::AccessFlags::empty(),
            dst_access_mask: vk::AccessFlags::TRANSFER_WRITE,
            old_layout: vk::ImageLayout::UNDEFINED,
            new_layout: vk::ImageLayout::TRANSFER_DST_OPTIMAL,
            src_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            dst_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            image: self.gui_white_image,
            subresource_range: full_range,
            ..Default::default()
        };
        self.device.cmd_pipeline_barrier(
            cb,
            vk::PipelineStageFlags::TOP_OF_PIPE,
            vk::PipelineStageFlags::TRANSFER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            std::slice::from_ref(&to_dst),
        );
        self.device.cmd_clear_color_image(
            cb,
            self.gui_white_image,
            vk::ImageLayout::TRANSFER_DST_OPTIMAL,
            &vk::ClearColorValue { float32: [1.0, 1.0, 1.0, 1.0] },
            std::slice::from_ref(&full_range),
        );
        let to_shader = vk::ImageMemoryBarrier {
            src_access_mask: vk::AccessFlags::TRANSFER_WRITE,
            dst_access_mask: vk::AccessFlags::SHADER_READ,
            old_layout: vk::ImageLayout::TRANSFER_DST_OPTIMAL,
            new_layout: vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
            src_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            dst_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            image: self.gui_white_image,
            subresource_range: full_range,
            ..Default::default()
        };
        self.device.cmd_pipeline_barrier(
            cb,
            vk::PipelineStageFlags::TRANSFER,
            vk::PipelineStageFlags::FRAGMENT_SHADER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            std::slice::from_ref(&to_shader),
        );
        self.device
            .end_command_buffer(cb)
            .map_err(|e| format!("vkEndCommandBuffer(gui white): {e}"))?;
        let fence = self.in_flight[0];
        self.device
            .reset_fences(&[fence])
            .map_err(|e| format!("vkResetFences(gui white): {e}"))?;
        let submit = vk::SubmitInfo::default().command_buffers(std::slice::from_ref(&cb));
        self.device
            .queue_submit(self.queue, std::slice::from_ref(&submit), fence)
            .map_err(|e| format!("vkQueueSubmit(gui white): {e}"))?;
        eprintln!("[vr] init: gui white image cleared, waiting fence…");
        self.device
            .wait_for_fences(&[fence], true, 10_000_000_000)
            .map_err(|e| format!("vkWaitForFences(gui white): {e}"))?;
        eprintln!("[vr] init: gui white fence signaled");
        let view_info = vk::ImageViewCreateInfo {
            image: self.gui_white_image,
            view_type: vk::ImageViewType::TYPE_2D,
            format: vk::Format::R8G8B8A8_UNORM,
            subresource_range: full_range,
            ..Default::default()
        };
        self.gui_white_view = self
            .device
            .create_image_view(&view_info, None)
            .map_err(|e| format!("vkCreateImageView(gui white): {e}"))?;
        let set = self.alloc_gui_set()?;
        self.write_gui_set(set, self.gui_white_view);
        self.gui_sets.push(set);
        self.gui_views.push(0);
        Ok(())
    }

    unsafe fn create_tile_resources(&mut self) -> Result<(), String> {
        let pool_sizes = [
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::UNIFORM_BUFFER,
                descriptor_count: FRAMES_IN_FLIGHT as u32,
            },
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::SAMPLED_IMAGE,
                descriptor_count: FRAMES_IN_FLIGHT as u32,
            },
            vk::DescriptorPoolSize {
                ty: vk::DescriptorType::SAMPLER,
                descriptor_count: FRAMES_IN_FLIGHT as u32,
            },
        ];
        self.descriptor_pool = self
            .device
            .create_descriptor_pool(
                &vk::DescriptorPoolCreateInfo::default()
                    .max_sets(FRAMES_IN_FLIGHT as u32)
                    .pool_sizes(&pool_sizes),
                None,
            )
            .map_err(|e| format!("vkCreateDescriptorPool: {e}"))?;
        let layouts = vec![self.descriptor_set_layout; FRAMES_IN_FLIGHT];
        self.descriptor_sets = self
            .device
            .allocate_descriptor_sets(
                &vk::DescriptorSetAllocateInfo::default()
                    .descriptor_pool(self.descriptor_pool)
                    .set_layouts(&layouts),
            )
            .map_err(|e| format!("vkAllocateDescriptorSets: {e}"))?;

        let host_visible = vk::MemoryPropertyFlags::HOST_VISIBLE
            | vk::MemoryPropertyFlags::HOST_COHERENT;
        for _ in 0..FRAMES_IN_FLIGHT {
            let (buffer, memory, mapped) = self.create_buffer(
                GLOBALS_BYTES as vk::DeviceSize,
                vk::BufferUsageFlags::UNIFORM_BUFFER,
                host_visible,
            )?;
            self.ubo_buffers.push(buffer);
            self.ubo_memories.push(memory);
            self.ubo_mapped.push(mapped);
            let (buffer, memory, mapped) = self.create_buffer(
                (MAX_LINE_VERTS + tile::UI_VERTS) as vk::DeviceSize
                    * LINE_VERTEX_BYTES as vk::DeviceSize,
                vk::BufferUsageFlags::VERTEX_BUFFER,
                host_visible,
            )?;
            self.line_buffers.push(buffer);
            self.line_memories.push(memory);
            self.line_mapped.push(mapped);
        }

        // 图集：1024² RGBA8
        let atlas_info = vk::ImageCreateInfo::default()
            .image_type(vk::ImageType::TYPE_2D)
            .format(vk::Format::R8G8B8A8_UNORM)
            .extent(vk::Extent3D {
                width: ATLAS_SIZE,
                height: ATLAS_SIZE,
                depth: 1,
            })
            .mip_levels(1)
            .array_layers(1)
            .samples(vk::SampleCountFlags::TYPE_1)
            .tiling(vk::ImageTiling::OPTIMAL)
            .usage(vk::ImageUsageFlags::SAMPLED | vk::ImageUsageFlags::TRANSFER_DST)
            .sharing_mode(vk::SharingMode::EXCLUSIVE);
        self.atlas_image = self
            .device
            .create_image(&atlas_info, None)
            .map_err(|e| format!("vkCreateImage(atlas): {e}"))?;
        let req = self.device.get_image_memory_requirements(self.atlas_image);
        let mem_type = self.find_memory_type(req.memory_type_bits, vk::MemoryPropertyFlags::DEVICE_LOCAL)?;
        let alloc = vk::MemoryAllocateInfo::default()
            .allocation_size(req.size)
            .memory_type_index(mem_type);
        self.atlas_memory = self
            .device
            .allocate_memory(&alloc, None)
            .map_err(|e| format!("vkAllocateMemory(atlas): {e}"))?;
        self.device
            .bind_image_memory(self.atlas_image, self.atlas_memory, 0)
            .map_err(|e| format!("vkBindImageMemory(atlas): {e}"))?;
        let view_info = vk::ImageViewCreateInfo {
            image: self.atlas_image,
            view_type: vk::ImageViewType::TYPE_2D,
            format: vk::Format::R8G8B8A8_UNORM,
            subresource_range: vk::ImageSubresourceRange {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0,
                level_count: 1,
                base_array_layer: 0,
                layer_count: 1,
            },
            ..Default::default()
        };
        self.atlas_view = self
            .device
            .create_image_view(&view_info, None)
            .map_err(|e| format!("vkCreateImageView(atlas): {e}"))?;
        self.atlas_sampler = self
            .device
            .create_sampler(
                &vk::SamplerCreateInfo::default()
                    .mag_filter(vk::Filter::NEAREST)
                    .min_filter(vk::Filter::NEAREST)
                    .mipmap_mode(vk::SamplerMipmapMode::NEAREST)
                    .address_mode_u(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .address_mode_v(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .address_mode_w(vk::SamplerAddressMode::CLAMP_TO_EDGE)
                    .min_lod(0.0)
                    .max_lod(0.0),
                None,
            )
            .map_err(|e| format!("vkCreateSampler: {e}"))?;
        let (buffer, memory, mapped) = self.create_buffer(
            ATLAS_BYTES as vk::DeviceSize,
            vk::BufferUsageFlags::TRANSFER_SRC,
            host_visible,
        )?;
        self.atlas_staging = buffer;
        self.atlas_staging_memory = memory;
        self.atlas_staging_mapped = mapped;

        for slot in 0..FRAMES_IN_FLIGHT {
            let ubo_info = vk::DescriptorBufferInfo::default()
                .buffer(self.ubo_buffers[slot])
                .offset(0)
                .range(GLOBALS_BYTES as u64);
            let image_info = vk::DescriptorImageInfo {
                sampler: vk::Sampler::null(),
                image_view: self.atlas_view,
                image_layout: vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
            };
            let sampler_info = vk::DescriptorImageInfo {
                sampler: self.atlas_sampler,
                image_view: vk::ImageView::null(),
                image_layout: vk::ImageLayout::UNDEFINED,
            };
            let writes = [
                vk::WriteDescriptorSet::default()
                    .dst_set(self.descriptor_sets[slot])
                    .dst_binding(0)
                    .descriptor_type(vk::DescriptorType::UNIFORM_BUFFER)
                    .buffer_info(std::slice::from_ref(&ubo_info)),
                vk::WriteDescriptorSet::default()
                    .dst_set(self.descriptor_sets[slot])
                    .dst_binding(1)
                    .descriptor_type(vk::DescriptorType::SAMPLED_IMAGE)
                    .image_info(std::slice::from_ref(&image_info)),
                vk::WriteDescriptorSet::default()
                    .dst_set(self.descriptor_sets[slot])
                    .dst_binding(2)
                    .descriptor_type(vk::DescriptorType::SAMPLER)
                    .image_info(std::slice::from_ref(&sampler_info)),
            ];
            self.device.update_descriptor_sets(&writes, &[]);
        }
        Ok(())
    }

    // -----------------------------------------------------------------------
    // 每帧
    // -----------------------------------------------------------------------

    pub unsafe fn frame(&mut self) -> Result<(), String> {
        if self.needs_recreate {
            self.recreate()?;
        }
        let slot = self.frame;
        let fence = self.in_flight[slot];
        self.device
            .wait_for_fences(&[fence], true, 10_000_000_000)
            .map_err(|e| format!("vkWaitForFences: {e}"))?;

        // 相机矩阵 / 雾参数写入当前帧槽的 UBO
        let fallback = FrameParams {
            w: self.extent.width,
            h: self.extent.height,
            x: 0.0,
            y: 0.0,
            z: 0.0,
            yaw: 0.0,
            pitch: 0.0,
            frame_id: 0,
        };
        let params = self.params.unwrap_or(fallback);
        let (cam_x, cam_y, cam_z) = (params.x, params.y, params.z);
        let mvp = tile::view_projection(&params);
        let (cam_right, cam_up) = tile::camera_axes(&params);
        self.sync_surface_lods(cam_x, cam_z);
        let globals = tile::pack_globals(
            &mvp,
            [params.x, params.y, params.z],
            self.fog_start,
            self.fog_end,
            self.fog_color,
        );
        let dirty_work = !self.dirty_sections.is_empty() || !self.dirty_lods.is_empty();
        if dirty_work || self.mesh_dirty || self.atlas_pending {
            let other = (slot + 1) % FRAMES_IN_FLIGHT;
            let _ = self
                .device
                .wait_for_fences(&[self.in_flight[other]], true, u64::MAX);
        }
        if self.atlas_pending {
            self.upload_atlas()?;
        }
        // 旧的 64³ 路径（Java 已不再发 kind=1，保留兼容）
        if self.mesh_dirty {
            let _ = tile::build_tile_mesh(&self.world, &mut self.mesh);
            self.mesh_dirty = false;
        }
        // 每帧最多重建 8 个脏 section 的持久 GPU buffer
        if !self.dirty_sections.is_empty() {
            let keys: Vec<[i32; 3]> = self.dirty_sections.iter().take(8).copied().collect();
            for key in keys {
                self.dirty_sections.remove(&key);
                self.rebuild_section_gpu(key)?;
            }
        }
        if !self.dirty_lods.is_empty() {
            let keys: Vec<[i64; 3]> = self.dirty_lods.iter().take(4).copied().collect();
            for key in keys {
                self.dirty_lods.remove(&key);
                self.rebuild_lod_gpu(key)?;
            }
        }
        std::ptr::copy_nonoverlapping(
            globals.as_ptr() as *const u8,
            self.ubo_mapped[slot],
            GLOBALS_BYTES,
        );

        let sem = self.image_available[slot];
        let image_index = match self.swapchain_loader.acquire_next_image(
            self.swapchain,
            1_000_000_000,
            sem,
            vk::Fence::null(),
        ) {
            Ok((index, _suboptimal)) => index,
            Err(vk::Result::ERROR_OUT_OF_DATE_KHR) => {
                self.needs_recreate = true;
                return Ok(());
            }
            Err(vk::Result::TIMEOUT) => return Ok(()),
            Err(e) => return Err(format!("vkAcquireNextImageKHR: {e}")),
        };
        self.device
            .reset_fences(&[fence])
            .map_err(|e| format!("vkResetFences: {e}"))?;
        let cb = self.command_buffers[slot];
        self.device
            .reset_command_buffer(cb, vk::CommandBufferResetFlags::empty())
            .map_err(|e| format!("vkResetCommandBuffer: {e}"))?;
        let begin = vk::CommandBufferBeginInfo::default()
            .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT);
        self.device
            .begin_command_buffer(cb, &begin)
            .map_err(|e| format!("vkBeginCommandBuffer: {e}"))?;

        let clear_values = [
            vk::ClearValue {
                color: vk::ClearColorValue {
                    float32: [self.fog_color[0], self.fog_color[1], self.fog_color[2], 1.0],
                },
            },
            vk::ClearValue {
                depth_stencil: vk::ClearDepthStencilValue {
                    depth: 1.0,
                    stencil: 0,
                },
            },
        ];
        let rp_begin = vk::RenderPassBeginInfo::default()
            .render_pass(self.render_pass)
            .framebuffer(self.framebuffers[image_index as usize])
            .render_area(vk::Rect2D {
                offset: vk::Offset2D { x: 0, y: 0 },
                extent: self.extent,
            })
            .clear_values(&clear_values);
        self.device
            .cmd_begin_render_pass(cb, &rp_begin, vk::SubpassContents::INLINE);

        let total_opaque: u32 = self
            .section_gpus
            .values()
            .flat_map(|gpu| gpu.ranges[..3].iter())
            .map(|r| r[1])
            .sum();
        let total_translucent: u32 = self
            .section_gpus
            .values()
            .flat_map(|gpu| gpu.ranges[3..6].iter())
            .map(|r| r[1])
            .sum();
        let total_lod: u32 = self.lod_gpus.values().map(|gpu| gpu.vertex_count as u32).sum();
        let has_terrain = total_opaque + total_translucent > 0;
        tile::build_line_vertices(&self.entity_boxes, self.outline, &mut self.line_mesh);
        let line_vertices = self.line_mesh.len().min(MAX_LINE_VERTS) as u32;
        tile::build_particle_quads(
            &self.colored_boxes,
            cam_right,
            cam_up,
            &mut self.particle_mesh,
        );
        let particle_vertices = self.particle_mesh.len().min(MAX_LINE_VERTS) as u32;
        let zenith = self.sky_color.unwrap_or(self.fog_color);
        tile::build_ui_vertices(
            zenith,
            self.fog_color,
            self.extent.width,
            self.extent.height,
            &mut self.ui_mesh,
        );
        let stride = LINE_VERTEX_BYTES as usize;
        let lbase = self.line_mapped[slot];
        let sky_bytes = tile::UI_SKY_VERTS * stride;
        std::ptr::copy_nonoverlapping(self.ui_mesh.as_ptr() as *const u8, lbase, sky_bytes);
        let line_bytes = line_vertices as usize * stride;
        if line_vertices > 0 {
            std::ptr::copy_nonoverlapping(
                self.line_mesh.as_ptr() as *const u8,
                lbase.add(sky_bytes),
                line_bytes,
            );
        }
        let particle_off = sky_bytes + line_bytes;
        if particle_vertices > 0 {
            std::ptr::copy_nonoverlapping(
                self.particle_mesh.as_ptr() as *const u8,
                lbase.add(particle_off),
                particle_vertices as usize * stride,
            );
        }
        std::ptr::copy_nonoverlapping(
            self.ui_mesh.as_ptr().add(tile::UI_SKY_VERTS) as *const u8,
            lbase.add(particle_off + particle_vertices as usize * stride),
            tile::UI_CROSS_VERTS * stride,
        );

        self.device.cmd_bind_descriptor_sets(
            cb,
            vk::PipelineBindPoint::GRAPHICS,
            self.pipeline_layout,
            0,
            std::slice::from_ref(&self.descriptor_sets[slot]),
            &[],
        );
        // 负高度视口：把 NDC 的 y 轴翻成 Vulkan 的 y 向下（与 wgpu-hal 做法一致）；
        // 世界 MVP / clip-space UI / 天空 / GUI 都按 y 向上的 NDC 写就能正着显示。
        let viewport = vk::Viewport {
            x: 0.0,
            y: self.extent.height as f32,
            width: self.extent.width as f32,
            height: -(self.extent.height as f32),
            min_depth: 0.0,
            max_depth: 1.0,
        };
        self.device
            .cmd_set_viewport(cb, 0, std::slice::from_ref(&viewport));
        let scissor = vk::Rect2D {
            offset: vk::Offset2D { x: 0, y: 0 },
            extent: self.extent,
        };
        self.device
            .cmd_set_scissor(cb, 0, std::slice::from_ref(&scissor));

        // 1) 天空渐变（全屏，不写深度）
        self.device.cmd_bind_pipeline(
            cb,
            vk::PipelineBindPoint::GRAPHICS,
            self.pipeline_sky,
        );
        self.device.cmd_bind_vertex_buffers(
            cb,
            0,
            std::slice::from_ref(&self.line_buffers[slot]),
            &[0],
        );
        self.device
            .cmd_draw(cb, tile::UI_SKY_VERTS as u32, 1, 0, 0);

        // 2) 地形：每个 section 绑定自己的持久顶点缓冲
        if has_terrain {
            let planes = frustum_planes(&mvp);
            let mut visible: Vec<(f32, [i32; 3])> = Vec::new();
            for &key in self.section_gpus.keys() {
                let min = [(key[0] * 16) as f32, (key[1] * 16) as f32, (key[2] * 16) as f32];
                let max = [
                    (key[0] * 16 + 16) as f32,
                    (key[1] * 16 + 16) as f32,
                    (key[2] * 16 + 16) as f32,
                ];
                if !aabb_visible(&planes, min, max) {
                    continue;
                }
                let dx = (min[0] + max[0]) * 0.5 - cam_x;
                let dy = (min[1] + max[1]) * 0.5 - cam_y;
                let dz = (min[2] + max[2]) * 0.5 - cam_z;
                visible.push((dx * dx + dy * dy + dz * dz, key));
            }
            STATS[8].store(visible.len() as u64, Ordering::Relaxed);
            if total_opaque > 0 {
                self.device.cmd_bind_pipeline(
                    cb,
                    vk::PipelineBindPoint::GRAPHICS,
                    self.pipeline,
                );
                // 不透明：近 → 远（early-z）
                visible.sort_by(|a, b| a.0.partial_cmp(&b.0).unwrap_or(std::cmp::Ordering::Equal));
                for &(_, key) in &visible {
                    let Some(gpu) = self.section_gpus.get(&key) else {
                        continue;
                    };
                    if gpu.vertex_count == 0 {
                        continue;
                    }
                    self.device.cmd_bind_vertex_buffers(
                        cb,
                        0,
                        std::slice::from_ref(&gpu.buffer),
                        &[0],
                    );
                    for axis in 0..3 {
                        let range = gpu.ranges[axis];
                        if range[1] > 0 {
                            self.device.cmd_draw(cb, range[1], 1, range[0], 0);
                        }
                    }
                }
            }
            if total_translucent > 0 {
                self.device.cmd_bind_pipeline(
                    cb,
                    vk::PipelineBindPoint::GRAPHICS,
                    self.pipeline_blend,
                );
                // 半透明：远 → 近
                visible.sort_by(|a, b| b.0.partial_cmp(&a.0).unwrap_or(std::cmp::Ordering::Equal));
                for &(_, key) in &visible {
                    let Some(gpu) = self.section_gpus.get(&key) else {
                        continue;
                    };
                    if gpu.vertex_count == 0 {
                        continue;
                    }
                    self.device.cmd_bind_vertex_buffers(
                        cb,
                        0,
                        std::slice::from_ref(&gpu.buffer),
                        &[0],
                    );
                    for axis in 3..6 {
                        let range = gpu.ranges[axis];
                        if range[1] > 0 {
                            self.device.cmd_draw(cb, range[1], 1, range[0], 0);
                        }
                    }
                }
            }
        }

        // 2.5) 远景 LOD 高度网格，复用三角形粒子管线的顶点格式和持久缓冲
        if total_lod > 0 {
            self.device.cmd_bind_pipeline(
                cb,
                vk::PipelineBindPoint::GRAPHICS,
                self.pipeline_particle,
            );
            let planes = frustum_planes(&mvp);
            for (&key, gpu) in &self.lod_gpus {
                let Some(lod) = self.lods.get(&key) else {
                    continue;
                };
                let size = (lod.samples.saturating_sub(1) as i64) * (1i64 << lod.level.clamp(0, 30));
                let min = [lod.origin_x as f32, -4096.0, lod.origin_z as f32];
                let max = [(lod.origin_x + size) as f32, 4096.0, (lod.origin_z + size) as f32];
                if !aabb_visible(&planes, min, max) {
                    continue;
                }
                self.device.cmd_bind_vertex_buffers(
                    cb,
                    0,
                    std::slice::from_ref(&gpu.buffer),
                    &[0],
                );
                self.device.cmd_draw(cb, gpu.vertex_count as u32, 1, 0, 0);
            }
        }

        // 3) 实体框线 + 选中方块框
        if line_vertices > 0 {
            self.device.cmd_bind_pipeline(
                cb,
                vk::PipelineBindPoint::GRAPHICS,
                self.pipeline_line,
            );
            self.device.cmd_bind_vertex_buffers(
                cb,
                0,
                std::slice::from_ref(&self.line_buffers[slot]),
                &[0],
            );
            self.device.cmd_draw(
                cb,
                line_vertices,
                1,
                tile::UI_SKY_VERTS as u32,
                0,
            );
        }

        // 3.5) 粒子 billboard（面向相机的彩色方片）
        if particle_vertices > 0 {
            self.device.cmd_bind_pipeline(
                cb,
                vk::PipelineBindPoint::GRAPHICS,
                self.pipeline_particle,
            );
            self.device.cmd_bind_vertex_buffers(
                cb,
                0,
                std::slice::from_ref(&self.line_buffers[slot]),
                &[0],
            );
            self.device.cmd_draw(
                cb,
                particle_vertices,
                1,
                tile::UI_SKY_VERTS as u32 + line_vertices,
                0,
            );
        }

        // 4) 准星
        self.device.cmd_bind_pipeline(
            cb,
            vk::PipelineBindPoint::GRAPHICS,
            self.pipeline_cross,
        );
        self.device.cmd_bind_vertex_buffers(
            cb,
            0,
            std::slice::from_ref(&self.line_buffers[slot]),
            &[0],
        );
        self.device.cmd_draw(
            cb,
            tile::UI_CROSS_VERTS as u32,
            1,
            tile::UI_SKY_VERTS as u32 + line_vertices + particle_vertices,
            0,
        );

        STATS[0].store(self.sections.len() as u64, Ordering::Relaxed);
        STATS[1].store(self.section_gpus.len() as u64, Ordering::Relaxed);
        STATS[2].store(
            self.section_gpus
                .values()
                .map(|gpu| gpu.vertex_count as u64)
                .sum(),
            Ordering::Relaxed,
        );
        STATS[3].store(
            self.section_gpus
                .values()
                .flat_map(|gpu| gpu.ranges[..3].iter())
                .filter(|r| r[1] > 0)
                .count() as u64,
            Ordering::Relaxed,
        );
        STATS[4].store(
            self.section_gpus
                .values()
                .flat_map(|gpu| gpu.ranges[3..6].iter())
                .filter(|r| r[1] > 0)
                .count() as u64,
            Ordering::Relaxed,
        );
        STATS[5].store(self.gui_draws.len() as u64, Ordering::Relaxed);
        STATS[7].store(self.dirty_sections.len() as u64, Ordering::Relaxed);
        STATS[10].store(self.lods.len() as u64, Ordering::Relaxed);
        STATS[11].store(self.lod_gpus.len() as u64, Ordering::Relaxed);
        STATS[12].store(self.dirty_lods.len() as u64, Ordering::Relaxed);
        STATS[13].store(total_lod as u64, Ordering::Relaxed);
        STATS[14].store(self.surfaces.len() as u64, Ordering::Relaxed);
        STATS[15].store(self.surface_dirty.len() as u64, Ordering::Relaxed);
        STATS[9].store(
            self.section_gpus
                .values()
                .filter(|gpu| gpu.vertex_count > 0)
                .count() as u64,
            Ordering::Relaxed,
        );

        // 5) GUI（像素坐标 + 贴图 + alpha 混合，画在最上层）
        if !self.gui_draws.is_empty()
            && !self.gui_vertices.is_empty()
            && self.gui_pipeline != vk::Pipeline::null()
        {
            if self.gui_size_written[0] != self.gui_w || self.gui_size_written[1] != self.gui_h {
                let vals: [f32; 4] = [self.gui_w, self.gui_h, 0.0, 0.0];
                std::ptr::copy_nonoverlapping(
                    vals.as_ptr() as *const u8,
                    self.gui_ubo_mapped,
                    16,
                );
                self.gui_size_written = [self.gui_w, self.gui_h];
            }
            let gui_verts = self.gui_vertices.len().min(MAX_GUI_VERTS);
            std::ptr::copy_nonoverlapping(
                self.gui_vertices.as_ptr() as *const u8,
                self.gui_vbuf_mapped,
                gui_verts * GUI_VERTEX_BYTES as usize,
            );
            self.device.cmd_bind_pipeline(
                cb,
                vk::PipelineBindPoint::GRAPHICS,
                self.gui_pipeline,
            );
            self.device.cmd_bind_vertex_buffers(
                cb,
                0,
                std::slice::from_ref(&self.gui_vbuf),
                &[0],
            );
            let scale = if self.gui_w > 0.0 {
                self.extent.width as f32 / self.gui_w
            } else {
                1.0
            };
            let full_scissor = vk::Rect2D {
                offset: vk::Offset2D { x: 0, y: 0 },
                extent: self.extent,
            };
            for draw in &self.gui_draws {
                let slot = draw.texture_slot.max(0) as usize;
                if slot >= self.gui_sets.len() || draw.vertex_count == 0 {
                    continue;
                }
                if draw.first_vertex as usize + draw.vertex_count as usize > gui_verts {
                    continue;
                }
                self.device.cmd_bind_descriptor_sets(
                    cb,
                    vk::PipelineBindPoint::GRAPHICS,
                    self.pipeline_layout,
                    0,
                    std::slice::from_ref(&self.gui_sets[slot]),
                    &[],
                );
                let scissor = if draw.scissor[0] >= 0
                    && draw.scissor[2] > draw.scissor[0]
                    && draw.scissor[3] > draw.scissor[1]
                {
                    let x0 = ((draw.scissor[0] as f32) * scale).floor().max(0.0) as i32;
                    let y0 = ((draw.scissor[1] as f32) * scale).floor().max(0.0) as i32;
                    let x1 = (((draw.scissor[2] as f32) * scale).ceil() as i32)
                        .min(self.extent.width as i32);
                    let y1 = (((draw.scissor[3] as f32) * scale).ceil() as i32)
                        .min(self.extent.height as i32);
                    vk::Rect2D {
                        offset: vk::Offset2D { x: x0, y: y0 },
                        extent: vk::Extent2D {
                            width: (x1 - x0).max(0) as u32,
                            height: (y1 - y0).max(0) as u32,
                        },
                    }
                } else {
                    full_scissor
                };
                self.device
                    .cmd_set_scissor(cb, 0, std::slice::from_ref(&scissor));
                self.device
                    .cmd_draw(cb, draw.vertex_count, 1, draw.first_vertex, 0);
            }
        }

        self.device.cmd_end_render_pass(cb);
        self.device
            .end_command_buffer(cb)
            .map_err(|e| format!("vkEndCommandBuffer: {e}"))?;

        let wait_sems = [sem];
        let wait_stages = [vk::PipelineStageFlags::COLOR_ATTACHMENT_OUTPUT];
        let signal_sems = [self.render_finished[slot]];
        let submit = vk::SubmitInfo::default()
            .wait_semaphores(&wait_sems)
            .wait_dst_stage_mask(&wait_stages)
            .command_buffers(std::slice::from_ref(&cb))
            .signal_semaphores(&signal_sems);
        self.device
            .queue_submit(self.queue, std::slice::from_ref(&submit), fence)
            .map_err(|e| format!("vkQueueSubmit: {e}"))?;
        let present = vk::PresentInfoKHR::default()
            .wait_semaphores(&signal_sems)
            .swapchains(std::slice::from_ref(&self.swapchain))
            .image_indices(std::slice::from_ref(&image_index));
        match self.swapchain_loader.queue_present(self.queue, &present) {
            Ok(false) => {}
            Ok(true) => self.needs_recreate = true,
            Err(vk::Result::ERROR_OUT_OF_DATE_KHR) => self.needs_recreate = true,
            Err(e) => return Err(format!("vkQueuePresentKHR: {e}")),
        }
        self.frame = (slot + 1) % FRAMES_IN_FLIGHT;
        Ok(())
    }

    /// 重建单个 section 的 CPU 网格，并只更新它自己的持久 GPU 顶点缓冲。
    unsafe fn rebuild_section_gpu(&mut self, key: [i32; 3]) -> Result<(), String> {
        if !self.sections.contains_key(&key) {
            if let Some(gpu) = self.section_gpus.remove(&key) {
                gpu.destroy(&self.device);
            }
            return Ok(());
        }
        let mut vertices: Vec<TileVertex> = Vec::new();
        let ranges;
        {
            let Some(section) = self.sections.get(&key) else {
                return Ok(());
            };
            let sections_ref = &self.sections;
            let solid = |wx: i32, wy: i32, wz: i32| -> bool {
                let cx = wx.div_euclid(16);
                let cy = wy.div_euclid(16);
                let cz = wz.div_euclid(16);
                match sections_ref.get(&[cx, cy, cz]) {
                    Some(sec) => {
                        let lx = wx.rem_euclid(16) as usize;
                        let ly = wy.rem_euclid(16) as usize;
                        let lz = wz.rem_euclid(16) as usize;
                        (sec.voxels[(ly * 16 + lz) * 16 + lx] & 0xFFFF) != 0
                    }
                    None => false,
                }
            };
            ranges = tile::build_section_mesh(
                section,
                &self.world.palette,
                [key[0] * 16, key[1] * 16, key[2] * 16],
                &solid,
                &mut vertices,
            );
        }
        let needed = vertices.len();
        if needed == 0 {
            if let Some(gpu) = self.section_gpus.remove(&key) {
                gpu.destroy(&self.device);
            }
            return Ok(());
        }
        let need_alloc = self
            .section_gpus
            .get(&key)
            .map(|gpu| gpu.capacity < needed)
            .unwrap_or(true);
        if need_alloc {
            if let Some(old) = self.section_gpus.remove(&key) {
                old.destroy(&self.device);
            }
            let capacity = needed.next_power_of_two().max(64);
            let size = capacity as vk::DeviceSize * VERTEX_BYTES as vk::DeviceSize;
            let (buffer, memory, mapped) = self.create_buffer(
                size,
                vk::BufferUsageFlags::VERTEX_BUFFER,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT,
            )?;
            std::ptr::copy_nonoverlapping(
                vertices.as_ptr() as *const u8,
                mapped,
                needed * VERTEX_BYTES as usize,
            );
            self.section_gpus.insert(
                key,
                SectionGpu {
                    buffer,
                    memory,
                    mapped,
                    capacity,
                    vertex_count: needed,
                    stride: VERTEX_BYTES,
                    ranges,
                },
            );
        } else if let Some(gpu) = self.section_gpus.get_mut(&key) {
            std::ptr::copy_nonoverlapping(
                vertices.as_ptr() as *const u8,
                gpu.mapped,
                needed * VERTEX_BYTES as usize,
            );
            gpu.vertex_count = needed;
            gpu.ranges = ranges;
        }
        Ok(())
    }

    unsafe fn rebuild_lod_gpu(&mut self, key: [i64; 3]) -> Result<(), String> {
        let Some(lod) = self.lods.get(&key) else {
            if let Some(gpu) = self.lod_gpus.remove(&key) {
                gpu.destroy(&self.device);
            }
            return Ok(());
        };
        let mut vertices = Vec::new();
        tile::build_lod_mesh(lod, &mut vertices);
        let needed = vertices.len();
        if needed == 0 {
            if let Some(gpu) = self.lod_gpus.remove(&key) {
                gpu.destroy(&self.device);
            }
            return Ok(());
        }
        let need_alloc = self
            .lod_gpus
            .get(&key)
            .map(|gpu| gpu.capacity < needed || gpu.stride != LINE_VERTEX_BYTES)
            .unwrap_or(true);
        if need_alloc {
            if let Some(old) = self.lod_gpus.remove(&key) {
                old.destroy(&self.device);
            }
            let capacity = needed.next_power_of_two().max(64);
            let size = capacity as vk::DeviceSize * LINE_VERTEX_BYTES as vk::DeviceSize;
            let (buffer, memory, mapped) = self.create_buffer(
                size,
                vk::BufferUsageFlags::VERTEX_BUFFER,
                vk::MemoryPropertyFlags::HOST_VISIBLE | vk::MemoryPropertyFlags::HOST_COHERENT,
            )?;
            std::ptr::copy_nonoverlapping(
                vertices.as_ptr() as *const u8,
                mapped,
                needed * LINE_VERTEX_BYTES as usize,
            );
            self.lod_gpus.insert(
                key,
                SectionGpu {
                    buffer,
                    memory,
                    mapped,
                    capacity,
                    vertex_count: needed,
                    stride: LINE_VERTEX_BYTES,
                    ranges: [[0, needed as u32], [0; 2], [0; 2], [0; 2], [0; 2], [0; 2]],
                },
            );
        } else if let Some(gpu) = self.lod_gpus.get_mut(&key) {
            std::ptr::copy_nonoverlapping(
                vertices.as_ptr() as *const u8,
                gpu.mapped,
                needed * LINE_VERTEX_BYTES as usize,
            );
            gpu.vertex_count = needed;
            gpu.ranges[0] = [0, needed as u32];
        }
        Ok(())
    }

    /// 把 atlas_cpu 上传到图集纹理。必须在所有帧空闲时调用（调用方已等过 fence）。
    unsafe fn upload_atlas(&mut self) -> Result<(), String> {
        let _ = self.device.device_wait_idle();
        let bytes = self.atlas_cpu.len().min(ATLAS_BYTES);
        std::ptr::copy_nonoverlapping(
            self.atlas_cpu.as_ptr(),
            self.atlas_staging_mapped,
            bytes,
        );
        let cb = self.command_buffers[self.frame];
        self.device
            .reset_command_buffer(cb, vk::CommandBufferResetFlags::empty())
            .map_err(|e| format!("vkResetCommandBuffer(atlas): {e}"))?;
        self.device
            .begin_command_buffer(
                cb,
                &vk::CommandBufferBeginInfo::default()
                    .flags(vk::CommandBufferUsageFlags::ONE_TIME_SUBMIT),
            )
            .map_err(|e| format!("vkBeginCommandBuffer(atlas): {e}"))?;
        let old_layout = self.atlas_layout;
        let (src_access, src_stage) = if old_layout == vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL {
            (vk::AccessFlags::SHADER_READ, vk::PipelineStageFlags::FRAGMENT_SHADER)
        } else {
            (vk::AccessFlags::empty(), vk::PipelineStageFlags::TOP_OF_PIPE)
        };
        let barrier = |old, new| vk::ImageMemoryBarrier {
            src_access_mask: src_access,
            dst_access_mask: vk::AccessFlags::TRANSFER_WRITE,
            old_layout: old,
            new_layout: new,
            src_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            dst_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            image: self.atlas_image,
            subresource_range: vk::ImageSubresourceRange {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0,
                level_count: 1,
                base_array_layer: 0,
                layer_count: 1,
            },
            ..Default::default()
        };
        let to_dst = barrier(old_layout, vk::ImageLayout::TRANSFER_DST_OPTIMAL);
        self.device.cmd_pipeline_barrier(
            cb,
            src_stage,
            vk::PipelineStageFlags::TRANSFER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            std::slice::from_ref(&to_dst),
        );
        let region = vk::BufferImageCopy {
            buffer_offset: 0,
            buffer_row_length: 0,
            buffer_image_height: 0,
            image_subresource: vk::ImageSubresourceLayers {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                mip_level: 0,
                base_array_layer: 0,
                layer_count: 1,
            },
            image_offset: vk::Offset3D { x: 0, y: 0, z: 0 },
            image_extent: vk::Extent3D {
                width: ATLAS_SIZE,
                height: ATLAS_SIZE,
                depth: 1,
            },
        };
        self.device.cmd_copy_buffer_to_image(
            cb,
            self.atlas_staging,
            self.atlas_image,
            vk::ImageLayout::TRANSFER_DST_OPTIMAL,
            std::slice::from_ref(&region),
        );
        let to_shader = vk::ImageMemoryBarrier {
            src_access_mask: vk::AccessFlags::TRANSFER_WRITE,
            dst_access_mask: vk::AccessFlags::SHADER_READ,
            old_layout: vk::ImageLayout::TRANSFER_DST_OPTIMAL,
            new_layout: vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL,
            src_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            dst_queue_family_index: vk::QUEUE_FAMILY_IGNORED,
            image: self.atlas_image,
            subresource_range: vk::ImageSubresourceRange {
                aspect_mask: vk::ImageAspectFlags::COLOR,
                base_mip_level: 0,
                level_count: 1,
                base_array_layer: 0,
                layer_count: 1,
            },
            ..Default::default()
        };
        self.device.cmd_pipeline_barrier(
            cb,
            vk::PipelineStageFlags::TRANSFER,
            vk::PipelineStageFlags::FRAGMENT_SHADER,
            vk::DependencyFlags::empty(),
            &[],
            &[],
            std::slice::from_ref(&to_shader),
        );
        self.device
            .end_command_buffer(cb)
            .map_err(|e| format!("vkEndCommandBuffer(atlas): {e}"))?;
        let fence = self.in_flight[self.frame];
        self.device
            .reset_fences(&[fence])
            .map_err(|e| format!("vkResetFences(atlas): {e}"))?;
        let submit = vk::SubmitInfo::default().command_buffers(std::slice::from_ref(&cb));
        self.device
            .queue_submit(self.queue, std::slice::from_ref(&submit), fence)
            .map_err(|e| format!("vkQueueSubmit(atlas): {e}"))?;
        self.device
            .wait_for_fences(&[fence], true, 10_000_000_000)
            .map_err(|e| format!("vkWaitForFences(atlas): {e}"))?;
        self.atlas_layout = vk::ImageLayout::SHADER_READ_ONLY_OPTIMAL;
        self.atlas_pending = false;
        eprintln!("[vr] atlas uploaded ({bytes} bytes)");
        Ok(())
    }

    unsafe fn recreate(&mut self) -> Result<(), String> {
        self.device
            .device_wait_idle()
            .map_err(|e| format!("vkDeviceWaitIdle: {e}"))?;
        self.destroy_swapchain_resources();
        let old = self.swapchain;
        let bundle = self.create_swapchain(old)?;
        self.swapchain_loader.destroy_swapchain(old, None);
        self.swapchain = vk::SwapchainKHR::null();
        self.apply_swapchain(bundle)?;
        self.create_framebuffers()?;
        self.needs_recreate = false;
        eprintln!(
            "[vr] swapchain recreated: {}x{}",
            self.extent.width, self.extent.height
        );
        Ok(())
    }
}

impl Drop for VkState {
    fn drop(&mut self) {
        unsafe {
            let _ = self.device.device_wait_idle();
            for &b in &self.ubo_buffers {
                self.device.destroy_buffer(b, None);
            }
            for &m in &self.ubo_memories {
                self.device.free_memory(m, None);
            }
            for gpu in self.section_gpus.values() {
                gpu.destroy(&self.device);
            }
            self.section_gpus.clear();
            for gpu in self.lod_gpus.values() {
                gpu.destroy(&self.device);
            }
            self.lod_gpus.clear();
            for &b in &self.line_buffers {
                self.device.destroy_buffer(b, None);
            }
            for &m in &self.line_memories {
                self.device.free_memory(m, None);
            }
            if self.atlas_staging != vk::Buffer::null() {
                self.device.destroy_buffer(self.atlas_staging, None);
            }
            if self.atlas_staging_memory != vk::DeviceMemory::null() {
                self.device.free_memory(self.atlas_staging_memory, None);
            }
            if self.atlas_sampler != vk::Sampler::null() {
                self.device.destroy_sampler(self.atlas_sampler, None);
            }
            if self.atlas_view != vk::ImageView::null() {
                self.device.destroy_image_view(self.atlas_view, None);
            }
            if self.atlas_image != vk::Image::null() {
                self.device.destroy_image(self.atlas_image, None);
            }
            if self.atlas_memory != vk::DeviceMemory::null() {
                self.device.free_memory(self.atlas_memory, None);
            }
            if self.descriptor_pool != vk::DescriptorPool::null() {
                self.device.destroy_descriptor_pool(self.descriptor_pool, None);
            }
            if self.descriptor_set_layout != vk::DescriptorSetLayout::null() {
                self.device
                    .destroy_descriptor_set_layout(self.descriptor_set_layout, None);
            }
            if self.pipeline != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline, None);
            }
            if self.pipeline_blend != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline_blend, None);
            }
            if self.pipeline_line != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline_line, None);
            }
            if self.pipeline_sky != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline_sky, None);
            }
            if self.pipeline_cross != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline_cross, None);
            }
            if self.pipeline_particle != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.pipeline_particle, None);
            }
            if self.gui_pipeline != vk::Pipeline::null() {
                self.device.destroy_pipeline(self.gui_pipeline, None);
            }
            if self.gui_sampler != vk::Sampler::null() {
                self.device.destroy_sampler(self.gui_sampler, None);
            }
            if self.gui_desc_pool != vk::DescriptorPool::null() {
                self.device.destroy_descriptor_pool(self.gui_desc_pool, None);
            }
            if self.gui_ubo != vk::Buffer::null() {
                self.device.destroy_buffer(self.gui_ubo, None);
            }
            if self.gui_ubo_memory != vk::DeviceMemory::null() {
                self.device.free_memory(self.gui_ubo_memory, None);
            }
            if self.gui_vbuf != vk::Buffer::null() {
                self.device.destroy_buffer(self.gui_vbuf, None);
            }
            if self.gui_vbuf_memory != vk::DeviceMemory::null() {
                self.device.free_memory(self.gui_vbuf_memory, None);
            }
            if self.gui_white_view != vk::ImageView::null() {
                self.device.destroy_image_view(self.gui_white_view, None);
            }
            if self.gui_white_image != vk::Image::null() {
                self.device.destroy_image(self.gui_white_image, None);
            }
            if self.gui_white_memory != vk::DeviceMemory::null() {
                self.device.free_memory(self.gui_white_memory, None);
            }
            if self.pipeline_layout != vk::PipelineLayout::null() {
                self.device.destroy_pipeline_layout(self.pipeline_layout, None);
            }
            self.destroy_swapchain_resources();
            for sem in self.image_available.drain(..) {
                self.device.destroy_semaphore(sem, None);
            }
            for sem in self.render_finished.drain(..) {
                self.device.destroy_semaphore(sem, None);
            }
            for fence in self.in_flight.drain(..) {
                self.device.destroy_fence(fence, None);
            }
            if self.command_pool != vk::CommandPool::null() {
                self.device.destroy_command_pool(self.command_pool, None);
            }
            if self.render_pass != vk::RenderPass::null() {
                self.device.destroy_render_pass(self.render_pass, None);
            }
            if self.swapchain != vk::SwapchainKHR::null() {
                self.swapchain_loader.destroy_swapchain(self.swapchain, None);
            }
            // instance / device / surface 归 VkLibrary（Java）所有，这里不销毁。
            let _ = &self.entry;
        }
    }
}

/// 从列主序 view-projection 提取 6 个视锥平面（NDC z ∈ [0,1]）：平面内 → a*x+b*y+c*z+d >= 0。
fn frustum_planes(m: &[f32; 16]) -> [[f32; 4]; 6] {
    let row = |r: usize| [m[r], m[4 + r], m[8 + r], m[12 + r]];
    let (r0, r1, r2, r3) = (row(0), row(1), row(2), row(3));
    let add = |a: [f32; 4], b: [f32; 4]| [a[0] + b[0], a[1] + b[1], a[2] + b[2], a[3] + b[3]];
    let sub = |a: [f32; 4], b: [f32; 4]| [a[0] - b[0], a[1] - b[1], a[2] - b[2], a[3] - b[3]];
    [add(r3, r0), sub(r3, r0), add(r3, r1), sub(r3, r1), r2, sub(r3, r2)]
}

/// AABB 与视锥求交（p-vertex 测试）。
fn aabb_visible(planes: &[[f32; 4]; 6], min: [f32; 3], max: [f32; 3]) -> bool {
    for p in planes {
        let px = if p[0] >= 0.0 { max[0] } else { min[0] };
        let py = if p[1] >= 0.0 { max[1] } else { min[1] };
        let pz = if p[2] >= 0.0 { max[2] } else { min[2] };
        if p[0] * px + p[1] * py + p[2] * pz + p[3] < 0.0 {
            return false;
        }
    }
    true
}

unsafe fn load_entry() -> Result<Entry, String> {
    let mut errors = String::new();
    for path in ["/system/lib64/libvulkan.so", "libvulkan.so"] {
        match Entry::load_from(path) {
            Ok(entry) => {
                eprintln!("[vr] loaded Vulkan loader: {path}");
                return Ok(entry);
            }
            Err(e) => errors.push_str(&format!("{path}: {e}; ")),
        }
    }
    Err(format!("cannot load Vulkan loader: {errors}"))
}
