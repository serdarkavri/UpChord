use jni::objects::{JClass, JFloatArray, JIntArray, ReleaseMode};
use jni::sys::{jboolean, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::f64::consts::PI;
use std::sync::OnceLock;

/// Four phases between each pair of samples (matches TruePeakLimiter.kt).
const OVERSAMPLE: usize = 4;

/// Sixteen-tap Hann-windowed sinc interpolator (matches TruePeakLimiter.kt).
const TAPS: usize = 16;
const FIRST_TAP: isize = -((TAPS as isize) / 2 - 1); // -7
const LAST_TAP: isize = FIRST_TAP + (TAPS as isize) - 1; // +8
const DENORMAL_FLOOR: f32 = 1e-20;
const MAX_CHANNELS: usize = 8;

static SINC_TABLE: OnceLock<[f32; OVERSAMPLE * TAPS]> = OnceLock::new();

fn sinc_table() -> &'static [f32; OVERSAMPLE * TAPS] {
    SINC_TABLE.get_or_init(|| {
        let mut table = [0.0f32; OVERSAMPLE * TAPS];
        for phase in 0..OVERSAMPLE {
            let t = (phase as f64) / (OVERSAMPLE as f64);
            let mut row = [0.0f64; TAPS];
            let mut sum = 0.0f64;
            for tap in 0..TAPS {
                let k = (FIRST_TAP + tap as isize) as f64;
                let distance = t - k;
                let sinc = if distance == 0.0 {
                    1.0
                } else {
                    (PI * distance).sin() / (PI * distance)
                };
                let window = 0.5 - 0.5 * (2.0 * PI * (tap as f64 + 0.5) / (TAPS as f64)).cos();
                let coeff = sinc * window;
                row[tap] = coeff;
                sum += coeff;
            }
            let base = phase * TAPS;
            for tap in 0..TAPS {
                table[base + tap] = (row[tap] / sum) as f32;
            }
        }
        table
    })
}

/// Computes the 4x oversampled true peak of every frame in an interleaved
/// Float32 PCM block, writing the per-frame peak into `out_peaks`.
pub fn compute_true_peak_block(
    samples: &[f32],
    frame_count: usize,
    channels: usize,
    out_peaks: &mut [f32],
) {
    if frame_count == 0 || channels == 0 {
        return;
    }
    let table = sinc_table();
    let last = (frame_count - 1) as isize;
    let p1 = &table[TAPS..2 * TAPS];
    let p2 = &table[2 * TAPS..3 * TAPS];
    let p3 = &table[3 * TAPS..4 * TAPS];

    let edge_start = (-FIRST_TAP) as usize;
    let edge_end = frame_count.saturating_sub(LAST_TAP as usize);

    for frame in 0..frame_count {
        let mut peak = 0.0f32;
        if frame >= edge_start && frame < edge_end {
            let start_frame = frame - edge_start;
            for ch in 0..channels {
                peak = peak.max(samples[frame * channels + ch].abs());
                let (mut acc1, mut acc2, mut acc3) = (0.0f32, 0.0f32, 0.0f32);
                let mut idx = start_frame * channels + ch;
                for tap in 0..TAPS {
                    let v = samples[idx];
                    acc1 += p1[tap] * v;
                    acc2 += p2[tap] * v;
                    acc3 += p3[tap] * v;
                    idx += channels;
                }
                peak = peak.max(acc1.abs()).max(acc2.abs()).max(acc3.abs());
            }
        } else {
            let f_isize = frame as isize;
            for ch in 0..channels {
                peak = peak.max(samples[frame * channels + ch].abs());
                let (mut acc1, mut acc2, mut acc3) = (0.0f32, 0.0f32, 0.0f32);
                for tap in 0..TAPS {
                    let clamped = (f_isize + FIRST_TAP + tap as isize).clamp(0, last) as usize;
                    let v = samples[clamped * channels + ch];
                    acc1 += p1[tap] * v;
                    acc2 += p2[tap] * v;
                    acc3 += p3[tap] * v;
                }
                peak = peak.max(acc1.abs()).max(acc2.abs()).max(acc3.abs());
            }
        }
        out_peaks[frame] = peak;
    }
}

/// Processes one trapezoidal State-Variable Filter equalizer sub-block in-place
/// (exact mathematical match to EqualizerProcessor.kt).
#[allow(clippy::too_many_arguments)]
pub fn process_eq_svf_sub_block(
    samples: &mut [f32],
    frame_offset: usize,
    sub_block: usize,
    channels: usize,
    total_slots: usize,
    active_slots: &[i32],
    active_count: usize,
    a1: &[f32],
    a2: &[f32],
    a3: &[f32],
    m0: &[f32],
    m1: &[f32],
    m2: &[f32],
    state: &mut [f32],
    channel_gain: &[f32],
) {
    for f in 0..sub_block {
        let base_idx = (frame_offset + f) * channels;
        for ch in 0..channels {
            let mut sample = samples[base_idx + ch];
            let ch_slot_base = ch * total_slots;
            for idx in 0..active_count {
                let slot = active_slots[idx] as usize;
                let si = (ch_slot_base + slot) * 2;
                let ic1 = state[si];
                let ic2 = state[si + 1];
                let v3 = sample - ic2;
                let v1 = a1[slot] * ic1 + a2[slot] * v3;
                let v2 = ic2 + a2[slot] * ic1 + a3[slot] * v3;
                state[si] = 2.0 * v1 - ic1;
                state[si + 1] = 2.0 * v2 - ic2;
                sample = m0[slot] * sample + m1[slot] * v1 + m2[slot] * v2;
            }
            samples[base_idx + ch] = sample * channel_gain[ch];
        }
    }
    // Flush subnormal integrator states to zero
    for idx in 0..active_count {
        let slot = active_slots[idx] as usize;
        for ch in 0..channels {
            let si = (ch * total_slots + slot) * 2;
            if state[si].abs() < DENORMAL_FLOOR {
                state[si] = 0.0;
            }
            if state[si + 1].abs() < DENORMAL_FLOOR {
                state[si + 1] = 0.0;
            }
        }
    }
}

/// Stateful per-sink Rust audio enhancer:
/// 1) De-Crackle / De-Click: DC-offset blocker + 3-sample impulse slew suppressor
/// 2) Noise Reduction: adaptive dual-band soft-knee downward expander (hiss + broadband)
/// 3) Audio Booster: glided gain + RMS-linked soft-knee compressor + analog tanh ceiling
pub struct AudioEnhancerState {
    sample_rate: f32,
    // DC blocker state per channel
    dc_prev_in: [f32; MAX_CHANNELS],
    dc_prev_out: [f32; MAX_CHANNELS],
    // De-crackle history & adaptive slew envelope per channel
    prev1: [f32; MAX_CHANNELS],
    prev2: [f32; MAX_CHANNELS],
    slew_env: [f32; MAX_CHANNELS],
    // Dual-band 1-pole crossover low-pass state (~2.4 kHz)
    lp_state: [f32; MAX_CHANNELS],
    // Adaptive noise floor & expander envelopes
    broad_env: f32,
    hiss_env: f32,
    broad_floor: f32,
    hiss_floor: f32,
    nr_broad_gain: f32,
    nr_hiss_gain: f32,
    // Audio Booster glided gain & RMS compressor envelope
    boost_gain_cur: f32,
    comp_env: f32,
}

impl AudioEnhancerState {
    pub fn new() -> Self {
        Self {
            sample_rate: 48_000.0,
            dc_prev_in: [0.0; MAX_CHANNELS],
            dc_prev_out: [0.0; MAX_CHANNELS],
            prev1: [0.0; MAX_CHANNELS],
            prev2: [0.0; MAX_CHANNELS],
            slew_env: [0.02; MAX_CHANNELS],
            lp_state: [0.0; MAX_CHANNELS],
            broad_env: 0.0,
            hiss_env: 0.0,
            broad_floor: 0.002,
            hiss_floor: 0.001,
            nr_broad_gain: 1.0,
            nr_hiss_gain: 1.0,
            boost_gain_cur: 1.0,
            comp_env: 0.0,
        }
    }

    pub fn reset(&mut self, sample_rate: i32) {
        self.sample_rate = if sample_rate > 0 {
            sample_rate as f32
        } else {
            48_000.0
        };
        self.dc_prev_in = [0.0; MAX_CHANNELS];
        self.dc_prev_out = [0.0; MAX_CHANNELS];
        self.prev1 = [0.0; MAX_CHANNELS];
        self.prev2 = [0.0; MAX_CHANNELS];
        self.slew_env = [0.02; MAX_CHANNELS];
        self.lp_state = [0.0; MAX_CHANNELS];
        self.broad_env = 0.0;
        self.hiss_env = 0.0;
        self.broad_floor = 0.002;
        self.hiss_floor = 0.001;
        self.nr_broad_gain = 1.0;
        self.nr_hiss_gain = 1.0;
        self.boost_gain_cur = 1.0;
        self.comp_env = 0.0;
    }

    pub fn process_block(
        &mut self,
        samples: &mut [f32],
        frame_count: usize,
        channels: usize,
        noise_reduction: bool,
        de_crackle: bool,
        boost_db: i32,
    ) {
        if frame_count == 0 || channels == 0 || channels > MAX_CHANNELS {
            return;
        }
        let clamped_boost = boost_db.clamp(0, 12);
        if !noise_reduction && !de_crackle && clamped_boost == 0 && (self.boost_gain_cur - 1.0).abs() < 1e-4 {
            return;
        }

        let sr = self.sample_rate.max(8_000.0);
        // Filter & envelope coefficients derived from sample rate
        let dc_r = 1.0 - (2.0 * std::f32::consts::PI * 30.0 / sr).min(0.05);
        let xover_alpha = (1.0 - (-2.0 * std::f32::consts::PI * 2_400.0 / sr).exp()).clamp(0.05, 0.85);
        let env_atk = 1.0 - (-1.0 / (0.005 * sr)).exp();
        let env_rel = 1.0 - (-1.0 / (0.085 * sr)).exp();
        let floor_rise = 1.0 - (-1.0 / (1.8 * sr)).exp();
        let floor_fall = 1.0 - (-1.0 / (0.05 * sr)).exp();
        let slew_rel = 1.0 - (-1.0 / (0.015 * sr)).exp();
        let boost_glide = 1.0 - (-1.0 / (0.025 * sr)).exp();
        let comp_atk = 1.0 - (-1.0 / (0.008 * sr)).exp();
        let comp_rel = 1.0 - (-1.0 / (0.120 * sr)).exp();

        let target_boost = 10.0f32.powf((clamped_boost as f32) / 20.0);

        for frame in 0..frame_count {
            let base = frame * channels;

            // --- Stage 1: De-Crackle & DC Blocker ---
            if de_crackle {
                for ch in 0..channels {
                    let raw = samples[base + ch];
                    // 1st-order DC blocker
                    let dc_clean = raw - self.dc_prev_in[ch] + dc_r * self.dc_prev_out[ch];
                    self.dc_prev_in[ch] = raw;
                    self.dc_prev_out[ch] = if dc_clean.abs() < DENORMAL_FLOOR { 0.0 } else { dc_clean };

                    // 3-sample impulse crackle detector on prev1 (1-sample lookahead)
                    let x0 = self.prev2[ch];
                    let x1 = self.prev1[ch];
                    let x2 = dc_clean;
                    let d_left = x1 - x0;
                    let d_right = x1 - x2;
                    let thresh = 5.5 * self.slew_env[ch] + 0.045;
                    let out = if d_left.abs() > thresh
                        && d_right.abs() > thresh
                        && d_left * d_right > 0.0
                    {
                        // Genuine isolated spike: linearly interpolate across neighbours
                        0.5 * (x0 + x2)
                    } else {
                        let slew = (x2 - x1).abs();
                        self.slew_env[ch] += (slew - self.slew_env[ch]) * slew_rel;
                        x1
                    };
                    self.prev2[ch] = out;
                    self.prev1[ch] = x2;
                    samples[base + ch] = out;
                }
            }

            // --- Stage 2: Adaptive Dual-Band Noise Reduction ---
            if noise_reduction {
                let mut frame_broad = 0.0f32;
                let mut frame_hiss = 0.0f32;
                let mut lows = [0.0f32; MAX_CHANNELS];
                let mut highs = [0.0f32; MAX_CHANNELS];

                for ch in 0..channels {
                    let x = samples[base + ch];
                    let lp = self.lp_state[ch] + xover_alpha * (x - self.lp_state[ch]);
                    self.lp_state[ch] = if lp.abs() < DENORMAL_FLOOR { 0.0 } else { lp };
                    let hp = x - lp;
                    lows[ch] = lp;
                    highs[ch] = hp;
                    frame_broad = frame_broad.max(x.abs());
                    frame_hiss = frame_hiss.max(hp.abs());
                }

                // Signal envelopes
                let b_coef = if frame_broad > self.broad_env { env_atk } else { env_rel };
                self.broad_env += (frame_broad - self.broad_env) * b_coef;
                let h_coef = if frame_hiss > self.hiss_env { env_atk } else { env_rel };
                self.hiss_env += (frame_hiss - self.hiss_env) * h_coef;

                // Adaptive noise floor (capped at -42 dBFS ~ 0.008 so quiet music stays intact)
                let b_fl_coef = if self.broad_env < self.broad_floor { floor_fall } else { floor_rise };
                self.broad_floor = (self.broad_floor + (self.broad_env - self.broad_floor) * b_fl_coef).clamp(0.0004, 0.008);
                let h_fl_coef = if self.hiss_env < self.hiss_floor { floor_fall } else { floor_rise };
                self.hiss_floor = (self.hiss_floor + (self.hiss_env - self.hiss_floor) * h_fl_coef).clamp(0.0002, 0.006);

                // Soft-knee downward expander gains
                let broad_thresh = self.broad_floor * 2.2;
                let target_b = if self.broad_env < broad_thresh && broad_thresh > 1e-6 {
                    let ratio = (self.broad_env / broad_thresh).clamp(0.0, 1.0);
                    (0.32 + 0.68 * ratio * ratio).clamp(0.32, 1.0)
                } else {
                    1.0
                };
                let hiss_thresh = self.hiss_floor * 2.6;
                let target_h = if self.hiss_env < hiss_thresh && hiss_thresh > 1e-6 {
                    let ratio = (self.hiss_env / hiss_thresh).clamp(0.0, 1.0);
                    (0.20 + 0.80 * ratio * ratio).clamp(0.20, 1.0)
                } else {
                    1.0
                };

                self.nr_broad_gain += (target_b - self.nr_broad_gain) * env_rel;
                self.nr_hiss_gain += (target_h - self.nr_hiss_gain) * env_rel;

                for ch in 0..channels {
                    samples[base + ch] = lows[ch] * self.nr_broad_gain + highs[ch] * self.nr_hiss_gain;
                }
            }

            // --- Stage 3: Professional Audio Booster (Glided Gain + Soft Compressor + Soft-Clip) ---
            if clamped_boost > 0 || (self.boost_gain_cur - 1.0).abs() >= 1e-4 {
                self.boost_gain_cur += (target_boost - self.boost_gain_cur) * boost_glide;

                // Measure boosted frame peak for linked soft-knee mastering compression
                let mut boosted_peak = 0.0f32;
                for ch in 0..channels {
                    boosted_peak = boosted_peak.max((samples[base + ch] * self.boost_gain_cur).abs());
                }
                let c_coef = if boosted_peak > self.comp_env { comp_atk } else { comp_rel };
                self.comp_env += (boosted_peak - self.comp_env) * c_coef;

                // Soft-knee compression above 0.55 (~ -5.2 dBFS), ratio 3:1
                let comp_gain = if self.comp_env > 0.55 {
                    let over = self.comp_env / 0.55;
                    let compressed = 0.55 * over.powf(1.0 / 3.0);
                    (compressed / self.comp_env).min(1.0)
                } else {
                    1.0
                };

                let total_gain = self.boost_gain_cur * comp_gain;
                for ch in 0..channels {
                    let y = samples[base + ch] * total_gain;
                    // Smooth analog-style tanh saturation above 0.88 (ceiling 0.985)
                    let abs_y = y.abs();
                    samples[base + ch] = if abs_y > 0.88 {
                        let knee = 0.105;
                        y.signum() * (0.88 + knee * ((abs_y - 0.88) / knee).tanh())
                    } else {
                        y
                    };
                }
            }
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeTruePeakBlock<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    frame_count: jint,
    channels: jint,
    out_peaks: JFloatArray<'local>,
) -> jboolean {
    if frame_count <= 0 || channels <= 0 {
        return JNI_TRUE;
    }
    let frames = frame_count as usize;
    let ch = channels as usize;
    let Some(needed_samples) = frames.checked_mul(ch) else {
        return JNI_FALSE;
    };

    let samples_guard = match unsafe { env.get_array_elements(&samples, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let out_guard = match unsafe { env.get_array_elements(&out_peaks, ReleaseMode::CopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };

    if samples_guard.len() < needed_samples || out_guard.len() < frames {
        return JNI_FALSE;
    }

    let in_slice = unsafe { core::slice::from_raw_parts(samples_guard.as_ptr(), needed_samples) };
    let out_slice = unsafe { core::slice::from_raw_parts_mut(out_guard.as_ptr(), frames) };
    compute_true_peak_block(in_slice, frames, ch, out_slice);

    JNI_TRUE
}

#[no_mangle]
#[allow(clippy::too_many_arguments)]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeEqSvfSubBlock<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    samples: JFloatArray<'local>,
    frame_offset: jint,
    sub_block: jint,
    channels: jint,
    total_slots: jint,
    active_slots: JIntArray<'local>,
    active_count: jint,
    coeff_a1: JFloatArray<'local>,
    coeff_a2: JFloatArray<'local>,
    coeff_a3: JFloatArray<'local>,
    mix_input: JFloatArray<'local>,
    mix_band: JFloatArray<'local>,
    mix_low: JFloatArray<'local>,
    state: JFloatArray<'local>,
    channel_gain: JFloatArray<'local>,
) -> jboolean {
    if sub_block <= 0 || channels <= 0 || total_slots <= 0 || frame_offset < 0 || active_count < 0 {
        return JNI_FALSE;
    }
    let fo = frame_offset as usize;
    let sb = sub_block as usize;
    let ch = channels as usize;
    let ts = total_slots as usize;
    let ac = active_count as usize;
    let Some(end_samples) = (fo + sb).checked_mul(ch) else {
        return JNI_FALSE;
    };
    let Some(needed_state) = ch.checked_mul(ts).and_then(|v| v.checked_mul(2)) else {
        return JNI_FALSE;
    };

    let samples_g = match unsafe { env.get_array_elements(&samples, ReleaseMode::CopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let active_g = match unsafe { env.get_array_elements(&active_slots, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let a1_g = match unsafe { env.get_array_elements(&coeff_a1, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let a2_g = match unsafe { env.get_array_elements(&coeff_a2, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let a3_g = match unsafe { env.get_array_elements(&coeff_a3, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let m0_g = match unsafe { env.get_array_elements(&mix_input, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let m1_g = match unsafe { env.get_array_elements(&mix_band, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let m2_g = match unsafe { env.get_array_elements(&mix_low, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let state_g = match unsafe { env.get_array_elements(&state, ReleaseMode::CopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let gain_g = match unsafe { env.get_array_elements(&channel_gain, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };

    if samples_g.len() < end_samples
        || active_g.len() < ac
        || a1_g.len() < ts
        || a2_g.len() < ts
        || a3_g.len() < ts
        || m0_g.len() < ts
        || m1_g.len() < ts
        || m2_g.len() < ts
        || state_g.len() < needed_state
        || gain_g.len() < ch
    {
        return JNI_FALSE;
    }

    let samples_s = unsafe { core::slice::from_raw_parts_mut(samples_g.as_ptr(), samples_g.len()) };
    let active_s = unsafe { core::slice::from_raw_parts(active_g.as_ptr(), ac) };
    let a1_s = unsafe { core::slice::from_raw_parts(a1_g.as_ptr(), ts) };
    let a2_s = unsafe { core::slice::from_raw_parts(a2_g.as_ptr(), ts) };
    let a3_s = unsafe { core::slice::from_raw_parts(a3_g.as_ptr(), ts) };
    let m0_s = unsafe { core::slice::from_raw_parts(m0_g.as_ptr(), ts) };
    let m1_s = unsafe { core::slice::from_raw_parts(m1_g.as_ptr(), ts) };
    let m2_s = unsafe { core::slice::from_raw_parts(m2_g.as_ptr(), ts) };
    let state_s = unsafe { core::slice::from_raw_parts_mut(state_g.as_ptr(), needed_state) };
    let gain_s = unsafe { core::slice::from_raw_parts(gain_g.as_ptr(), ch) };

    for &slot in active_s {
        if slot < 0 || (slot as usize) >= ts {
            return JNI_FALSE;
        }
    }

    process_eq_svf_sub_block(
        samples_s, fo, sb, ch, ts, active_s, ac, a1_s, a2_s, a3_s, m0_s, m1_s, m2_s, state_s, gain_s,
    );
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeEnhancerCreate<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jlong {
    Box::into_raw(Box::new(AudioEnhancerState::new())) as jlong
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeEnhancerDestroy<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) {
    if handle != 0 {
        unsafe {
            drop(Box::from_raw(handle as *mut AudioEnhancerState));
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeEnhancerReset<
    'local,
>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    sample_rate: jint,
) {
    if handle != 0 {
        let state = unsafe { &mut *(handle as *mut AudioEnhancerState) };
        state.reset(sample_rate);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeEnhancerProcess<
    'local,
>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    samples: JFloatArray<'local>,
    frame_count: jint,
    channels: jint,
    noise_reduction: jboolean,
    de_crackle: jboolean,
    boost_db: jint,
) -> jboolean {
    if handle == 0 || frame_count <= 0 || channels <= 0 {
        return JNI_FALSE;
    }
    let frames = frame_count as usize;
    let ch = channels as usize;
    let Some(needed) = frames.checked_mul(ch) else {
        return JNI_FALSE;
    };

    let guard = match unsafe { env.get_array_elements(&samples, ReleaseMode::CopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    if guard.len() < needed {
        return JNI_FALSE;
    }

    let state = unsafe { &mut *(handle as *mut AudioEnhancerState) };
    let slice = unsafe { core::slice::from_raw_parts_mut(guard.as_ptr(), needed) };
    state.process_block(
        slice,
        frames,
        ch,
        noise_reduction != JNI_FALSE,
        de_crackle != JNI_FALSE,
        boost_db,
    );
    JNI_TRUE
}

#[no_mangle]
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeVersion<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    match env.new_string("upchord_dsp 0.2.0 (rust: true-peak + svf-eq + enhancer)") {
        Ok(s) => s.into_raw(),
        Err(_) => core::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn silence_gives_zero_peaks() {
        let samples = vec![0.0f32; 64 * 2];
        let mut peaks = vec![1.0f32; 64];
        compute_true_peak_block(&samples, 64, 2, &mut peaks);
        assert!(peaks.iter().all(|&p| p == 0.0));
    }

    #[test]
    fn catches_intersample_peak_at_quarter_sample_rate() {
        let frames = 64;
        let mut samples = vec![0.0f32; frames * 2];
        for i in 0..frames {
            let v = ((i as f64) * PI / 2.0 + PI / 4.0).sin() as f32;
            samples[i * 2] = v;
            samples[i * 2 + 1] = v;
        }
        let mut peaks = vec![0.0f32; frames];
        compute_true_peak_block(&samples, frames, 2, &mut peaks);
        assert!(peaks[32] > 0.98 && peaks[32] < 1.03);
    }

    #[test]
    fn eq_svf_passthrough_preserves_signal() {
        let mut samples = vec![0.25f32, -0.5, 0.75, -0.25];
        let active = [0i32];
        let a1 = [0.0f32];
        let a2 = [0.0f32];
        let a3 = [0.0f32];
        let m0 = [1.0f32];
        let m1 = [0.0f32];
        let m2 = [0.0f32];
        let mut state = [0.0f32; 4];
        let gain = [1.0f32, 1.0f32];
        process_eq_svf_sub_block(
            &mut samples, 0, 2, 2, 1, &active, 1, &a1, &a2, &a3, &m0, &m1, &m2, &mut state, &gain,
        );
        assert!((samples[0] - 0.25).abs() < 1e-6);
        assert!((samples[3] + 0.25).abs() < 1e-6);
    }

    #[test]
    fn decrackle_suppresses_isolated_spike() {
        let mut st = AudioEnhancerState::new();
        st.reset(48_000);
        let mut buf = vec![0.0f32; 64 * 2];
        // Inject a sharp digital crackle impulse at frame 30 on left channel
        buf[30 * 2] = 0.9;
        st.process_block(&mut buf, 64, 2, false, true, 0);
        // Output is 1-sample delayed, so frame 31 corresponds to input frame 30
        assert!(buf[31 * 2].abs() < 0.15, "crackle spike was not suppressed: {}", buf[31 * 2]);
    }

    #[test]
    fn audio_booster_lifts_level_within_safe_ceiling() {
        let mut st = AudioEnhancerState::new();
        st.reset(48_000);
        let frames = 2048;
        let mut buf = vec![0.0f32; frames * 2];
        for i in 0..frames {
            let v = 0.25 * ((i as f32) * 0.05).sin();
            buf[i * 2] = v;
            buf[i * 2 + 1] = v;
        }
        st.process_block(&mut buf, frames, 2, false, false, 12);
        let tail_max = buf[frames..].iter().fold(0.0f32, |m, &v| m.max(v.abs()));
        assert!(tail_max > 0.45 && tail_max <= 0.99, "unexpected boosted peak: {tail_max}");
    }
}
