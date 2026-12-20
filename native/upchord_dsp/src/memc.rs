//! Real-time Motion Estimation (MEMC) core for 60 fps video frame interpolation.
//!
//! Operates on downscaled 8-bit luma frames (typically 240x136) using 8x8 block
//! matching with spatial prediction, three-step refinement, and parabolic
//! sub-pixel estimation so subtle motion (~1 px at 1080p) is tracked smoothly.
//! On ARM64 (`aarch64`), the 8x8 SAD inner loop uses explicit NEON SIMD
//! (`vabd_u8` + `vaddw_u8` + `vaddvq_u16`); other ABIs (`armeabi-v7a`, `x86_64`)
//! use an identical scalar fallback.

pub const BLOCK_SIZE: usize = 8;
pub const SEARCH_RADIUS: i32 = 12;

/// Mild bias toward zero motion so completely static text/UI stays locked
/// without suppressing subtle real-world motion (hands, faces, slow pans).
const ZERO_MOTION_BIAS: u32 = 14;

/// Skip full search only when an 8x8 block is virtually identical (< ~0.6 luma/px).
const STATIC_BLOCK_SAD: u32 = 40;

/// Scene-cut thresholds (mean absolute luma difference per pixel in 0..255).
const SCENE_CUT_ZERO_MAD: f32 = 38.0;
const SCENE_CUT_COMP_MAD: f32 = 26.0;

/// Maximum supported block grid size on the stack (e.g. 240x136 -> 30x17 = 510).
const MAX_BLOCKS: usize = 1024;

#[cfg(target_arch = "aarch64")]
#[inline]
fn sad_8x8(
    prev: &[u8],
    curr: &[u8],
    stride: usize,
    px: usize,
    py: usize,
    cx: usize,
    cy: usize,
) -> u32 {
    use std::arch::aarch64::*;
    // Safety: caller guarantees px+8 <= stride, cx+8 <= stride, and
    // (py+7)*stride + px + 8 <= prev.len(), (cy+7)*stride + cx + 8 <= curr.len().
    unsafe {
        let p_base = prev.as_ptr();
        let c_base = curr.as_ptr();
        let mut acc = vdupq_n_u16(0);
        for row in 0..8usize {
            let p_row = vld1_u8(p_base.add((py + row) * stride + px));
            let c_row = vld1_u8(c_base.add((cy + row) * stride + cx));
            let diff = vabd_u8(p_row, c_row);
            acc = vaddw_u8(acc, diff);
        }
        vaddvq_u16(acc) as u32
    }
}

#[cfg(not(target_arch = "aarch64"))]
#[inline]
fn sad_8x8(
    prev: &[u8],
    curr: &[u8],
    stride: usize,
    px: usize,
    py: usize,
    cx: usize,
    cy: usize,
) -> u32 {
    let mut sum = 0u32;
    for row in 0..8usize {
        let p_off = (py + row) * stride + px;
        let c_off = (cy + row) * stride + cx;
        for col in 0..8usize {
            sum += prev[p_off + col].abs_diff(curr[c_off + col]) as u32;
        }
    }
    sum
}

#[inline]
fn median_f32(vals: &mut [f32], len: usize) -> f32 {
    for i in 1..len {
        let key = vals[i];
        let mut j = i;
        while j > 0 && vals[j - 1] > key {
            vals[j] = vals[j - 1];
            j -= 1;
        }
        vals[j] = key;
    }
    vals[len / 2]
}

#[inline]
fn encode_mv(v: f32) -> u8 {
    let norm = (v / SEARCH_RADIUS as f32).clamp(-1.0, 1.0);
    (norm * 127.0 + 128.0).round().clamp(0.0, 255.0) as u8
}

/// Estimates a dense 8x8 sub-pixel block motion field from `prev` to `curr` luma
/// frames and writes an `RGBA8` texture of size `(width / 8) * (height / 8) * 4`:
/// - `R`: horizontal motion `dx` mapped `[-SEARCH_RADIUS, +SEARCH_RADIUS]` -> `[1, 255]` (`128` = 0)
/// - `G`: vertical motion `dy` mapped `[-SEARCH_RADIUS, +SEARCH_RADIUS]` -> `[1, 255]` (`128` = 0)
/// - `B`: match confidence `[0, 255]`
/// - `A`: `255` for valid motion field, `0` when a hard scene cut was detected
///
/// Returns `0` on normal motion estimation, `1` on scene cut, or `-1` on invalid input.
pub fn estimate_motion_field(
    prev: &[u8],
    curr: &[u8],
    width: usize,
    height: usize,
    out_flow_rgba: &mut [u8],
) -> i32 {
    if width < BLOCK_SIZE * 2 || height < BLOCK_SIZE * 2 {
        return -1;
    }
    let pixel_count = width.saturating_mul(height);
    if prev.len() < pixel_count || curr.len() < pixel_count {
        return -1;
    }
    let grid_w = width / BLOCK_SIZE;
    let grid_h = height / BLOCK_SIZE;
    let block_count = grid_w.saturating_mul(grid_h);
    if block_count == 0 || block_count > MAX_BLOCKS || out_flow_rgba.len() < block_count * 4 {
        return -1;
    }

    let max_x = (width - BLOCK_SIZE) as i32;
    let max_y = (height - BLOCK_SIZE) as i32;

    let mut raw_dx = [0.0f32; MAX_BLOCKS];
    let mut raw_dy = [0.0f32; MAX_BLOCKS];
    let mut raw_conf = [0u8; MAX_BLOCKS];

    let mut total_zero_sad: u64 = 0;
    let mut total_best_sad: u64 = 0;

    for by in 0..grid_h {
        let py = by * BLOCK_SIZE;
        let py_i = py as i32;
        for bx in 0..grid_w {
            let px = bx * BLOCK_SIZE;
            let px_i = px as i32;
            let idx = by * grid_w + bx;

            let zero_sad = sad_8x8(prev, curr, width, px, py, px, py);
            total_zero_sad += zero_sad as u64;

            let mut best_dx = 0i32;
            let mut best_dy = 0i32;
            let mut best_sad = zero_sad;
            let mut best_cost = zero_sad;

            let try_candidate = |dx: i32,
                                 dy: i32,
                                 best_dx: &mut i32,
                                 best_dy: &mut i32,
                                 best_sad: &mut u32,
                                 best_cost: &mut u32| {
                if dx.abs() > SEARCH_RADIUS || dy.abs() > SEARCH_RADIUS {
                    return;
                }
                let cx = px_i + dx;
                let cy = py_i + dy;
                if cx < 0 || cy < 0 || cx > max_x || cy > max_y {
                    return;
                }
                let sad = sad_8x8(prev, curr, width, px, py, cx as usize, cy as usize);
                let cost = if dx == 0 && dy == 0 {
                    sad
                } else {
                    sad.saturating_add(ZERO_MOTION_BIAS)
                };
                if cost < *best_cost {
                    *best_cost = cost;
                    *best_sad = sad;
                    *best_dx = dx;
                    *best_dy = dy;
                }
            };

            let mut sub_x = 0.0f32;
            let mut sub_y = 0.0f32;

            if zero_sad > STATIC_BLOCK_SAD {
                // Spatial predictors (left and top neighbors) capture fast coherent pans cheaply.
                if bx > 0 {
                    let l_idx = idx - 1;
                    try_candidate(
                        raw_dx[l_idx].round() as i32,
                        raw_dy[l_idx].round() as i32,
                        &mut best_dx,
                        &mut best_dy,
                        &mut best_sad,
                        &mut best_cost,
                    );
                }
                if by > 0 {
                    let t_idx = idx - grid_w;
                    try_candidate(
                        raw_dx[t_idx].round() as i32,
                        raw_dy[t_idx].round() as i32,
                        &mut best_dx,
                        &mut best_dy,
                        &mut best_sad,
                        &mut best_cost,
                    );
                }

                // Three-step coarse-to-fine integer search: step 4 -> 2 -> 1.
                const OFFSETS: [(i32, i32); 8] = [
                    (-1, 0),
                    (1, 0),
                    (0, -1),
                    (0, 1),
                    (-1, -1),
                    (1, -1),
                    (-1, 1),
                    (1, 1),
                ];
                for step in [4i32, 2, 1] {
                    let base_x = best_dx;
                    let base_y = best_dy;
                    for &(ox, oy) in &OFFSETS {
                        try_candidate(
                            base_x + ox * step,
                            base_y + oy * step,
                            &mut best_dx,
                            &mut best_dy,
                            &mut best_sad,
                            &mut best_cost,
                        );
                    }
                }

                // Parabolic sub-pixel refinement around (best_dx, best_dy) so slow motion
                // (< 1 downscaled luma pixel, i.e. 1..8 px at 1080p) is tracked continuously.
                let cx = px_i + best_dx;
                let cy = py_i + best_dy;
                if cx > 0 && cx < max_x {
                    let sad_l = sad_8x8(prev, curr, width, px, py, (cx - 1) as usize, cy as usize) as f32;
                    let sad_r = sad_8x8(prev, curr, width, px, py, (cx + 1) as usize, cy as usize) as f32;
                    let denom = sad_l + sad_r - 2.0 * (best_sad as f32);
                    if denom > 2.0 {
                        sub_x = (0.5 * (sad_l - sad_r) / denom).clamp(-0.5, 0.5);
                    }
                }
                if cy > 0 && cy < max_y {
                    let sad_u = sad_8x8(prev, curr, width, px, py, cx as usize, (cy - 1) as usize) as f32;
                    let sad_d = sad_8x8(prev, curr, width, px, py, cx as usize, (cy + 1) as usize) as f32;
                    let denom = sad_u + sad_d - 2.0 * (best_sad as f32);
                    if denom > 2.0 {
                        sub_y = (0.5 * (sad_u - sad_d) / denom).clamp(-0.5, 0.5);
                    }
                }
            }

            total_best_sad += best_sad as u64;
            let rad = SEARCH_RADIUS as f32;
            raw_dx[idx] = (best_dx as f32 + sub_x).clamp(-rad, rad);
            raw_dy[idx] = (best_dy as f32 + sub_y).clamp(-rad, rad);

            // Confidence in [0, 255]: 0 SAD -> 255, >= 52 MAD/pixel -> 0.
            let mad = (best_sad as f32) / 64.0;
            let conf = (1.0 - mad / 52.0).clamp(0.0, 1.0);
            raw_conf[idx] = (conf * 255.0).round() as u8;
        }
    }

    let sampled_pixels = (block_count * 64) as f32;
    let mean_zero_mad = (total_zero_sad as f32) / sampled_pixels;
    let mean_comp_mad = (total_best_sad as f32) / sampled_pixels;

    if mean_zero_mad > SCENE_CUT_ZERO_MAD && mean_comp_mad > SCENE_CUT_COMP_MAD {
        // Hard scene cut: zero vectors and set alpha = 0 so GPU snaps cleanly.
        for i in 0..block_count {
            let o = i * 4;
            out_flow_rgba[o] = 128;
            out_flow_rgba[o + 1] = 128;
            out_flow_rgba[o + 2] = 0;
            out_flow_rgba[o + 3] = 0;
        }
        return 1;
    }

    // 3x3 float median filter over sub-pixel motion vectors to suppress outliers
    // while preserving sharp motion boundaries and sub-pixel precision.
    for by in 0..grid_h {
        let y0 = by.saturating_sub(1);
        let y1 = (by + 1).min(grid_h - 1);
        for bx in 0..grid_w {
            let x0 = bx.saturating_sub(1);
            let x1 = (bx + 1).min(grid_w - 1);
            let mut win_x = [0.0f32; 9];
            let mut win_y = [0.0f32; 9];
            let mut n = 0usize;
            for ny in y0..=y1 {
                let row_off = ny * grid_w;
                for nx in x0..=x1 {
                    let n_idx = row_off + nx;
                    win_x[n] = raw_dx[n_idx];
                    win_y[n] = raw_dy[n_idx];
                    n += 1;
                }
            }
            let mdx = median_f32(&mut win_x, n);
            let mdy = median_f32(&mut win_y, n);
            let idx = by * grid_w + bx;
            let o = idx * 4;
            out_flow_rgba[o] = encode_mv(mdx);
            out_flow_rgba[o + 1] = encode_mv(mdy);
            out_flow_rgba[o + 2] = raw_conf[idx];
            out_flow_rgba[o + 3] = 255;
        }
    }

    0
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_pattern(w: usize, h: usize, shift_x: f32, shift_y: f32) -> Vec<u8> {
        let mut buf = vec![0u8; w * h];
        for y in 0..h {
            for x in 0..w {
                let sx = (x as f32 - shift_x).clamp(0.0, (w - 1) as f32);
                let sy = (y as f32 - shift_y).clamp(0.0, (h - 1) as f32);
                let v = 127.5
                    + 60.0 * (sx * 0.22).sin() * (sy * 0.19).cos()
                    + 45.0 * ((sx + sy) * 0.14).cos();
                buf[y * w + x] = v.clamp(0.0, 255.0) as u8;
            }
        }
        buf
    }

    #[test]
    fn static_frame_produces_zero_motion_and_high_confidence() {
        let w = 240;
        let h = 136;
        let frame = synthetic_pattern(w, h, 0.0, 0.0);
        let mut out = vec![0u8; (w / 8) * (h / 8) * 4];
        let status = estimate_motion_field(&frame, &frame, w, h, &mut out);
        assert_eq!(status, 0);
        for chunk in out.chunks_exact(4) {
            assert_eq!(chunk[0], 128);
            assert_eq!(chunk[1], 128);
            assert!(chunk[2] >= 250);
            assert_eq!(chunk[3], 255);
        }
    }

    #[test]
    fn detects_horizontal_pan_vector_accurately() {
        let w = 240;
        let h = 136;
        let prev = synthetic_pattern(w, h, 0.0, 0.0);
        let curr = synthetic_pattern(w, h, 5.0, -2.0);
        let mut out = vec![0u8; (w / 8) * (h / 8) * 4];
        let status = estimate_motion_field(&prev, &curr, w, h, &mut out);
        assert_eq!(status, 0);
        let grid_w = w / 8;
        let center_idx = (8 * grid_w + 15) * 4;
        let est_dx = ((out[center_idx] as f32 - 128.0) / 127.0) * SEARCH_RADIUS as f32;
        let est_dy = ((out[center_idx + 1] as f32 - 128.0) / 127.0) * SEARCH_RADIUS as f32;
        assert!((est_dx - 5.0).abs() <= 0.6, "expected dx~5, got {est_dx}");
        assert!((est_dy - (-2.0)).abs() <= 0.6, "expected dy~-2, got {est_dy}");
        assert!(out[center_idx + 2] >= 200, "expected high confidence");
        assert_eq!(out[center_idx + 3], 255);
    }

    #[test]
    fn detects_subpixel_motion_without_quantizing_to_zero() {
        let w = 240;
        let h = 136;
        let prev = synthetic_pattern(w, h, 0.0, 0.0);
        let curr = synthetic_pattern(w, h, 0.45, 0.0);
        let mut out = vec![0u8; (w / 8) * (h / 8) * 4];
        let status = estimate_motion_field(&prev, &curr, w, h, &mut out);
        assert_eq!(status, 0);
        let grid_w = w / 8;
        let center_idx = (8 * grid_w + 15) * 4;
        let est_dx = ((out[center_idx] as f32 - 128.0) / 127.0) * SEARCH_RADIUS as f32;
        assert!(est_dx > 0.2 && est_dx < 0.8, "expected sub-pixel dx~0.45, got {est_dx}");
    }

    #[test]
    fn detects_hard_scene_cut_and_clears_alpha() {
        let w = 240;
        let h = 136;
        let prev = vec![20u8; w * h];
        let curr = vec![235u8; w * h];
        let mut out = vec![0u8; (w / 8) * (h / 8) * 4];
        let status = estimate_motion_field(&prev, &curr, w, h, &mut out);
        assert_eq!(status, 1);
        assert!(out.chunks_exact(4).all(|c| c[0] == 128 && c[1] == 128 && c[3] == 0));
    }
}
