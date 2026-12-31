pub mod anthropic;
pub mod common;
pub mod gemini;
pub mod local;
pub mod openai;
pub mod orchestrator;
pub mod pricing;
pub mod privacy;
pub mod traits;

use zeroize::Zeroizing;

use crate::storage::{AppConfig, PolishMode, PolisherModel, SttApiModel};

pub use anthropic::AnthropicPolisherProvider;
pub use gemini::{
    delete_remote_file_with_retry, GeminiPolisherProvider, GeminiSttProvider, RemoteFileRegistry,
    DEFAULT_GEMINI_BASE_URL, SHUTDOWN_DRAIN_TIMEOUT_SECS,
};
pub use openai::{
    is_local_base_url, list_custom_models, validate_custom_base_url, OpenAiCompatiblePolisherProvider,
    OpenAiCompatibleSttProvider,
};
pub use orchestrator::{DictationOutput, DictationPipeline};
pub use pricing::{count_words_and_chars, CostBreakdown, PricingTable};
pub use privacy::{friendly_http_error, friendly_network_error, redact_secrets};
pub use traits::{
    PolishRequest, PolishResult, PolisherProvider, ProviderError, SttProvider, SttRequest,
    SttResult, TokenUsage, UnavailablePolisher,
};

pub fn build_api_stt(
    model: SttApiModel,
    api_key: Zeroizing<String>,
    remote_files: RemoteFileRegistry,
    shutdown_rx: tokio::sync::watch::Receiver<bool>,
) -> Result<Box<dyn SttProvider>, ProviderError> {
    Ok(match model {
        SttApiModel::GeminiTranscribe1 => Box::new(GeminiSttProvider::with_registry_and_shutdown(
            api_key,
            remote_files,
            shutdown_rx,
        )?),
        _ => Box::new(OpenAiCompatibleSttProvider::new(model, api_key)?),
    })
}

/// Never fails: a polisher that cannot be set up becomes one that falls back to the raw text.
pub fn build_polisher(
    cfg: &AppConfig,
    api_key: Option<Zeroizing<String>>,
) -> Box<dyn PolisherProvider> {
    let reasoning = cfg.polish_reasoning_level;
    let missing_key = || {
        ProviderError::Setup(format!(
            "{} API 키가 설정되지 않았습니다.",
            cfg.polisher_model.credential_slot().label()
        ))
    };
    let built: Result<Box<dyn PolisherProvider>, ProviderError> = (|| {
        Ok(match cfg.polisher_model {
            PolisherModel::Gemini38Flash | PolisherModel::Gemini35FlashLite => Box::new(
                GeminiPolisherProvider::new(api_key.ok_or_else(missing_key)?, reasoning)?,
            )
                as Box<dyn PolisherProvider>,
            PolisherModel::OpenAiGpt6Luna => Box::new(OpenAiCompatiblePolisherProvider::openai(
                api_key.ok_or_else(missing_key)?,
                reasoning,
            )?),
            PolisherModel::ClaudeHaiku55 | PolisherModel::ClaudeSonnet56 => Box::new(
                AnthropicPolisherProvider::new(api_key.ok_or_else(missing_key)?, reasoning)?,
            ),
            PolisherModel::Custom => {
                let endpoint = cfg.selected_custom_endpoint().ok_or_else(|| {
                    ProviderError::Setup(
                        "사용할 커스텀 엔드포인트가 없습니다. API 연결 탭에서 추가한 뒤 문장 교정 탭에서 선택해 주세요."
                            .to_string(),
                    )
                })?;
                Box::new(OpenAiCompatiblePolisherProvider::custom(
                    &endpoint.base_url,
                    &endpoint.model,
                    api_key,
                    reasoning,
                )?)
            }
        })
    })();
    built.unwrap_or_else(|err| Box::new(UnavailablePolisher(err.to_string())))
}

/// Whether polishing in `mode` can cost money, and so needs the budget and call limits.
pub fn polish_is_billable(cfg: &AppConfig, mode: PolishMode) -> bool {
    mode != PolishMode::Raw
        && !(cfg.polisher_model == PolisherModel::Custom
            && cfg
                .selected_custom_endpoint()
                .is_some_and(|e| is_local_base_url(&e.base_url)))
}
