use zeroize::{Zeroize, Zeroizing};

pub const TARGET_SAMPLE_RATE: u32 = 16_000;
const FRAME_MS: usize = 20;
const SAMPLES_PER_FRAME: usize = (TARGET_SAMPLE_RATE as usize * FRAME_MS) / 1000; // 320 samples

#[derive(Debug, Clone, Copy)]
pub struct VadConfig {
    /// RMS threshold in 16-bit PCM scale (0..=32768).
    pub speech_rms_threshold: f32,
    /// Padding kept before first speech frame and after last speech frame (ms).
    pub edge_padding_ms: usize,
    /// Internal silence >= this duration (ms) is compressed.
    pub long_silence_threshold_ms: usize,
    /// Target duration (ms) to compress long internal silence into.
    pub compressed_silence_ms: usize,
    /// Minimum total active speech duration (ms) required to avoid skipping API call.
    pub min_speech_ms: usize,
}

impl Default for VadConfig {
    fn default() -> Self {
        Self {
            speech_rms_threshold: 300.0,
            edge_padding_ms: 200,
            long_silence_threshold_ms: 1_200,
            compressed_silence_ms: 400,
            min_speech_ms: 400,
        }
    }
}

#[derive(Debug)]
pub enum VadResult {
    Speech {
        samples: Zeroizing<Vec<i16>>,
        active_speech_ms: u32,
        trimmed_duration_ms: u32,
    },
    NoSpeech,
}

pub fn mixdown_to_mono(samples: &[f32], channels: usize) -> Vec<f32> {
    if channels <= 1 {
        return samples.to_vec();
    }
    let frame_count = samples.len() / channels;
    let mut mono = Vec::with_capacity(frame_count);
    let inv = 1.0 / channels as f32;
    for frame in samples.chunks_exact(channels) {
        let sum: f32 = frame.iter().copied().sum();
        mono.push(sum * inv);
    }
    mono
}

pub fn resample_linear(samples: &[f32], src_rate: u32, dst_rate: u32) -> Vec<f32> {
    if samples.is_empty() || src_rate == 0 || dst_rate == 0 {
        return Vec::new();
    }
    if src_rate == dst_rate {
        return samples.to_vec();
    }
    let ratio = src_rate as f64 / dst_rate as f64;
    let out_len = ((samples.len() as f64) / ratio).round().max(1.0) as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let src_pos = i as f64 * ratio;
        let idx = src_pos.floor() as usize;
        let frac = (src_pos - idx as f64) as f32;
        let s0 = samples[idx.min(samples.len() - 1)];
        let s1 = samples[(idx + 1).min(samples.len() - 1)];
        out.push(s0 + (s1 - s0) * frac);
    }
    out
}

pub fn f32_to_i16_pcm(samples: &[f32]) -> Zeroizing<Vec<i16>> {
    let mut out = Vec::with_capacity(samples.len());
    for &s in samples {
        let clamped = s.clamp(-1.0, 1.0);
        let scaled = (clamped * i16::MAX as f32).round() as i16;
        out.push(scaled);
    }
    Zeroizing::new(out)
}

pub fn compute_rms_f32(samples: &[f32]) -> f32 {
    if samples.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = samples
        .iter()
        .map(|&s| {
            let v = s as f64;
            v * v
        })
        .sum();
    (sum_sq / samples.len() as f64).sqrt().min(1.0) as f32
}

fn frame_rms_i16(frame: &[i16]) -> f32 {
    if frame.is_empty() {
        return 0.0;
    }
    let sum_sq: f64 = frame
        .iter()
        .map(|&s| {
            let v = s as f64;
            v * v
        })
        .sum();
    (sum_sq / frame.len() as f64).sqrt() as f32
}

/// Safe VAD trimming:
/// - Trims leading/trailing silence while keeping `edge_padding_ms` (200ms) padding.
/// - Compresses internal silence runs >= `long_silence_threshold_ms` (1200ms) to `compressed_silence_ms` (400ms).
/// - Skips audio if active speech < `min_speech_ms` (400ms).
pub fn trim_silence_vad(samples: &[i16], config: VadConfig) -> VadResult {
    if samples.is_empty() {
        return VadResult::NoSpeech;
    }

    let frames: Vec<&[i16]> = samples.chunks(SAMPLES_PER_FRAME).collect();
    let is_speech: Vec<bool> = frames
        .iter()
        .map(|f| frame_rms_i16(f) >= config.speech_rms_threshold)
        .collect();

    let active_samples: usize = frames
        .iter()
        .zip(is_speech.iter())
        .filter(|(_, &speech)| speech)
        .map(|(frame, _)| frame.len())
        .sum();
    let min_speech_samples = (TARGET_SAMPLE_RATE as usize * config.min_speech_ms) / 1000;
    let active_speech_ms = ((active_samples as u64 * 1000) / TARGET_SAMPLE_RATE as u64) as u32;
    if active_samples < min_speech_samples {
        return VadResult::NoSpeech;
    }

    let first_speech = match is_speech.iter().position(|&b| b) {
        Some(idx) => idx,
        None => return VadResult::NoSpeech,
    };
    let last_speech = match is_speech.iter().rposition(|&b| b) {
        Some(idx) => idx,
        None => return VadResult::NoSpeech,
    };

    let pad_frames = config.edge_padding_ms / FRAME_MS;
    let start_frame = first_speech.saturating_sub(pad_frames);
    let end_frame = (last_speech + pad_frames).min(frames.len() - 1);

    let long_silence_frames = config.long_silence_threshold_ms / FRAME_MS;
    let compressed_frames = config.compressed_silence_ms / FRAME_MS;

    let mut out = Vec::with_capacity((end_frame - start_frame + 1) * SAMPLES_PER_FRAME);

    // Emit leading padding up to first_speech
    for frame in &frames[start_frame..first_speech] {
        out.extend_from_slice(frame);
    }

    // Walk from first_speech..=last_speech, compressing long internal silence runs
    let mut idx = first_speech;
    while idx <= last_speech {
        if is_speech[idx] {
            out.extend_from_slice(frames[idx]);
            idx += 1;
        } else {
            let run_start = idx;
            while idx <= last_speech && !is_speech[idx] {
                idx += 1;
            }
            let run_len = idx - run_start;
            if run_len >= long_silence_frames {
                let half = compressed_frames / 2;
                let tail = compressed_frames - half;
                for frame in &frames[run_start..run_start + half] {
                    out.extend_from_slice(frame);
                }
                for frame in &frames[idx - tail..idx] {
                    out.extend_from_slice(frame);
                }
            } else {
                for frame in &frames[run_start..idx] {
                    out.extend_from_slice(frame);
                }
            }
        }
    }

    // Emit trailing padding after last_speech
    if last_speech < end_frame {
        for frame in &frames[last_speech + 1..=end_frame] {
            out.extend_from_slice(frame);
        }
    }

    let trimmed_duration_ms = ((out.len() as u64 * 1000) / TARGET_SAMPLE_RATE as u64) as u32;
    VadResult::Speech {
        samples: Zeroizing::new(out),
        active_speech_ms,
        trimmed_duration_ms,
    }
}

/// Splits audio into chunks of at most `max_samples`, cutting in the quietest 200 ms found
/// within the last 30 s of each chunk.
pub fn split_at_silence(samples: &[i16], max_samples: usize) -> Vec<&[i16]> {
    const WINDOW: usize = SAMPLES_PER_FRAME * 10;
    const SEARCH: usize = TARGET_SAMPLE_RATE as usize * 30;

    let mut chunks = Vec::new();
    let mut rest = samples;
    while rest.len() > max_samples {
        let search_from = max_samples.saturating_sub(SEARCH).max(max_samples / 2);
        let cut = rest[search_from..max_samples]
            .chunks_exact(WINDOW)
            .enumerate()
            .min_by(|(_, a), (_, b)| frame_rms_i16(a).total_cmp(&frame_rms_i16(b)))
            .map_or(max_samples, |(i, _)| search_from + i * WINDOW + WINDOW / 2);
        let (chunk, tail) = rest.split_at(cut);
        chunks.push(chunk);
        rest = tail;
    }
    if !rest.is_empty() {
        chunks.push(rest);
    }
    chunks
}

/// Encodes 16kHz mono 16-bit PCM into a RAM WAV buffer wrapped in `Zeroizing`.
pub fn encode_wav_16khz_mono(samples: &[i16]) -> Zeroizing<Vec<u8>> {
    let data_bytes = (samples.len() * 2) as u32;
    let riff_size = 36u32.saturating_add(data_bytes);
    let byte_rate = TARGET_SAMPLE_RATE * 2; // 16000 * 1ch * 2bytes

    let mut buf = Vec::with_capacity(44 + data_bytes as usize);
    buf.extend_from_slice(b"RIFF");
    buf.extend_from_slice(&riff_size.to_le_bytes());
    buf.extend_from_slice(b"WAVE");
    buf.extend_from_slice(b"fmt ");
    buf.extend_from_slice(&16u32.to_le_bytes()); // PCM fmt chunk size
    buf.extend_from_slice(&1u16.to_le_bytes()); // AudioFormat = 1 (PCM)
    buf.extend_from_slice(&1u16.to_le_bytes()); // NumChannels = 1
    buf.extend_from_slice(&TARGET_SAMPLE_RATE.to_le_bytes());
    buf.extend_from_slice(&byte_rate.to_le_bytes());
    buf.extend_from_slice(&2u16.to_le_bytes()); // BlockAlign = 2
    buf.extend_from_slice(&16u16.to_le_bytes()); // BitsPerSample = 16
    buf.extend_from_slice(b"data");
    buf.extend_from_slice(&data_bytes.to_le_bytes());

    for &s in samples {
        buf.extend_from_slice(&s.to_le_bytes());
    }

    Zeroizing::new(buf)
}

/// Helper to explicitly zeroize a sample slice.
pub fn zeroize_f32_vec(mut buf: Vec<f32>) {
    buf.zeroize();
    drop(buf);
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn split_at_silence_cuts_in_the_pause_and_loses_nothing() {
        let sec = TARGET_SAMPLE_RATE as usize;
        let mut audio = vec![4_000i16; sec * 10];
        audio[sec * 7..sec * 8].fill(0);
        let chunks = split_at_silence(&audio, sec * 9);
        assert_eq!(chunks.len(), 2);
        assert!((sec * 7..sec * 8).contains(&chunks[0].len()));
        assert_eq!(chunks.concat(), audio);

        // No pause and a size limit below one window still make progress.
        for max in [1, 5_000, sec] {
            let loud = vec![4_000i16; sec * 2 + 7];
            let chunks = split_at_silence(&loud, max);
            assert!(chunks.iter().all(|c| !c.is_empty() && c.len() <= max));
            assert_eq!(chunks.concat(), loud);
        }
        assert_eq!(split_at_silence(&audio, audio.len()).len(), 1);
        assert!(split_at_silence(&[], 10).is_empty());
    }

    fn silence_ms(ms: usize) -> Vec<i16> {
        vec![0i16; (TARGET_SAMPLE_RATE as usize * ms) / 1000]
    }

    fn tone_ms(ms: usize, amplitude: i16) -> Vec<i16> {
        let len = (TARGET_SAMPLE_RATE as usize * ms) / 1000;
        (0..len)
            .map(|i| {
                let phase = 2.0 * std::f32::consts::PI * 440.0 * (i as f32)
                    / TARGET_SAMPLE_RATE as f32;
                (phase.sin() * amplitude as f32) as i16
            })
            .collect()
    }

    #[test]
    fn mixdown_and_resample_to_16khz() {
        // 48kHz stereo 1 second -> 16kHz mono 1 second
        let mut stereo = Vec::with_capacity(48_000 * 2);
        for _ in 0..48_000 {
            stereo.push(0.5);
            stereo.push(0.1);
        }
        let mono = mixdown_to_mono(&stereo, 2);
        assert_eq!(mono.len(), 48_000);
        assert!((mono[0] - 0.3).abs() < 1e-5);

        let resampled = resample_linear(&mono, 48_000, TARGET_SAMPLE_RATE);
        assert_eq!(resampled.len(), 16_000);
        assert!((resampled[100] - 0.3).abs() < 1e-4);
    }

    #[test]
    fn vad_skips_pure_silence_and_short_speech() {
        let silent = silence_ms(2000);
        assert!(matches!(
            trim_silence_vad(&silent, VadConfig::default()),
            VadResult::NoSpeech
        ));

        let mut short = silence_ms(500);
        short.extend(tone_ms(300, 6000)); // < 400ms
        short.extend(silence_ms(500));
        assert!(matches!(
            trim_silence_vad(&short, VadConfig::default()),
            VadResult::NoSpeech
        ));
    }

    #[test]
    fn vad_min_speech_boundary_399ms_vs_400ms() {
        // 399ms = 6384 samples (< 6400 samples for 400ms) -> must be NoSpeech
        let speech_399 = tone_ms(399, 8000);
        assert_eq!(speech_399.len(), 6384);
        assert!(matches!(
            trim_silence_vad(&speech_399, VadConfig::default()),
            VadResult::NoSpeech
        ));

        // 400ms = 6400 samples -> must be Speech
        let speech_400 = tone_ms(400, 8000);
        assert_eq!(speech_400.len(), 6400);
        match trim_silence_vad(&speech_400, VadConfig::default()) {
            VadResult::Speech {
                active_speech_ms, ..
            } => assert_eq!(active_speech_ms, 400),
            VadResult::NoSpeech => panic!("400ms speech must be detected"),
        }
    }

    #[test]
    fn vad_preserves_200ms_edge_padding_and_compresses_long_silence() {
        // 1000ms leading silence + 600ms speech + 2000ms silence + 600ms speech + 1000ms trailing silence
        // Expected: 200ms + 600ms + 400ms + 600ms + 200ms = 2000ms
        let mut audio = Vec::new();
        audio.extend(silence_ms(1000));
        audio.extend(tone_ms(600, 8000));
        audio.extend(silence_ms(2000));
        audio.extend(tone_ms(600, 8000));
        audio.extend(silence_ms(1000));

        match trim_silence_vad(&audio, VadConfig::default()) {
            VadResult::Speech {
                samples,
                active_speech_ms,
                trimmed_duration_ms,
            } => {
                assert_eq!(active_speech_ms, 1200);
                assert_eq!(trimmed_duration_ms, 2000);
                assert_eq!(samples.len(), 32_000);
            }
            VadResult::NoSpeech => panic!("expected speech"),
        }
    }

    #[test]
    fn vad_keeps_short_internal_pause_intact() {
        // 500ms leading silence + 500ms speech + 800ms pause (<1200ms) + 500ms speech + 500ms trailing
        // Expected: 200 + 500 + 800 + 500 + 200 = 2200ms
        let mut audio = Vec::new();
        audio.extend(silence_ms(500));
        audio.extend(tone_ms(500, 8000));
        audio.extend(silence_ms(800));
        audio.extend(tone_ms(500, 8000));
        audio.extend(silence_ms(500));

        match trim_silence_vad(&audio, VadConfig::default()) {
            VadResult::Speech {
                trimmed_duration_ms,
                ..
            } => {
                assert_eq!(trimmed_duration_ms, 2200);
            }
            VadResult::NoSpeech => panic!("expected speech"),
        }
    }

    #[test]
    fn wav_encoding_header_is_valid_16khz_mono_pcm() {
        let samples = tone_ms(100, 5000); // 1600 samples = 3200 bytes
        let wav = encode_wav_16khz_mono(&samples);
        assert_eq!(&wav[0..4], b"RIFF");
        assert_eq!(&wav[8..12], b"WAVE");
        assert_eq!(&wav[12..16], b"fmt ");
        assert_eq!(u16::from_le_bytes([wav[20], wav[21]]), 1); // PCM
        assert_eq!(u16::from_le_bytes([wav[22], wav[23]]), 1); // Mono
        assert_eq!(
            u32::from_le_bytes([wav[24], wav[25], wav[26], wav[27]]),
            16_000
        );
        assert_eq!(u16::from_le_bytes([wav[34], wav[35]]), 16); // 16-bit
        assert_eq!(&wav[36..40], b"data");
        assert_eq!(
            u32::from_le_bytes([wav[40], wav[41], wav[42], wav[43]]),
            3200
        );
        assert_eq!(wav.len(), 44 + 3200);
    }
}
