use std::fs;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::Duration;

use async_trait::async_trait;
use serde_json::Value;
use tempfile::tempdir;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpListener;
use zeroize::Zeroizing;

use voiscribe_desktop_lib::audio::{trim_silence_vad, VadConfig, VadResult};
use voiscribe_desktop_lib::providers::{
    DictationPipeline, GeminiPolisherProvider, GeminiSttProvider, PolishRequest, PolishResult,
    PolisherProvider, PricingTable, ProviderError, RemoteFileRegistry, SttProvider, SttRequest,
    SttResult, TokenUsage,
};
use voiscribe_desktop_lib::storage::dictionary::validate_dictionary_document;
use voiscribe_desktop_lib::storage::{
    validate_history_item, validate_usage_event, DictionaryDocument, DictionaryEntry,
    DictionaryImportMode, DictionaryStore, PolishMode, PolisherModel, UsageHistoryStore,
};
use voiscribe_desktop_lib::sync::{SyncPageCursor, SyncPayload, SYNC_SCHEMA_VERSION};

fn fixture_path(name: &str) -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("../../shared/fixtures")
        .join(name)
}

#[test]
fn golden_dictionary_fixture_deserializes_merges_and_enforces_deny_unknown_fields() {
    let raw = fs::read_to_string(fixture_path("dictionary_sample.v1.json"))
        .expect("read dictionary_sample.v1.json");
    let doc: DictionaryDocument =
        serde_json::from_str(&raw).expect("parse golden DictionaryDocument");
    let validated = validate_dictionary_document(&doc).expect("validate golden dictionary");

    assert_eq!(validated.schema_version, 1);
    assert_eq!(validated.entries.len(), 7);
    assert!(validated
        .entries
        .iter()
        .any(|e| e.category.as_deref() == Some("app") && e.term == "voiscribe"));
    assert!(validated
        .entries
        .iter()
        .any(|e| e.category.as_deref() == Some("dev") && e.term == "gemini-3.8-flash"));
    assert!(validated
        .entries
        .iter()
        .any(|e| e.category.as_deref() == Some("person") && e.term == "김태훈"));
    assert!(validated
        .entries
        .iter()
        .any(|e| e.category.as_deref() == Some("school") && e.term == "연세대학교"));
    assert!(validated
        .entries
        .iter()
        .any(|e| e.category.as_deref() == Some("research") && e.term == "Securitization"));
    assert!(validated
        .entries
        .iter()
        .any(|e| e.id == "dict-tombstone-legacy" && e.deleted_at.is_some()));

    // Round-trip serialization preserves all fields
    let reserialized = serde_json::to_string_pretty(&validated).expect("serialize");
    let roundtrip: DictionaryDocument =
        serde_json::from_str(&reserialized).expect("roundtrip parse");
    assert_eq!(validated, roundtrip);

    // Import into store & verify tombstone filtering and LWW merge
    let dir = tempdir().expect("tempdir");
    let store = DictionaryStore::new(dir.path().join("dictionary.json"));
    let report = store
        .import_v1_json(&raw, DictionaryImportMode::Merge)
        .expect("import golden dictionary");
    assert_eq!(report.inserted, 7);
    assert_eq!(report.total_active, 6);

    let stt_vocab = store.stt_custom_vocabulary();
    assert_eq!(stt_vocab.len(), 6);
    assert!(stt_vocab.contains(&"voiscribe".to_string()));
    assert!(!stt_vocab.contains(&"LegacyVoiceTool".to_string()));

    let polisher_vocab = store.polisher_vocabulary();
    assert_eq!(polisher_vocab.len(), 6);
    assert!(polisher_vocab
        .iter()
        .any(|line| line.contains("김태훈") && line.contains("김태운")));

    // Older incoming entry must be skipped; equal-timestamp active entry must NOT resurrect tombstone
    let older_voiscribe = DictionaryEntry {
        id: "dict-app-voiscribe".into(),
        term: "OLD".into(),
        aliases: vec![],
        category: Some("app".into()),
        note: None,
        updated_at: "2026-12-17T00:00:00Z".into(),
        deleted_at: None,
    };
    let resurrect_attempt = DictionaryEntry {
        id: "dict-tombstone-legacy".into(),
        term: "LegacyVoiceTool".into(),
        aliases: vec![],
        category: Some("other".into()),
        note: None,
        updated_at: "2026-12-17T02:00:00Z".into(),
        deleted_at: None,
    };
    let lww_rep = store
        .merge_entries(&[older_voiscribe, resurrect_attempt])
        .expect("lww merge");
    assert_eq!(lww_rep.skipped, 2);
    assert_eq!(lww_rep.total_active, 6);

    // deny_unknown_fields must reject extra top-level or entry keys
    let mut bad_doc: Value = serde_json::from_str(&raw).unwrap();
    bad_doc["unknownField"] = Value::Bool(true);
    assert!(serde_json::from_value::<DictionaryDocument>(bad_doc).is_err());

    let mut bad_entry: Value = serde_json::from_str(&raw).unwrap();
    bad_entry["entries"][0]["extraKey"] = Value::String("nope".into());
    assert!(serde_json::from_value::<DictionaryDocument>(bad_entry).is_err());
}

#[test]
fn golden_sync_payload_fixture_roundtrips_deduplicates_and_enforces_schema() {
    let raw = fs::read_to_string(fixture_path("sync_payload_sample.v1.json"))
        .expect("read sync_payload_sample.v1.json");

    // Security invariant: zero API keys and zero audio fields in sync payload
    assert!(!raw.contains("AIza"));
    assert!(!raw.contains("apiKey"));
    assert!(!raw.contains("audioBytes"));
    assert!(!raw.contains("audioWav"));

    let payload: SyncPayload = serde_json::from_str(&raw).expect("parse golden SyncPayload");
    assert_eq!(payload.schema_version, SYNC_SCHEMA_VERSION);
    assert_eq!(payload.device_id, "win-vivo-golden");
    assert!(payload.include_usage);
    assert!(payload.include_history);
    assert!(payload.truncated);
    assert_eq!(
        payload.usage_before_cursor,
        Some(SyncPageCursor {
            created_at: "2026-12-17T02:30:00Z".into(),
            event_id: "ev-cursor-usage-001".into(),
        })
    );
    assert_eq!(
        payload.next_usage_cursor,
        Some(SyncPageCursor {
            created_at: "2026-12-17T01:15:00Z".into(),
            event_id: "ev-and-002".into(),
        })
    );
    assert_eq!(payload.monthly_budget_totals.get("2026-12"), Some(&4.25));
    assert_eq!(payload.dictionary.len(), 2);
    assert_eq!(payload.usage_events.len(), 2);
    assert_eq!(payload.history_items.len(), 2);

    for (ev, item) in payload.usage_events.iter().zip(payload.history_items.iter()) {
        validate_usage_event(ev).expect("valid golden usage event");
        validate_history_item(item).expect("valid golden history item");
        let expected_chars = item.polished_text.chars().count() as u32;
        let expected_words = item.polished_text.split_whitespace().count() as u32;
        assert_eq!(ev.char_count, expected_chars);
        assert_eq!(item.char_count, expected_chars);
        assert_eq!(ev.word_count, expected_words);
        assert_eq!(item.word_count, expected_words);
    }

    // Round-trip serialization
    let reserialized = serde_json::to_string(&payload).expect("serialize SyncPayload");
    let reparsed: SyncPayload = serde_json::from_str(&reserialized).expect("reparse SyncPayload");
    assert_eq!(reparsed.usage_events, payload.usage_events);
    assert_eq!(reparsed.history_items, payload.history_items);
    assert_eq!(reparsed.dictionary, payload.dictionary);

    // Deduplicated merge across repeated syncs
    let dir = tempdir().expect("tempdir");
    let dict_store = DictionaryStore::new(dir.path().join("dictionary.json"));
    let usage_store = UsageHistoryStore::new(dir.path().to_path_buf());

    let d1 = dict_store.merge_entries(&payload.dictionary).unwrap();
    let u1 = usage_store.merge_usage_events(&payload.usage_events).unwrap();
    let h1 = usage_store
        .merge_history_items(&payload.history_items)
        .unwrap();
    assert_eq!(d1.inserted, 2);
    assert_eq!(d1.total_active, 1);
    assert_eq!(u1, 2);
    assert_eq!(h1, 2);

    // Second identical merge must insert 0 duplicates and keep budget total identical
    let d2 = dict_store.merge_entries(&payload.dictionary).unwrap();
    let u2 = usage_store.merge_usage_events(&payload.usage_events).unwrap();
    let h2 = usage_store
        .merge_history_items(&payload.history_items)
        .unwrap();
    assert_eq!(d2.inserted, 0);
    assert_eq!(d2.updated, 0);
    assert_eq!(d2.skipped, 2);
    assert_eq!(u2, 0);
    assert_eq!(h2, 0);
    assert!((usage_store.monthly_budget_spent_usd("2026-12").unwrap() - 0.0021).abs() < 1e-9);

    // deny_unknown_fields on SyncPayload and SyncPageCursor
    let mut bad_payload: Value = serde_json::from_str(&raw).unwrap();
    bad_payload["secretApiKey"] = Value::String("AIzaFake".into());
    assert!(serde_json::from_value::<SyncPayload>(bad_payload).is_err());

    let mut bad_cursor: Value = serde_json::from_str(&raw).unwrap();
    bad_cursor["nextUsageCursor"]["extra"] = Value::from(123);
    assert!(serde_json::from_value::<SyncPayload>(bad_cursor).is_err());
}

struct ScenarioStt {
    raw_text: String,
    input_tokens: u64,
    output_tokens: u64,
}

#[async_trait]
impl SttProvider for ScenarioStt {
    async fn transcribe(&self, _request: SttRequest) -> Result<SttResult, ProviderError> {
        Ok(SttResult {
            raw_text: self.raw_text.clone(),
            usage: TokenUsage::normalized(self.input_tokens, self.output_tokens, None),
            latency_ms: 280,
        })
    }
}

struct ScenarioPolisher {
    polished_text: String,
}

#[async_trait]
impl PolisherProvider for ScenarioPolisher {
    async fn polish(&self, _request: PolishRequest) -> Result<PolishResult, ProviderError> {
        Ok(PolishResult {
            polished_text: self.polished_text.clone(),
            usage: TokenUsage::normalized(160, 45, None),
            latency_ms: 190,
        })
    }
}

#[tokio::test]
async fn scenario_mixed_self_correction_non_expansion_and_long_form_pipeline() {
    // Verify shared polish_modes.v1.json includes required rules for all modes
    let prompts_raw = fs::read_to_string(
        PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("../../shared/prompts/polish_modes.v1.json"),
    )
    .expect("read polish_modes.v1.json");
    assert!(prompts_raw.contains("엄격한 비확장 원칙"));
    assert!(prompts_raw.contains("질문에 답변하지 말고"));
    assert!(prompts_raw.contains("목요일 아니 금요일"));
    assert!(prompts_raw.contains("영어 개발 용어"));

    let pricing = PricingTable::load_embedded();

    // 1. Mixed Korean + English dev terms + person name + date/numbers + mid-sentence correction
    //    using REAL GeminiPolisherProvider against a local mock HTTP server to verify wire payload
    let captured_body: Arc<Mutex<Option<String>>> = Arc::new(Mutex::new(None));
    let captured_clone = Arc::clone(&captured_body);
    let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let addr = listener.local_addr().expect("addr");
    tokio::spawn(async move {
        if let Ok((mut sock, _)) = listener.accept().await {
            let mut raw = Vec::new();
            let mut buf = [0u8; 4096];
            let mut header_end = None;
            let mut content_len: usize = 0;
            loop {
                let n = sock.read(&mut buf).await.unwrap_or(0);
                if n == 0 {
                    break;
                }
                raw.extend_from_slice(&buf[..n]);
                if header_end.is_none() {
                    if let Some(pos) = raw.windows(4).position(|w| w == b"\r\n\r\n") {
                        header_end = Some(pos + 4);
                        let headers = String::from_utf8_lossy(&raw[..pos]);
                        for line in headers.lines() {
                            if let Some((k, v)) = line.split_once(':') {
                                if k.eq_ignore_ascii_case("content-length") {
                                    content_len = v.trim().parse().unwrap_or(0);
                                }
                            }
                        }
                    }
                }
                if let Some(end) = header_end {
                    if raw.len() >= end + content_len {
                        let body = String::from_utf8_lossy(&raw[end..end + content_len]).to_string();
                        *captured_clone.lock().unwrap() = Some(body);
                        break;
                    }
                }
            }
            let resp_json = r#"{"candidates":[{"content":{"parts":[{"text":"김태훈 님, voiscribe Tailscale 동기화를 금요일 12월 18일 오후 3시에 테스트해요."}]}}],"usageMetadata":{"promptTokenCount":160,"candidatesTokenCount":45,"totalTokenCount":205}}"#;
            let resp = format!(
                "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: {}\r\nConnection: close\r\n\r\n{resp_json}",
                resp_json.len()
            );
            let _ = sock.write_all(resp.as_bytes()).await;
        }
    });

    let mixed_raw =
        "음 김태훈 님 voiscribe Tailscale 동기화를 목요일 아니 금요일 12월 18일 오후 3시에 테스트해요";
    let real_polisher = GeminiPolisherProvider::with_full_config(
        Zeroizing::new("AIzaSyPhase4WireCaptureKey123456".to_string()),
        format!("http://{addr}"),
        Duration::from_secs(5),
        1024 * 1024,
    )
    .unwrap();
    let mixed_pipeline = DictationPipeline::new(
        ScenarioStt {
            raw_text: mixed_raw.into(),
            input_tokens: 720,
            output_tokens: 52,
        },
        real_polisher,
        pricing.clone(),
    );
    let out_mixed = mixed_pipeline
        .run(
            SttRequest {
                audio_wav: Zeroizing::new(vec![1u8; 32]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec!["voiscribe".into(), "Tailscale".into(), "김태훈".into()],
            },
            PolishMode::Coding,
            PolisherModel::Gemini38Flash,
            Some("orca.exe".into()),
            vec!["voiscribe".into(), "Tailscale".into(), "김태훈".into()],
        )
        .await
        .expect("mixed pipeline");
    assert!(out_mixed.final_text.contains("금요일 12월 18일 오후 3시"));
    assert!(!out_mixed.final_text.contains("목요일"));
    assert!(out_mixed.final_text.contains("voiscribe"));
    assert!(out_mixed.final_text.contains("김태훈"));

    // Verify the actual Polisher HTTP request body sent over the wire
    let wire_body = captured_body
        .lock()
        .unwrap()
        .clone()
        .expect("polisher HTTP body captured");
    let wire_json: Value = serde_json::from_str(&wire_body).expect("valid polisher request json");
    let user_text = wire_json["contents"][0]["parts"][0]["text"]
        .as_str()
        .expect("user text");
    let sys_text = wire_json["systemInstruction"]["parts"][0]["text"]
        .as_str()
        .expect("system text");
    assert!(user_text.contains("<transcript>"));
    assert!(user_text.contains(mixed_raw));
    assert!(sys_text.contains("AI 코딩 도구"));
    assert!(sys_text.contains("<dictionary>"));
    assert!(sys_text.contains("voiscribe"));
    assert!(sys_text.contains("Tailscale"));
    assert!(sys_text.contains("김태훈"));
    assert_eq!(
        wire_json["generationConfig"]["thinkingConfig"]["thinkingLevel"].as_str(),
        Some("LOW")
    );

    // 2. Question-form utterance remains a question (non-expansion)
    let question_pipeline = DictationPipeline::new(
        ScenarioStt {
            raw_text: "오늘 오후 3시에 릴리즈 빌드 올려도 될까요".into(),
            input_tokens: 300,
            output_tokens: 24,
        },
        ScenarioPolisher {
            polished_text: "오늘 오후 3시에 릴리즈 빌드 올려도 될까요?".into(),
        },
        pricing.clone(),
    );
    let out_q = question_pipeline
        .run(
            SttRequest {
                audio_wav: Zeroizing::new(vec![1u8; 32]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec![],
            },
            PolishMode::Light,
            PolisherModel::Gemini35FlashLite,
            None,
            vec![],
        )
        .await
        .expect("question pipeline");
    assert!(out_q.final_text.ends_with('?'));

    // 3. Long-form 60s+ utterance aggregates higher token/word counts cleanly
    let long_sentence = (1..=80)
        .map(|i| format!("문장{i}"))
        .collect::<Vec<_>>()
        .join(" ");
    let long_pipeline = DictationPipeline::new(
        ScenarioStt {
            raw_text: long_sentence.clone(),
            input_tokens: 4_800,
            output_tokens: 320,
        },
        ScenarioPolisher {
            polished_text: long_sentence,
        },
        pricing,
    );
    let out_long = long_pipeline
        .run(
            SttRequest {
                audio_wav: Zeroizing::new(vec![1u8; 64]),
                mime_type: "audio/wav".into(),
                custom_vocabulary: vec![],
            },
            PolishMode::Formal,
            PolisherModel::Gemini38Flash,
            None,
            vec![],
        )
        .await
        .expect("long pipeline");
    assert_eq!(out_long.word_count, 80);
    assert_eq!(out_long.total_tokens, 4_800 + 320 + 160 + 45);
    assert!(out_long.cost.total_usd > 0.0);
}

#[tokio::test]
async fn scenario_http_401_429_offline_and_silence_vad_safety() {
    // 1. Silence (< 0.4s active speech) skips API call
    let silent_samples = vec![0i16; 16_000 * 2]; // 2 seconds of silence
    let vad = trim_silence_vad(&silent_samples, VadConfig::default());
    assert!(matches!(vad, VadResult::NoSpeech));

    // 2. 401 & 429 from mock Gemini endpoint return friendly errors with zero secret leak
    async fn start_status_server(status_line: &'static str) -> String {
        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
        let addr = listener.local_addr().expect("addr");
        tokio::spawn(async move {
            if let Ok((mut sock, _)) = listener.accept().await {
                let mut buf = [0u8; 2048];
                let _ = sock.read(&mut buf).await;
                let resp = format!(
                    "HTTP/1.1 {status_line}\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{{}}"
                );
                let _ = sock.write_all(resp.as_bytes()).await;
            }
        });
        format!("http://{addr}")
    }

    let fake_key = "AIzaSyPhase4TestSecretKey1234567890";
    let (_shutdown_tx, shutdown_rx) = tokio::sync::watch::channel(false);

    let url_401 = start_status_server("401 Unauthorized").await;
    let stt_401 = GeminiSttProvider::with_full_config(
        Zeroizing::new(fake_key.to_string()),
        url_401,
        1024 * 1024,
        1024 * 1024,
        RemoteFileRegistry::default(),
        shutdown_rx.clone(),
    )
    .unwrap();
    let err_401 = stt_401
        .transcribe(SttRequest {
            audio_wav: Zeroizing::new(vec![1u8; 16]),
            mime_type: "audio/wav".into(),
            custom_vocabulary: vec![],
        })
        .await
        .expect_err("401 must fail");
    match &err_401 {
        ProviderError::Http { status, message } => {
            assert_eq!(*status, 401);
            assert!(message.contains("API 키"));
            assert!(!message.contains(fake_key));
        }
        other => panic!("expected Http 401, got {other:?}"),
    }

    let url_429 = start_status_server("429 Too Many Requests").await;
    let polisher_429 = GeminiPolisherProvider::with_full_config(
        Zeroizing::new(fake_key.to_string()),
        url_429,
        Duration::from_secs(5),
        1024 * 1024,
    )
    .unwrap();
    let err_429 = polisher_429
        .polish(PolishRequest {
            raw_text: "테스트".into(),
            mode: PolishMode::Light,
            model: PolisherModel::Gemini38Flash,
            app_context: None,
            custom_vocabulary: vec![],
        })
        .await
        .expect_err("429 must fail");
    match &err_429 {
        ProviderError::Http { status, message } => {
            assert_eq!(*status, 429);
            assert!(message.contains("한도"));
            assert!(!message.contains(fake_key));
        }
        other => panic!("expected Http 429, got {other:?}"),
    }

    // 3. Offline / unreachable port returns Network error without leaking key
    let dead_listener = TcpListener::bind("127.0.0.1:0").await.expect("bind");
    let dead_addr = dead_listener.local_addr().expect("addr");
    drop(dead_listener);
    let stt_offline = GeminiSttProvider::with_full_config(
        Zeroizing::new(fake_key.to_string()),
        format!("http://{dead_addr}"),
        1024 * 1024,
        1024 * 1024,
        RemoteFileRegistry::default(),
        shutdown_rx,
    )
    .unwrap();
    let err_offline = stt_offline
        .transcribe(SttRequest {
            audio_wav: Zeroizing::new(vec![1u8; 16]),
            mime_type: "audio/wav".into(),
            custom_vocabulary: vec![],
        })
        .await
        .expect_err("offline must fail");
    assert!(matches!(err_offline, ProviderError::Network(_)));
    let raw_err = err_offline.to_string();
    assert!(!raw_err.contains(fake_key));
}
