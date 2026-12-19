//! 零拷贝上传环（与 JVM 共享）+ 瓦片世界状态。
//!
//! `liblodrender.so` 加载进 Minecraft JVM，Java 与 Rust 同地址空间：ring 在此分配，Java 直接写。
//! 记录类型（与 Java `RustFramePipeline` 对齐，16 字节头 `[kind u32][index u32][payloadBytes u32][reserved u32]`）：
//! - kind 1：16³ section 体素载荷（`id | (light << 16)`，u32，0 = 空气）
//! - kind 2：调色板表（20 字节/项：6×u16 瓦片编号 + u32 tint + u8 layer）
//! - kind 3：图集（1024² RGBA，16×16 瓦片 → `tile % 64, tile / 64`）
//!
//! 「瓦片」思路：调色板每项给 6 个面的瓦片编号（pattern table = 1024² 图集），
//! 32³ 体素网格就是 nametable；渲染时按面从图集取样。

use std::collections::VecDeque;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, Mutex};

/// 体素网格边长（与 Java 侧 `RustFramePipeline.GRID` 一致）。
pub const GRID: u32 = 32;
/// 体素总数（32³）。
pub const GRID_VOXELS: usize = (GRID * GRID * GRID) as usize;
/// section 边长（与 Java 侧 `WorldSectionDirty.SECTION` 一致）。
pub const SECTION: u32 = 16;
/// 每个 section 的体素数（16³）。
pub const SECTION_VOXELS: usize = (SECTION * SECTION * SECTION) as usize;
/// 每条记录的头部字节数：kind + index + payloadBytes + reserved。
const RECORD_HEADER: usize = 16;
/// section 记录的 payload 字节数：每体素一个 u32。
pub const SECTION_PAYLOAD: usize = SECTION_VOXELS * 4;
/// section 记录类型：打包体素 section。
const KIND_VOXEL_SECTION: u32 = 1;
/// 调色板记录类型。
const KIND_PALETTE: u32 = 2;
/// 图集记录类型。
const KIND_ATLAS: u32 = 3;
/// 32³ 网格里的 section 总数（(32/16)³ = 8）。
const SECTION_COUNT: u32 = (GRID / SECTION) * (GRID / SECTION) * (GRID / SECTION);
/// 图集边长（块纹理图集，1024×1024）。
pub const ATLAS_SIZE: u32 = 1024;
/// 图集字节数（RGBA）。
pub const ATLAS_BYTES: usize = (ATLAS_SIZE * ATLAS_SIZE * 4) as usize;
/// 调色板单项字节数：6×u16 瓦片 + u32 tint + u8 layer + 3 字节填充。
pub const PALETTE_ENTRY: usize = 20;
/// 调色板最多项数。
const MAX_PALETTE_ENTRIES: usize = 4096;

pub struct UploadRing {
    data: Box<[u8]>,
    capacity: usize,
    pending: Mutex<VecDeque<(usize, usize)>>,
    wake: Condvar,
    consumed: AtomicU64,
    closed: AtomicBool,
}

impl UploadRing {
    pub fn new(bytes: u64) -> Result<Self, ()> {
        let capacity = usize::try_from(bytes).map_err(|_| ())?;
        if capacity == 0 {
            return Err(());
        }
        Ok(Self {
            data: vec![0u8; capacity].into_boxed_slice(),
            capacity,
            pending: Mutex::new(VecDeque::new()),
            wake: Condvar::new(),
            consumed: AtomicU64::new(0),
            closed: AtomicBool::new(false),
        })
    }

    pub fn data_ptr(&self) -> *const u8 {
        self.data.as_ptr()
    }

    pub fn capacity(&self) -> usize {
        self.capacity
    }

    pub fn publish(&self, offset: usize, len: usize) {
        if len == 0 || offset.checked_add(len).map_or(true, |end| end > self.capacity) {
            return;
        }
        self.pending
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .push_back((offset, len));
        self.wake.notify_one();
    }

    pub fn consumed_cursor(&self) -> u64 {
        self.consumed.load(Ordering::Acquire)
    }

    pub fn take_segments(&self) -> Vec<(usize, usize)> {
        let mut queue = self.pending.lock().unwrap_or_else(|e| e.into_inner());
        while queue.is_empty() && !self.closed.load(Ordering::Acquire) {
            queue = self.wake.wait(queue).unwrap_or_else(|e| e.into_inner());
        }
        queue.drain(..).collect()
    }

    pub fn read(&self, offset: usize, len: usize) -> &[u8] {
        let start = offset.min(self.capacity);
        let end = start.saturating_add(len).min(self.capacity);
        &self.data[start..end]
    }

    pub fn advance_consumed(&self, len: usize) {
        self.consumed.fetch_add(len as u64, Ordering::Release);
    }

    pub fn close(&self) {
        self.closed.store(true, Ordering::Release);
        self.wake.notify_all();
    }
}

/// 一条已解析的 ring 记录。
pub enum Record<'a> {
    Section { index: u32, payload: &'a [u8] },
    Palette(&'a [u8]),
    Atlas(&'a [u8]),
}

/// 解析一条 ring 记录；非法记录返回 None。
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
            if payload_len % PALETTE_ENTRY == 0 && payload_len <= MAX_PALETTE_ENTRIES * PALETTE_ENTRY {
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
        _ => None,
    }
}

/// 32³ 体素世界状态（上传线程写、渲染线程读）。
pub struct WorldState {
    /// 体素：`palette_id | (light << 16)`，0 = 空气。索引 `(y*32 + z)*32 + x`。
    pub voxels: Box<[u32; GRID_VOXELS]>,
    /// 调色板：20 字节/项。
    pub palette: Vec<u8>,
    /// 自上次构建瓦片网格后是否有更新。
    pub dirty: bool,
}

impl WorldState {
    pub fn new() -> Self {
        Self {
            voxels: Box::new([0u32; GRID_VOXELS]),
            palette: Vec::new(),
            dirty: true,
        }
    }

    /// 写入一个 16³ section。
    ///
    /// 载荷内顺序为 `(ly*16 + lz)*16 + lx`（与 Java `writeSection` 的循环顺序一致），
    /// 这里按 section 坐标散列进全局 `(y*32 + z)*32 + x` 网格。
    pub fn apply_section(&mut self, index: u32, payload: &[u8]) {
        let per = GRID / SECTION; // 2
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
        self.dirty = true;
    }

    pub fn apply_palette(&mut self, payload: &[u8]) {
        self.palette.clear();
        self.palette.extend_from_slice(payload);
        self.dirty = true;
    }

    #[inline]
    pub fn solid(&self, x: i32, y: i32, z: i32) -> bool {
        if x < 0 || y < 0 || z < 0 || x >= GRID as i32 || y >= GRID as i32 || z >= GRID as i32 {
            return false;
        }
        (self.voxels[((y as usize) * GRID as usize + z as usize) * GRID as usize + x as usize] & 0xFFFF)
            != 0
    }

    #[inline]
    pub fn palette_entry(&self, id: usize) -> Option<&[u8]> {
        let base = id.checked_mul(PALETTE_ENTRY)?;
        self.palette.get(base..base + PALETTE_ENTRY)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn record(kind: u32, index: u32, payload: &[u8]) -> Vec<u8> {
        let mut out = Vec::with_capacity(RECORD_HEADER + payload.len());
        out.extend_from_slice(&kind.to_le_bytes());
        out.extend_from_slice(&index.to_le_bytes());
        out.extend_from_slice(&(payload.len() as u32).to_le_bytes());
        out.extend_from_slice(&0u32.to_le_bytes());
        out.extend_from_slice(payload);
        out
    }

    #[test]
    fn parses_section_record() {
        let payload = vec![0u8; SECTION_PAYLOAD];
        let data = record(KIND_VOXEL_SECTION, 3, &payload);
        match parse_record(&data) {
            Some(Record::Section { index, payload }) => {
                assert_eq!(index, 3);
                assert_eq!(payload.len(), SECTION_PAYLOAD);
            }
            _ => panic!("expected section record"),
        }
    }

    #[test]
    fn parses_palette_and_atlas() {
        let palette = vec![0u8; PALETTE_ENTRY * 2];
        assert!(matches!(parse_record(&record(KIND_PALETTE, 0, &palette)), Some(Record::Palette(_))));
        // 非 20 的倍数被拒绝
        assert!(parse_record(&record(KIND_PALETTE, 0, &vec![0u8; 7])).is_none());
        let atlas = vec![0u8; ATLAS_BYTES];
        assert!(matches!(parse_record(&record(KIND_ATLAS, 0, &atlas)), Some(Record::Atlas(_))));
        assert!(parse_record(&record(KIND_ATLAS, 0, &vec![0u8; 16])).is_none());
    }

    #[test]
    fn rejects_bad_records() {
        assert!(parse_record(&[]).is_none());
        let mut data = record(KIND_VOXEL_SECTION, 0, &vec![0u8; SECTION_PAYLOAD]);
        data[0] = 9;
        assert!(parse_record(&data).is_none());
        let data = record(KIND_VOXEL_SECTION, SECTION_COUNT, &vec![0u8; SECTION_PAYLOAD]);
        assert!(parse_record(&data).is_none());
    }

    #[test]
    fn section_scatter_matches_global_layout() {
        let mut st = WorldState::new();
        // section 索引 (sx=1, sz=0, sy=0) → index = 1
        let mut payload = vec![0u8; SECTION_PAYLOAD];
        payload[0..4].copy_from_slice(&7u32.to_le_bytes()); // 局部 (lx=0, ly=0, lz=0)
        st.apply_section(1, &payload);
        // 全局坐标 (16, 0, 0) → idx = (0*32 + 0)*32 + 16 = 16
        assert_eq!(st.voxels[16], 7);
        assert!(st.solid(16, 0, 0));
        assert!(!st.solid(0, 0, 0));
    }
}
