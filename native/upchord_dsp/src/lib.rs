use jni::objects::{JClass, JFloatArray, ReleaseMode};
use jni::sys::{jboolean, jint, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use std::f64::consts::PI;
use std::sync::OnceLock;

/// Four phases between each pair of samples (matches TruePeakLimiter.kt).
const OVERSAMPLE: usize = 4;

/// Sixteen-tap Hann-windowed sinc interpolator (matches TruePeakLimiter.kt).
const TAPS: usize = 16;
const FIRST_TAP: isize = -((TAPS as isize) / 2 - 1); // -7
const LAST_TAP: isize = FIRST_TAP + (TAPS as isize) - 1; // +8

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

    let edge_start = (-FIRST_TAP) as usize; // 7
    let edge_end = frame_count.saturating_sub(LAST_TAP as usize); // frame_count - 8

    for frame in 0..frame_count {
        let mut peak = 0.0f32;
        if frame >= edge_start && frame < edge_end {
            // Fast interior path: all 16 taps are strictly in-bounds.
            let start_frame = frame - edge_start;
            for ch in 0..channels {
                let s0 = samples[frame * channels + ch].abs();
                if s0 > peak {
                    peak = s0;
                }
                let mut acc1 = 0.0f32;
                let mut acc2 = 0.0f32;
                let mut acc3 = 0.0f32;
                let mut idx = start_frame * channels + ch;
                for tap in 0..TAPS {
                    let v = samples[idx];
                    acc1 += p1[tap] * v;
                    acc2 += p2[tap] * v;
                    acc3 += p3[tap] * v;
                    idx += channels;
                }
                let m1 = acc1.abs();
                let m2 = acc2.abs();
                let m3 = acc3.abs();
                if m1 > peak {
                    peak = m1;
                }
                if m2 > peak {
                    peak = m2;
                }
                if m3 > peak {
                    peak = m3;
                }
            }
        } else {
            // Edge path: clamp out-of-range taps to the nearest block boundary.
            let f_isize = frame as isize;
            for ch in 0..channels {
                let s0 = samples[frame * channels + ch].abs();
                if s0 > peak {
                    peak = s0;
                }
                let mut acc1 = 0.0f32;
                let mut acc2 = 0.0f32;
                let mut acc3 = 0.0f32;
                for tap in 0..TAPS {
                    let clamped = (f_isize + FIRST_TAP + tap as isize).clamp(0, last) as usize;
                    let v = samples[clamped * channels + ch];
                    acc1 += p1[tap] * v;
                    acc2 += p2[tap] * v;
                    acc3 += p3[tap] * v;
                }
                let m1 = acc1.abs();
                let m2 = acc2.abs();
                let m3 = acc3.abs();
                if m1 > peak {
                    peak = m1;
                }
                if m2 > peak {
                    peak = m2;
                }
                if m3 > peak {
                    peak = m3;
                }
            }
        }
        out_peaks[frame] = peak;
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

    let mut env_out = match unsafe { env.unsafe_clone() } {
        Ok(e) => e,
        Err(_) => return JNI_FALSE,
    };

    let samples_guard = match unsafe { env.get_array_elements(&samples, ReleaseMode::NoCopyBack) } {
        Ok(g) => g,
        Err(_) => return JNI_FALSE,
    };
    let out_guard = match unsafe { env_out.get_array_elements(&out_peaks, ReleaseMode::CopyBack) } {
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
pub extern "system" fn Java_com_serdarkavri_upchord_playback_audio_RustDsp_nativeVersion<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jstring {
    match env.new_string("upchord_dsp 0.1.0 (rust)") {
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
        // fs/4 sine sampled at 45 degrees: sample peak is ~0.7071, true peak is ~1.0.
        let frames = 64;
        let mut samples = vec![0.0f32; frames * 2];
        for i in 0..frames {
            let v = ((i as f64) * PI / 2.0 + PI / 4.0).sin() as f32;
            samples[i * 2] = v;
            samples[i * 2 + 1] = v;
        }
        let mut peaks = vec![0.0f32; frames];
        compute_true_peak_block(&samples, frames, 2, &mut peaks);
        let mid_peak = peaks[32];
        assert!(
            mid_peak > 0.98 && mid_peak < 1.03,
            "expected ~1.0 inter-sample peak, got {mid_peak}"
        );
    }
}
