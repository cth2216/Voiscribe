use chrono::Local;
use serde::Serialize;

use crate::audio::TARGET_SAMPLE_RATE;
use crate::storage::{PolishMode, PolisherModel};

use super::pricing::{count_words_and_chars, CostBreakdown, PricingTable};
use super::traits::{
    PolishRequest, PolisherProvider, ProviderError, SttProvider, SttRequest, TokenUsage,
};

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DictationOutput {
    pub final_text: String,
    pub raw_text: String,
    pub mode: PolishMode,
    pub polisher_model: PolisherModel,
    pub stt_model: String,
    pub polisher_fallback: bool,
    pub warning: Option<String>,
    pub word_count: u32,
    pub char_count: u32,
    pub stt_usage: TokenUsage,
    pub polish_usage: TokenUsage,
    pub total_tokens: u64,
    pub cost: CostBreakdown,
    pub stt_latency_ms: u64,
    pub polish_latency_ms: u64,
    pub total_latency_ms: u64,
}

pub struct DictationPipeline<S: SttProvider, P: PolisherProvider> {
    stt: S,
    polisher: P,
    pricing: PricingTable,
}

impl<S: SttProvider, P: PolisherProvider> DictationPipeline<S, P> {
    pub fn new(stt: S, polisher: P, pricing: PricingTable) -> Self {
        Self {
            stt,
            polisher,
            pricing,
        }
    }

    pub async fn run(
        &self,
        stt_request: SttRequest,
        mode: PolishMode,
        model: PolisherModel,
        app_context: Option<String>,
        custom_vocabulary: Vec<String>,
    ) -> Result<DictationOutput, ProviderError> {
        self.run_with_stage_callback(
            stt_request,
            mode,
            model,
            app_context,
            custom_vocabulary,
            || {},
        )
        .await
    }

    pub async fn run_with_stage_callback<F>(
        &self,
        stt_request: SttRequest,
        mode: PolishMode,
        model: PolisherModel,
        app_context: Option<String>,
        custom_vocabulary: Vec<String>,
        on_polishing_start: F,
    ) -> Result<DictationOutput, ProviderError>
    where
        F: FnOnce(),
    {
        self.run_with_guards(
            stt_request,
            mode,
            model,
            app_context,
            custom_vocabulary,
            |_stt_cost_usd| Ok(()),
            on_polishing_start,
        )
        .await
    }

    /// Runs the 2-stage pipeline with a post-STT / pre-Polisher guard (`before_polish`).
    /// After STT succeeds, `before_polish(stt_cost_usd)` records the STT cost and re-checks the
    /// monthly budget cap. If it returns `Err(msg)`, the Polisher call is skipped (0 network requests)
    /// and `raw_text` is returned with `warning = Some(msg)`.
    #[allow(clippy::too_many_arguments)]
    pub async fn run_with_guards<G, F>(
        &self,
        stt_request: SttRequest,
        mode: PolishMode,
        model: PolisherModel,
        app_context: Option<String>,
        custom_vocabulary: Vec<String>,
        before_polish: G,
        on_polishing_start: F,
    ) -> Result<DictationOutput, ProviderError>
    where
        G: FnOnce(f64) -> Result<(), String>,
        F: FnOnce(),
    {
        let audio_sec = stt_request.pcm_16khz_mono.len() as f64 / TARGET_SAMPLE_RATE as f64;
        let stt_model = self.stt.model_id().to_string();
        let stt_result = self.stt.transcribe(stt_request).await?;
        let today = Local::now().date_naive();
        let stt_only_cost = self.pricing.calculate_breakdown(
            &stt_model,
            &stt_result.usage,
            audio_sec,
            None,
            today,
        );

        if mode == PolishMode::Raw {
            let _ = before_polish(stt_only_cost.stt_usd);
            let (word_count, char_count) = count_words_and_chars(&stt_result.raw_text);
            return Ok(DictationOutput {
                final_text: stt_result.raw_text.clone(),
                raw_text: stt_result.raw_text,
                mode,
                polisher_model: model,
                stt_model,
                polisher_fallback: false,
                warning: None,
                word_count,
                char_count,
                total_tokens: stt_result.usage.total_tokens,
                stt_usage: stt_result.usage,
                polish_usage: TokenUsage::default(),
                cost: stt_only_cost,
                stt_latency_ms: stt_result.latency_ms,
                polish_latency_ms: 0,
                total_latency_ms: stt_result.latency_ms,
            });
        }

        if let Err(block_reason) = before_polish(stt_only_cost.stt_usd) {
            let (word_count, char_count) = count_words_and_chars(&stt_result.raw_text);
            return Ok(DictationOutput {
                final_text: stt_result.raw_text.clone(),
                raw_text: stt_result.raw_text,
                mode,
                polisher_model: model,
                stt_model,
                polisher_fallback: true,
                warning: Some(block_reason),
                word_count,
                char_count,
                total_tokens: stt_result.usage.total_tokens,
                stt_usage: stt_result.usage,
                polish_usage: TokenUsage::default(),
                cost: stt_only_cost,
                stt_latency_ms: stt_result.latency_ms,
                polish_latency_ms: 0,
                total_latency_ms: stt_result.latency_ms,
            });
        }

        on_polishing_start();

        let polish_res = self
            .polisher
            .polish(PolishRequest {
                raw_text: stt_result.raw_text.clone(),
                mode,
                model,
                app_context,
                custom_vocabulary,
            })
            .await;

        let (final_text, polish_usage, polish_latency_ms, polisher_fallback, warning) =
            match polish_res {
                Ok(p) => (p.polished_text, p.usage, p.latency_ms, false, None),
                Err(err) => (
                    stt_result.raw_text.clone(),
                    TokenUsage::default(),
                    0,
                    true,
                    Some(match err {
                        ProviderError::Setup(msg) => format!("원문으로 입력됨 — {msg}"),
                        _ => "교정 실패 — 원문으로 입력됨".to_string(),
                    }),
                ),
            };

        let (word_count, char_count) = count_words_and_chars(&final_text);
        let polish_cost_input = if polisher_fallback {
            None
        } else {
            Some((model.as_str(), &polish_usage))
        };
        let cost = self.pricing.calculate_breakdown(
            &stt_model,
            &stt_result.usage,
            audio_sec,
            polish_cost_input,
            today,
        );

        let total_tokens = stt_result
            .usage
            .total_tokens
            .saturating_add(polish_usage.total_tokens);

        Ok(DictationOutput {
            final_text,
            raw_text: stt_result.raw_text,
            mode,
            polisher_model: model,
            stt_model,
            polisher_fallback,
            warning,
            word_count,
            char_count,
            stt_usage: stt_result.usage,
            polish_usage,
            total_tokens,
            cost,
            stt_latency_ms: stt_result.latency_ms,
            polish_latency_ms,
            total_latency_ms: stt_result.latency_ms.saturating_add(polish_latency_ms),
        })
    }
}

#[cfg(test)]
mod tests {
    use async_trait::async_trait;
    use zeroize::Zeroizing;

    use super::*;
    use crate::providers::traits::{PolishResult, SttResult};

    struct StubStt {
        text: String,
    }

    #[async_trait]
    impl SttProvider for StubStt {
        fn model_id(&self) -> &str {
            "gemini-transcribe-1"
        }

        async fn transcribe(&self, _request: SttRequest) -> Result<SttResult, ProviderError> {
            Ok(SttResult {
                raw_text: self.text.clone(),
                usage: TokenUsage::normalized(500, 30, None),
                latency_ms: 420,
            })
        }
    }

    struct StubPolisher {
        fail: bool,
    }

    #[async_trait]
    impl PolisherProvider for StubPolisher {
        async fn polish(&self, request: PolishRequest) -> Result<PolishResult, ProviderError> {
            if self.fail {
                return Err(ProviderError::Timeout("timeout".into()));
            }
            Ok(PolishResult {
                polished_text: format!("교정됨: {}", request.raw_text),
                usage: TokenUsage::normalized(100, 20, None),
                latency_ms: 180,
            })
        }
    }

    #[tokio::test]
    async fn raw_mode_skips_polisher() {
        let pipeline = DictationPipeline::new(
            StubStt {
                text: "원문 그대로 테스트".into(),
            },
            StubPolisher { fail: true },
            PricingTable::load_embedded(),
        );
        let out = pipeline
            .run(
                SttRequest {
                    pcm_16khz_mono: Zeroizing::new(vec![0i16; 4]),
                    custom_vocabulary: vec![],
                },
                PolishMode::Raw,
                PolisherModel::Gemini38Flash,
                None,
                vec![],
            )
            .await
            .expect("raw run");

        assert_eq!(out.final_text, "원문 그대로 테스트");
        assert!(!out.polisher_fallback);
        assert!(out.warning.is_none());
        assert_eq!(out.polish_usage.total_tokens, 0);
        assert_eq!(out.word_count, 3);
    }

    #[tokio::test]
    async fn polisher_failure_falls_back_to_raw_text_with_warning() {
        let pipeline = DictationPipeline::new(
            StubStt {
                text: "폴백 원문 텍스트".into(),
            },
            StubPolisher { fail: true },
            PricingTable::load_embedded(),
        );
        let out = pipeline
            .run(
                SttRequest {
                    pcm_16khz_mono: Zeroizing::new(vec![0i16; 4]),
                    custom_vocabulary: vec![],
                },
                PolishMode::Light,
                PolisherModel::Gemini38Flash,
                None,
                vec![],
            )
            .await
            .expect("fallback run");

        assert_eq!(out.final_text, "폴백 원문 텍스트");
        assert!(out.polisher_fallback);
        assert_eq!(out.warning.as_deref(), Some("교정 실패 — 원문으로 입력됨"));
    }

    #[tokio::test]
    async fn unsupported_reasoning_level_falls_back_once_with_a_hint() {
        use crate::providers::common::test_support::{spawn_mock_server, MockResponse};
        use crate::providers::OpenAiCompatiblePolisherProvider;
        use crate::storage::ReasoningLevel;

        let (base_url, reqs) =
            spawn_mock_server(|_, _| MockResponse::json(400, "{}".into())).await;
        for (level, hinted) in [(ReasoningLevel::High, true), (ReasoningLevel::Default, false)] {
            let out = DictationPipeline::new(
                StubStt {
                    text: "폴백 원문".into(),
                },
                OpenAiCompatiblePolisherProvider::custom(&base_url, "m", None, level).unwrap(),
                PricingTable::load_embedded(),
            )
            .run(
                SttRequest {
                    pcm_16khz_mono: Zeroizing::new(vec![0i16; 4]),
                    custom_vocabulary: vec![],
                },
                PolishMode::Auto,
                PolisherModel::Custom,
                None,
                vec![],
            )
            .await
            .expect("fallback run");
            assert_eq!(out.final_text, "폴백 원문");
            assert!(out.polisher_fallback);
            let warning = out.warning.unwrap();
            assert!(warning.contains("원문으로 입력됨"));
            assert_eq!(warning.contains("추론 수준을 '기본'으로"), hinted);
        }
        assert_eq!(reqs.lock().unwrap().len(), 2, "one call per run, no retry");
    }

    #[tokio::test]
    async fn two_stage_success_aggregates_tokens_and_cost() {
        let pipeline = DictationPipeline::new(
            StubStt {
                text: "목요일 아니 금요일".into(),
            },
            StubPolisher { fail: false },
            PricingTable::load_embedded(),
        );
        let out = pipeline
            .run(
                SttRequest {
                    pcm_16khz_mono: Zeroizing::new(vec![0i16; 4]),
                    custom_vocabulary: vec![],
                },
                PolishMode::Light,
                PolisherModel::Gemini38Flash,
                None,
                vec![],
            )
            .await
            .expect("two stage");

        assert_eq!(out.final_text, "교정됨: 목요일 아니 금요일");
        assert!(!out.polisher_fallback);
        assert_eq!(out.total_tokens, 650);
        assert!(out.cost.total_usd > 0.0);
        assert!(out.cost.total_krw > 0.0);
        assert_eq!(out.total_latency_ms, 600);
    }

    #[tokio::test]
    async fn pre_polish_budget_guard_skips_polisher_and_falls_back_to_raw() {
        let pipeline = DictationPipeline::new(
            StubStt {
                text: "예산 초과 직전 전사문".into(),
            },
            StubPolisher { fail: false },
            PricingTable::load_embedded(),
        );
        let out = pipeline
            .run_with_guards(
                SttRequest {
                    pcm_16khz_mono: Zeroizing::new(vec![0i16; 4]),
                    custom_vocabulary: vec![],
                },
                PolishMode::Light,
                PolisherModel::Gemini38Flash,
                None,
                vec![],
                |_stt_cost| Err("월 예산 한도 도달 — 교정 생략".into()),
                || panic!("on_polishing_start must not be called when guard blocks"),
            )
            .await
            .expect("guard fallback");

        assert_eq!(out.final_text, "예산 초과 직전 전사문");
        assert!(out.polisher_fallback);
        assert_eq!(out.polish_usage.total_tokens, 0);
        assert_eq!(
            out.warning.as_deref(),
            Some("월 예산 한도 도달 — 교정 생략")
        );
    }

    struct GroqStub;

    #[async_trait]
    impl SttProvider for GroqStub {
        fn model_id(&self) -> &str {
            "groq/whisper-large-v3-turbo"
        }

        async fn transcribe(&self, _request: SttRequest) -> Result<SttResult, ProviderError> {
            Ok(SttResult {
                raw_text: "시간 과금 전사".into(),
                usage: TokenUsage::default(),
                latency_ms: 1,
            })
        }
    }

    #[tokio::test]
    async fn duration_billed_stt_reaches_the_guard_and_the_total() {
        let pipeline =
            DictationPipeline::new(GroqStub, StubPolisher { fail: true }, PricingTable::load_embedded());
        for mode in [PolishMode::Raw, PolishMode::Light] {
            let guarded = std::cell::Cell::new(0.0);
            let out = pipeline
                .run_with_guards(
                    SttRequest {
                        pcm_16khz_mono: Zeroizing::new(vec![0i16; 16_000 * 36]),
                        custom_vocabulary: vec![],
                    },
                    mode,
                    PolisherModel::Gemini38Flash,
                    None,
                    vec![],
                    |stt_cost| {
                        guarded.set(stt_cost);
                        Ok(())
                    },
                    || {},
                )
                .await
                .expect("run");
            // 36 s at $0.04 per hour
            assert!((guarded.get() - 0.0004).abs() < 1e-12);
            assert!((out.cost.total_usd - 0.0004).abs() < 1e-12);
            assert_eq!(out.stt_model, "groq/whisper-large-v3-turbo");
        }
    }
}
