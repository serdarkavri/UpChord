use std::collections::VecDeque;
use std::f32::consts::PI;
use std::sync::Mutex;

const SILENCE_THRESHOLD: f32 = 0.004;
const TARGET_PEAK: f32 = 0.86;
const MAX_NORM_GAIN: f32 = 4.0;
// Keep WSOLA time-compression gentle so human voice timbre never sounds metallic.
const MAX_WSOLA_SPEED: f32 = 1.14;

#[inline]
fn soft_limit(x: f32) -> f32 {
    if x.abs() <= 0.92 {
        x
    } else {
        let sign = x.signum();
        let excess = (x.abs() - 0.92) / 0.08;
        sign * (0.92 + 0.08 * excess.tanh())
    }
}

/// Lightweight Transposed Direct Form II biquad filter for broadcast voice polish.
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl Biquad {
    fn high_pass(sample_rate: f32, freq_hz: f32, q: f32) -> Self {
        let w0 = 2.0 * PI * (freq_hz / sample_rate).clamp(0.0005, 0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q.max(0.1));
        let a0 = 1.0 + alpha;
        Self {
            b0: ((1.0 + cos_w0) * 0.5) / a0,
            b1: (-(1.0 + cos_w0)) / a0,
            b2: ((1.0 + cos_w0) * 0.5) / a0,
            a1: (-2.0 * cos_w0) / a0,
            a2: (1.0 - alpha) / a0,
            z1: 0.0,
            z2: 0.0,
        }
    }

    fn peaking_eq(sample_rate: f32, freq_hz: f32, q: f32, gain_db: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * (freq_hz / sample_rate).clamp(0.0005, 0.45);
        let cos_w0 = w0.cos();
        let alpha = w0.sin() / (2.0 * q.max(0.1));
        let a0 = 1.0 + alpha / a;
        Self {
            b0: (1.0 + alpha * a) / a0,
            b1: (-2.0 * cos_w0) / a0,
            b2: (1.0 - alpha * a) / a0,
            a1: (-2.0 * cos_w0) / a0,
            a2: (1.0 - alpha / a) / a0,
            z1: 0.0,
            z2: 0.0,
        }
    }

    fn high_shelf(sample_rate: f32, freq_hz: f32, q: f32, gain_db: f32) -> Self {
        let a = 10.0f32.powf(gain_db / 40.0);
        let w0 = 2.0 * PI * (freq_hz / sample_rate).clamp(0.0005, 0.45);
        let cos_w0 = w0.cos();
        let sin_w0 = w0.sin();
        let alpha = sin_w0 / (2.0 * q.max(0.1));
        let two_sqrt_a_alpha = 2.0 * a.sqrt() * alpha;
        let a0 = (a + 1.0) - (a - 1.0) * cos_w0 + two_sqrt_a_alpha;
        Self {
            b0: (a * ((a + 1.0) + (a - 1.0) * cos_w0 + two_sqrt_a_alpha)) / a0,
            b1: (-2.0 * a * ((a - 1.0) + (a + 1.0) * cos_w0)) / a0,
            b2: (a * ((a + 1.0) + (a - 1.0) * cos_w0 - two_sqrt_a_alpha)) / a0,
            a1: (2.0 * ((a - 1.0) - (a + 1.0) * cos_w0)) / a0,
            a2: ((a + 1.0) - (a - 1.0) * cos_w0 - two_sqrt_a_alpha) / a0,
            z1: 0.0,
            z2: 0.0,
        }
    }

    #[inline]
    fn process_sample(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }
}

/// Applies studio broadcast voice polish to synthesized speech:
/// - 85 Hz HPF to remove low-end rumble/plosives
/// - 210 Hz (+2.0 dB) subtle chest warmth
/// - 2.8 kHz (+1.5 dB) diction & presence clarity
/// - 6.8 kHz (-2.5 dB) high-shelf de-harshness to remove robotic/metallic sibilance
fn apply_voice_polish(samples: &mut [f32], sample_rate: u32) {
    if samples.is_empty() || sample_rate < 16_000 {
        return;
    }
    let sr = sample_rate as f32;
    let mut hpf = Biquad::high_pass(sr, 85.0, 0.707);
    let mut warmth = Biquad::peaking_eq(sr, 210.0, 0.85, 2.4);
    let mut clarity = Biquad::peaking_eq(sr, 2_800.0, 1.05, 1.8);
    let mut smooth = Biquad::high_shelf(sr, 6_200.0, 0.707, -3.2);

    for s in samples.iter_mut() {
        let y = hpf.process_sample(*s);
        let y = warmth.process_sample(y);
        let y = clarity.process_sample(y);
        let y = smooth.process_sample(y);
        *s = if y.is_finite() { y } else { 0.0 };
    }
}

/// Trims leading/trailing silence, resamples mono PCM from `in_rate` to
/// `out_rate`, optionally time-compresses with pitch-preserving WSOLA to fit
/// `max_duration_ms`, applies studio broadcast voice polish, and normalizes
/// with click-free fade edges.
pub fn prepare_dub_clip(
    pcm_in: &[f32],
    in_rate: u32,
    out_rate: u32,
    max_duration_ms: u32,
) -> Vec<f32> {
    if pcm_in.is_empty() || in_rate == 0 || out_rate == 0 {
        return Vec::new();
    }

    // 1. Trim leading/trailing silence while preserving 10 ms margin for natural breaths/plosives.
    let margin = ((in_rate as usize) * 10 / 1000).max(16);
    let first_non_silent = pcm_in.iter().position(|&v| v.abs() >= SILENCE_THRESHOLD);
    let last_non_silent = pcm_in.iter().rposition(|&v| v.abs() >= SILENCE_THRESHOLD);
    let (start_idx, end_idx) = match (first_non_silent, last_non_silent) {
        (Some(s), Some(e)) if e >= s => (
            s.saturating_sub(margin),
            (e + 1 + margin).min(pcm_in.len()),
        ),
        _ => return Vec::new(),
    };
    let trimmed = &pcm_in[start_idx..end_idx];
    if trimmed.len() < 16 {
        return Vec::new();
    }

    // 2. Resample to target output sample rate using Catmull-Rom cubic interpolation.
    let mut resampled = if in_rate == out_rate {
        trimmed.to_vec()
    } else {
        resample_cubic_mono(trimmed, in_rate, out_rate)
    };

    // 3. Pitch-preserving WSOLA time-compression if clip exceeds subtitle window.
    if max_duration_ms > 0 {
        let max_samples = ((out_rate as u64) * (max_duration_ms as u64) / 1000) as usize;
        let min_window_samples = (out_rate as usize) / 5; // >= 200 ms
        if max_samples >= min_window_samples && resampled.len() > max_samples {
            let speed = (resampled.len() as f32 / max_samples as f32).clamp(1.0, MAX_WSOLA_SPEED);
            if speed > 1.04 {
                resampled = wsola_compress(&resampled, out_rate, speed);
            }
        }
    }

    if resampled.is_empty() {
        return resampled;
    }

    // 4. Broadcast voice warmth/clarity/de-harshness polish.
    apply_voice_polish(&mut resampled, out_rate);

    // 5. Peak-normalize to -1.3 dBFS and soft-limit.
    let mut peak = 0.0f32;
    for &v in &resampled {
        let a = v.abs();
        if a > peak {
            peak = a;
        }
    }
    if peak > 1e-5 {
        let gain = (TARGET_PEAK / peak).min(MAX_NORM_GAIN);
        for v in &mut resampled {
            *v = soft_limit(*v * gain);
        }
    }

    // 6. Apply 6 ms fade-in and fade-out edges for click-free splicing.
    let fade = ((out_rate as usize) * 6 / 1000).min(resampled.len() / 4);
    if fade > 1 {
        let denom = fade as f32;
        let n = resampled.len();
        for i in 0..fade {
            let g = (i as f32) / denom;
            resampled[i] *= g;
            resampled[n - 1 - i] *= g;
        }
    }

    resampled
}

fn resample_cubic_mono(input: &[f32], in_rate: u32, out_rate: u32) -> Vec<f32> {
    let in_len = input.len();
    if in_len < 2 {
        return input.to_vec();
    }
    let ratio = (in_rate as f64) / (out_rate as f64);
    let out_len = (((in_len as f64) / ratio).round() as usize).max(1);
    let mut out = Vec::with_capacity(out_len);
    let last = (in_len - 1) as isize;

    for i in 0..out_len {
        let pos = (i as f64) * ratio;
        let idx = pos.floor() as isize;
        let frac = (pos - (idx as f64)) as f32;

        let p0 = input[(idx - 1).clamp(0, last) as usize];
        let p1 = input[idx.clamp(0, last) as usize];
        let p2 = input[(idx + 1).clamp(0, last) as usize];
        let p3 = input[(idx + 2).clamp(0, last) as usize];

        // Catmull-Rom spline
        let a0 = -0.5 * p0 + 1.5 * p1 - 1.5 * p2 + 0.5 * p3;
        let a1 = p0 - 2.5 * p1 + 2.0 * p2 - 0.5 * p3;
        let a2 = -0.5 * p0 + 0.5 * p2;
        let a3 = p1;
        out.push(((a0 * frac + a1) * frac + a2) * frac + a3);
    }
    out
}

/// Pitch-preserving WSOLA (Waveform Similarity Overlap-Add) time-compression
/// for `speed > 1.0`. Keeps voice timbre natural while fitting translated dub
/// sentences into tighter original subtitle windows.
fn wsola_compress(input: &[f32], sample_rate: u32, speed: f32) -> Vec<f32> {
    let mut win = ((sample_rate as usize) / 50).clamp(128, 2048); // ~20 ms
    if win % 2 != 0 {
        win += 1;
    }
    let hs = win / 2;
    let ha = ((hs as f32) * speed).round().max((hs + 1) as f32) as usize;
    let delta = (win / 4).max(16);

    if input.len() <= win + delta {
        return input.to_vec();
    }

    let hann: Vec<f32> = (0..win)
        .map(|i| 0.5 - 0.5 * (2.0 * PI * (i as f32) / (win as f32)).cos())
        .collect();

    let est_out = (((input.len() as f32) / speed).ceil() as usize) + win;
    let mut out = vec![0.0f32; est_out];
    let mut norm = vec![0.0f32; est_out];

    // Copy initial frame
    for i in 0..win {
        out[i] += input[i] * hann[i];
        norm[i] += hann[i];
    }

    let mut out_pos = hs;
    let mut natural_pos = hs;
    let mut step_idx = 1usize;

    loop {
        let target_in = step_idx * ha;
        if target_in + win >= input.len() {
            break;
        }
        if out_pos + win >= out.len() {
            out.resize(out_pos + win + hs, 0.0);
            norm.resize(out_pos + win + hs, 0.0);
        }

        // Reference template: natural continuation from previous chosen frame
        let ref_start = natural_pos.min(input.len() - win);
        let search_lo = target_in.saturating_sub(delta);
        let search_hi = (target_in + delta).min(input.len() - win);

        let mut best_pos = target_in;
        let mut best_corr = f32::NEG_INFINITY;
        // Stride by 2 samples in correlation search for 2x speed with negligible quality diff
        let mut cand = search_lo;
        while cand <= search_hi {
            let mut dot = 0.0f32;
            let mut energy = 1e-6f32;
            let mut k = 0usize;
            while k < hs {
                let a = input[ref_start + k];
                let b = input[cand + k];
                dot += a * b;
                energy += b * b;
                k += 2;
            }
            let score = dot / energy.sqrt();
            if score > best_corr {
                best_corr = score;
                best_pos = cand;
            }
            cand += 2;
        }

        for i in 0..win {
            out[out_pos + i] += input[best_pos + i] * hann[i];
            norm[out_pos + i] += hann[i];
        }

        natural_pos = best_pos + hs;
        out_pos += hs;
        step_idx += 1;
    }

    let final_len = (out_pos + hs).min(out.len());
    out.truncate(final_len);
    for i in 0..final_len {
        if norm[i] > 1e-4 {
            out[i] /= norm[i];
        }
    }
    out
}

struct QueueState {
    clips: VecDeque<Vec<f32>>,
    clear_active: bool,
}

/// Real-time stateful Float32 dubbing mixer with smooth voice ducking and
/// stereo mid-channel speech attenuation.
pub struct DubMixer {
    sample_rate: u32,
    env: f32,
    hold_samples: usize,
    active: Vec<f32>,
    cursor: usize,
    queue: Mutex<QueueState>,
}

impl DubMixer {
    pub fn new() -> Self {
        Self {
            sample_rate: 48_000,
            env: 1.0,
            hold_samples: 0,
            active: Vec::new(),
            cursor: 0,
            queue: Mutex::new(QueueState {
                clips: VecDeque::with_capacity(4),
                clear_active: false,
            }),
        }
    }

    pub fn reset(&mut self, sample_rate: u32) {
        self.sample_rate = sample_rate.max(8_000);
        self.env = 1.0;
        self.hold_samples = 0;
        self.active.clear();
        self.cursor = 0;
        if let Ok(mut q) = self.queue.lock() {
            q.clips.clear();
            q.clear_active = false;
        }
    }

    pub fn push_clip(&self, clip: Vec<f32>) {
        if clip.is_empty() {
            return;
        }
        if let Ok(mut q) = self.queue.lock() {
            // Keep at most 2 queued sentences so speech never falls behind video
            while q.clips.len() >= 2 {
                q.clips.pop_front();
            }
            q.clips.push_back(clip);
        }
    }

    pub fn clear(&self) {
        if let Ok(mut q) = self.queue.lock() {
            q.clips.clear();
            q.clear_active = true;
        }
    }

    /// Mixes queued dub vocal into `samples` in-place with smooth ducking and
    /// stereo center-voice attenuation. Returns `true` if samples were modified.
    pub fn process(
        &mut self,
        samples: &mut [f32],
        frame_count: usize,
        channels: usize,
        duck_gain: f32,
    ) -> bool {
        if frame_count == 0 || channels == 0 || samples.len() < frame_count * channels {
            return false;
        }

        // Non-blocking drain from producer thread so real-time audio never stalls.
        if let Ok(mut q) = self.queue.try_lock() {
            if q.clear_active {
                self.active.clear();
                self.cursor = 0;
                self.hold_samples = 0;
                q.clear_active = false;
            }
            if self.cursor >= self.active.len() {
                if let Some(next) = q.clips.pop_front() {
                    self.active = next;
                    self.cursor = 0;
                }
            }
        }

        if self.cursor >= self.active.len() && self.hold_samples == 0 && self.env >= 0.999 {
            self.env = 1.0;
            return false;
        }

        let sr = self.sample_rate.max(8_000) as f32;
        let attack_coeff = (-1.0 / (0.020 * sr)).exp(); // 20 ms fast duck attack
        let release_coeff = (-1.0 / (0.450 * sr)).exp(); // 450 ms smooth release
        let hold_frames = ((sr * 0.70) as usize).max(1); // 700 ms hold between sentences
        let target_duck = duck_gain.clamp(0.04, 0.85);

        for frame in 0..frame_count {
            let dub_sample = if self.cursor < self.active.len() {
                let s = self.active[self.cursor];
                self.cursor += 1;
                self.hold_samples = hold_frames;
                Some(s)
            } else {
                if self.hold_samples > 0 {
                    self.hold_samples -= 1;
                }
                None
            };

            let target = if dub_sample.is_some() || self.hold_samples > 0 {
                target_duck
            } else {
                1.0
            };
            let coeff = if target < self.env { attack_coeff } else { release_coeff };
            self.env = target + coeff * (self.env - target);

            let dub = dub_sample.unwrap_or(0.0);
            let base = frame * channels;

            if channels == 2 {
                let l = samples[base];
                let r = samples[base + 1];
                let mid = 0.5 * (l + r);
                let side = 0.5 * (l - r);
                // Strongly suppress center-panned original dialogue to prevent double-voice clash
                let mid_gain = self.env * 0.16;
                let side_gain = 0.28 + 0.72 * self.env;
                let out_l = mid * mid_gain + side * side_gain + dub;
                let out_r = mid * mid_gain - side * side_gain + dub;
                samples[base] = soft_limit(out_l);
                samples[base + 1] = soft_limit(out_r);
            } else {
                for ch in 0..channels {
                    let s = samples[base + ch] * self.env + dub;
                    samples[base + ch] = soft_limit(s);
                }
            }
        }

        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn prepare_dub_clip_trims_resamples_and_wsola_compresses() {
        let in_rate = 24_000u32;
        let out_rate = 48_000u32;
        // 0.2s silence + 2.0s 220 Hz tone + 0.2s silence
        let mut pcm = vec![0.0f32; (in_rate as usize) * 24 / 10];
        let start = (in_rate as usize) * 2 / 10;
        let end = (in_rate as usize) * 22 / 10;
        for i in start..end {
            let t = (i as f32) / (in_rate as f32);
            pcm[i] = 0.35 * (2.0 * PI * 220.0 * t).sin();
        }
        // Compress 2.0s speech toward 1.5s window (clamped by MAX_WSOLA_SPEED = 1.14 -> ~1.75s = ~84000 samples)
        let prepared = prepare_dub_clip(&pcm, in_rate, out_rate, 1500);
        assert!(
            prepared.len() > 75_000 && prepared.len() < 92_000,
            "expected gently compressed length around 84000, got {}",
            prepared.len()
        );
        let max_amp = prepared.iter().fold(0.0f32, |acc, &v| acc.max(v.abs()));
        assert!(max_amp > 0.75 && max_amp <= 1.0, "unexpected peak {max_amp}");
        assert!(prepared.iter().all(|v| v.is_finite()));
    }

    #[test]
    fn dub_mixer_ducks_original_and_clears_cleanly() {
        let mut mixer = DubMixer::new();
        mixer.reset(48_000);
        let clip = vec![0.4f32; 4_800]; // 100 ms
        mixer.push_clip(clip);

        let mut buf = vec![0.5f32; 4_800 * 2];
        let active = mixer.process(&mut buf, 4_800, 2, 0.20);
        assert!(active);
        // After duck attack (~25 ms = 1200 frames), original center 0.5 is ducked to ~0.065 + 0.4 dub
        let tail = buf[4_000 * 2];
        assert!(tail > 0.40 && tail < 0.55, "unexpected ducked+mixed sample: {tail}");

        mixer.clear();
        let mut buf2 = vec![0.5f32; 2_400 * 2];
        mixer.process(&mut buf2, 2_400, 2, 0.20);
        assert_eq!(mixer.cursor, 0);
    }
}
