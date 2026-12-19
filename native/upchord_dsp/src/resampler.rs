use std::f64::consts::PI;

const ZERO_CROSSINGS: usize = 64;
const CUTOFF: f64 = 0.96;
const KAISER_BETA: f64 = 10.06;

fn gcd(mut a: usize, mut b: usize) -> usize {
    while b != 0 {
        let next = a % b;
        a = b;
        b = next;
    }
    a.max(1)
}

fn sinc(x: f64) -> f64 {
    if x == 0.0 {
        1.0
    } else {
        (PI * x).sin() / (PI * x)
    }
}

fn bessel_i0(x: f64) -> f64 {
    let mut sum = 1.0f64;
    let mut term = 1.0f64;
    let mut k = 1usize;
    while term > sum * 1e-12 {
        let ratio = x / (2.0 * k as f64);
        term *= ratio * ratio;
        sum += term;
        k += 1;
    }
    sum
}

/// Explicit 8-wide ARM64 NEON FMA dot-product (2x4 accumulators) for contiguous
/// FIR tap slices. Breaks the serial IEEE-754 addition dependency chain that
/// prevents Rust/LLVM from auto-vectorizing naive `sum += a[i] * b[i]` loops.
#[inline]
fn dot_f32_slice(a: &[f32], b: &[f32]) -> f32 {
    let n = a.len().min(b.len());
    #[cfg(target_arch = "aarch64")]
    {
        // SAFETY: NEON is mandatory on all AArch64 targets; pointer bounds are
        // strictly guarded by `i + 8 <= n` and `i + 4 <= n`.
        unsafe {
            use std::arch::aarch64::*;
            let pa = a.as_ptr();
            let pb = b.as_ptr();
            let mut acc0 = vdupq_n_f32(0.0);
            let mut acc1 = vdupq_n_f32(0.0);
            let mut i = 0usize;
            while i + 8 <= n {
                let va0 = vld1q_f32(pa.add(i));
                let vb0 = vld1q_f32(pb.add(i));
                acc0 = vfmaq_f32(acc0, va0, vb0);
                let va1 = vld1q_f32(pa.add(i + 4));
                let vb1 = vld1q_f32(pb.add(i + 4));
                acc1 = vfmaq_f32(acc1, va1, vb1);
                i += 8;
            }
            if i + 4 <= n {
                let va = vld1q_f32(pa.add(i));
                let vb = vld1q_f32(pb.add(i));
                acc0 = vfmaq_f32(acc0, va, vb);
                i += 4;
            }
            let mut sum = vaddvq_f32(vaddq_f32(acc0, acc1));
            while i < n {
                sum += *pa.add(i) * *pb.add(i);
                i += 1;
            }
            return sum;
        }
    }
    #[cfg(not(target_arch = "aarch64"))]
    {
        let mut s0 = 0.0f32;
        let mut s1 = 0.0f32;
        let mut s2 = 0.0f32;
        let mut s3 = 0.0f32;
        let mut i = 0usize;
        while i + 4 <= n {
            s0 += a[i] * b[i];
            s1 += a[i + 1] * b[i + 1];
            s2 += a[i + 2] * b[i + 2];
            s3 += a[i + 3] * b[i + 3];
            i += 4;
        }
        let mut sum = (s0 + s1) + (s2 + s3);
        while i < n {
            sum += a[i] * b[i];
            i += 1;
        }
        sum
    }
}

/// Rational-ratio 128+-tap Kaiser-windowed sinc polyphase resampler matching
/// `StreamingResampler.kt`, compiled with `-O3` + LTO for NEON SIMD throughput.
///
/// Stores history in planar per-channel rings so each FIR inner dot-product
/// reads contiguous `f32` slices (ideal for ARM64 NEON vectorization).
pub struct RustPolyphaseResampler {
    channels: usize,
    up_factor: usize,
    down_factor: usize,
    half_taps: usize,
    taps: usize,
    table: Vec<f32>,
    /// Planar history: `channels` vectors of contiguous samples.
    history: Vec<Vec<f32>>,
    filled: usize,
    start: usize,
    phase: usize,
}

impl RustPolyphaseResampler {
    pub fn new(input_rate: usize, output_rate: usize, channels: usize, max_input_frames: usize) -> Self {
        let ch = channels.clamp(1, 8);
        let in_r = input_rate.max(8_000);
        let out_r = output_rate.max(8_000);
        let div = gcd(in_r, out_r);
        let up_factor = out_r / div;
        let down_factor = in_r / div;

        let ratio = (down_factor as f64 / up_factor as f64).max(1.0);
        let half_taps = ((ZERO_CROSSINGS as f64) * ratio).ceil() as usize;
        let taps = half_taps * 2;

        let table = Self::build_table(up_factor, down_factor, half_taps, taps);
        let cap = taps + max_input_frames.max(256) + 16;
        let history = vec![vec![0.0f32; cap]; ch];

        Self {
            channels: ch,
            up_factor,
            down_factor,
            half_taps,
            taps,
            table,
            history,
            filled: half_taps.saturating_sub(1),
            start: 0,
            phase: 0,
        }
    }

    fn build_table(up_factor: usize, down_factor: usize, half_taps: usize, taps: usize) -> Vec<f32> {
        let mut table = vec![0.0f32; up_factor * taps];
        let cutoff = 0.5 * CUTOFF * (up_factor as f64 / down_factor as f64).min(1.0);
        let window_div = bessel_i0(KAISER_BETA);
        let mut row_buf = vec![0.0f64; taps];

        for row in 0..up_factor {
            let phase_offset = (row as f64) / (up_factor as f64);
            let mut sum = 0.0f64;
            for tap in 0..taps {
                let distance = phase_offset - ((tap as isize - (half_taps as isize - 1)) as f64);
                let position = distance / (half_taps as f64);
                let arg = (1.0 - position * position).max(0.0).sqrt();
                let window = bessel_i0(KAISER_BETA * arg) / window_div;
                let value = sinc(2.0 * cutoff * distance) * window;
                row_buf[tap] = value;
                sum += value;
            }
            let inv_sum = if sum.abs() > 1e-12 { 1.0 / sum } else { 1.0 };
            let base = row * taps;
            for tap in 0..taps {
                table[base + tap] = (row_buf[tap] * inv_sum) as f32;
            }
        }
        table
    }

    pub fn reset(&mut self) {
        for ch in &mut self.history {
            ch.fill(0.0);
        }
        self.filled = self.half_taps.saturating_sub(1);
        self.start = 0;
        self.phase = 0;
    }

    #[inline]
    fn ready(&self) -> bool {
        self.start + self.taps <= self.filled
    }

    fn ensure_room(&mut self, incoming: usize) {
        let cap = self.history[0].len();
        if self.filled + incoming <= cap {
            return;
        }
        let remain = self.filled.saturating_sub(self.start);
        if remain + incoming > cap {
            let new_cap = (remain + incoming + self.taps + 64).max(cap * 2);
            for ch in &mut self.history {
                ch.copy_within(self.start..self.filled, 0);
                ch.resize(new_cap, 0.0);
            }
        } else {
            for ch in &mut self.history {
                ch.copy_within(self.start..self.filled, 0);
            }
        }
        self.filled = remain;
        self.start = 0;
    }

    #[inline]
    fn pull_frame(&mut self, out: &mut [f32], out_offset: usize) {
        let row_start = self.phase * self.taps;
        let coeffs = &self.table[row_start..row_start + self.taps];
        let s = self.start;
        let e = s + self.taps;

        for c in 0..self.channels {
            let hist = &self.history[c][s..e];
            out[out_offset + c] = dot_f32_slice(coeffs, hist);
        }

        self.phase += self.down_factor;
        self.start += self.phase / self.up_factor;
        self.phase %= self.up_factor;
    }

    pub fn process(
        &mut self,
        input: &[f32],
        in_frames: usize,
        out: &mut [f32],
        out_capacity_frames: usize,
    ) -> usize {
        if out_capacity_frames == 0 || out.len() < out_capacity_frames * self.channels {
            return 0;
        }
        let mut out_frames = 0usize;
        while self.ready() && out_frames < out_capacity_frames {
            self.pull_frame(out, out_frames * self.channels);
            out_frames += 1;
        }
        if in_frames > 0 && input.len() >= in_frames * self.channels {
            self.ensure_room(in_frames);
            for frame in 0..in_frames {
                let base = frame * self.channels;
                for c in 0..self.channels {
                    self.history[c][self.filled] = input[base + c];
                }
                self.filled += 1;
                while self.ready() && out_frames < out_capacity_frames {
                    self.pull_frame(out, out_frames * self.channels);
                    out_frames += 1;
                }
            }
        }
        out_frames
    }

    pub fn flush(&mut self, out: &mut [f32], out_capacity_frames: usize) -> usize {
        if out_capacity_frames == 0 || out.len() < out_capacity_frames * self.channels {
            return 0;
        }
        let pad = self.half_taps + 1;
        self.ensure_room(pad);
        let mut out_frames = 0usize;
        for _ in 0..pad {
            for c in 0..self.channels {
                self.history[c][self.filled] = 0.0;
            }
            self.filled += 1;
            while self.ready() && out_frames < out_capacity_frames {
                self.pull_frame(out, out_frames * self.channels);
                out_frames += 1;
            }
        }
        while self.ready() && out_frames < out_capacity_frames {
            self.pull_frame(out, out_frames * self.channels);
            out_frames += 1;
        }
        out_frames
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn resampler_44100_to_48000_preserves_dc_and_frame_ratio() {
        let mut r = RustPolyphaseResampler::new(44_100, 48_000, 2, 1024);
        let in_frames = 4410usize;
        let input = vec![0.5f32; in_frames * 2];
        let mut out = vec![0.0f32; 6000 * 2];
        let mut total = r.process(&input, in_frames, &mut out, 6000);
        let mut tail = vec![0.0f32; 1024 * 2];
        total += r.flush(&mut tail, 1024);
        assert!((total as isize - 4800).abs() <= 4, "unexpected resampled frame count: {total}");
        // Interior samples must stay at unity DC = 0.5
        let mid = out[2000 * 2];
        assert!((mid - 0.5).abs() < 1e-3, "DC drift in resampler: {mid}");
    }

    #[test]
    fn resampler_dot_product_matches_scalar_reference() {
        for &len in &[1usize, 3, 4, 7, 8, 15, 128, 131] {
            let a: Vec<f32> = (0..len).map(|i| ((i as f32) * 0.13).sin()).collect();
            let b: Vec<f32> = (0..len).map(|i| ((i as f32) * 0.29).cos()).collect();
            let expected: f32 = a.iter().zip(b.iter()).map(|(x, y)| x * y).sum();
            let got = dot_f32_slice(&a, &b);
            assert!(
                (got - expected).abs() < 1e-4,
                "dot_f32_slice mismatch for len={len}: got={got}, expected={expected}"
            );
        }
    }
}
