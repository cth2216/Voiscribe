use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use thiserror::Error;
use zeroize::Zeroizing;

use crate::storage::{PolishMode, PolisherModel};

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct TokenUsage {
    pub input_tokens: u64,
    pub output_tokens: u64,
    pub total_tokens: u64,
}

impl TokenUsage {
    pub fn normalized(input_tokens: u64, output_tokens: u64, total_tokens: Option<u64>) -> Self {
        let total = total_tokens
            .unwrap_or(0)
            .max(input_tokens.saturating_add(output_tokens));
        Self {
            input_tokens,
            output_tokens,
            total_tokens: total,
        }
    }
}

#[derive(Debug)]
pub struct SttRequest {
    pub pcm_16khz_mono: Zeroizing<Vec<i16>>,
    pub custom_vocabulary: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct SttResult {
    pub raw_text: String,
    pub usage: TokenUsage,
    pub latency_ms: u64,
}

#[derive(Debug, Clone)]
pub struct PolishRequest {
    pub raw_text: String,
    pub mode: PolishMode,
    pub model: PolisherModel,
    pub app_context: Option<String>,
    pub custom_vocabulary: Vec<String>,
}

#[derive(Debug, Clone)]
pub struct PolishResult {
    pub polished_text: String,
    pub usage: TokenUsage,
    pub latency_ms: u64,
}

#[derive(Debug, Error)]
pub enum ProviderError {
    #[error("{message}")]
    Http { status: u16, message: String },
    #[error("{0}")]
    Network(String),
    #[error("{0}")]
    Timeout(String),
    #[error("응답에서 텍스트를 찾을 수 없습니다.")]
    EmptyResponse,
    #[error("API 응답 크기가 허용 상한을 초과했습니다.")]
    ResponseTooLarge,
    #[error("API 응답을 해석할 수 없습니다.")]
    ParseError,
    #[error("앱 종료로 요청이 취소되었습니다.")]
    Cancelled,
    #[error("API 키가 설정되어 있지 않습니다. 설정에서 Gemini API 키를 입력해 주세요.")]
    MissingApiKey,
    /// The user has to change a setting (key, model or URL) before this can work.
    #[error("{0}")]
    Setup(String),
}

#[async_trait]
pub trait SttProvider: Send + Sync {
    /// Pricing table key, also recorded as the model of unpolished dictations.
    fn model_id(&self) -> &str;
    async fn transcribe(&self, request: SttRequest) -> Result<SttResult, ProviderError>;
}

#[async_trait]
pub trait PolisherProvider: Send + Sync {
    async fn polish(&self, request: PolishRequest) -> Result<PolishResult, ProviderError>;
}

#[async_trait]
impl SttProvider for Box<dyn SttProvider> {
    fn model_id(&self) -> &str {
        (**self).model_id()
    }

    async fn transcribe(&self, request: SttRequest) -> Result<SttResult, ProviderError> {
        (**self).transcribe(request).await
    }
}

#[async_trait]
impl PolisherProvider for Box<dyn PolisherProvider> {
    async fn polish(&self, request: PolishRequest) -> Result<PolishResult, ProviderError> {
        (**self).polish(request).await
    }
}

/// Stands in when no polisher can be called, so dictation still falls back to the raw text.
pub struct UnavailablePolisher(pub String);

#[async_trait]
impl PolisherProvider for UnavailablePolisher {
    async fn polish(&self, _request: PolishRequest) -> Result<PolishResult, ProviderError> {
        Err(ProviderError::Setup(self.0.clone()))
    }
}
