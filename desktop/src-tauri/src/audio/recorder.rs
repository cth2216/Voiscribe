use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::SampleFormat;
use serde::Serialize;
use zeroize::{Zeroize, Zeroizing};

use super::dsp::{
    compute_rms_f32, f32_to_i16_pcm, mixdown_to_mono, resample_linear, zeroize_f32_vec,
    TARGET_SAMPLE_RATE,
};
use super::AudioError;

const CHUNK_LEN: usize = 4096;

/// Fixed-size chunked sample buffer that never reallocates/copies previously recorded PCM
/// onto a new heap allocation, and zeroizes every chunk on drop.
struct ChunkedF32Buffer {
    chunks: Vec<Box<[f32; CHUNK_LEN]>>,
    tail_len: usize,
    total_len: usize,
}

impl ChunkedF32Buffer {
    fn new() -> Self {
        Self {
            chunks: Vec::new(),
            tail_len: CHUNK_LEN,
            total_len: 0,
        }
    }

    fn push_slice(&mut self, mut src: &[f32]) {
        while !src.is_empty() {
            if self.tail_len == CHUNK_LEN {
                self.chunks.push(Box::new([0.0f32; CHUNK_LEN]));
                self.tail_len = 0;
            }
            let chunk = self.chunks.last_mut().expect("chunk exists");
            let space = CHUNK_LEN - self.tail_len;
            let n = space.min(src.len());
            chunk[self.tail_len..self.tail_len + n].copy_from_slice(&src[..n]);
            self.tail_len += n;
            self.total_len += n;
            src = &src[n..];
        }
    }

    /// Copies all chunks into a single exact-capacity `Vec<f32>` (zero reallocations)
    /// and zeroizes all source chunks when dropped.
    fn into_flat_exact(self) -> Vec<f32> {
        let mut out = Vec::with_capacity(self.total_len);
        let chunk_count = self.chunks.len();
        for (idx, chunk) in self.chunks.iter().enumerate() {
            let valid = if idx + 1 == chunk_count {
                self.tail_len
            } else {
                CHUNK_LEN
            };
            out.extend_from_slice(&chunk[..valid]);
        }
        out
    }

    fn clear_and_zeroize(&mut self) {
        for chunk in &mut self.chunks {
            chunk.as_mut_slice().zeroize();
        }
        self.chunks.clear();
        self.tail_len = CHUNK_LEN;
        self.total_len = 0;
    }
}

impl Drop for ChunkedF32Buffer {
    fn drop(&mut self) {
        self.clear_and_zeroize();
    }
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MicStatus {
    pub connected: bool,
    pub device_name: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LevelUpdate {
    pub rms: f32,
    pub elapsed_secs: f32,
    pub remaining_secs: u32,
    pub countdown_active: bool,
}

#[derive(Debug)]
pub struct RecordedAudio {
    pub pcm_16khz_mono: Zeroizing<Vec<i16>>,
    pub duration_ms: u32,
}

struct ActiveCapture {
    session_id: u64,
    stop_flag: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
    join_handle: JoinHandle<Result<RecordedAudio, AudioError>>,
}

#[derive(Default)]
pub struct AudioRecorder {
    active: Mutex<Option<ActiveCapture>>,
}

#[derive(Debug, Clone)]
pub struct VadAutoStopConfig {
    pub silence_secs: f32,
    pub armed: Arc<AtomicBool>,
}

#[derive(Debug, Clone)]
pub struct VadAutoStopTracker {
    silence_ms_threshold: u64,
    cumulative_speech_ms: u64,
    silence_ms: u64,
}

impl VadAutoStopTracker {
    pub const SPEECH_RMS_THRESHOLD: f32 = 0.015;
    pub const MIN_CUMULATIVE_SPEECH_MS: u64 = 240;

    pub fn new(silence_secs: f32) -> Self {
        let clamped = if silence_secs.is_finite() {
            silence_secs.clamp(0.8, 5.0)
        } else {
            1.8
        };
        Self {
            silence_ms_threshold: (clamped * 1000.0).round() as u64,
            cumulative_speech_ms: 0,
            silence_ms: 0,
        }
    }

    pub fn update(&mut self, rms: f32, dt_ms: u64, armed: bool) -> bool {
        if !armed {
            return false;
        }
        if rms >= Self::SPEECH_RMS_THRESHOLD {
            self.cumulative_speech_ms = self.cumulative_speech_ms.saturating_add(dt_ms);
            self.silence_ms = 0;
            false
        } else if self.cumulative_speech_ms >= Self::MIN_CUMULATIVE_SPEECH_MS {
            self.silence_ms = self.silence_ms.saturating_add(dt_ms);
            self.silence_ms >= self.silence_ms_threshold
        } else {
            self.cumulative_speech_ms = 0;
            self.silence_ms = 0;
            false
        }
    }
}

pub fn list_input_devices() -> Vec<String> {
    let host = cpal::default_host();
    let Ok(devices) = host.input_devices() else {
        return Vec::new();
    };
    let mut names = Vec::new();
    for dev in devices {
        if let Ok(name) = dev.name() {
            if !name.trim().is_empty() && !names.contains(&name) {
                names.push(name);
            }
        }
    }
    names
}

impl AudioRecorder {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn check_microphone_status(preferred_device: Option<&str>) -> MicStatus {
        let host = cpal::default_host();
        if let Some(target) = preferred_device.filter(|s| !s.trim().is_empty()) {
            if let Ok(mut devs) = host.input_devices() {
                if let Some(device) = devs.find(|d| d.name().ok().as_deref() == Some(target)) {
                    return MicStatus {
                        connected: true,
                        device_name: device.name().ok(),
                    };
                }
            }
        }
        match host.default_input_device() {
            Some(device) => MicStatus {
                connected: true,
                device_name: device.name().ok(),
            },
            None => MicStatus {
                connected: false,
                device_name: None,
            },
        }
    }

    pub fn is_recording(&self) -> bool {
        self.active
            .lock()
            .map(|guard| guard.is_some())
            .unwrap_or(false)
    }

    pub fn active_session_id(&self) -> Option<u64> {
        self.active
            .lock()
            .ok()
            .and_then(|guard| guard.as_ref().map(|c| c.session_id))
    }

    pub fn start<FLevel, FAutoStop>(
        &self,
        session_id: u64,
        max_duration_secs: u32,
        preferred_device: Option<String>,
        vad_config: Option<VadAutoStopConfig>,
        on_level: FLevel,
        on_auto_stop: FAutoStop,
    ) -> Result<(), AudioError>
    where
        FLevel: Fn(LevelUpdate) + Send + 'static,
        FAutoStop: FnOnce() + Send + 'static,
    {
        let mut guard = self
            .active
            .lock()
            .map_err(|_| AudioError::StreamBuild("내부 잠금 오류".into()))?;
        if guard.is_some() {
            return Err(AudioError::AlreadyRecording);
        }

        let stop_flag = Arc::new(AtomicBool::new(false));
        let cancel_flag = Arc::new(AtomicBool::new(false));
        let stop_clone = Arc::clone(&stop_flag);
        let cancel_clone = Arc::clone(&cancel_flag);

        let (ready_tx, ready_rx) = mpsc::channel::<Result<(), AudioError>>();

        let join_handle = thread::spawn(move || {
            capture_thread_main(
                max_duration_secs,
                preferred_device,
                vad_config,
                stop_clone,
                cancel_clone,
                ready_tx,
                on_level,
                on_auto_stop,
            )
        });

        match ready_rx.recv() {
            Ok(Ok(())) => {
                *guard = Some(ActiveCapture {
                    session_id,
                    stop_flag,
                    cancel_flag,
                    join_handle,
                });
                Ok(())
            }
            Ok(Err(err)) => {
                let _ = join_handle.join();
                Err(err)
            }
            Err(_) => {
                let _ = join_handle.join();
                Err(AudioError::StreamBuild(
                    "녹음 스레드 초기화에 실패했습니다.".into(),
                ))
            }
        }
    }

    /// Atomically verifies `expected_session_id` and takes ownership of the active capture
    /// inside a single mutex lock, returning `Ok(None)` if the session does not match.
    pub fn stop_for_session(
        &self,
        expected_session_id: u64,
    ) -> Result<Option<RecordedAudio>, AudioError> {
        let capture = {
            let mut guard = self
                .active
                .lock()
                .map_err(|_| AudioError::StreamBuild("내부 잠금 오류".into()))?;
            match guard.as_ref() {
                Some(cap) if cap.session_id == expected_session_id => guard.take(),
                _ => return Ok(None),
            }
        };
        let Some(capture) = capture else {
            return Ok(None);
        };
        capture.stop_flag.store(true, Ordering::SeqCst);
        capture
            .join_handle
            .join()
            .map_err(|_| AudioError::StreamBuild("녹음 스레드 종료 오류".into()))?
            .map(Some)
    }

    pub fn cancel(&self) -> bool {
        let capture = {
            let Ok(mut guard) = self.active.lock() else {
                return false;
            };
            guard.take()
        };
        if let Some(capture) = capture {
            capture.cancel_flag.store(true, Ordering::SeqCst);
            capture.stop_flag.store(true, Ordering::SeqCst);
            let _ = capture.join_handle.join();
            true
        } else {
            false
        }
    }
}

fn capture_thread_main<FLevel, FAutoStop>(
    max_duration_secs: u32,
    preferred_device: Option<String>,
    vad_config: Option<VadAutoStopConfig>,
    stop_flag: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
    ready_tx: mpsc::Sender<Result<(), AudioError>>,
    on_level: FLevel,
    on_auto_stop: FAutoStop,
) -> Result<RecordedAudio, AudioError>
where
    FLevel: Fn(LevelUpdate) + Send + 'static,
    FAutoStop: FnOnce() + Send + 'static,
{
    let host = cpal::default_host();
    let selected = preferred_device.and_then(|target| {
        host.input_devices().ok().and_then(|mut devs| {
            devs.find(|d| d.name().ok().as_deref() == Some(target.as_str()))
        })
    });
    let (device, supported) = match selected {
        Some(sel) => match sel.default_input_config() {
            Ok(cfg) => (sel, cfg),
            Err(_) => {
                let fallback = match host.default_input_device() {
                    Some(d) => d,
                    None => {
                        let _ = ready_tx.send(Err(AudioError::NoInputDevice));
                        return Err(AudioError::NoInputDevice);
                    }
                };
                let cfg = match fallback.default_input_config() {
                    Ok(c) => c,
                    Err(e) => {
                        let err = AudioError::DeviceConfig(e.to_string());
                        let _ = ready_tx.send(Err(AudioError::DeviceConfig(e.to_string())));
                        return Err(err);
                    }
                };
                (fallback, cfg)
            }
        },
        None => {
            let dev = match host.default_input_device() {
                Some(d) => d,
                None => {
                    let _ = ready_tx.send(Err(AudioError::NoInputDevice));
                    return Err(AudioError::NoInputDevice);
                }
            };
            let cfg = match dev.default_input_config() {
                Ok(c) => c,
                Err(e) => {
                    let err = AudioError::DeviceConfig(e.to_string());
                    let _ = ready_tx.send(Err(AudioError::DeviceConfig(e.to_string())));
                    return Err(err);
                }
            };
            (dev, cfg)
        }
    };

    let sample_rate = supported.sample_rate().0;
    let channels = supported.channels() as usize;
    let sample_format = supported.sample_format();
    let stream_config: cpal::StreamConfig = supported.into();

    let raw_samples: Arc<Mutex<ChunkedF32Buffer>> = Arc::new(Mutex::new(ChunkedF32Buffer::new()));
    let recent_rms: Arc<Mutex<f32>> = Arc::new(Mutex::new(0.0));
    let device_error: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));

    let buf_ref = Arc::clone(&raw_samples);
    let rms_ref = Arc::clone(&recent_rms);
    let err_slot = Arc::clone(&device_error);
    let stop_on_err = Arc::clone(&stop_flag);
    let err_fn = move |err: cpal::StreamError| {
        tracing::warn!("cpal input stream error: {err}");
        if let Ok(mut slot) = err_slot.lock() {
            if slot.is_none() {
                *slot = Some(err.to_string());
            }
        }
        stop_on_err.store(true, Ordering::SeqCst);
    };

    let stream = match sample_format {
        SampleFormat::F32 => device.build_input_stream(
            &stream_config,
            move |data: &[f32], _| {
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(data);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.push_slice(data);
                }
            },
            err_fn,
            None,
        ),
        SampleFormat::I16 => device.build_input_stream(
            &stream_config,
            move |data: &[i16], _| {
                let mut converted = Vec::with_capacity(data.len());
                for &s in data {
                    converted.push(s as f32 / i16::MAX as f32);
                }
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(&converted);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.push_slice(&converted);
                }
                zeroize_f32_vec(converted);
            },
            err_fn,
            None,
        ),
        SampleFormat::U16 => device.build_input_stream(
            &stream_config,
            move |data: &[u16], _| {
                let mut converted = Vec::with_capacity(data.len());
                for &s in data {
                    converted.push((s as f32 - 32768.0) / 32768.0);
                }
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(&converted);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.push_slice(&converted);
                }
                zeroize_f32_vec(converted);
            },
            err_fn,
            None,
        ),
        other => {
            let msg = format!("지원하지 않는 오디오 포맷: {other:?}");
            let _ = ready_tx.send(Err(AudioError::StreamBuild(msg.clone())));
            return Err(AudioError::StreamBuild(msg));
        }
    };

    let stream = match stream {
        Ok(s) => s,
        Err(e) => {
            let msg = e.to_string();
            let _ = ready_tx.send(Err(AudioError::StreamBuild(msg.clone())));
            return Err(AudioError::StreamBuild(msg));
        }
    };

    if let Err(e) = stream.play() {
        let msg = e.to_string();
        let _ = ready_tx.send(Err(AudioError::StreamBuild(msg.clone())));
        return Err(AudioError::StreamBuild(msg));
    }

    let _ = ready_tx.send(Ok(()));

    let started = Instant::now();
    let max_dur = Duration::from_secs(max_duration_secs as u64);
    let mut auto_stop_callback = Some(on_auto_stop);
    let mut vad_tracker = vad_config
        .as_ref()
        .map(|cfg| (VadAutoStopTracker::new(cfg.silence_secs), Arc::clone(&cfg.armed)));
    let mut last_tick = Instant::now();

    while !stop_flag.load(Ordering::SeqCst) {
        thread::sleep(Duration::from_millis(60));
        if stop_flag.load(Ordering::SeqCst) {
            break;
        }
        let now = Instant::now();
        let dt_ms = now.duration_since(last_tick).as_millis() as u64;
        last_tick = now;

        let elapsed = started.elapsed();
        let elapsed_secs = elapsed.as_secs_f32();
        let remaining_secs = max_duration_secs.saturating_sub(elapsed.as_secs() as u32);
        let rms = recent_rms.lock().map(|v| *v).unwrap_or(0.0);

        on_level(LevelUpdate {
            rms,
            elapsed_secs,
            remaining_secs,
            countdown_active: remaining_secs <= 10,
        });

        if let Some((tracker, armed)) = vad_tracker.as_mut() {
            if tracker.update(rms, dt_ms, armed.load(Ordering::SeqCst)) {
                if let Some(cb) = auto_stop_callback.take() {
                    cb();
                }
                break;
            }
        }

        if elapsed >= max_dur {
            if let Some(cb) = auto_stop_callback.take() {
                cb();
            }
            break;
        }
    }

    drop(stream);

    // If a device stream error occurred, drop & zeroize all partial audio and abort!
    let stream_err = device_error.lock().ok().and_then(|mut g| g.take());
    if let Some(err_msg) = stream_err {
        if let Ok(mut guard) = raw_samples.lock() {
            guard.clear_and_zeroize();
        }
        // Notify auto-stop handler so UI/session state cleans up if error happened asynchronously
        if let Some(cb) = auto_stop_callback.take() {
            cb();
        }
        return Err(AudioError::DeviceStream(err_msg));
    }

    let captured = {
        let mut guard = raw_samples
            .lock()
            .map_err(|_| AudioError::StreamBuild("버퍼 잠금 오류".into()))?;
        std::mem::replace(&mut *guard, ChunkedF32Buffer::new())
    };

    if cancel_flag.load(Ordering::SeqCst) {
        drop(captured);
        return Err(AudioError::NoSpeechDetected);
    }

    let flat = captured.into_flat_exact();
    let mono = mixdown_to_mono(&flat, channels);
    zeroize_f32_vec(flat);
    let resampled = resample_linear(&mono, sample_rate, TARGET_SAMPLE_RATE);
    zeroize_f32_vec(mono);
    let pcm = f32_to_i16_pcm(&resampled);
    zeroize_f32_vec(resampled);

    let duration_ms = ((pcm.len() as u64 * 1000) / TARGET_SAMPLE_RATE as u64) as u32;
    Ok(RecordedAudio {
        pcm_16khz_mono: pcm,
        duration_ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn chunked_buffer_preserves_samples_across_chunk_boundaries() {
        let mut buf = ChunkedF32Buffer::new();
        let data: Vec<f32> = (0..(CHUNK_LEN * 2 + 123))
            .map(|i| (i as f32) * 0.001)
            .collect();
        buf.push_slice(&data[..500]);
        buf.push_slice(&data[500..]);
        assert_eq!(buf.chunks.len(), 3);
        let flat = buf.into_flat_exact();
        assert_eq!(flat.len(), data.len());
        assert_eq!(flat[0], data[0]);
        assert_eq!(flat[CHUNK_LEN], data[CHUNK_LEN]);
        assert_eq!(flat.last(), data.last());
    }

    #[test]
    fn vad_auto_stop_ignores_single_tick_noise_and_respects_armed_flag() {
        let mut tracker = VadAutoStopTracker::new(1.0);
        // Single 60ms loud tick (< 240ms) followed by long silence should NOT trigger
        assert!(!tracker.update(0.05, 60, true));
        for _ in 0..30 {
            assert!(!tracker.update(0.0, 60, true));
        }

        // Speech >= 240ms while unarmed (e.g. Both-mode PTT) should NOT trigger
        for _ in 0..5 {
            assert!(!tracker.update(0.05, 60, false));
        }
        for _ in 0..20 {
            assert!(!tracker.update(0.0, 60, false));
        }
    }

    #[test]
    fn vad_auto_stop_triggers_after_speech_and_silence() {
        let mut tracker = VadAutoStopTracker::new(1.0);
        // 240ms speech (4 * 60ms)
        for _ in 0..4 {
            assert!(!tracker.update(0.04, 60, true));
        }
        // 960ms silence -> not yet
        for _ in 0..16 {
            assert!(!tracker.update(0.0, 60, true));
        }
        // +60ms silence -> 1020ms >= 1000ms -> triggers!
        assert!(tracker.update(0.0, 60, true));
    }
}
