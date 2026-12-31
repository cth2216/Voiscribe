use std::time::Instant;

use async_trait::async_trait;
use reqwest::Client;
use serde_json::json;
use zeroize::Zeroizing;

use crate::storage::{PolisherModel, ReasoningLevel};

use super::common::{
    build_polish_prompts, extract_usage_metadata, map_reqwest_error, polish_http_error,
    polisher_timeout, read_bounded_json, DEFAULT_MAX_RESPONSE_BYTES,
};
use super::privacy::{friendly_network_error, friendly_provider_http_error};
use super::traits::{PolishRequest, PolishResult, PolisherProvider, ProviderError};

const ANTHROPIC_BASE_URL: &str = "https://api.anthropic.com";
const ANTHROPIC_VERSION: &str = "2023-06-01";
/// Covers a 10-minute dictation plus the model's thinking, which counts toward the limit.
const MAX_TOKENS: u32 = 16_000;

pub struct AnthropicPolisherProvider {
    client: Client,
    base_url: String,
    api_key: Zeroizing<String>,
    reasoning: ReasoningLevel,
}

impl AnthropicPolisherProvider {
    pub fn new(
        api_key: Zeroizing<String>,
        reasoning: ReasoningLevel,
    ) -> Result<Self, ProviderError> {
        Self::with_base_url(api_key, ANTHROPIC_BASE_URL.to_string(), reasoning)
    }

    pub fn with_base_url(
        api_key: Zeroizing<String>,
        base_url: String,
        reasoning: ReasoningLevel,
    ) -> Result<Self, ProviderError> {
        Ok(Self {
            client: Client::builder()
                .retry(reqwest::retry::never())
                .redirect(reqwest::redirect::Policy::none())
                .timeout(polisher_timeout(reasoning))
                .build()
                .map_err(|_| ProviderError::Network(friendly_network_error(false)))?,
            base_url,
            api_key,
            reasoning,
        })
    }
}

#[async_trait]
impl PolisherProvider for AnthropicPolisherProvider {
    async fn polish(&self, request: PolishRequest) -> Result<PolishResult, ProviderError> {
        let started = Instant::now();
        let (system_prompt, user_prompt) = build_polish_prompts(&request);
        let model = request.model.as_str();
        // No sampling parameters: both models reject non-default values.
        let mut payload = json!({
            "model": model.rsplit('/').next().unwrap_or(model),
            "max_tokens": MAX_TOKENS,
            "system": system_prompt,
            "messages": [{ "role": "user", "content": user_prompt }]
        });
        let effort = match self.reasoning {
            ReasoningLevel::Default => None,
            // Sonnet 5.6 rejects disabled thinking; low effort is the least it accepts.
            ReasoningLevel::Minimal if request.model == PolisherModel::ClaudeSonnet56 => Some("low"),
            ReasoningLevel::Minimal => {
                payload["thinking"] = json!({ "type": "disabled" });
                None
            }
            ReasoningLevel::Low => Some("low"),
            ReasoningLevel::Medium => Some("medium"),
            ReasoningLevel::High => Some("high"),
        };
        if let Some(effort) = effort {
            payload["output_config"] = json!({ "effort": effort });
        }

        let resp = self
            .client
            .post(format!("{}/v1/messages", self.base_url))
            .header("x-api-key", self.api_key.as_str())
            .header("anthropic-version", ANTHROPIC_VERSION)
            .json(&payload)
            .send()
            .await
            .map_err(map_reqwest_error)?;
        let status = resp.status();
        if !status.is_success() {
            return Err(polish_http_error(
                status.as_u16(),
                self.reasoning,
                friendly_provider_http_error("Anthropic", status.as_u16()),
            ));
        }

        let body = read_bounded_json(resp, DEFAULT_MAX_RESPONSE_BYTES).await?;
        // "refusal" and "max_tokens" also arrive as HTTP 200, with unusable text.
        if body["stop_reason"] != "end_turn" {
            return Err(ProviderError::EmptyResponse);
        }
        let polished_text = body["content"]
            .as_array()
            .into_iter()
            .flatten()
            .filter(|block| block["type"] == "text")
            .filter_map(|block| block["text"].as_str())
            .collect::<String>()
            .trim()
            .to_string();
        if polished_text.is_empty() {
            return Err(ProviderError::EmptyResponse);
        }
        Ok(PolishResult {
            polished_text,
            usage: extract_usage_metadata(&body),
            latency_ms: started.elapsed().as_millis() as u64,
        })
    }
}

#[cfg(test)]
mod tests {
    use serde_json::Value;

    use super::*;
    use crate::providers::common::test_support::{spawn_mock_server, MockResponse};
    use crate::storage::PolishMode;

    fn request(model: PolisherModel) -> PolishRequest {
        PolishRequest {
            raw_text: "목요일 아니 금요일 <b>".into(),
            mode: PolishMode::Light,
            model,
            app_context: None,
            custom_vocabulary: vec!["voiscribe".into()],
        }
    }

    #[tokio::test]
    async fn sends_messages_api_shape_and_reads_only_text_blocks() {
        let (base_url, reqs) = spawn_mock_server(|_, _| {
            MockResponse::json(
                200,
                json!({
                    "content": [
                        { "type": "thinking", "thinking": "", "signature": "x" },
                        { "type": "text", "text": "금요일" }
                    ],
                    "stop_reason": "end_turn",
                    "usage": { "input_tokens": 300, "output_tokens": 12 }
                })
                .to_string(),
            )
        })
        .await;
        let provider = AnthropicPolisherProvider::with_base_url(
            Zeroizing::new("sk-ant-Fake123456".into()),
            base_url,
            ReasoningLevel::Default,
        )
        .unwrap();
        for model in [PolisherModel::ClaudeHaiku55, PolisherModel::ClaudeSonnet56] {
            let out = provider.polish(request(model)).await.expect("polish");
            assert_eq!(out.polished_text, "금요일");
            assert_eq!(out.usage.input_tokens, 300);
            assert_eq!(out.usage.output_tokens, 12);

            let req = reqs.lock().unwrap().pop().unwrap();
            assert_eq!(req.path, "/v1/messages");
            assert_eq!(req.headers["x-api-key"], "sk-ant-Fake123456");
            assert_eq!(req.headers["anthropic-version"], "2023-06-01");
            let body: Value = serde_json::from_str(&req.body).unwrap();
            assert_eq!(body["model"], model.as_str().split_once('/').unwrap().1);
            assert!(body["max_tokens"].as_u64().unwrap() > 0);
            assert!(body["system"].as_str().unwrap().contains("<dictionary>"));
            assert_eq!(body["messages"].as_array().unwrap().len(), 1);
            assert!(body["messages"][0]["content"]
                .as_str()
                .unwrap()
                .contains("금요일 &lt;b&gt;"));
            assert!(body.get("temperature").is_none());
            assert!(body.get("thinking").is_none());
            assert!(body.get("output_config").is_none());
        }
    }

    #[tokio::test]
    async fn reasoning_levels_map_to_thinking_and_effort() {
        let (base_url, reqs) = spawn_mock_server(|_, _| {
            MockResponse::json(
                200,
                json!({ "content": [{ "type": "text", "text": "교정" }], "stop_reason": "end_turn" })
                    .to_string(),
            )
        })
        .await;
        let disabled = json!({ "type": "disabled" });
        for (model, level, thinking, effort) in [
            (PolisherModel::ClaudeHaiku55, ReasoningLevel::Default, None, None),
            (PolisherModel::ClaudeHaiku55, ReasoningLevel::Minimal, Some(&disabled), None),
            (PolisherModel::ClaudeHaiku55, ReasoningLevel::Low, None, Some("low")),
            (PolisherModel::ClaudeHaiku55, ReasoningLevel::Medium, None, Some("medium")),
            (PolisherModel::ClaudeHaiku55, ReasoningLevel::High, None, Some("high")),
            (PolisherModel::ClaudeSonnet56, ReasoningLevel::Minimal, None, Some("low")),
        ] {
            AnthropicPolisherProvider::with_base_url(
                Zeroizing::new("sk-ant-Fake123456".into()),
                base_url.clone(),
                level,
            )
            .unwrap()
            .polish(request(model))
            .await
            .expect("polish");
            let req = reqs.lock().unwrap().pop().unwrap();
            let body: Value = serde_json::from_str(&req.body).unwrap();
            assert_eq!(body.get("thinking"), thinking, "{model:?} {level:?}");
            assert_eq!(
                body.get("output_config"),
                effort.map(|e| json!({ "effort": e })).as_ref(),
                "{model:?} {level:?}"
            );
        }
    }

    #[tokio::test]
    async fn refusal_and_truncation_are_failures() {
        for stop_reason in ["refusal", "max_tokens"] {
            let (base_url, _) = spawn_mock_server(move |_, _| {
                MockResponse::json(
                    200,
                    json!({
                        "content": [{ "type": "text", "text": "일부" }],
                        "stop_reason": stop_reason
                    })
                    .to_string(),
                )
            })
            .await;
            let provider = AnthropicPolisherProvider::with_base_url(
                Zeroizing::new("sk-ant-Fake123456".into()),
                base_url,
                ReasoningLevel::Default,
            )
            .unwrap();
            assert!(provider
                .polish(request(PolisherModel::ClaudeSonnet56))
                .await
                .is_err());
        }
    }
}
