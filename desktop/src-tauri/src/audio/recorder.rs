use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{mpsc, Arc, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::SampleFormat;
use serde::Serialize;
use zeroize::Zeroizing;

use super::dsp::{
    compute_rms_f32, f32_to_i16_pcm, mixdown_to_mono, resample_linear, zeroize_f32_vec,
    TARGET_SAMPLE_RATE,
};
use super::AudioError;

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
    stop_flag: Arc<AtomicBool>,
    cancel_flag: Arc<AtomicBool>,
    join_handle: JoinHandle<Result<RecordedAudio, AudioError>>,
}

#[derive(Default)]
pub struct AudioRecorder {
    active: Mutex<Option<ActiveCapture>>,
}

impl AudioRecorder {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn check_microphone_status() -> MicStatus {
        let host = cpal::default_host();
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

    pub fn start<FLevel, FAutoStop>(
        &self,
        max_duration_secs: u32,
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

    pub fn stop(&self) -> Result<RecordedAudio, AudioError> {
        let capture = {
            let mut guard = self
                .active
                .lock()
                .map_err(|_| AudioError::StreamBuild("내부 잠금 오류".into()))?;
            guard.take().ok_or(AudioError::NotRecording)?
        };
        capture.stop_flag.store(true, Ordering::SeqCst);
        capture
            .join_handle
            .join()
            .map_err(|_| AudioError::StreamBuild("녹음 스레드 종료 오류".into()))?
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
    let device = match host.default_input_device() {
        Some(d) => d,
        None => {
            let _ = ready_tx.send(Err(AudioError::NoInputDevice));
            return Err(AudioError::NoInputDevice);
        }
    };

    let supported = match device.default_input_config() {
        Ok(c) => c,
        Err(e) => {
            let err = AudioError::DeviceConfig(e.to_string());
            let _ = ready_tx.send(Err(AudioError::DeviceConfig(e.to_string())));
            return Err(err);
        }
    };

    let sample_rate = supported.sample_rate().0;
    let channels = supported.channels() as usize;
    let sample_format = supported.sample_format();
    let stream_config: cpal::StreamConfig = supported.into();

    let raw_samples: Arc<Mutex<Vec<f32>>> = Arc::new(Mutex::new(Vec::with_capacity(
        sample_rate as usize * channels * 10,
    )));
    let recent_rms: Arc<Mutex<f32>> = Arc::new(Mutex::new(0.0));

    let buf_ref = Arc::clone(&raw_samples);
    let rms_ref = Arc::clone(&recent_rms);
    let err_fn = |err| {
        tracing::warn!("cpal input stream error: {err}");
    };

    let stream = match sample_format {
        SampleFormat::F32 => device.build_input_stream(
            &stream_config,
            move |data: &[f32], _| {
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(data);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.extend_from_slice(data);
                }
            },
            err_fn,
            None,
        ),
        SampleFormat::I16 => device.build_input_stream(
            &stream_config,
            move |data: &[i16], _| {
                let converted: Vec<f32> = data.iter().map(|&s| s as f32 / i16::MAX as f32).collect();
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(&converted);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.extend_from_slice(&converted);
                }
            },
            err_fn,
            None,
        ),
        SampleFormat::U16 => device.build_input_stream(
            &stream_config,
            move |data: &[u16], _| {
                let converted: Vec<f32> = data
                    .iter()
                    .map(|&s| (s as f32 - 32768.0) / 32768.0)
                    .collect();
                if let Ok(mut rms) = rms_ref.lock() {
                    *rms = compute_rms_f32(&converted);
                }
                if let Ok(mut buf) = buf_ref.lock() {
                    buf.extend_from_slice(&converted);
                }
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

    while !stop_flag.load(Ordering::SeqCst) {
        thread::sleep(Duration::from_millis(60));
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

        if elapsed >= max_dur {
            if let Some(cb) = auto_stop_callback.take() {
                cb();
            }
            break;
        }
    }

    drop(stream);

    let captured = {
        let mut guard = raw_samples
            .lock()
            .map_err(|_| AudioError::StreamBuild("버퍼 잠금 오류".into()))?;
        std::mem::take(&mut *guard)
    };

    if cancel_flag.load(Ordering::SeqCst) {
        zeroize_f32_vec(captured);
        return Err(AudioError::NoSpeechDetected);
    }

    let mono = mixdown_to_mono(&captured, channels);
    zeroize_f32_vec(captured);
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
