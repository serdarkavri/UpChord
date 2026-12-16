use std::collections::HashMap;
use std::f32::consts::PI;
use std::fs::File;
use std::io::{BufReader, BufWriter, Read, Write};
use std::sync::{Mutex, OnceLock};

const TARGET_SR: usize = 11_025;
const FFT_SIZE: usize = 1024;
const HOP_SIZE: usize = 256;
const INDEX_MAGIC: &[u8; 4] = b"SHZM";

#[derive(Clone, Debug)]
pub struct ShazamMatch {
    pub track_id: String,
    pub offset_ms: i64,
    pub score: usize,
    pub confidence: f32,
}

#[derive(Default)]
struct ShazamIndex {
    tracks: Vec<String>,
    track_map: HashMap<String, u32>,
    buckets: HashMap<u32, Vec<(u32, u16)>>,
}

static INDEX: Mutex<Option<ShazamIndex>> = Mutex::new(None);
static HANN_1024: OnceLock<[f32; FFT_SIZE]> = OnceLock::new();

fn hann_window() -> &'static [f32; FFT_SIZE] {
    HANN_1024.get_or_init(|| {
        let mut w = [0.0f32; FFT_SIZE];
        for (i, dst) in w.iter_mut().enumerate() {
            *dst = 0.5 * (1.0 - (2.0 * PI * (i as f32) / (FFT_SIZE as f32)).cos());
        }
        w
    })
}

fn with_index<R>(f: impl FnOnce(&mut ShazamIndex) -> R) -> R {
    let mut guard = INDEX.lock().unwrap_or_else(|e| e.into_inner());
    let idx = guard.get_or_insert_with(ShazamIndex::default);
    f(idx)
}

pub fn index_track_count() -> usize {
    with_index(|idx| idx.tracks.len())
}

pub fn has_track(track_id: &str) -> bool {
    with_index(|idx| idx.track_map.contains_key(track_id))
}

pub fn index_track(track_id: &str, samples: &[f32], sample_rate: u32, channels: usize) -> usize {
    let hashes = extract_hashes(samples, sample_rate, channels);
    if hashes.is_empty() {
        return 0;
    }
    let count = hashes.len();
    with_index(|idx| {
        if idx.track_map.contains_key(track_id) {
            return;
        }
        let tid = idx.tracks.len() as u32;
        idx.tracks.push(track_id.to_string());
        idx.track_map.insert(track_id.to_string(), tid);
        for (h, t1) in hashes {
            idx.buckets.entry(h).or_default().push((tid, t1));
        }
    });
    count
}

pub fn match_snippet(samples: &[f32], sample_rate: u32, channels: usize) -> Option<ShazamMatch> {
    let hashes = extract_hashes(samples, sample_rate, channels);
    if hashes.len() < 8 {
        return None;
    }
    with_index(|idx| {
        if idx.tracks.is_empty() {
            return None;
        }
        let mut histograms: HashMap<(u32, i32), usize> = HashMap::new();
        for (h, q_t) in &hashes {
            if let Some(entries) = idx.buckets.get(h) {
                for &(tid, db_t) in entries {
                    let delta = (db_t as i32) - (*q_t as i32);
                    *histograms.entry((tid, delta)).or_insert(0) += 1;
                }
            }
        }
        let mut best_by_track: HashMap<u32, (i32, usize)> = HashMap::new();
        for ((tid, delta), votes) in histograms {
            let entry = best_by_track.entry(tid).or_insert((delta, 0));
            if votes > entry.1 {
                *entry = (delta, votes);
            }
        }
        let mut ranked: Vec<(u32, i32, usize)> = best_by_track
            .into_iter()
            .map(|(tid, (delta, votes))| (tid, delta, votes))
            .collect();
        ranked.sort_by(|a, b| b.2.cmp(&a.2));

        let &(best_tid, best_delta, best_votes) = ranked.first()?;
        if best_votes < 6 {
            return None;
        }
        let second_votes = ranked.get(1).map(|r| r.2).unwrap_or(0);
        let ratio = (best_votes as f32) / ((second_votes.max(1)) as f32);
        let confidence = ((best_votes as f32 / 24.0).min(0.85) + (ratio - 1.0).clamp(0.0, 0.15))
            .clamp(0.15, 0.99);
        let offset_ms = ((best_delta as f64) * (HOP_SIZE as f64) / (TARGET_SR as f64) * 1000.0)
            .round() as i64;
        Some(ShazamMatch {
            track_id: idx.tracks[best_tid as usize].clone(),
            offset_ms: offset_ms.max(0),
            score: best_votes,
            confidence,
        })
    })
}

pub fn save_index(path: &str) -> Result<(), String> {
    with_index(|idx| {
        let file = File::create(path).map_err(|e| format!("Failed creating shazam index: {e}"))?;
        let mut w = BufWriter::new(file);
        w.write_all(INDEX_MAGIC).map_err(|e| e.to_string())?;
        w.write_all(&(idx.tracks.len() as u32).to_le_bytes())
            .map_err(|e| e.to_string())?;
        for t in &idx.tracks {
            let b = t.as_bytes();
            w.write_all(&(b.len() as u16).to_le_bytes())
                .map_err(|e| e.to_string())?;
            w.write_all(b).map_err(|e| e.to_string())?;
        }
        let total_entries: usize = idx.buckets.values().map(|v| v.len()).sum();
        w.write_all(&(total_entries as u32).to_le_bytes())
            .map_err(|e| e.to_string())?;
        for (&hash, list) in &idx.buckets {
            for &(tid, t1) in list {
                w.write_all(&hash.to_le_bytes()).map_err(|e| e.to_string())?;
                w.write_all(&tid.to_le_bytes()).map_err(|e| e.to_string())?;
                w.write_all(&t1.to_le_bytes()).map_err(|e| e.to_string())?;
            }
        }
        w.flush().map_err(|e| e.to_string())
    })
}

pub fn load_index(path: &str) -> Result<usize, String> {
    let file = File::open(path).map_err(|e| format!("Failed opening shazam index: {e}"))?;
    let mut r = BufReader::new(file);
    let mut magic = [0u8; 4];
    r.read_exact(&mut magic).map_err(|e| e.to_string())?;
    if &magic != INDEX_MAGIC {
        return Err("Invalid shazam index magic".to_string());
    }
    let n_tracks = read_u32(&mut r)? as usize;
    let mut tracks = Vec::with_capacity(n_tracks);
    let mut track_map = HashMap::with_capacity(n_tracks);
    for i in 0..n_tracks {
        let len = read_u16(&mut r)? as usize;
        let mut buf = vec![0u8; len];
        r.read_exact(&mut buf).map_err(|e| e.to_string())?;
        let id = String::from_utf8_lossy(&buf).into_owned();
        track_map.insert(id.clone(), i as u32);
        tracks.push(id);
    }
    let n_entries = read_u32(&mut r)? as usize;
    let mut buckets: HashMap<u32, Vec<(u32, u16)>> = HashMap::new();
    for _ in 0..n_entries {
        let h = read_u32(&mut r)?;
        let tid = read_u32(&mut r)?;
        let t1 = read_u16(&mut r)?;
        buckets.entry(h).or_default().push((tid, t1));
    }
    with_index(|idx| {
        idx.tracks = tracks;
        idx.track_map = track_map;
        idx.buckets = buckets;
        idx.tracks.len()
    })
    .pipe_ok()
}

trait PipeOk: Sized {
    fn pipe_ok(self) -> Result<Self, String> {
        Ok(self)
    }
}
impl<T> PipeOk for T {}

pub fn extract_hashes(samples: &[f32], sample_rate: u32, channels: usize) -> Vec<(u32, u16)> {
    let mono = downsample_mono_11k(samples, sample_rate, channels);
    if mono.len() < FFT_SIZE {
        return Vec::new();
    }
    let hann = hann_window();
    let bands: [(usize, usize); 6] = [
        (3, 8),     // 32 - 86 Hz
        (8, 18),    // 86 - 194 Hz
        (18, 38),   // 194 - 409 Hz
        (38, 82),   // 409 - 883 Hz
        (82, 180),  // 883 - 1938 Hz
        (180, 450), // 1938 - 4845 Hz
    ];

    let n_frames = (mono.len() - FFT_SIZE) / HOP_SIZE + 1;
    let mut peaks: Vec<(u16, u16)> = Vec::with_capacity(n_frames * 3);
    let mut re = [0.0f32; FFT_SIZE];
    let mut im = [0.0f32; FFT_SIZE];
    let mut mag = [0.0f32; FFT_SIZE / 2];

    for frame in 0..n_frames {
        let start = frame * HOP_SIZE;
        for i in 0..FFT_SIZE {
            re[i] = mono[start + i] * hann[i];
            im[i] = 0.0;
        }
        fft_radix2(&mut re, &mut im);
        for k in 0..FFT_SIZE / 2 {
            mag[k] = (re[k] * re[k] + im[k] * im[k]).sqrt();
        }
        let mut band_peaks = [(0usize, 0.0f32); 6];
        let mut sum_peak = 0.0f32;
        for (bi, &(lo, hi)) in bands.iter().enumerate() {
            let mut best_bin = lo;
            let mut best_val = 0.0f32;
            for k in lo..hi {
                if mag[k] > best_val {
                    best_val = mag[k];
                    best_bin = k;
                }
            }
            band_peaks[bi] = (best_bin, best_val);
            sum_peak += best_val;
        }
        let threshold = (sum_peak / 6.0) * 1.15;
        for &(bin, val) in &band_peaks {
            if val > threshold && val > 1e-4 {
                peaks.push((frame as u16, bin as u16));
            }
        }
    }

    let mut hashes = Vec::with_capacity(peaks.len() * 4);
    for (i, &(t1, f1)) in peaks.iter().enumerate() {
        let mut targets = 0usize;
        for &(t2, f2) in peaks.iter().skip(i + 1) {
            let dt = t2.saturating_sub(t1);
            if dt < 2 {
                continue;
            }
            if dt > 64 {
                break;
            }
            let hash = (((f1 as u32) & 0x3FF) << 20)
                | (((f2 as u32) & 0x3FF) << 10)
                | ((dt as u32) & 0x3FF);
            hashes.push((hash, t1));
            targets += 1;
            if targets >= 5 {
                break;
            }
        }
    }
    hashes
}

fn downsample_mono_11k(samples: &[f32], sample_rate: u32, channels: usize) -> Vec<f32> {
    if samples.is_empty() || sample_rate == 0 || channels == 0 {
        return Vec::new();
    }
    let frames = samples.len() / channels;
    let mut mono = Vec::with_capacity(frames);
    if channels == 1 {
        mono.extend_from_slice(&samples[..frames]);
    } else {
        for f in 0..frames {
            let mut sum = 0.0f32;
            for c in 0..channels {
                sum += samples[f * channels + c];
            }
            mono.push(sum / (channels as f32));
        }
    }
    if sample_rate == TARGET_SR as u32 {
        return mono;
    }
    let ratio = (sample_rate as f64) / (TARGET_SR as f64);
    let out_len = ((frames as f64) / ratio).floor() as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = (i as f64) * ratio;
        let idx = pos as usize;
        let frac = (pos - idx as f64) as f32;
        let s0 = mono[idx];
        let s1 = mono.get(idx + 1).copied().unwrap_or(s0);
        out.push(s0 + (s1 - s0) * frac);
    }
    out
}

fn fft_radix2(re: &mut [f32; FFT_SIZE], im: &mut [f32; FFT_SIZE]) {
    let n = FFT_SIZE;
    let mut j = 0usize;
    for i in 1..n {
        let mut bit = n >> 1;
        while (j & bit) != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if i < j {
            re.swap(i, j);
            im.swap(i, j);
        }
    }
    let mut len = 2usize;
    while len <= n {
        let ang = -2.0 * PI / (len as f32);
        let wlen_re = ang.cos();
        let wlen_im = ang.sin();
        let half = len / 2;
        for i in (0..n).step_by(len) {
            let mut w_re = 1.0f32;
            let mut w_im = 0.0f32;
            for k in 0..half {
                let u_re = re[i + k];
                let u_im = im[i + k];
                let v_re = re[i + k + half] * w_re - im[i + k + half] * w_im;
                let v_im = re[i + k + half] * w_im + im[i + k + half] * w_re;
                re[i + k] = u_re + v_re;
                im[i + k] = u_im + v_im;
                re[i + k + half] = u_re - v_re;
                im[i + k + half] = u_im - v_im;
                let next_re = w_re * wlen_re - w_im * wlen_im;
                w_im = w_re * wlen_im + w_im * wlen_re;
                w_re = next_re;
            }
        }
        len <<= 1;
    }
}

fn read_u32(r: &mut impl Read) -> Result<u32, String> {
    let mut b = [0u8; 4];
    r.read_exact(&mut b).map_err(|e| e.to_string())?;
    Ok(u32::from_le_bytes(b))
}

fn read_u16(r: &mut impl Read) -> Result<u16, String> {
    let mut b = [0u8; 2];
    r.read_exact(&mut b).map_err(|e| e.to_string())?;
    Ok(u16::from_le_bytes(b))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn constellation_fingerprints_match_time_shifted_snippet() {
        let sr = 16_000u32;
        let len = sr as usize * 6;
        let mut song = Vec::with_capacity(len);
        for i in 0..len {
            let t = i as f32 / sr as f32;
            let f1 = 220.0 + ((i / 4000) % 5) as f32 * 110.0;
            let f2 = 880.0 + ((i / 3000) % 4) as f32 * 220.0;
            song.push(0.5 * (2.0 * PI * f1 * t).sin() + 0.4 * (2.0 * PI * f2 * t).sin());
        }
        let n_hashes = index_track("test_track_shazam", &song, sr, 1);
        assert!(n_hashes > 10);

        // Slice 2.0s..5.5s as mic snippet with mild noise
        let snippet = &song[(sr as usize * 2)..(sr as usize * 5 + sr as usize / 2)];
        let m = match_snippet(snippet, sr, 1).expect("expected shazam match");
        assert_eq!(m.track_id, "test_track_shazam");
        assert!(m.score >= 6);
    }
}
