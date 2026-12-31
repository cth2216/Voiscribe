//! On-device transcription: one installed model at a time, run in-process on in-memory PCM.

pub mod model_manager;
mod tinyasr;
mod whisper;

use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use zeroize::Zeroizing;

use super::common::sanitize_custom_vocabulary;
use super::traits::{ProviderError, SttProvider, SttRequest, SttResult, TokenUsage};

pub use model_manager::{
    InstallPhase, LocalModelInfo, LocalModelManager, ModelProgress, MODEL_PROGRESS_EVENT_NAME,
};
use model_manager::{EngineKind, LocalModel};

pub const IDLE_UNLOAD: Duration = Duration::from_secs(5 * 60);

trait LocalEngine: Send {
    /// Must return soon after `cancel` turns true.
    fn transcribe(
        &mut self,
        pcm: &[f32],
        vocabulary: &[String],
        cancel: &AtomicBool,
    ) -> Result<String, ProviderError>;
}

struct LoadedEngine {
    model_id: String,
    engine: Box<dyn LocalEngine>,
    last_used: Instant,
}

/// Keeps the last used model in memory between dictations.
#[derive(Default)]
pub struct LocalRuntime {
    loaded: Mutex<Option<LoadedEngine>>,
}

impl LocalRuntime {
    pub fn new() -> Self {
        Self::default()
    }

    fn lock(&self) -> MutexGuard<'_, Option<LoadedEngine>> {
        self.loaded.lock().unwrap_or_else(|poisoned| {
            // An engine that panicked is in an unknown state: drop it and load again.
            self.loaded.clear_poison();
            let mut guard = poisoned.into_inner();
            *guard = None;
            guard
        })
    }

    /// Frees the model, waiting for a running transcription to end first.
    pub fn unload(&self) {
        *self.lock() = None;
    }

    pub fn unload_if_idle(&self, max_idle: Duration) {
        let mut guard = self.lock();
        if guard
            .as_ref()
            .is_some_and(|l| l.last_used.elapsed() >= max_idle)
        {
            *guard = None;
        }
    }

    pub fn is_loaded(&self) -> bool {
        self.lock().is_some()
    }

    fn transcribe(
        &self,
        model_id: &str,
        load: impl FnOnce() -> Result<Box<dyn LocalEngine>, ProviderError>,
        pcm: &[i16],
        vocabulary: &[String],
        cancel: &AtomicBool,
    ) -> Result<String, ProviderError> {
        let mut guard = self.lock();
        if guard.as_ref().is_some_and(|l| l.model_id != model_id) {
            *guard = None;
        }
        if guard.is_none() {
            *guard = Some(LoadedEngine {
                model_id: model_id.to_string(),
                engine: load()?,
                last_used: Instant::now(),
            });
        }
        let Some(loaded) = guard.as_mut() else {
            return Err(ProviderError::EmptyResponse);
        };
        if cancel.load(Ordering::SeqCst) {
            return Err(ProviderError::Cancelled);
        }
        let samples: Zeroizing<Vec<f32>> =
            Zeroizing::new(pcm.iter().map(|&s| f32::from(s) / 32_768.0).collect());
        let result = loaded.engine.transcribe(&samples, vocabulary, cancel);
        loaded.last_used = Instant::now();
        if cancel.load(Ordering::SeqCst) {
            return Err(ProviderError::Cancelled);
        }
        result
    }
}

fn load_engine(model: &LocalModel, dir: &Path) -> Result<Box<dyn LocalEngine>, ProviderError> {
    model_manager::verify_installed(model, dir).map_err(|e| {
        tracing::warn!("local model verification failed: {e}");
        ProviderError::Setup(
            "로컬 음성 인식 모델 파일이 손상되었거나 변조되어 불러오지 않았습니다. 설정에서 모델을 삭제한 뒤 다시 설치해 주세요."
                .to_string(),
        )
    })?;
    match model.engine {
        EngineKind::Tinyasr => tinyasr::load(model, dir),
        EngineKind::Whisper => whisper::load(model, dir),
    }
}

fn load_failed(detail: impl std::fmt::Display) -> ProviderError {
    tracing::warn!("local model load failed: {detail}");
    ProviderError::Setup(
        "로컬 음성 인식 모델을 불러오지 못했습니다. 설정에서 모델을 삭제한 뒤 다시 설치해 주세요."
            .to_string(),
    )
}

fn inference_failed(detail: impl std::fmt::Display) -> ProviderError {
    tracing::warn!("local inference failed: {detail}");
    ProviderError::Setup("로컬 음성 인식 중 오류가 발생했습니다.".to_string())
}

/// Leaves one core for the UI and the app being dictated into.
fn inference_threads() -> usize {
    std::thread::available_parallelism().map_or(4, |n| (n.get() - 1).clamp(1, 8))
}

pub struct LocalSttProvider {
    runtime: Arc<LocalRuntime>,
    manager: Arc<LocalModelManager>,
    model: &'static LocalModel,
    pricing_id: String,
    cancel: Arc<AtomicBool>,
}

impl LocalSttProvider {
    pub fn new(
        runtime: Arc<LocalRuntime>,
        manager: Arc<LocalModelManager>,
        model_id: &str,
        cancel: Arc<AtomicBool>,
    ) -> Result<Self, ProviderError> {
        manager.ensure_installed(model_id).map_err(ProviderError::Setup)?;
        let model = model_manager::find_model(model_id).map_err(ProviderError::Setup)?;
        Ok(Self {
            runtime,
            manager,
            model,
            pricing_id: format!("local/{model_id}"),
            cancel,
        })
    }
}

#[async_trait]
impl SttProvider for LocalSttProvider {
    fn model_id(&self) -> &str {
        &self.pricing_id
    }

    async fn transcribe(&self, request: SttRequest) -> Result<SttResult, ProviderError> {
        let started = Instant::now();
        let runtime = Arc::clone(&self.runtime);
        let cancel = Arc::clone(&self.cancel);
        let model = self.model;
        let dir = self.manager.model_dir(&model.id);
        let result = tokio::task::spawn_blocking(move || {
            let vocabulary = sanitize_custom_vocabulary(&request.custom_vocabulary);
            runtime.transcribe(
                &model.id,
                || load_engine(model, &dir),
                &request.pcm_16khz_mono,
                &vocabulary,
                &cancel,
            )
        })
        .await
        .map_err(inference_failed)?;

        let runtime = Arc::clone(&self.runtime);
        tokio::spawn(async move {
            // The margin makes sure this use counts as idle by the time the timer fires.
            tokio::time::sleep(IDLE_UNLOAD + Duration::from_secs(1)).await;
            let _ = tokio::task::spawn_blocking(move || runtime.unload_if_idle(IDLE_UNLOAD)).await;
        });

        let raw_text = result?.trim().to_string();
        if raw_text.is_empty() {
            return Err(ProviderError::EmptyResponse);
        }
        Ok(SttResult {
            raw_text,
            usage: TokenUsage::default(),
            latency_ms: started.elapsed().as_millis() as u64,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    struct FakeEngine;

    impl LocalEngine for FakeEngine {
        fn transcribe(
            &mut self,
            pcm: &[f32],
            _vocabulary: &[String],
            cancel: &AtomicBool,
        ) -> Result<String, ProviderError> {
            if pcm.is_empty() {
                panic!("engine crash");
            }
            if pcm.len() > 100 {
                while !cancel.load(Ordering::SeqCst) {
                    std::thread::sleep(Duration::from_millis(1));
                }
            }
            Ok(format!("{:.1}", pcm[0]))
        }
    }

    fn fake() -> Result<Box<dyn LocalEngine>, ProviderError> {
        Ok(Box::new(FakeEngine))
    }

    #[test]
    fn model_is_cached_switched_and_unloaded_when_idle() {
        let rt = LocalRuntime::new();
        let go = AtomicBool::new(false);
        let text = rt.transcribe("a", fake, &[16_384], &[], &go).unwrap();
        assert_eq!(text, "0.5");
        rt.transcribe("a", || panic!("must reuse the model"), &[1], &[], &go)
            .unwrap();
        let mut reloaded = false;
        rt.transcribe(
            "b",
            || {
                reloaded = true;
                fake()
            },
            &[1],
            &[],
            &go,
        )
        .unwrap();
        assert!(reloaded);

        rt.unload_if_idle(Duration::from_secs(60));
        assert!(rt.is_loaded());
        rt.unload_if_idle(Duration::ZERO);
        assert!(!rt.is_loaded());
    }

    #[test]
    fn cancel_stops_a_running_transcription() {
        let rt = LocalRuntime::new();
        let cancel = AtomicBool::new(false);
        std::thread::scope(|s| {
            let job = s.spawn(|| rt.transcribe("a", fake, &[0; 200], &[], &cancel));
            std::thread::sleep(Duration::from_millis(20));
            cancel.store(true, Ordering::SeqCst);
            assert!(matches!(
                job.join().unwrap(),
                Err(ProviderError::Cancelled)
            ));
        });
    }

    #[test]
    fn a_crashed_engine_is_dropped_and_reloaded() {
        let rt = LocalRuntime::new();
        let go = AtomicBool::new(false);
        let crash = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
            let _ = rt.transcribe("a", fake, &[], &[], &go);
        }));
        assert!(crash.is_err());
        assert!(!rt.is_loaded());
        assert!(rt.transcribe("a", fake, &[1], &[], &go).is_ok());
    }

    /// Real models, real speech. Set `VOISCRIBE_TEST_MODELS` to a models folder and
    /// `VOISCRIBE_TEST_WAV` to a 16 kHz mono 16-bit WAV, then run with `--ignored --nocapture`.
    #[tokio::test]
    #[ignore]
    async fn transcribes_real_speech() {
        let root = std::env::var("VOISCRIBE_TEST_MODELS").unwrap();
        let wav = std::fs::read(std::env::var("VOISCRIBE_TEST_WAV").unwrap()).unwrap();
        let pcm: Vec<i16> = wav[44..]
            .chunks_exact(2)
            .map(|b| i16::from_le_bytes([b[0], b[1]]))
            .collect();
        let manager = Arc::new(LocalModelManager::new(root.into()));
        for info in manager.list() {
            if !info.installed {
                continue;
            }
            let stt = LocalSttProvider::new(
                Arc::new(LocalRuntime::new()),
                Arc::clone(&manager),
                &info.id,
                Arc::new(AtomicBool::new(false)),
            )
            .unwrap();
            for run in ["cold", "warm"] {
                let out = stt
                    .transcribe(SttRequest {
                        pcm_16khz_mono: Zeroizing::new(pcm.clone()),
                        custom_vocabulary: vec!["voiscribe".into()],
                    })
                    .await
                    .unwrap();
                println!("{} {run} {} ms: {}", info.id, out.latency_ms, out.raw_text);
            }
        }
    }
}
