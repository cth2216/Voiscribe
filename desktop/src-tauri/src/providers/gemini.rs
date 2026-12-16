use std::collections::{HashMap, HashSet};
use std::time::{Duration, Instant};

use async_trait::async_trait;
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use reqwest::Client;
use serde::Deserialize;
use serde_json::{json, Value};
use zeroize::Zeroizing;

use crate::storage::{PolishMode, PolisherModel};

use super::privacy::{friendly_http_error, friendly_network_error};
use super::traits::{
    PolishRequest, PolishResult, PolisherProvider, ProviderError, SttProvider, SttRequest,
    SttResult, TokenUsage,
};

pub const DEFAULT_GEMINI_BASE_URL: &str = "https://generativelanguage.googleapis.com";
pub const STT_MODEL_ID: &str = "gemini-transcribe-1";
pub const DEFAULT_INLINE_LIMIT_BYTES: usize = 10 * 1024 * 1024; // 10MB
pub const MAX_CUSTOM_VOCABULARY: usize = 1_000;
const POLISHER_TIMEOUT_SECS: u64 = 15;
const STT_TIMEOUT_SECS: u64 = 60;

const EMBEDDED_PROMPTS_JSON: &str = include_str!("../../../../shared/prompts/polish_modes.v1.json");

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct PolishPromptsDoc {
    modes: HashMap<String, ModePromptDef>,
}

#[derive(Debug, Deserialize)]
#[serde(rename_all = "camelCase")]
struct ModePromptDef {
    system_prompt: String,
}

fn load_mode_prompt(mode: PolishMode) -> String {
    let doc: PolishPromptsDoc = serde_json::from_str(EMBEDDED_PROMPTS_JSON)
        .expect("embedded shared/prompts/polish_modes.v1.json must be valid");
    doc.modes
        .get(mode.as_str())
        .map(|m| m.system_prompt.clone())
        .unwrap_or_default()
}

fn sanitize_custom_vocabulary(terms: &[String]) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for term in terms {
        let trimmed = term.trim();
        if trimmed.is_empty() {
            continue;
        }
        if seen.insert(trimmed.to_string()) {
            out.push(trimmed.to_string());
            if out.len() >= MAX_CUSTOM_VOCABULARY {
                break;
            }
        }
    }
    out
}

pub struct GeminiSttProvider {
    client: Client,
    base_url: String,
    api_key: Zeroizing<String>,
    inline_limit_bytes: usize,
}

impl GeminiSttProvider {
    pub fn new(api_key: Zeroizing<String>) -> Result<Self, ProviderError> {
        Self::with_config(
            api_key,
            DEFAULT_GEMINI_BASE_URL.to_string(),
            DEFAULT_INLINE_LIMIT_BYTES,
        )
    }

    pub fn with_config(
        api_key: Zeroizing<String>,
        base_url: String,
        inline_limit_bytes: usize,
    ) -> Result<Self, ProviderError> {
        if api_key.trim().is_empty() {
            return Err(ProviderError::MissingApiKey);
        }
        let client = Client::builder()
            .timeout(Duration::from_secs(STT_TIMEOUT_SECS))
            .build()
            .map_err(|_| ProviderError::Network(friendly_network_error(false)))?;
        Ok(Self {
            client,
            base_url: base_url.trim_end_matches('/').to_string(),
            api_key,
            inline_limit_bytes,
        })
    }

    async fn upload_file(
        &self,
        bytes: &[u8],
        mime_type: &str,
    ) -> Result<(String, String), ProviderError> {
        let url = format!("{}/upload/v1beta/files", self.base_url);
        let resp = self
            .client
            .post(&url)
            .header("x-goog-api-key", self.api_key.as_str())
            .header("X-Goog-Upload-Protocol", "raw")
            .header("Content-Type", mime_type)
            .body(bytes.to_vec())
            .send()
            .await
            .map_err(map_reqwest_error)?;

        let status = resp.status();
        if !status.is_success() {
            return Err(ProviderError::Http {
                status: status.as_u16(),
                message: friendly_http_error(status.as_u16()),
            });
        }

        let body: Value = resp.json().await.map_err(|_| ProviderError::ParseError)?;
        let file_obj = body.get("file").unwrap_or(&body);
        let uri = file_obj
            .get("uri")
            .and_then(Value::as_str)
            .ok_or(ProviderError::ParseError)?
            .to_string();
        let name = file_obj
            .get("name")
            .and_then(Value::as_str)
            .ok_or(ProviderError::ParseError)?
            .to_string();
        Ok((name, uri))
    }

    async fn delete_remote_file(&self, file_name: &str) {
        let normalized = file_name.trim_start_matches('/');
        let url = format!("{}/v1beta/{}", self.base_url, normalized);
        let _ = self
            .client
            .delete(&url)
            .header("x-goog-api-key", self.api_key.as_str())
            .send()
            .await;
    }

    fn build_interactions_payload(
        input_part: Value,
        custom_vocabulary: &[String],
    ) -> Value {
        let mut payload = json!({
            "model": STT_MODEL_ID,
            "input": [input_part]
        });

        let vocab = sanitize_custom_vocabulary(custom_vocabulary);
        if !vocab.is_empty() {
            // Never include diarization_mode or timestamp_granularities (conflicts with custom_vocabulary)
            payload["generation_config"] = json!({
                "transcription_config": {
                    "custom_vocabulary": vocab
                }
            });
        }
        payload
    }
}

#[async_trait]
impl SttProvider for GeminiSttProvider {
    async fn transcribe(&self, request: SttRequest) -> Result<SttResult, ProviderError> {
        let started = Instant::now();
        let mut uploaded_file_name: Option<String> = None;

        let input_part = if request.audio_wav.len() <= self.inline_limit_bytes {
            let encoded = Zeroizing::new(BASE64_STANDARD.encode(request.audio_wav.as_slice()));
            json!({
                "type": "audio",
                "inline_data": {
                    "mime_type": request.mime_type,
                    "data": encoded.as_str()
                }
            })
        } else {
            let (name, uri) = self
                .upload_file(request.audio_wav.as_slice(), &request.mime_type)
                .await?;
            uploaded_file_name = Some(name);
            json!({
                "type": "audio",
                "file_data": {
                    "mime_type": request.mime_type,
                    "file_uri": uri
                }
            })
        };

        let payload = Self::build_interactions_payload(input_part, &request.custom_vocabulary);
        let url = format!("{}/v1beta/interactions", self.base_url);

        let result = async {
            let resp = self
                .client
                .post(&url)
                .header("x-goog-api-key", self.api_key.as_str())
                .json(&payload)
                .send()
                .await
                .map_err(map_reqwest_error)?;

            let status = resp.status();
            if !status.is_success() {
                return Err(ProviderError::Http {
                    status: status.as_u16(),
                    message: friendly_http_error(status.as_u16()),
                });
            }

            let body: Value = resp.json().await.map_err(|_| ProviderError::ParseError)?;
            let raw_text = extract_interactions_text(&body)
                .map(|s| s.trim().to_string())
                .filter(|s| !s.is_empty())
                .ok_or(ProviderError::EmptyResponse)?;
            let usage = extract_usage_metadata(&body);

            Ok(SttResult {
                raw_text,
                usage,
                latency_ms: started.elapsed().as_millis() as u64,
            })
        }
        .await;

        // Always delete remote file on both success and error paths
        if let Some(file_name) = uploaded_file_name {
            self.delete_remote_file(&file_name).await;
        }

        result
    }
}

pub struct GeminiPolisherProvider {
    client: Client,
    base_url: String,
    api_key: Zeroizing<String>,
}

impl GeminiPolisherProvider {
    pub fn new(api_key: Zeroizing<String>) -> Result<Self, ProviderError> {
        Self::with_config(
            api_key,
            DEFAULT_GEMINI_BASE_URL.to_string(),
            Duration::from_secs(POLISHER_TIMEOUT_SECS),
        )
    }

    pub fn with_config(
        api_key: Zeroizing<String>,
        base_url: String,
        timeout: Duration,
    ) -> Result<Self, ProviderError> {
        if api_key.trim().is_empty() {
            return Err(ProviderError::MissingApiKey);
        }
        let client = Client::builder()
            .timeout(timeout)
            .build()
            .map_err(|_| ProviderError::Network(friendly_network_error(false)))?;
        Ok(Self {
            client,
            base_url: base_url.trim_end_matches('/').to_string(),
            api_key,
        })
    }

    fn build_generate_content_payload(request: &PolishRequest) -> Value {
        let mut system_prompt = load_mode_prompt(request.mode);
        let vocab = sanitize_custom_vocabulary(&request.custom_vocabulary);
        if !vocab.is_empty() {
            system_prompt.push_str("\n\n개인 사전 우선 표기 목록: ");
            system_prompt.push_str(&vocab.join(", "));
        }
        if let Some(ctx) = &request.app_context {
            let trimmed = ctx.trim();
            if !trimmed.is_empty() {
                system_prompt.push_str("\n현재 활성 앱 컨텍스트: ");
                system_prompt.push_str(trimmed);
            }
        }

        let user_prompt = format!("<transcript>\n{}\n</transcript>", request.raw_text);

        let mut payload = json!({
            "systemInstruction": {
                "parts": [{ "text": system_prompt }]
            },
            "contents": [
                {
                    "role": "user",
                    "parts": [{ "text": user_prompt }]
                }
            ]
        });

        if request.model == PolisherModel::Gemini38Flash {
            // Mandatory for gemini-3.8-flash: thinkingLevel = "LOW" (never thinking_budget or MINIMAL)
            payload["generationConfig"] = json!({
                "thinkingConfig": {
                    "thinkingLevel": "LOW"
                }
            });
        }

        payload
    }
}

#[async_trait]
impl PolisherProvider for GeminiPolisherProvider {
    async fn polish(&self, request: PolishRequest) -> Result<PolishResult, ProviderError> {
        let started = Instant::now();
        let url = format!(
            "{}/v1beta/models/{}:generateContent",
            self.base_url,
            request.model.as_str()
        );
        let payload = Self::build_generate_content_payload(&request);

        let resp = self
            .client
            .post(&url)
            .header("x-goog-api-key", self.api_key.as_str())
            .json(&payload)
            .send()
            .await
            .map_err(map_reqwest_error)?;

        let status = resp.status();
        if !status.is_success() {
            return Err(ProviderError::Http {
                status: status.as_u16(),
                message: friendly_http_error(status.as_u16()),
            });
        }

        let body: Value = resp.json().await.map_err(|_| ProviderError::ParseError)?;
        let polished_text = extract_generate_content_text(&body)
            .map(|s| s.trim().to_string())
            .filter(|s| !s.is_empty())
            .ok_or(ProviderError::EmptyResponse)?;
        let usage = extract_usage_metadata(&body);

        Ok(PolishResult {
            polished_text,
            usage,
            latency_ms: started.elapsed().as_millis() as u64,
        })
    }
}

fn map_reqwest_error(err: reqwest::Error) -> ProviderError {
    // Never include URL/headers/body from reqwest error to guarantee zero secret leakage
    if err.is_timeout() {
        ProviderError::Timeout(friendly_network_error(true))
    } else {
        ProviderError::Network(friendly_network_error(false))
    }
}

fn extract_interactions_text(body: &Value) -> Option<String> {
    if let Some(outputs) = body.get("outputs").and_then(Value::as_array) {
        let mut parts = Vec::new();
        for item in outputs {
            if let Some(t) = item.get("text").and_then(Value::as_str) {
                if !t.trim().is_empty() {
                    parts.push(t.trim());
                }
            } else if let Some(content_parts) = item
                .get("content")
                .and_then(|c| c.get("parts"))
                .and_then(Value::as_array)
            {
                for p in content_parts {
                    if let Some(t) = p.get("text").and_then(Value::as_str) {
                        if !t.trim().is_empty() {
                            parts.push(t.trim());
                        }
                    }
                }
            }
        }
        if !parts.is_empty() {
            return Some(parts.join("\n"));
        }
    }

    if let Some(t) = body.get("text").and_then(Value::as_str) {
        return Some(t.to_string());
    }

    extract_generate_content_text(body)
}

fn extract_generate_content_text(body: &Value) -> Option<String> {
    let candidates = body.get("candidates").and_then(Value::as_array)?;
    let first = candidates.first()?;
    let parts = first
        .get("content")
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)?;
    let mut texts = Vec::new();
    for part in parts {
        // Ignore thought parts if present
        if part.get("thought").and_then(Value::as_bool) == Some(true) {
            continue;
        }
        if let Some(t) = part.get("text").and_then(Value::as_str) {
            texts.push(t);
        }
    }
    if texts.is_empty() {
        None
    } else {
        Some(texts.join(""))
    }
}

fn extract_usage_metadata(body: &Value) -> TokenUsage {
    let meta = body
        .get("usageMetadata")
        .or_else(|| body.get("usage_metadata"))
        .or_else(|| body.get("usage"));

    let Some(m) = meta else {
        return TokenUsage::default();
    };

    let input = m
        .get("promptTokenCount")
        .or_else(|| m.get("input_tokens"))
        .or_else(|| m.get("total_input_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let output = m
        .get("candidatesTokenCount")
        .or_else(|| m.get("output_tokens"))
        .or_else(|| m.get("total_output_tokens"))
        .and_then(Value::as_u64)
        .unwrap_or(0);
    let total = m
        .get("totalTokenCount")
        .or_else(|| m.get("total_tokens"))
        .and_then(Value::as_u64);

    TokenUsage::normalized(input, output, total)
}

#[cfg(test)]
mod tests {
    use std::sync::{Arc, Mutex};

    use tokio::io::{AsyncReadExt, AsyncWriteExt};
    use tokio::net::TcpListener;

    use super::*;

    #[derive(Debug, Clone)]
    struct RecordedHttpRequest {
        method: String,
        path: String,
        headers: HashMap<String, String>,
        body: String,
    }

    async fn spawn_mock_server<F>(
        handler: F,
    ) -> (String, Arc<Mutex<Vec<RecordedHttpRequest>>>)
    where
        F: Fn(&RecordedHttpRequest) -> (u16, String) + Send + Sync + 'static,
    {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        let recorded = Arc::new(Mutex::new(Vec::new()));
        let recorded_clone = Arc::clone(&recorded);
        let handler = Arc::new(handler);

        tokio::spawn(async move {
            loop {
                let Ok((mut socket, _)) = listener.accept().await else {
                    break;
                };
                let recorded_ref = Arc::clone(&recorded_clone);
                let handler_ref = Arc::clone(&handler);

                tokio::spawn(async move {
                    let mut buf = Vec::new();
                    let mut tmp = [0u8; 4096];
                    let header_end;
                    loop {
                        let Ok(n) = socket.read(&mut tmp).await else {
                            return;
                        };
                        if n == 0 {
                            return;
                        }
                        buf.extend_from_slice(&tmp[..n]);
                        if let Some(pos) = buf.windows(4).position(|w| w == b"\r\n\r\n") {
                            header_end = pos + 4;
                            break;
                        }
                    }

                    let header_text = String::from_utf8_lossy(&buf[..header_end]).to_string();
                    let mut lines = header_text.lines();
                    let first_line = lines.next().unwrap_or("");
                    let mut parts = first_line.split_whitespace();
                    let method = parts.next().unwrap_or("").to_string();
                    let path = parts.next().unwrap_or("").to_string();

                    let mut headers = HashMap::new();
                    let mut content_length = 0usize;
                    for line in lines {
                        if let Some((k, v)) = line.split_once(':') {
                            let key = k.trim().to_ascii_lowercase();
                            let val = v.trim().to_string();
                            if key == "content-length" {
                                content_length = val.parse().unwrap_or(0);
                            }
                            headers.insert(key, val);
                        }
                    }

                    while buf.len() - header_end < content_length {
                        let Ok(n) = socket.read(&mut tmp).await else {
                            break;
                        };
                        if n == 0 {
                            break;
                        }
                        buf.extend_from_slice(&tmp[..n]);
                    }

                    let body_bytes = &buf[header_end..header_end + content_length.min(buf.len() - header_end)];
                    let body = String::from_utf8_lossy(body_bytes).to_string();

                    let req = RecordedHttpRequest {
                        method,
                        path,
                        headers,
                        body,
                    };
                    let (status, resp_body) = handler_ref(&req);
                    recorded_ref.lock().unwrap().push(req);

                    let response = format!(
                        "HTTP/1.1 {status} OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{}",
                        resp_body.len(),
                        resp_body
                    );
                    let _ = socket.write_all(response.as_bytes()).await;
                });
            }
        });

        (format!("http://{addr}"), recorded)
    }

    #[tokio::test]
    async fn stt_inline_sends_header_key_and_custom_vocabulary_without_diarization() {
        let (base_url, reqs) = spawn_mock_server(|_req| {
            (
                200,
                json!({
                    "outputs": [{ "text": "안녕하세요 voiscribe 테스트입니다" }],
                    "usageMetadata": {
                        "promptTokenCount": 400,
                        "candidatesTokenCount": 25,
                        "totalTokenCount": 425
                    }
                })
                .to_string(),
            )
        })
        .await;

        let provider = GeminiSttProvider::with_config(
            Zeroizing::new("fake-test-api-key-0001".to_string()),
            base_url,
            DEFAULT_INLINE_LIMIT_BYTES,
        )
        .expect("provider");

        let res = provider
            .transcribe(SttRequest {
                audio_wav: Zeroizing::new(b"RIFFfakewavdata".to_vec()),
                mime_type: "audio/wav".to_string(),
                custom_vocabulary: vec!["voiscribe".into(), "Tauri".into(), "voiscribe".into()],
            })
            .await
            .expect("transcribe");

        assert_eq!(res.raw_text, "안녕하세요 voiscribe 테스트입니다");
        assert_eq!(res.usage.input_tokens, 400);
        assert_eq!(res.usage.output_tokens, 25);

        let captured = reqs.lock().unwrap();
        assert_eq!(captured.len(), 1);
        let req = &captured[0];
        assert_eq!(req.method, "POST");
        assert_eq!(req.path, "/v1beta/interactions");
        assert!(!req.path.contains("key="));
        assert_eq!(
            req.headers.get("x-goog-api-key").map(String::as_str),
            Some("fake-test-api-key-0001")
        );

        let body_json: Value = serde_json::from_str(&req.body).expect("json");
        assert_eq!(body_json["model"], "gemini-transcribe-1");
        assert!(body_json["input"][0]["inline_data"]["data"].is_string());
        let vocab = &body_json["generation_config"]["transcription_config"]["custom_vocabulary"];
        assert_eq!(vocab, &json!(["voiscribe", "Tauri"]));
        assert!(body_json["generation_config"]["transcription_config"]
            .get("diarization_mode")
            .is_none());
        assert!(body_json["generation_config"]["transcription_config"]
            .get("timestamp_granularities")
            .is_none());
    }

    #[tokio::test]
    async fn stt_over_limit_uses_files_api_and_always_deletes_on_error() {
        let (base_url, reqs) = spawn_mock_server(|req| {
            if req.method == "POST" && req.path == "/upload/v1beta/files" {
                (
                    200,
                    json!({
                        "file": {
                            "name": "files/temp-audio-999",
                            "uri": "https://generativelanguage.googleapis.com/v1beta/files/temp-audio-999"
                        }
                    })
                    .to_string(),
                )
            } else if req.method == "POST" && req.path == "/v1beta/interactions" {
                (500, json!({ "error": "internal" }).to_string())
            } else if req.method == "DELETE" && req.path == "/v1beta/files/temp-audio-999" {
                (200, "{}".to_string())
            } else {
                (404, "{}".to_string())
            }
        })
        .await;

        let provider = GeminiSttProvider::with_config(
            Zeroizing::new("fake-key-files-test".to_string()),
            base_url,
            8, // force Files API path for 16-byte buffer
        )
        .expect("provider");

        let err = provider
            .transcribe(SttRequest {
                audio_wav: Zeroizing::new(vec![1u8; 16]),
                mime_type: "audio/wav".to_string(),
                custom_vocabulary: vec![],
            })
            .await
            .expect_err("should fail on 500");

        assert!(matches!(err, ProviderError::Http { status: 500, .. }));

        let captured = reqs.lock().unwrap();
        assert_eq!(captured.len(), 3);
        assert_eq!(captured[0].method, "POST");
        assert_eq!(captured[0].path, "/upload/v1beta/files");
        assert_eq!(captured[1].method, "POST");
        assert_eq!(captured[1].path, "/v1beta/interactions");
        assert_eq!(captured[2].method, "DELETE");
        assert_eq!(captured[2].path, "/v1beta/files/temp-audio-999");
    }

    #[tokio::test]
    async fn polisher_sets_thinking_level_low_for_3_8_flash_and_omits_for_lite() {
        let (base_url, reqs) = spawn_mock_server(|_req| {
            (
                200,
                json!({
                    "candidates": [{
                        "content": {
                            "parts": [{ "text": "금요일에 만나요." }]
                        }
                    }],
                    "usageMetadata": {
                        "promptTokenCount": 120,
                        "candidatesTokenCount": 12,
                        "totalTokenCount": 132
                    }
                })
                .to_string(),
            )
        })
        .await;

        let provider = GeminiPolisherProvider::with_config(
            Zeroizing::new("fake-polisher-key-9999".to_string()),
            base_url,
            Duration::from_secs(5),
        )
        .expect("provider");

        let res_flash = provider
            .polish(PolishRequest {
                raw_text: "음 목요일 아니 금요일에 만나요".into(),
                mode: PolishMode::Light,
                model: PolisherModel::Gemini38Flash,
                app_context: None,
                custom_vocabulary: vec!["voiscribe".into()],
            })
            .await
            .expect("flash polish");
        assert_eq!(res_flash.polished_text, "금요일에 만나요.");

        let _res_lite = provider
            .polish(PolishRequest {
                raw_text: "테스트 문장".into(),
                mode: PolishMode::Coding,
                model: PolisherModel::Gemini35FlashLite,
                app_context: Some("Code.exe".into()),
                custom_vocabulary: vec![],
            })
            .await
            .expect("lite polish");

        let captured = reqs.lock().unwrap();
        assert_eq!(captured.len(), 2);

        // Request 1: gemini-3.8-flash
        assert_eq!(
            captured[0].path,
            "/v1beta/models/gemini-3.8-flash:generateContent"
        );
        assert!(!captured[0].path.contains("key="));
        let b0: Value = serde_json::from_str(&captured[0].body).unwrap();
        assert_eq!(b0["generationConfig"]["thinkingConfig"]["thinkingLevel"], "LOW");
        assert!(b0["generationConfig"]["thinkingConfig"]
            .get("thinking_budget")
            .is_none());
        let user_text = b0["contents"][0]["parts"][0]["text"].as_str().unwrap();
        assert!(user_text.contains("<transcript>"));
        assert!(user_text.contains("</transcript>"));

        // Request 2: gemini-3.5-flash-lite
        assert_eq!(
            captured[1].path,
            "/v1beta/models/gemini-3.5-flash-lite:generateContent"
        );
        let b1: Value = serde_json::from_str(&captured[1].body).unwrap();
        assert!(b1.get("generationConfig").is_none());
    }

    #[tokio::test]
    async fn stt_handles_401_429_and_offline_without_leaking_key() {
        let secret = "AIzaSyFakeSecretNeverLeak123456";
        let (base_url_401, _) = spawn_mock_server(|_| (401, "{}".to_string())).await;
        let p401 = GeminiSttProvider::with_config(
            Zeroizing::new(secret.to_string()),
            base_url_401,
            DEFAULT_INLINE_LIMIT_BYTES,
        )
        .unwrap();
        let e401 = p401
            .transcribe(SttRequest {
                audio_wav: Zeroizing::new(vec![0u8; 4]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec![],
            })
            .await
            .unwrap_err();
        assert!(e401.to_string().contains("API 키"));
        assert!(!e401.to_string().contains(secret));

        let (base_url_429, _) = spawn_mock_server(|_| (429, "{}".to_string())).await;
        let p429 = GeminiSttProvider::with_config(
            Zeroizing::new(secret.to_string()),
            base_url_429,
            DEFAULT_INLINE_LIMIT_BYTES,
        )
        .unwrap();
        let e429 = p429
            .transcribe(SttRequest {
                audio_wav: Zeroizing::new(vec![0u8; 4]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec![],
            })
            .await
            .unwrap_err();
        assert!(e429.to_string().contains("한도"));
        assert!(!e429.to_string().contains(secret));

        // Offline / closed port
        let p_offline = GeminiSttProvider::with_config(
            Zeroizing::new(secret.to_string()),
            "http://127.0.0.1:9".to_string(),
            DEFAULT_INLINE_LIMIT_BYTES,
        )
        .unwrap();
        let e_off = p_offline
            .transcribe(SttRequest {
                audio_wav: Zeroizing::new(vec![0u8; 4]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec![],
            })
            .await
            .unwrap_err();
        assert!(e_off.to_string().contains("네트워크"));
        assert!(!e_off.to_string().contains(secret));
    }
}
