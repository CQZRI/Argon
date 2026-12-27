//! 瓦片（tile）渲染的数据与 CPU 侧逻辑：
//! 32³ 体素世界状态、ring 记录解析、按 X/Y/Z 三轴的瓦片网格构建、相机矩阵、WGSL 着色器。

use std::collections::HashMap;

pub const GRID: u32 = 64;
pub const GRID_VOXELS: usize = (GRID * GRID * GRID) as usize;
pub const SECTION: u32 = 16;
pub const SECTION_VOXELS: usize = (SECTION * SECTION * SECTION) as usize;
const RECORD_HEADER: usize = 16;
pub const SECTION_PAYLOAD: usize = SECTION_VOXELS * 4;
const KIND_VOXEL_SECTION: u32 = 1;
const KIND_PALETTE: u32 = 2;
const KIND_ATLAS: u32 = 3;
const KIND_ENTITIES: u32 = 4;
const KIND_COLORED: u32 = 5;
pub const KIND_GUI: u32 = 6;
pub const KIND_SECTION_ABS: u32 = 7;
pub const KIND_SECTION_REMOVE: u32 = 8;
pub const KIND_LOD: u32 = 9;
pub const KIND_LOD_REMOVE: u32 = 10;
pub const KIND_SURFACE: u32 = 11;
pub const KIND_SURFACE_REMOVE: u32 = 12;
const SECTION_COUNT: u32 = (GRID / SECTION) * (GRID / SECTION) * (GRID / SECTION);
pub const ATLAS_SIZE: u32 = 1024;
pub const ATLAS_BYTES: usize = (ATLAS_SIZE * ATLAS_SIZE * 4) as usize;
pub const PALETTE_ENTRY: usize = 20;
const MAX_PALETTE_ENTRIES: usize = 4096;
const MAX_LOD_SAMPLES: usize = 64;
pub const SURFACE_SIDE: usize = 16;
pub const SURFACE_COUNT: usize = SURFACE_SIDE * SURFACE_SIDE;
pub const SURFACE_META_BYTES: usize = 12;
pub const SURFACE_PAYLOAD: usize = SURFACE_META_BYTES + SURFACE_COUNT * 2 + SURFACE_COUNT * 4;
pub const SURFACE_REMOVE_PAYLOAD: usize = 8;
pub const LOD_SAMPLES: usize = 32;
pub const LOD_MAX_LEVEL: i32 = 4;
pub const LOD_RADIUS: f64 = 1500.0;
pub const LOD_SPLIT_FRACTIONS: [f64; 5] = [0.0, 0.032, 0.107, 0.341, 0.683];

pub const VERTEX_BYTES: u32 = 40;
pub const LINE_VERTEX_BYTES: u32 = 24;
pub const MAX_BOXES: usize = 512;
pub const MAX_COLORED_BOXES: usize = 512;
pub const GUI_VERTEX_BYTES: u32 = 32;
pub const MAX_GUI_VERTS: usize = 65536;
pub const MAX_GUI_DRAWS: usize = 1024;
pub const GUI_DRAW_BYTES: usize = 28;
pub const MAX_VERTICES: usize = 500_000;
const VERTS_PER_FACE: usize = 6;
const TILE_UV: f32 = 16.0 / ATLAS_SIZE as f32;
const TILES_PER_ROW: usize = 64;

/// 垂直 FOV（弧度，约 70°）。
const VERTICAL_FOV: f32 = 1.2217;
const NEAR: f32 = 0.05;
const FAR: f32 = 2048.0;

/// 40 字节顶点：pos + uv（块内重复坐标）+ tile 原点 + color。
#[repr(C)]
#[derive(Clone, Copy)]
pub struct TileVertex {
    pub pos: [f32; 3],
    pub uv: [f32; 2],
    pub tile: [f32; 2],
    pub color: [f32; 3],
}

#[derive(Clone, Copy)]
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

pub enum Record<'a> {
    Section { index: u32, payload: &'a [u8] },
    Palette(&'a [u8]),
    Atlas(&'a [u8]),
    Entities(&'a [u8]),
    ColoredBoxes(&'a [u8]),
    Gui(&'a [u8]),
    SectionAbs { sx: i32, sy: i32, sz: i32, payload: &'a [u8] },
    SectionRemove { sx: i32, sy: i32, sz: i32 },
    Lod { level: i32, origin_x: i64, origin_z: i64, samples: usize, heights: &'a [u8], colors: &'a [u8] },
    LodRemove { level: i32, origin_x: i64, origin_z: i64 },
    Surface { chunk_x: i32, chunk_z: i32, min_y: i32, heights: &'a [u8], colors: &'a [u8] },
    SurfaceRemove { chunk_x: i32, chunk_z: i32 },
}

pub fn parse_record(data: &[u8]) -> Option<Record<'_>> {
    if data.len() < RECORD_HEADER {
        return None;
    }
    let kind = u32::from_le_bytes([data[0], data[1], data[2], data[3]]);
    let index = u32::from_le_bytes([data[4], data[5], data[6], data[7]]);
    let payload_len = u32::from_le_bytes([data[8], data[9], data[10], data[11]]) as usize;
    let end = RECORD_HEADER.checked_add(payload_len)?;
    if end > data.len() {
        return None;
    }
    let payload = &data[RECORD_HEADER..end];
    match kind {
        KIND_VOXEL_SECTION => {
            if payload_len == SECTION_PAYLOAD && index < SECTION_COUNT {
                Some(Record::Section { index, payload })
            } else {
                None
            }
        }
        KIND_PALETTE => {
            if payload_len % PALETTE_ENTRY == 0 && payload_len <= MAX_PALETTE_ENTRIES * PALETTE_ENTRY
            {
                Some(Record::Palette(payload))
            } else {
                None
            }
        }
        KIND_ATLAS => {
            if payload_len == ATLAS_BYTES {
                Some(Record::Atlas(payload))
            } else {
                None
            }
        }
        KIND_ENTITIES => {
            if payload_len >= 4
                && (payload_len - 4) % 24 == 0
                && payload_len <= 4 + MAX_BOXES * 24
            {
                Some(Record::Entities(payload))
            } else {
                None
            }
        }
        KIND_COLORED => {
            if payload_len >= 4
                && (payload_len - 4) % 36 == 0
                && payload_len <= 4 + MAX_COLORED_BOXES * 36
            {
                Some(Record::ColoredBoxes(payload))
            } else {
                None
            }
        }
        KIND_SECTION_ABS => {
            if payload_len == 12 + SECTION_PAYLOAD {
                let sx = i32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
                let sy = i32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]);
                let sz = i32::from_le_bytes([payload[8], payload[9], payload[10], payload[11]]);
                Some(Record::SectionAbs { sx, sy, sz, payload: &payload[12..] })
            } else {
                None
            }
        }
        KIND_SECTION_REMOVE => {
            if payload_len == 12 {
                let sx = i32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
                let sy = i32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]);
                let sz = i32::from_le_bytes([payload[8], payload[9], payload[10], payload[11]]);
                Some(Record::SectionRemove { sx, sy, sz })
            } else {
                None
            }
        }
        KIND_SURFACE => {
            if payload_len != SURFACE_PAYLOAD {
                return None;
            }
            let chunk_x = i32::from_le_bytes(payload[0..4].try_into().ok()?);
            let chunk_z = i32::from_le_bytes(payload[4..8].try_into().ok()?);
            let min_y = i32::from_le_bytes(payload[8..12].try_into().ok()?);
            let heights_end = SURFACE_META_BYTES + SURFACE_COUNT * 2;
            Some(Record::Surface {
                chunk_x,
                chunk_z,
                min_y,
                heights: &payload[SURFACE_META_BYTES..heights_end],
                colors: &payload[heights_end..],
            })
        }
        KIND_SURFACE_REMOVE => {
            if payload_len == SURFACE_REMOVE_PAYLOAD {
                let chunk_x = i32::from_le_bytes(payload[0..4].try_into().ok()?);
                let chunk_z = i32::from_le_bytes(payload[4..8].try_into().ok()?);
                Some(Record::SurfaceRemove { chunk_x, chunk_z })
            } else {
                None
            }
        }
        KIND_LOD => {
            if payload_len < 24 {
                return None;
            }
            let level = i32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
            let origin_x = i64::from_le_bytes(payload[4..12].try_into().ok()?);
            let origin_z = i64::from_le_bytes(payload[12..20].try_into().ok()?);
            let samples = u32::from_le_bytes([payload[20], payload[21], payload[22], payload[23]]) as usize;
            let count = samples.checked_mul(samples)?;
            if samples < 2 || samples > MAX_LOD_SAMPLES
                || payload_len != 24 + count * 2 + count * 4 {
                return None;
            }
            Some(Record::Lod {
                level,
                origin_x,
                origin_z,
                samples,
                heights: &payload[24..24 + count * 2],
                colors: &payload[24 + count * 2..],
            })
        }
        KIND_LOD_REMOVE => {
            if payload_len == 20 {
                let level = i32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]);
                let origin_x = i64::from_le_bytes(payload[4..12].try_into().ok()?);
                let origin_z = i64::from_le_bytes(payload[12..20].try_into().ok()?);
                Some(Record::LodRemove { level, origin_x, origin_z })
            } else {
                None
            }
        }
        KIND_GUI => {
            if payload_len >= 8 {
                let vc = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]) as usize;
                let dc = u32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]) as usize;
                if vc <= MAX_GUI_VERTS
                    && dc <= MAX_GUI_DRAWS
                    && payload_len == 8 + vc * GUI_VERTEX_BYTES as usize + dc * GUI_DRAW_BYTES
                {
                    Some(Record::Gui(payload))
                } else {
                    None
                }
            } else {
                None
            }
        }
        _ => None,
    }
}

/// 32³ 体素世界状态（Java 经 ring 写入）。
pub struct WorldState {
    pub voxels: Box<[u32]>,
    pub palette: Vec<u8>,
}

impl WorldState {
    pub fn new() -> Self {
        Self {
            voxels: vec![0u32; GRID_VOXELS].into_boxed_slice(),
            palette: Vec::new(),
        }
    }

    pub fn apply_section(&mut self, index: u32, payload: &[u8]) {
        let per = GRID / SECTION;
        let sx = (index % per) as i32;
        let sz = ((index / per) % per) as i32;
        let sy = (index / (per * per)) as i32;
        for i in 0..SECTION_VOXELS {
            let o = i * 4;
            let v = u32::from_le_bytes([payload[o], payload[o + 1], payload[o + 2], payload[o + 3]]);
            let lx = (i as i32) & 15;
            let lz = ((i as i32) >> 4) & 15;
            let ly = ((i as i32) >> 8) & 15;
            let gx = (sx * SECTION as i32 + lx) as usize;
            let gy = (sy * SECTION as i32 + ly) as usize;
            let gz = (sz * SECTION as i32 + lz) as usize;
            self.voxels[(gy * GRID as usize + gz) * GRID as usize + gx] = v;
        }
    }

    pub fn apply_palette(&mut self, payload: &[u8]) {
        self.palette.clear();
        self.palette.extend_from_slice(payload);
    }

    #[inline]
    pub fn solid(&self, x: i32, y: i32, z: i32) -> bool {
        if x < 0 || y < 0 || z < 0 || x >= GRID as i32 || y >= GRID as i32 || z >= GRID as i32 {
            return false;
        }
        (self.voxels[((y as usize) * GRID as usize + z as usize) * GRID as usize + x as usize]
            & 0xFFFF)
            != 0
    }

    #[inline]
    pub fn palette_entry(&self, id: usize) -> Option<&[u8]> {
        let base = id.checked_mul(PALETTE_ENTRY)?;
        self.palette.get(base..base + PALETTE_ENTRY)
    }
}

// ---------------------------------------------------------------------------
// 瓦片网格构建（与 lodrender 的 build_tile_mesh 一致）
// ---------------------------------------------------------------------------

const FACE_OFFSET: [[i32; 3]; 6] = [
    [1, 0, 0],
    [-1, 0, 0],
    [0, 1, 0],
    [0, -1, 0],
    [0, 0, 1],
    [0, 0, -1],
];

const FACE_SHADE: [f32; 6] = [0.6, 0.6, 1.0, 0.5, 0.8, 0.8];

const AXIS_FACES: [[usize; 2]; 3] = [[0, 1], [2, 3], [4, 5]];
const UV_AXES: [[usize; 2]; 6] = [[2, 1], [2, 1], [0, 2], [0, 2], [0, 1], [0, 1]];

const FACE_CORNERS: [[([i32; 3], [f32; 2]); 4]; 6] = [
    [([1, 0, 1], [0.0, 1.0]), ([1, 0, 0], [1.0, 1.0]), ([1, 1, 0], [1.0, 0.0]), ([1, 1, 1], [0.0, 0.0])],
    [([0, 0, 0], [0.0, 1.0]), ([0, 1, 0], [0.0, 0.0]), ([0, 1, 1], [1.0, 0.0]), ([0, 0, 1], [1.0, 1.0])],
    [([0, 1, 0], [0.0, 0.0]), ([0, 1, 1], [0.0, 1.0]), ([1, 1, 1], [1.0, 1.0]), ([1, 1, 0], [1.0, 0.0])],
    [([0, 0, 0], [0.0, 0.0]), ([1, 0, 0], [1.0, 0.0]), ([1, 0, 1], [1.0, 1.0]), ([0, 0, 1], [0.0, 1.0])],
    [([0, 0, 1], [0.0, 1.0]), ([1, 0, 1], [1.0, 1.0]), ([1, 1, 1], [1.0, 0.0]), ([0, 1, 1], [0.0, 0.0])],
    [([1, 0, 0], [0.0, 1.0]), ([0, 0, 0], [1.0, 1.0]), ([0, 1, 0], [1.0, 0.0]), ([1, 1, 0], [0.0, 0.0])],
];

/// 从 `WorldState` 构建瓦片网格：不透明在前（按 X/Y/Z 三组），半透明追加在后（同样三组）。
/// 返回 6 组 `[起始顶点, 顶点数]`：0..3 不透明三轴，3..6 半透明三轴。
pub fn build_tile_mesh(state: &WorldState, out: &mut Vec<TileVertex>) -> [[u32; 2]; 6] {
    out.clear();
    out.reserve(GRID as usize * GRID as usize * 8);
    let mut ranges = [[0u32; 2]; 6];
    let mut translucent: Vec<TileVertex> = Vec::new();

    for (axis, faces) in AXIS_FACES.iter().enumerate() {
        let start = out.len();
        let start_t = translucent.len();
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

                let tint = u32::from_le_bytes([entry[12], entry[13], entry[14], entry[15]]);
                let (tr, tg, tb) = if tint == 0 || tint == 0xFFFF_FFFF {
                    (1.0f32, 1.0f32, 1.0f32)
                } else {
                    (
                        ((tint >> 16) & 0xFF) as f32 / 255.0,
                        ((tint >> 8) & 0xFF) as f32 / 255.0,
                        (tint & 0xFF) as f32 / 255.0,
                    )
                };

                let light = ((v >> 16) & 0xFF) as u8;
                let sky = ((light >> 4) & 0xF) as f32 / 15.0;
                let block = (light & 0xF) as f32 / 15.0;
                let bright = (0.05 + 0.95 * sky.max(block)) * shade;
                let color = [tr * bright, tg * bright, tb * bright];

                if out.len() + translucent.len() + VERTS_PER_FACE > MAX_VERTICES {
                    break;
                }
                let target = if entry[16] != 0 { &mut translucent } else { &mut *out };
                let corners = &FACE_CORNERS[face];
                let verts: [TileVertex; 4] = std::array::from_fn(|i| {
                    let (local, uv) = corners[i];
                    TileVertex {
                        pos: [(x + local[0]) as f32, (y + local[1]) as f32, (z + local[2]) as f32],
                        uv: [uv[0], uv[1]],
                        tile: [u0, v0],
                        color,
                    }
                });
                target.push(verts[0]);
                target.push(verts[1]);
                target.push(verts[2]);
                target.push(verts[0]);
                target.push(verts[2]);
                target.push(verts[3]);
            }
        }
        ranges[axis] = [start as u32, (out.len() - start) as u32];
        ranges[3 + axis] = [start_t as u32, (translucent.len() - start_t) as u32];
    }

    let base = out.len() as u32;
    for r in ranges[3..6].iter_mut() {
        r[0] += base;
    }
    out.append(&mut translucent);
    ranges
}

// ---------------------------------------------------------------------------
// 流式 terrain：绝对坐标的 16³ section（独立建网格，边界外当空气）
// ---------------------------------------------------------------------------

/// 一个 16³ section 的体素数据：`id | (light << 16)`，0 = 空气，索引 `(y*16+z)*16+x`。
pub struct SectionData {
    pub voxels: Box<[u32]>,
}

impl SectionData {
    pub fn from_payload(payload: &[u8]) -> Self {
        let mut voxels = vec![0u32; SECTION_VOXELS].into_boxed_slice();
        let n = payload.len() / 4;
        for (i, voxel) in voxels.iter_mut().enumerate().take(n) {
            let o = i * 4;
            *voxel = u32::from_le_bytes([payload[o], payload[o + 1], payload[o + 2], payload[o + 3]]);
        }
        Self { voxels }
    }

    #[inline]
    fn solid(&self, x: i32, y: i32, z: i32) -> bool {
        if x < 0 || y < 0 || z < 0 || x >= SECTION as i32 || y >= SECTION as i32 || z >= SECTION as i32 {
            return false;
        }
        (self.voxels[((y as usize) * 16 + z as usize) * 16 + x as usize] & 0xFFFF) != 0
    }
}

pub struct LodData {
    pub level: i32,
    pub origin_x: i64,
    pub origin_z: i64,
    pub samples: usize,
    pub heights: Vec<i16>,
    pub colors: Vec<u32>,
    // 每行 32 个有效位；旧 kind 9 没有缺失标记，不能按零颜色或最低高度判空。
    coverage: Option<[u32; LOD_SAMPLES]>,
}

impl LodData {
    pub fn from_bytes(
        level: i32,
        origin_x: i64,
        origin_z: i64,
        samples: usize,
        heights: &[u8],
        colors: &[u8],
    ) -> Self {
        let count = samples * samples;
        let heights = (0..count)
            .map(|i| i16::from_le_bytes([heights[i * 2], heights[i * 2 + 1]]))
            .collect();
        let colors = (0..count)
            .map(|i| u32::from_le_bytes([
                colors[i * 4], colors[i * 4 + 1], colors[i * 4 + 2], colors[i * 4 + 3],
            ]))
            .collect();
        Self { level, origin_x, origin_z, samples, heights, colors, coverage: None }
    }
}

#[derive(Clone)]
pub struct SurfaceChunk {
    pub heights: [i16; SURFACE_COUNT],
    pub colors: [u32; SURFACE_COUNT],
}

impl SurfaceChunk {
    pub fn from_bytes(
        _chunk_x: i32,
        _chunk_z: i32,
        _min_y: i32,
        heights: &[u8],
        colors: &[u8],
    ) -> Self {
        let mut height_values = [0i16; SURFACE_COUNT];
        let mut color_values = [0u32; SURFACE_COUNT];
        for i in 0..SURFACE_COUNT {
            height_values[i] = i16::from_le_bytes([heights[i * 2], heights[i * 2 + 1]]);
            color_values[i] = u32::from_le_bytes([
                colors[i * 4], colors[i * 4 + 1], colors[i * 4 + 2], colors[i * 4 + 3],
            ]);
        }
        Self { heights: height_values, colors: color_values }
    }

    #[inline]
    pub fn sample(&self, x: i32, z: i32) -> (i16, u32) {
        let lx = x.rem_euclid(SURFACE_SIDE as i32) as usize;
        let lz = z.rem_euclid(SURFACE_SIDE as i32) as usize;
        let index = lz * SURFACE_SIDE + lx;
        (self.heights[index], self.colors[index])
    }
}

pub fn surface_sample(
    surfaces: &HashMap<[i32; 2], SurfaceChunk>,
    x: i32,
    z: i32,
    default_y: i32,
) -> (i16, u32, bool) {
    let key = [x.div_euclid(SURFACE_SIDE as i32), z.div_euclid(SURFACE_SIDE as i32)];
    match surfaces.get(&key) {
        Some(chunk) => {
            let (height, color) = chunk.sample(x, z);
            (height, color, true)
        }
        None => (default_y.clamp(i16::MIN as i32, i16::MAX as i32) as i16, 0, false),
    }
}

pub fn sample_lod_from_surface(
    level: i32,
    origin_x: i64,
    origin_z: i64,
    surfaces: &HashMap<[i32; 2], SurfaceChunk>,
    default_y: i32,
) -> Option<LodData> {
    if surfaces.is_empty() {
        return None;
    }
    let spacing = 1i64 << level.clamp(0, 30);
    let mut heights = vec![0i16; LOD_SAMPLES * LOD_SAMPLES];
    let mut colors = vec![0u32; LOD_SAMPLES * LOD_SAMPLES];
    let mut coverage = [0u32; LOD_SAMPLES];
    for (z, row) in coverage.iter_mut().enumerate() {
        for x in 0..LOD_SAMPLES {
            let world_x = origin_x + x as i64 * spacing + spacing / 2;
            let world_z = origin_z + z as i64 * spacing + spacing / 2;
            let (height, color, present) = surface_sample(
                surfaces,
                world_x as i32,
                world_z as i32,
                default_y,
            );
            let index = z * LOD_SAMPLES + x;
            heights[index] = height;
            colors[index] = color;
            if present {
                *row |= 1 << x;
            }
        }
    }
    if coverage.iter().all(|&row| row == 0) {
        return None;
    }
    Some(LodData {
        level, origin_x, origin_z, samples: LOD_SAMPLES, heights, colors,
        coverage: Some(coverage),
    })
}

#[inline]
fn lod_node_size(level: i32) -> i64 {
    (LOD_SAMPLES as i64) * (1i64 << level.clamp(0, 30))
}

fn distance_to_lod_node(level: i32, origin_x: i64, origin_z: i64, x: f64, z: f64) -> f64 {
    let size = lod_node_size(level) as f64;
    let dx = (origin_x as f64 - x).max(0.0).max(x - (origin_x as f64 + size));
    let dz = (origin_z as f64 - z).max(0.0).max(z - (origin_z as f64 + size));
    (dx * dx + dz * dz).sqrt()
}

fn visit_lod_nodes(
    level: i32,
    origin_x: i64,
    origin_z: i64,
    x: f64,
    z: f64,
    selected: &mut Vec<[i64; 3]>,
) {
    let distance = distance_to_lod_node(level, origin_x, origin_z, x, z);
    if distance > LOD_RADIUS {
        return;
    }
    if level == 0 || distance > LOD_SPLIT_FRACTIONS[level as usize] * LOD_RADIUS {
        selected.push([level as i64, origin_x, origin_z]);
        return;
    }
    let half = lod_node_size(level) / 2;
    visit_lod_nodes(level - 1, origin_x, origin_z, x, z, selected);
    visit_lod_nodes(level - 1, origin_x + half, origin_z, x, z, selected);
    visit_lod_nodes(level - 1, origin_x, origin_z + half, x, z, selected);
    visit_lod_nodes(level - 1, origin_x + half, origin_z + half, x, z, selected);
}

pub fn select_lod_keys(x: f64, z: f64) -> Vec<[i64; 3]> {
    let mut root_level = 0;
    while root_level < LOD_MAX_LEVEL && (lod_node_size(root_level) as f64) < 2.0 * LOD_RADIUS {
        root_level += 1;
    }
    let root_size = lod_node_size(root_level);
    let min_x = (x - LOD_RADIUS).floor() as i64;
    let max_x = (x + LOD_RADIUS).ceil() as i64;
    let min_z = (z - LOD_RADIUS).floor() as i64;
    let max_z = (z + LOD_RADIUS).ceil() as i64;
    let start_x = min_x.div_euclid(root_size) * root_size;
    let start_z = min_z.div_euclid(root_size) * root_size;
    let mut selected = Vec::new();
    let mut origin_x = start_x;
    while origin_x <= max_x {
        let mut origin_z = start_z;
        while origin_z <= max_z {
            visit_lod_nodes(root_level, origin_x, origin_z, x, z, &mut selected);
            origin_z += root_size;
        }
        origin_x += root_size;
    }
    selected
}

pub fn lod_node_intersects_chunk(key: [i64; 3], chunk_x: i32, chunk_z: i32) -> bool {
    let size = lod_node_size(key[0] as i32);
    let min_x = chunk_x as i64 * SURFACE_SIDE as i64;
    let min_z = chunk_z as i64 * SURFACE_SIDE as i64;
    let max_x = min_x + SURFACE_SIDE as i64;
    let max_z = min_z + SURFACE_SIDE as i64;
    key[1] < max_x && key[1] + size > min_x && key[2] < max_z && key[2] + size > min_z
}

pub fn build_lod_mesh(data: &LodData, out: &mut Vec<LineVertex>) {
    out.clear();
    if data.samples < 2 {
        return;
    }
    let spacing = (1i64 << data.level.clamp(0, 30)) as f32;
    let origin_x = data.origin_x as f32;
    let origin_z = data.origin_z as f32;
    let samples = data.samples;
    let color_at = |index: usize| {
        let color = data.colors[index];
        if color == 0 {
            [0.25, 0.55, 0.25]
        } else {
            [
                ((color >> 16) & 0xff) as f32 / 255.0,
                ((color >> 8) & 0xff) as f32 / 255.0,
                (color & 0xff) as f32 / 255.0,
            ]
        }
    };
    out.reserve((samples - 1) * (samples - 1) * 6);
    for z in 0..samples - 1 {
        for x in 0..samples - 1 {
            if let Some(rows) = &data.coverage {
                let mask = 3u32 << x;
                if rows[z] & rows[z + 1] & mask != mask {
                    continue;
                }
            }
            let i00 = z * samples + x;
            let i10 = i00 + 1;
            let i01 = i00 + samples;
            let i11 = i01 + 1;
            let p00 = [origin_x + x as f32 * spacing, data.heights[i00] as f32, origin_z + z as f32 * spacing];
            let p10 = [origin_x + (x + 1) as f32 * spacing, data.heights[i10] as f32, origin_z + z as f32 * spacing];
            let p01 = [origin_x + x as f32 * spacing, data.heights[i01] as f32, origin_z + (z + 1) as f32 * spacing];
            let p11 = [origin_x + (x + 1) as f32 * spacing, data.heights[i11] as f32, origin_z + (z + 1) as f32 * spacing];
            let c = color_at(i00);
            for p in [p00, p10, p11, p00, p11, p01] {
                out.push(LineVertex { pos: p, color: c });
            }
        }
    }
}

/// 调色板项（20 字节）。
pub fn palette_entry(palette: &[u8], id: usize) -> Option<&[u8]> {
    let base = id.checked_mul(PALETTE_ENTRY)?;
    palette.get(base..base + PALETTE_ENTRY)
}

/// 单个 section 的瓦片网格：不透明在前（X/Y/Z 三轴），半透明追加在后（三轴）。
/// `origin` 是 section 的世界坐标最小值；`solid` 按世界坐标判断某体素是否固体
/// （调用方负责跨 section 查询；越界/未加载当空气）。
pub fn build_section_mesh(
    section: &SectionData,
    palette: &[u8],
    origin: [i32; 3],
    solid: &dyn Fn(i32, i32, i32) -> bool,
    out: &mut Vec<TileVertex>,
) -> [[u32; 2]; 6] {
    out.clear();
    let mut ranges = [[0u32; 2]; 6];
    let mut translucent: Vec<TileVertex> = Vec::new();

    for (axis, faces) in AXIS_FACES.iter().enumerate() {
        let start = out.len();
        let start_t = translucent.len();
        for &face in faces {
            let off = FACE_OFFSET[face];
            let shade = FACE_SHADE[face];
            let normal = face / 2;
            let [u_axis, v_axis] = UV_AXES[face];
            for slice in 0..16i32 {
                let mut mask = [0u32; 256];
                let mut has_face = false;
                for vv in 0..16usize {
                    for uu in 0..16usize {
                        let mut local = [0i32; 3];
                        local[normal] = slice;
                        local[u_axis] = uu as i32;
                        local[v_axis] = vv as i32;
                        let idx = ((local[1] as usize) * 16 + local[2] as usize) * 16
                            + local[0] as usize;
                        let voxel = section.voxels[idx];
                        let id = (voxel & 0xFFFF) as usize;
                        if id == 0 {
                            continue;
                        }
                        let (x, y, z) = (
                            origin[0] + local[0],
                            origin[1] + local[1],
                            origin[2] + local[2],
                        );
                        if solid(x + off[0], y + off[1], z + off[2]) {
                            continue;
                        }
                        let Some(entry) = palette_entry(palette, id) else {
                            continue;
                        };
                        let tile = i16::from_le_bytes([entry[face * 2], entry[face * 2 + 1]]);
                        if tile < 0 {
                            continue;
                        }
                        mask[vv * 16 + uu] = voxel;
                        has_face = true;
                    }
                }
                if !has_face {
                    continue;
                }
                let mut visited = [false; 256];
                for row0 in 0..16usize {
                    for col0 in 0..16usize {
                        let i0 = row0 * 16 + col0;
                        if mask[i0] == 0 || visited[i0] {
                            continue;
                        }
                        let key = mask[i0];
                        let mut w = 1usize;
                        while col0 + w < 16 {
                            let i = row0 * 16 + col0 + w;
                            if visited[i] || mask[i] != key {
                                break;
                            }
                            w += 1;
                        }
                        let mut h = 1usize;
                        while row0 + h < 16 {
                            let mut same = true;
                            for dx in 0..w {
                                let i = (row0 + h) * 16 + col0 + dx;
                                if visited[i] || mask[i] != key {
                                    same = false;
                                    break;
                                }
                            }
                            if !same {
                                break;
                            }
                            h += 1;
                        }
                        for dy in 0..h {
                            for dx in 0..w {
                                visited[(row0 + dy) * 16 + col0 + dx] = true;
                            }
                        }
                        let id = (key & 0xFFFF) as usize;
                        let Some(entry) = palette_entry(palette, id) else {
                            continue;
                        };
                        let tile = i16::from_le_bytes([entry[face * 2], entry[face * 2 + 1]]);
                        if tile < 0 {
                            continue;
                        }
                        let tile = tile as usize;
                        let tile_u = (tile % TILES_PER_ROW) as f32 * TILE_UV;
                        let tile_v = (tile / TILES_PER_ROW) as f32 * TILE_UV;
                        let tint = u32::from_le_bytes([entry[12], entry[13], entry[14], entry[15]]);
                        let (tr, tg, tb) = if tint == 0 || tint == 0xFFFF_FFFF {
                            (1.0f32, 1.0f32, 1.0f32)
                        } else {
                            (
                                ((tint >> 16) & 0xFF) as f32 / 255.0,
                                ((tint >> 8) & 0xFF) as f32 / 255.0,
                                (tint & 0xFF) as f32 / 255.0,
                            )
                        };
                        let light = ((key >> 16) & 0xFF) as u8;
                        let sky = ((light >> 4) & 0xF) as f32 / 15.0;
                        let block = (light & 0xF) as f32 / 15.0;
                        let bright = (0.05 + 0.95 * sky.max(block)) * shade;
                        let color = [tr * bright, tg * bright, tb * bright];
                        let mut base = [0i32; 3];
                        base[normal] = slice;
                        base[u_axis] = col0 as i32;
                        base[v_axis] = row0 as i32;
                        let corners = &FACE_CORNERS[face];
                        let verts: [TileVertex; 4] = std::array::from_fn(|i| {
                            let (local, uv) = corners[i];
                            let mut lp = [0i32; 3];
                            lp[normal] = local[normal];
                            lp[u_axis] = local[u_axis] * w as i32;
                            lp[v_axis] = local[v_axis] * h as i32;
                            TileVertex {
                                pos: [
                                    (origin[0] + base[0] + lp[0]) as f32,
                                    (origin[1] + base[1] + lp[1]) as f32,
                                    (origin[2] + base[2] + lp[2]) as f32,
                                ],
                                uv: [uv[0] * w as f32, uv[1] * h as f32],
                                tile: [tile_u, tile_v],
                                color,
                            }
                        });
                        let target = if entry[16] != 0 {
                            &mut translucent
                        } else {
                            &mut *out
                        };
                        target.push(verts[0]);
                        target.push(verts[1]);
                        target.push(verts[2]);
                        target.push(verts[0]);
                        target.push(verts[2]);
                        target.push(verts[3]);
                    }
                }
            }
        }
        ranges[axis] = [start as u32, (out.len() - start) as u32];
        ranges[3 + axis] = [start_t as u32, (translucent.len() - start_t) as u32];
    }
    let base = out.len() as u32;
    for r in ranges[3..6].iter_mut() {
        r[0] += base;
    }
    out.append(&mut translucent);
    ranges
}

// ---------------------------------------------------------------------------
// 相机矩阵（与 lodrender 一致）
// ---------------------------------------------------------------------------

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

/// 由相机参数构建列主序 view-projection（NDC z ∈ [0,1]）。
pub fn view_projection(params: &FrameParams) -> [f32; 16] {
    let (sy, cy) = params.yaw.sin_cos();
    let (sp, cp) = params.pitch.sin_cos();
    let f = [-sy * cp, sp, cy * cp];
    let r_raw = [-f[2], 0.0, f[0]];
    let rl = (r_raw[0] * r_raw[0] + r_raw[2] * r_raw[2]).sqrt().max(1e-6);
    let r = [r_raw[0] / rl, 0.0, r_raw[2] / rl];
    let u = [
        r[1] * f[2] - r[2] * f[1],
        r[2] * f[0] - r[0] * f[2],
        r[0] * f[1] - r[1] * f[0],
    ];
    let eye = [params.x, params.y, params.z];
    let dot = |a: [f32; 3], b: [f32; 3]| a[0] * b[0] + a[1] * b[1] + a[2] * b[2];

    let v: [f32; 16] = [
        r[0], u[0], -f[0], 0.0,
        r[1], u[1], -f[1], 0.0,
        r[2], u[2], -f[2], 0.0,
        -dot(r, eye), -dot(u, eye), dot(f, eye), 1.0,
    ];

    let aspect = if params.h > 0 { params.w as f32 / params.h as f32 } else { 1.0 };
    let t = (VERTICAL_FOV * 0.5).tan();
    let ff = 1.0 / t;
    let p: [f32; 16] = [
        ff / aspect, 0.0, 0.0, 0.0,
        0.0, ff, 0.0, 0.0,
        0.0, 0.0, FAR / (NEAR - FAR), -1.0,
        0.0, 0.0, (NEAR * FAR) / (NEAR - FAR), 0.0,
    ];

    mul4(&p, &v)
}

// ---------------------------------------------------------------------------
// WGSL → SPIR-V（naga）
// ---------------------------------------------------------------------------

/// 瓦片着色器：MVP 变换 + 图集采样（alpha cutout 丢弃）。
pub const SHADER: &str = r#"
struct Globals {
    mvp: mat4x4<f32>,
    eye: vec4<f32>,
    fog: vec4<f32>,
    fog_color: vec4<f32>,
};
@group(0) @binding(0) var<uniform> globals: Globals;
@group(0) @binding(1) var atlas_tex: texture_2d<f32>;
@group(0) @binding(2) var atlas_sampler: sampler;

struct Vin {
    @location(0) pos: vec3<f32>,
    @location(1) uv: vec2<f32>,
    @location(2) tile: vec2<f32>,
    @location(3) color: vec3<f32>,
};

struct Vout {
    @builtin(position) clip: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) tile: vec2<f32>,
    @location(2) color: vec3<f32>,
    @location(3) world: vec3<f32>,
};

const TILE_UV: f32 = 16.0 / 1024.0;

@vertex
fn vs_main(in: Vin) -> Vout {
    var out: Vout;
    out.clip = globals.mvp * vec4<f32>(in.pos, 1.0);
    out.uv = in.uv;
    out.tile = in.tile;
    out.color = in.color;
    out.world = in.pos;
    return out;
}

@fragment
fn fs_main(in: Vout) -> @location(0) vec4<f32> {
    let atlas_uv = in.tile + fract(in.uv) * TILE_UV;
    let c = textureSample(atlas_tex, atlas_sampler, atlas_uv);
    if (c.a < 0.1) {
        discard;
    }
    let dist = length(in.world - globals.eye.xyz);
    let denom = max(globals.fog.y - globals.fog.x, 0.001);
    let f = clamp((dist - globals.fog.x) / denom, 0.0, 1.0);
    let rgb = mix(c.rgb * in.color, globals.fog_color.rgb, f);
    return vec4<f32>(rgb, c.a);
}
"#;

/// UBO 里的 f32 个数：mvp(16) + eye(4) + fog(4) + fog_color(4)。
pub const GLOBALS_FLOATS: usize = 28;
pub const GLOBALS_BYTES: usize = GLOBALS_FLOATS * 4;

/// 组装 Globals UBO：mvp + 相机位置 + 雾参数 + 雾色。
pub fn pack_globals(
    mvp: &[f32; 16],
    eye: [f32; 3],
    fog_start: f32,
    fog_end: f32,
    fog_color: [f32; 3],
) -> [f32; GLOBALS_FLOATS] {
    let mut out = [0f32; GLOBALS_FLOATS];
    out[0..16].copy_from_slice(mvp);
    out[16] = eye[0];
    out[17] = eye[1];
    out[18] = eye[2];
    out[20] = fog_start;
    out[21] = fog_end;
    out[24] = fog_color[0];
    out[25] = fog_color[1];
    out[26] = fog_color[2];
    out
}

/// 线着色器：选中方块框 + 实体包围盒（顶点色，无贴图、无雾）。
pub const LINE_SHADER: &str = r#"
struct Globals {
    mvp: mat4x4<f32>,
    eye: vec4<f32>,
    fog: vec4<f32>,
    fog_color: vec4<f32>,
};
@group(0) @binding(0) var<uniform> globals: Globals;

struct Vin {
    @location(0) pos: vec3<f32>,
    @location(1) color: vec3<f32>,
};

struct Vout {
    @builtin(position) clip: vec4<f32>,
    @location(0) color: vec3<f32>,
};

@vertex
fn vs_main(in: Vin) -> Vout {
    var out: Vout;
    out.clip = globals.mvp * vec4<f32>(in.pos, 1.0);
    out.color = in.color;
    return out;
}

@fragment
fn fs_main(in: Vout) -> @location(0) vec4<f32> {
    return vec4<f32>(in.color, 1.0);
}
"#;

/// UI 着色器：顶点直接给裁剪空间坐标（天空渐变四边形 + 准星）。
pub const UI_SHADER: &str = r#"
struct Vin {
    @location(0) pos: vec3<f32>,
    @location(1) color: vec3<f32>,
};

struct Vout {
    @builtin(position) clip: vec4<f32>,
    @location(0) color: vec3<f32>,
};

@vertex
fn vs_main(in: Vin) -> Vout {
    var out: Vout;
    out.clip = vec4<f32>(in.pos.x, in.pos.y, 0.0, 1.0);
    out.color = in.color;
    return out;
}

@fragment
fn fs_main(in: Vout) -> @location(0) vec4<f32> {
    return vec4<f32>(in.color, 1.0);
}
"#;

/// UI 顶点数：6（全屏渐变两三角）+ 4（准星两条线）。
pub const UI_SKY_VERTS: usize = 6;
pub const UI_CROSS_VERTS: usize = 4;
pub const UI_VERTS: usize = UI_SKY_VERTS + UI_CROSS_VERTS;

/// 组装 UI 顶点：先天空渐变（下=地平线色，上=天顶色），后屏幕准星。
pub fn build_ui_vertices(
    zenith: [f32; 3],
    horizon: [f32; 3],
    width: u32,
    height: u32,
    out: &mut Vec<LineVertex>,
) {
    out.clear();
    let b = LineVertex { pos: [0.0, 0.0, 0.0], color: horizon };
    let t = LineVertex { pos: [0.0, 0.0, 0.0], color: zenith };
    let mut push = |x: f32, y: f32, c: LineVertex| {
        out.push(LineVertex { pos: [x, y, 0.0], color: c.color });
    };
    // 两个三角形铺满 [-1,1]^2
    push(-1.0, -1.0, b);
    push(1.0, -1.0, b);
    push(1.0, 1.0, t);
    push(-1.0, -1.0, b);
    push(1.0, 1.0, t);
    push(-1.0, 1.0, t);
    // 准星（屏幕空间等长：y 方向按 width/height 缩放）
    let s = 0.012f32;
    let k = if height > 0 { width as f32 / height as f32 } else { 1.0 };
    let c = [1.0f32, 1.0, 1.0];
    out.push(LineVertex { pos: [-s, 0.0, 0.0], color: c });
    out.push(LineVertex { pos: [s, 0.0, 0.0], color: c });
    out.push(LineVertex { pos: [0.0, -s * k, 0.0], color: c });
    out.push(LineVertex { pos: [0.0, s * k, 0.0], color: c });
}

#[repr(C)]
#[derive(Clone, Copy)]
pub struct LineVertex {
    pub pos: [f32; 3],
    pub color: [f32; 3],
}

const BOX_EDGES: [(usize, usize); 12] = [
    (0, 1), (2, 3), (4, 5), (6, 7),
    (0, 2), (1, 3), (4, 6), (5, 7),
    (0, 4), (1, 5), (2, 6), (3, 7),
];

fn push_box(out: &mut Vec<LineVertex>, min: [f32; 3], max: [f32; 3], color: [f32; 3]) {
    let c = [
        [min[0], min[1], min[2]],
        [max[0], min[1], min[2]],
        [min[0], max[1], min[2]],
        [max[0], max[1], min[2]],
        [min[0], min[1], max[2]],
        [max[0], min[1], max[2]],
        [min[0], max[1], max[2]],
        [max[0], max[1], max[2]],
    ];
    for (a, b) in BOX_EDGES {
        out.push(LineVertex { pos: c[a], color });
        out.push(LineVertex { pos: c[b], color });
    }
}

/// 解析 kind=5 彩色盒记录：`[count u32][9 f32 × count]`（bbox 6 + rgb 3）。
pub fn parse_colored_boxes(payload: &[u8]) -> Vec<[f32; 9]> {
    if payload.len() < 4 {
        return Vec::new();
    }
    let count = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]) as usize;
    let count = count.min((payload.len() - 4) / 36).min(MAX_COLORED_BOXES);
    (0..count)
        .map(|i| {
            let base = 4 + i * 36;
            std::array::from_fn(|k| {
                let o = base + k * 4;
                f32::from_le_bytes([payload[o], payload[o + 1], payload[o + 2], payload[o + 3]])
            })
        })
        .collect()
}

/// 实体包围盒（白线）+ 选中方块框（黑线，略放大避免 z-fighting）。
pub fn build_line_vertices(boxes: &[[f32; 6]], outline: Option<[i32; 3]>, out: &mut Vec<LineVertex>) {
    out.clear();
    for b in boxes {
        push_box(out, [b[0], b[1], b[2]], [b[3], b[4], b[5]], [0.95, 0.95, 0.95]);
    }
    if let Some(p) = outline {
        let (x, y, z) = (p[0] as f32, p[1] as f32, p[2] as f32);
        let e = 0.002;
        push_box(
            out,
            [x - e, y - e, z - e],
            [x + 1.0 + e, y + 1.0 + e, z + 1.0 + e],
            [0.0, 0.0, 0.0],
        );
    }
}

/// GUI 顶点（32 B）：GUI 像素坐标 pos + uv + rgba。
#[repr(C)]
#[derive(Clone, Copy)]
pub struct GuiVertex {
    pub pos: [f32; 2],
    pub uv: [f32; 2],
    pub color: [f32; 4],
}

/// GUI 绘制批次：一段连续顶点 + 纹理槽 + 裁剪矩形（GUI 坐标，全 -1 表示不裁剪）。
#[derive(Clone, Copy)]
pub struct GuiDraw {
    pub first_vertex: u32,
    pub vertex_count: u32,
    pub texture_slot: i32,
    pub scissor: [i32; 4],
}

/// 解析 kind=6 GUI 记录：`[vertexCount u32][drawCount u32][vertices][draws]`。
pub fn parse_gui(payload: &[u8]) -> (Vec<GuiVertex>, Vec<GuiDraw>) {
    if payload.len() < 8 {
        return (Vec::new(), Vec::new());
    }
    let vc = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]) as usize;
    let dc = u32::from_le_bytes([payload[4], payload[5], payload[6], payload[7]]) as usize;
    let mut vertices = Vec::with_capacity(vc);
    let vbase = 8;
    for i in 0..vc {
        let o = vbase + i * GUI_VERTEX_BYTES as usize;
        let f = |off: usize| {
            f32::from_le_bytes([payload[o + off], payload[o + off + 1], payload[o + off + 2], payload[o + off + 3]])
        };
        vertices.push(GuiVertex {
            pos: [f(0), f(4)],
            uv: [f(8), f(12)],
            color: [f(16), f(20), f(24), f(28)],
        });
    }
    let dbase = vbase + vc * GUI_VERTEX_BYTES as usize;
    let mut draws = Vec::with_capacity(dc);
    for i in 0..dc {
        let o = dbase + i * GUI_DRAW_BYTES;
        let u = |off: usize| u32::from_le_bytes([payload[o + off], payload[o + off + 1], payload[o + off + 2], payload[o + off + 3]]) as i32;
        draws.push(GuiDraw {
            first_vertex: u(0) as u32,
            vertex_count: u(4) as u32,
            texture_slot: u(8),
            scissor: [u(12), u(16), u(20), u(24)],
        });
    }
    (vertices, draws)
}

/// GUI 着色器：GUI 像素坐标 → NDC；贴图采样 + 顶点 RGBA 相乘（alpha 混合）。
pub const GUI_SHADER: &str = r#"
struct GuiGlobals { size: vec4<f32> };
@group(0) @binding(0) var<uniform> globals: GuiGlobals;
@group(0) @binding(1) var gui_tex: texture_2d<f32>;
@group(0) @binding(2) var gui_smp: sampler;

struct Vin {
    @location(0) pos: vec2<f32>,
    @location(1) uv: vec2<f32>,
    @location(2) color: vec4<f32>,
};

struct Vout {
    @builtin(position) clip: vec4<f32>,
    @location(0) uv: vec2<f32>,
    @location(1) color: vec4<f32>,
};

@vertex
fn vs_main(in: Vin) -> Vout {
    var out: Vout;
    out.clip = vec4<f32>(
        in.pos.x / globals.size.x * 2.0 - 1.0,
        1.0 - in.pos.y / globals.size.y * 2.0,
        0.0,
        1.0,
    );
    out.uv = in.uv;
    out.color = in.color;
    return out;
}

@fragment
fn fs_main(in: Vout) -> @location(0) vec4<f32> {
    let c = textureSample(gui_tex, gui_smp, in.uv);
    return vec4<f32>(c.rgb * in.color.rgb, c.a * in.color.a);
}
"#;

/// GUI 着色器（像素坐标 + 贴图）。
pub fn compile_gui_shader() -> Result<(Vec<u32>, Vec<u32>), String> {
    compile_wgsl(GUI_SHADER)
}

/// 相机右/上方向（世界空间单位向量，用于粒子 billboard）。
pub fn camera_axes(params: &FrameParams) -> ([f32; 3], [f32; 3]) {
    let (sy, cy) = params.yaw.sin_cos();
    let (sp, cp) = params.pitch.sin_cos();
    let f = [-sy * cp, sp, cy * cp];
    let r_raw = [-f[2], 0.0, f[0]];
    let rl = (r_raw[0] * r_raw[0] + r_raw[2] * r_raw[2]).sqrt().max(1e-6);
    let r = [r_raw[0] / rl, 0.0, r_raw[2] / rl];
    let u = [
        r[1] * f[2] - r[2] * f[1],
        r[2] * f[0] - r[0] * f[2],
        r[0] * f[1] - r[1] * f[0],
    ];
    (r, u)
}

/// 粒子 billboard：每颗一个面向相机的彩色方片（6 顶点 / 2 三角形）。
pub fn build_particle_quads(
    colored: &[[f32; 9]],
    right: [f32; 3],
    up: [f32; 3],
    out: &mut Vec<LineVertex>,
) {
    out.clear();
    for b in colored {
        let cx = (b[0] + b[3]) * 0.5;
        let cy = (b[1] + b[4]) * 0.5;
        let cz = (b[2] + b[5]) * 0.5;
        let half = ((b[3] - b[0]).abs() * 0.5)
            .max((b[4] - b[1]).abs() * 0.5)
            .max((b[5] - b[2]).abs() * 0.5)
            .max(0.02);
        let color = [b[6], b[7], b[8]];
        let c = [cx, cy, cz];
        let corner = |sx: f32, sy: f32| -> [f32; 3] {
            [
                c[0] + right[0] * half * sx + up[0] * half * sy,
                c[1] + right[1] * half * sx + up[1] * half * sy,
                c[2] + right[2] * half * sx + up[2] * half * sy,
            ]
        };
        let v = [
            corner(-1.0, -1.0),
            corner(1.0, -1.0),
            corner(1.0, 1.0),
            corner(-1.0, 1.0),
        ];
        for i in [0usize, 1, 2, 0, 2, 3] {
            out.push(LineVertex { pos: v[i], color });
        }
    }
}

/// 解析 kind=4 实体记录：`[count u32][6 f32 × count]`（min xyz + max xyz，相对快照 origin）。
pub fn parse_entity_boxes(payload: &[u8]) -> Vec<[f32; 6]> {
    if payload.len() < 4 {
        return Vec::new();
    }
    let count = u32::from_le_bytes([payload[0], payload[1], payload[2], payload[3]]) as usize;
    let count = count.min((payload.len() - 4) / 24).min(MAX_BOXES);
    (0..count)
        .map(|i| {
            let base = 4 + i * 24;
            std::array::from_fn(|k| {
                let o = base + k * 4;
                f32::from_le_bytes([payload[o], payload[o + 1], payload[o + 2], payload[o + 3]])
            })
        })
        .collect()
}

/// 编译 WGSL 为（顶点, 片元）两份 SPIR-V。
pub fn compile_wgsl(src: &str) -> Result<(Vec<u32>, Vec<u32>), String> {
    use naga::back::spv;
    let module = naga::front::wgsl::parse_str(src)
        .map_err(|e| format!("wgsl parse: {e}"))?;
    let mut validator = naga::valid::Validator::new(
        naga::valid::ValidationFlags::all(),
        naga::valid::Capabilities::empty(),
    );
    let info = validator
        .validate(&module)
        .map_err(|e| format!("wgsl validate: {e}"))?;
    let options = spv::Options {
        lang_version: (1, 3),
        flags: spv::WriterFlags::FORCE_POINT_SIZE,
        fake_missing_bindings: true,
        capabilities: None,
        ..Default::default()
    };
    let vs = spv::write_vec(
        &module,
        &info,
        &options,
        Some(&spv::PipelineOptions {
            shader_stage: naga::ShaderStage::Vertex,
            entry_point: "vs_main".to_string(),
        }),
    )
    .map_err(|e| format!("spv vs: {e}"))?;
    let fs = spv::write_vec(
        &module,
        &info,
        &options,
        Some(&spv::PipelineOptions {
            shader_stage: naga::ShaderStage::Fragment,
            entry_point: "fs_main".to_string(),
        }),
    )
    .map_err(|e| format!("spv fs: {e}"))?;
    Ok((vs, fs))
}

/// 瓦片着色器（带贴图 + 雾）。
pub fn compile_shader() -> Result<(Vec<u32>, Vec<u32>), String> {
    compile_wgsl(SHADER)
}

/// 线着色器（选中框 / 实体包围盒）。
pub fn compile_line_shader() -> Result<(Vec<u32>, Vec<u32>), String> {
    compile_wgsl(LINE_SHADER)
}

/// UI 着色器（天空渐变 / 准星）。
pub fn compile_ui_shader() -> Result<(Vec<u32>, Vec<u32>), String> {
    compile_wgsl(UI_SHADER)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn decorations(words: &[u32], decoration: u32) -> Vec<u32> {
        let mut out = Vec::new();
        let mut i = 5;
        while i < words.len() {
            let wc = (words[i] >> 16) as usize;
            let op = words[i] & 0xFFFF;
            if wc == 0 {
                break;
            }
            if op == 71 && wc == 4 && words[i + 2] == decoration {
                out.push(words[i + 3]);
            }
            i += wc;
        }
        out
    }

    #[test]
    fn compiles_wgsl_to_spirv() {
        let (vs, fs) = compile_shader().expect("shader compile");
        assert_eq!(vs[0], 0x0723_0203);
        assert_eq!(fs[0], 0x0723_0203);
        // vs: UBO 在 binding 0；fs: 采样图 binding 1、采样器 binding 2，均 set 0
        assert_eq!(decorations(&vs, 33), vec![0]);
        // fs 也要读 globals（雾），所以有 0/1/2 三个 binding
        let fs_bindings = decorations(&fs, 33);
        assert!(fs_bindings.contains(&1) && fs_bindings.contains(&2), "{fs_bindings:?}");
        assert!(decorations(&vs, 34).iter().all(|&s| s == 0));
        assert!(decorations(&fs, 34).iter().all(|&s| s == 0));
    }

    #[test]
    fn splits_translucent_layer() {
        let mut world = WorldState::new();
        let mut palette = vec![0u8; PALETTE_ENTRY * 2];
        palette[PALETTE_ENTRY + 16] = 1; // id 1 → layer = 1（半透明）
        world.apply_palette(&palette);
        let mut voxels = vec![0u32; SECTION_VOXELS];
        for v in voxels.iter_mut() {
            *v = 1;
        }
        let payload: Vec<u8> = voxels.iter().flat_map(|v| v.to_le_bytes()).collect();
        world.apply_section(0, &payload);
        let mut out = Vec::new();
        let ranges = build_tile_mesh(&world, &mut out);
        let opaque: u32 = ranges[0..3].iter().map(|r| r[1]).sum();
        let translucent: u32 = ranges[3..6].iter().map(|r| r[1]).sum();
        assert_eq!(opaque, 0);
        assert_eq!(translucent as usize, out.len());
        assert_eq!(translucent as usize, 6 * 256 * 6);
    }

    #[test]
    fn builds_simple_tile_mesh() {
        let mut world = WorldState::new();
        world.apply_palette(&vec![0u8; PALETTE_ENTRY * 2]);
        let mut voxels = vec![0u32; SECTION_VOXELS];
        for v in voxels.iter_mut() {
            *v = 1;
        }
        let payload: Vec<u8> = voxels.iter().flat_map(|v| v.to_le_bytes()).collect();
        world.apply_section(0, &payload);
        let mut out = Vec::new();
        let ranges = build_tile_mesh(&world, &mut out);
        let total: u32 = ranges.iter().map(|r| r[1]).sum();
        assert_eq!(total as usize, out.len());
        // 单个 16³ 方块包围盒：6 面 × 256 面 × 6 顶点
        assert_eq!(total as usize, 6 * 256 * 6);
    }

    #[test]
    fn compiles_line_shader_and_builds_boxes() {
        let (_vs, _fs) = compile_line_shader().expect("line shader compile");
        let mut payload = Vec::new();
        payload.extend_from_slice(&1u32.to_le_bytes());
        for v in [0.0f32, 0.0, 0.0, 1.0, 2.0, 3.0] {
            payload.extend_from_slice(&v.to_le_bytes());
        }
        let boxes = parse_entity_boxes(&payload);
        assert_eq!(boxes.len(), 1);
        assert_eq!(boxes[0][4], 2.0);
        let mut out = Vec::new();
        build_line_vertices(&boxes, Some([4, 5, 6]), &mut out);
        assert_eq!(out.len(), 24 + 24);
    }

    #[test]
    fn builds_section_mesh_and_parses_abs_record() {
        let mut payload = Vec::new();
        payload.extend_from_slice(&2i32.to_le_bytes());
        payload.extend_from_slice(&3i32.to_le_bytes());
        payload.extend_from_slice(&(-1i32).to_le_bytes());
        for _ in 0..SECTION_VOXELS {
            payload.extend_from_slice(&1u32.to_le_bytes());
        }
        let mut rec = Vec::new();
        rec.extend_from_slice(&KIND_SECTION_ABS.to_le_bytes());
        rec.extend_from_slice(&0u32.to_le_bytes());
        rec.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        rec.extend_from_slice(&0u32.to_le_bytes());
        rec.extend_from_slice(&payload);
        match parse_record(&rec) {
            Some(Record::SectionAbs { sx, sy, sz, payload }) => {
                let data = SectionData::from_payload(payload);
                let palette = vec![0u8; PALETTE_ENTRY * 2];
                let mut out = Vec::new();
                let ranges = build_section_mesh(&data, &palette, [sx * 16, sy * 16, sz * 16], &|x, y, z| {
                    x >= sx * 16 && x < sx * 16 + 16
                        && y >= sy * 16 && y < sy * 16 + 16
                        && z >= sz * 16 && z < sz * 16 + 16
                }, &mut out);
                let total: u32 = ranges.iter().map(|r| r[1]).sum();
                assert_eq!(total as usize, 6 * 6);
                assert_eq!(total as usize, out.len());
                assert_eq!(out[0].pos[0].floor() as i32 >= 32, true);
            }
            _ => panic!("expected abs section record"),
        }
    }

    #[test]
    fn parses_lod_record_and_builds_mesh() {
        let samples = 2u32;
        let mut payload = Vec::new();
        payload.extend_from_slice(&2i32.to_le_bytes());
        payload.extend_from_slice(&128i64.to_le_bytes());
        payload.extend_from_slice(&(-64i64).to_le_bytes());
        payload.extend_from_slice(&samples.to_le_bytes());
        for height in [10i16, 11, 12, 13] {
            payload.extend_from_slice(&height.to_le_bytes());
        }
        for color in [0xff336699u32; 4] {
            payload.extend_from_slice(&color.to_le_bytes());
        }
        let mut record = Vec::new();
        record.extend_from_slice(&KIND_LOD.to_le_bytes());
        record.extend_from_slice(&0u32.to_le_bytes());
        record.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        record.extend_from_slice(&0u32.to_le_bytes());
        record.extend_from_slice(&payload);
        match parse_record(&record) {
            Some(Record::Lod { level, origin_x, origin_z, samples, heights, colors }) => {
                let data = LodData::from_bytes(level, origin_x, origin_z, samples, heights, colors);
                let mut mesh = Vec::new();
                build_lod_mesh(&data, &mut mesh);
                assert_eq!(mesh.len(), 6);
                assert_eq!(mesh[0].pos, [128.0, 10.0, -64.0]);
                assert_eq!(mesh[0].color, [0.2, 0.4, 0.6]);
            }
            _ => panic!("expected lod record"),
        }
        let mut remove = Vec::new();
        remove.extend_from_slice(&KIND_LOD_REMOVE.to_le_bytes());
        remove.extend_from_slice(&0u32.to_le_bytes());
        remove.extend_from_slice(&20u32.to_le_bytes());
        remove.extend_from_slice(&0u32.to_le_bytes());
        remove.extend_from_slice(&2i32.to_le_bytes());
        remove.extend_from_slice(&128i64.to_le_bytes());
        remove.extend_from_slice(&(-64i64).to_le_bytes());
        assert!(matches!(parse_record(&remove), Some(Record::LodRemove { .. })));
    }

    #[test]
    fn compiles_gui_shader_and_parses_gui() {
        let (_vs, _fs) = compile_gui_shader().expect("gui shader compile");
        let mut payload = Vec::new();
        payload.extend_from_slice(&4u32.to_le_bytes());
        payload.extend_from_slice(&1u32.to_le_bytes());
        for _ in 0..4 {
            for v in [1.0f32, 2.0, 0.0, 0.0, 1.0, 1.0, 1.0, 1.0] {
                payload.extend_from_slice(&v.to_le_bytes());
            }
        }
        let draw: [i32; 7] = [0, 4, 2, -1, -1, -1, -1];
        for v in draw {
            payload.extend_from_slice(&v.to_le_bytes());
        }
        match parse_record(&{
            let mut rec = Vec::new();
            rec.extend_from_slice(&KIND_GUI.to_le_bytes());
            rec.extend_from_slice(&0u32.to_le_bytes());
            rec.extend_from_slice(&(payload.len() as u32).to_le_bytes());
            rec.extend_from_slice(&0u32.to_le_bytes());
            rec.extend_from_slice(&payload);
            rec
        }) {
            Some(Record::Gui(p)) => {
                let (verts, draws) = parse_gui(p);
                assert_eq!(verts.len(), 4);
                assert_eq!(draws.len(), 1);
                assert_eq!(draws[0].texture_slot, 2);
                assert_eq!(verts[0].pos, [1.0, 2.0]);
            }
            _ => panic!("expected gui record"),
        }
    }

    #[test]
    fn builds_particle_quads() {
        let mut payload = Vec::new();
        payload.extend_from_slice(&1u32.to_le_bytes());
        for v in [0.0f32, 0.0, 0.0, 0.4, 0.8, 0.4, 1.0, 0.5, 0.2] {
            payload.extend_from_slice(&v.to_le_bytes());
        }
        let boxes = parse_colored_boxes(&payload);
        assert_eq!(boxes.len(), 1);
        let mut out = Vec::new();
        build_particle_quads(&boxes, [1.0, 0.0, 0.0], [0.0, 1.0, 0.0], &mut out);
        assert_eq!(out.len(), 6);
        assert_eq!(out[0].color, [1.0, 0.5, 0.2]);
    }

    #[test]
    fn parses_surface_and_samples_lod() {
        let mut payload = Vec::new();
        payload.extend_from_slice(&0i32.to_le_bytes());
        payload.extend_from_slice(&0i32.to_le_bytes());
        payload.extend_from_slice(&(-64i32).to_le_bytes());
        for i in 0..SURFACE_COUNT {
            payload.extend_from_slice(&(70i16 + (i % SURFACE_SIDE) as i16).to_le_bytes());
        }
        for _ in 0..SURFACE_COUNT {
            payload.extend_from_slice(&0xff336699u32.to_le_bytes());
        }
        let mut record = Vec::new();
        record.extend_from_slice(&KIND_SURFACE.to_le_bytes());
        record.extend_from_slice(&0u32.to_le_bytes());
        record.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        record.extend_from_slice(&0u32.to_le_bytes());
        record.extend_from_slice(&payload);
        let surface = match parse_record(&record) {
            Some(Record::Surface { chunk_x, chunk_z, min_y, heights, colors }) => {
                assert_eq!((chunk_x, chunk_z, min_y), (0, 0, -64));
                SurfaceChunk::from_bytes(chunk_x, chunk_z, min_y, heights, colors)
            }
            _ => panic!("expected surface record"),
        };
        assert_eq!(surface.sample(3, 0), (73, 0xff336699));
        let mut surfaces = HashMap::new();
        for chunk_x in 0..2 {
            for chunk_z in 0..2 {
                surfaces.insert([chunk_x, chunk_z], surface.clone());
            }
        }
        let lod = sample_lod_from_surface(0, 0, 0, &surfaces, -64).expect("lod");
        assert_eq!(lod.samples, LOD_SAMPLES);
        assert_eq!(lod.heights[0], 70);
        assert_eq!(lod.colors[0], 0xff336699);
        let keys = select_lod_keys(0.0, 0.0);
        assert!(!keys.is_empty());
        assert!(keys.contains(&[0, 0, 0]));
    }

    #[test]
    fn surface_negative_coordinates_and_removal() {
        let mut chunk = SurfaceChunk {
            heights: [-64; SURFACE_COUNT],
            colors: [0; SURFACE_COUNT],
        };
        chunk.heights[2 * SURFACE_SIDE + 15] = -7;
        chunk.colors[2 * SURFACE_SIDE + 15] = 0xff123456;
        let mut surfaces = HashMap::from([([-1, -2], chunk)]);
        assert_eq!(surface_sample(&surfaces, -1, -30, -64), (-7, 0xff123456, true));
        assert!(lod_node_intersects_chunk([0, -32, -32], -1, -2));
        assert!(!lod_node_intersects_chunk([0, 0, -32], -1, -2));

        let record = [12i32, 0, 8, 0, -1, -2].map(i32::to_le_bytes).concat();
        let Some(Record::SurfaceRemove { chunk_x, chunk_z }) = parse_record(&record) else {
            panic!("expected surface removal");
        };
        assert!(surfaces.remove(&[chunk_x, chunk_z]).is_some());
        assert_eq!(surface_sample(&surfaces, -1, -30, -64), (-64, 0, false));
        assert!(sample_lod_from_surface(0, -32, -32, &surfaces, -64).is_none());
    }

    #[test]
    fn removed_surface_does_not_leave_geometry_or_cliffs() {
        let chunk = SurfaceChunk { heights: [80; SURFACE_COUNT], colors: [0; SURFACE_COUNT] };
        let mut surfaces = HashMap::from([([0, 0], chunk.clone()), ([1, 0], chunk)]);
        let mut mesh = Vec::new();
        for width in [32, 16] {
            let lod = sample_lod_from_surface(0, 0, 0, &surfaces, -64).unwrap();
            build_lod_mesh(&lod, &mut mesh);
            assert_eq!(mesh.len(), (width - 1) * 15 * 6);
            assert!(mesh.iter().all(|v| v.pos[1] == 80.0 && v.pos[0] < width as f32));
            surfaces.remove(&[1, 0]);
        }
    }

    #[test]
    fn rejects_invalid_surface_lengths() {
        for (kind, size) in [(11u32, 1548usize), (12, 8)] {
            let mut record = vec![0u8; RECORD_HEADER + size + 1];
            record[..4].copy_from_slice(&kind.to_le_bytes());
            record[8..12].copy_from_slice(&(size as u32).to_le_bytes());
            assert!(parse_record(&record[..RECORD_HEADER + size]).is_some());
            assert!(parse_record(&record[..RECORD_HEADER + size - 1]).is_none());
            for len in [size - 1, size + 1] {
                record[8..12].copy_from_slice(&(len as u32).to_le_bytes());
                assert!(parse_record(&record).is_none());
            }
        }
    }

    #[test]
    fn compiles_ui_shader_and_builds_ui() {
        let (_vs, _fs) = compile_ui_shader().expect("ui shader compile");
        let mut out = Vec::new();
        build_ui_vertices([0.3, 0.5, 0.9], [0.7, 0.8, 1.0], 1190, 561, &mut out);
        assert_eq!(out.len(), UI_VERTS);
    }
}
