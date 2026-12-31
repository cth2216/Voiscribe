use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};

use tinyasr::{Models, Transcription, DEFAULT_BEAM, DEFAULT_CONTEXT_SCORE};

use crate::providers::traits::ProviderError;

use super::model_manager::{FileRole, LocalModel};
use super::{inference_failed, inference_threads, load_failed, LocalEngine};

struct TinyAsrEngine {
    models: Models,
    language: String,
}

pub(super) fn load(model: &LocalModel, dir: &Path) -> Result<Box<dyn LocalEngine>, ProviderError> {
    let asr = model.file(FileRole::Model).ok_or_else(|| load_failed("no model file"))?;
    let vad = model.file(FileRole::Vad).ok_or_else(|| load_failed("no vad file"))?;
    let mut models =
        Models::load_file(dir.join(&asr.file_name), dir.join(&vad.file_name)).map_err(load_failed)?;
    models.set_threads(inference_threads());
    Ok(Box::new(TinyAsrEngine {
        models,
        language: model.languages.first().cloned().unwrap_or_default(),
    }))
}

impl LocalEngine for TinyAsrEngine {
    fn transcribe(
        &mut self,
        pcm: &[f32],
        vocabulary: &[String],
        cancel: &AtomicBool,
    ) -> Result<String, ProviderError> {
        let mut job = Transcription::new(&self.models, &self.language, DEFAULT_BEAM)
            .map_err(inference_failed)?;
        let phrases: Vec<&str> = vocabulary.iter().map(String::as_str).collect();
        job.set_context_phrases(&phrases, DEFAULT_CONTEXT_SCORE);
        job.push(pcm);
        job.finish();

        let mut text = String::new();
        // Each step decodes one sentence-sized piece, which bounds how long a cancel can take.
        for words in job {
            if cancel.load(Ordering::SeqCst) {
                return Err(ProviderError::Cancelled);
            }
            for word in words {
                if !word.join && !text.is_empty() {
                    text.push(' ');
                }
                text.push_str(&word.text);
            }
        }
        Ok(text)
    }
}
