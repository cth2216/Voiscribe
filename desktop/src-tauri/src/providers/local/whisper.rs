use std::ffi::c_void;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Once;

use whisper_rs::{FullParams, SamplingStrategy, WhisperContext, WhisperContextParameters};

use crate::providers::openai::vocabulary_prompt;
use crate::providers::traits::ProviderError;

use super::model_manager::{FileRole, LocalModel};
use super::{inference_failed, inference_threads, load_failed, LocalEngine};

/// whisper.cpp returns nothing for audio shorter than 100 ms and is unreliable below a second.
const MIN_SAMPLES: usize = 16_000 + 1_600;

struct WhisperEngine {
    context: WhisperContext,
}

#[cfg(target_arch = "x86_64")]
fn cpu_is_supported() -> bool {
    // Must cover what `GGML_NATIVE=OFF` compiles in, or inference dies on an illegal instruction.
    is_x86_feature_detected!("avx2")
        && is_x86_feature_detected!("fma")
        && is_x86_feature_detected!("f16c")
        && is_x86_feature_detected!("bmi2")
}

#[cfg(not(target_arch = "x86_64"))]
fn cpu_is_supported() -> bool {
    true
}

pub(super) fn load(model: &LocalModel, dir: &Path) -> Result<Box<dyn LocalEngine>, ProviderError> {
    static QUIET_LOGS: Once = Once::new();
    QUIET_LOGS.call_once(whisper_rs::install_logging_hooks);

    if !cpu_is_supported() {
        return Err(ProviderError::Setup(
            "이 PC의 CPU는 Whisper 모델에 필요한 AVX2를 지원하지 않습니다. TinyASR 모델을 사용해 주세요."
                .to_string(),
        ));
    }
    let file = model.file(FileRole::Model).ok_or_else(|| load_failed("no model file"))?;
    let path = dir.join(&file.file_name);
    let context = WhisperContext::new_with_params(&path, WhisperContextParameters::default())
        .map_err(load_failed)?;
    Ok(Box::new(WhisperEngine { context }))
}

unsafe extern "C" fn abort_when_cancelled(cancel: *mut c_void) -> bool {
    // SAFETY: `transcribe` passes a pointer to an `AtomicBool` that outlives the inference call.
    unsafe { &*cancel.cast::<AtomicBool>() }.load(Ordering::SeqCst)
}

impl LocalEngine for WhisperEngine {
    fn transcribe(
        &mut self,
        pcm: &[f32],
        vocabulary: &[String],
        cancel: &AtomicBool,
    ) -> Result<String, ProviderError> {
        let mut params = FullParams::new(SamplingStrategy::Greedy { best_of: 1 });
        // shortcut: fixed to Korean, because "auto" runs the encoder twice and took 2.5x as long
        // for the same text. Make it a setting when other languages are supported.
        params.set_language(Some("ko"));
        params.set_n_threads(inference_threads() as i32);
        params.set_no_context(true);
        params.set_no_timestamps(true);
        params.set_suppress_nst(true);
        params.set_print_special(false);
        params.set_print_progress(false);
        params.set_print_realtime(false);
        params.set_print_timestamps(false);
        if let Some(prompt) = vocabulary_prompt(vocabulary) {
            // A NUL byte would panic inside whisper-rs.
            params.set_initial_prompt(&prompt.replace('\0', ""));
        }
        // SAFETY: the callback only reads the flag, and `cancel` is borrowed for the whole call.
        // (whisper-rs's safe variant casts its user data to the wrong type.)
        unsafe {
            params.set_abort_callback(Some(abort_when_cancelled));
            params.set_abort_callback_user_data(std::ptr::from_ref(cancel).cast_mut().cast());
        }

        let padded;
        let pcm = if pcm.len() < MIN_SAMPLES {
            let mut samples = zeroize::Zeroizing::new(pcm.to_vec());
            samples.resize(MIN_SAMPLES, 0.0);
            padded = samples;
            padded.as_slice()
        } else {
            pcm
        };

        let mut state = self.context.create_state().map_err(inference_failed)?;
        state.full(params, pcm).map_err(inference_failed)?;
        let mut text = String::new();
        for segment in state.as_iter() {
            text.push_str(&segment.to_str_lossy().map_err(inference_failed)?);
        }
        Ok(text)
    }
}
