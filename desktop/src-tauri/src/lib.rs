pub mod audio;
pub mod budget;
pub mod hotkey;
pub mod injector;
pub mod overlay;
pub mod providers;
pub mod storage;
pub mod sync;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use chrono::Local;
use serde::Serialize;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, WebviewWindow, WindowEvent};
use uuid::Uuid;

use crate::audio::{
    encode_wav_16khz_mono, trim_silence_vad, AudioRecorder, MicStatus, VadConfig, VadResult,
};
use crate::budget::{
    aggregate_usage_dashboard, check_budget_spent_usd, BudgetLevel, BudgetStatus,
    UsageDashboardStats,
};
use crate::hotkey::{check_korean_hotkey_warning, HotkeyManager};
use crate::injector::{
    capture_foreground_target, clear_pairing_clipboard_if_matches, copy_secret_with_auto_clear,
    inject_text_with_override, ForegroundTarget, InjectionOutcome, PairingClipboardToken,
};
use crate::overlay::{OverlayController, OverlayPhase, OverlayStatePayload};
use crate::providers::{
    delete_remote_file_with_retry, redact_secrets, DictationOutput, DictationPipeline,
    GeminiPolisherProvider, GeminiSttProvider, PricingTable, RemoteFileRegistry, SttRequest,
    DEFAULT_GEMINI_BASE_URL, SHUTDOWN_DRAIN_TIMEOUT_SECS,
};
use crate::storage::{
    current_date_prefix, current_month_key, mask_api_key, AppConfig, ConfigStore, DictionaryEntry,
    DictionaryImportMode, DictionaryMergeReport, DictionaryStore, DictionaryUpsertInput,
    HistoryItem, SecretStore, UsageEvent, UsageHistoryStore, WindowsCredentialStore,
};
use crate::sync::{
    build_pairing_uri, detect_tailscale_status, ensure_sync_token, regenerate_sync_token,
    render_pairing_qr_svg, SyncServerManager, SyncServiceState, TailscaleStatus,
    PAIRING_CLIPBOARD_CLEAR_SECS,
};

pub const RESULT_EVENT_NAME: &str = "voiscribe://dictation-result";
pub const STATE_EVENT_NAME: &str = "voiscribe://recording-state";
pub const DATA_UPDATED_EVENT_NAME: &str = "voiscribe://data-updated";

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LastDictationSummary {
    pub output: DictationOutput,
    pub injection: InjectionOutcome,
    pub timestamp_iso: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct AppSnapshot {
    pub config: AppConfig,
    pub config_error: Option<String>,
    pub dashboard_error: Option<String>,
    pub api_key_configured: bool,
    pub api_key_masked: Option<String>,
    pub mic_status: MicStatus,
    pub is_recording: bool,
    pub hotkey_warning: Option<String>,
    pub last_result: Option<LastDictationSummary>,
    pub dashboard: UsageDashboardStats,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ConfigUpdateResponse {
    pub config: AppConfig,
    pub hotkey_warning: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncStatusInfo {
    pub server_running: bool,
    pub port: u16,
    pub last_error: Option<String>,
    pub token_masked: Option<String>,
    pub tailscale: TailscaleStatus,
    pub device_id: String,
    pub last_synced_at: Option<String>,
}

pub struct AppState {
    pub config_store: ConfigStore,
    pub config: Arc<Mutex<AppConfig>>,
    pub config_load_error: Mutex<Option<String>>,
    pub budget_write_failed: Mutex<Option<String>>,
    pub secret_store: Arc<dyn SecretStore>,
    pub sync_token_store: Arc<dyn SecretStore>,
    pub dictionary_store: DictionaryStore,
    pub usage_history_store: UsageHistoryStore,
    pub sync_server: Arc<SyncServerManager>,
    pub sync_merge_lock: Arc<Mutex<()>>,
    pub last_synced_at: Arc<Mutex<Option<String>>>,
    pub vad_armed: Arc<AtomicBool>,
    pub recording_transition_lock: Mutex<()>,
    pub recorder: Arc<AudioRecorder>,
    pub hotkeys: Arc<HotkeyManager>,
    pub overlay: Arc<OverlayController>,
    pub pricing: PricingTable,
    pub remote_files: RemoteFileRegistry,
    pub active_target: Mutex<ForegroundTarget>,
    pub recording_session_id: AtomicU64,
    pub processing: AtomicBool,
    pub shutting_down: AtomicBool,
    pub shutdown_tx: tokio::sync::watch::Sender<bool>,
    pub last_result: Mutex<Option<LastDictationSummary>>,
    pub active_pairing_clipboard: Mutex<Option<PairingClipboardToken>>,
}

/// Loads config fail-closed: if `config.json` fails to read or parse, forces `sync_history = false`
/// so existing history is never inadvertently transmitted, and returns the load error message for UI display.
fn load_config_fail_closed(config_store: &ConfigStore) -> (AppConfig, Option<String>) {
    match config_store.load() {
        Ok(cfg) => (cfg, None),
        Err(err) => {
            let safe_default = AppConfig {
                sync_history: false,
                ..AppConfig::default()
            };
            (
                safe_default,
                Some(format!(
                    "설정 파일(config.json) 로드 실패로 안전을 위해 기록 동기화를 비활성화했습니다: {err}"
                )),
            )
        }
    }
}

impl AppState {
    pub fn initialize() -> Self {
        let config_store = ConfigStore::default_location().unwrap_or_else(|_| {
            ConfigStore::new(std::env::temp_dir().join("voiscribe").join("config.json"))
        });
        let (config, config_load_error) = load_config_fail_closed(&config_store);
        let dictionary_store = DictionaryStore::default_location().unwrap_or_else(|_| {
            DictionaryStore::new(
                std::env::temp_dir()
                    .join("voiscribe")
                    .join("dictionary.json"),
            )
        });
        let usage_history_store = UsageHistoryStore::default_location()
            .unwrap_or_else(|_| UsageHistoryStore::new(std::env::temp_dir().join("voiscribe")));

        let sync_token_store: Arc<dyn SecretStore> =
            Arc::new(WindowsCredentialStore::for_sync_token());
        let _ = ensure_sync_token(sync_token_store.as_ref());

        let (shutdown_tx, _rx) = tokio::sync::watch::channel(false);

        Self {
            config_store,
            config: Arc::new(Mutex::new(config)),
            config_load_error: Mutex::new(config_load_error),
            budget_write_failed: Mutex::new(None),
            secret_store: Arc::new(WindowsCredentialStore::new()),
            sync_token_store,
            dictionary_store,
            usage_history_store,
            sync_server: Arc::new(SyncServerManager::new()),
            sync_merge_lock: Arc::new(Mutex::new(())),
            last_synced_at: Arc::new(Mutex::new(None)),
            vad_armed: Arc::new(AtomicBool::new(false)),
            recording_transition_lock: Mutex::new(()),
            recorder: Arc::new(AudioRecorder::new()),
            hotkeys: Arc::new(HotkeyManager::new()),
            overlay: Arc::new(OverlayController::new()),
            pricing: PricingTable::load_embedded(),
            remote_files: RemoteFileRegistry::new(),
            active_target: Mutex::new(ForegroundTarget::default()),
            recording_session_id: AtomicU64::new(0),
            processing: AtomicBool::new(false),
            shutting_down: AtomicBool::new(false),
            shutdown_tx,
            last_result: Mutex::new(None),
            active_pairing_clipboard: Mutex::new(None),
        }
    }

    fn current_config(&self) -> AppConfig {
        self.config.lock().map(|g| g.clone()).unwrap_or_default()
    }

    /// Serializes budget check with sync merges under `sync_merge_lock` and fails closed on IO/parse error
    /// or an active `budget_write_failed` latch from a previous failed persistence.
    fn check_budget_fail_closed(&self, cfg: &AppConfig, month_key: &str) -> Result<BudgetStatus, String> {
        let _guard = self
            .sync_merge_lock
            .lock()
            .map_err(|_| "예산 잠금 오류로 안전을 위해 API 호출을 차단했습니다.".to_string())?;
        if let Some(latch_err) = self
            .budget_write_failed
            .lock()
            .map_err(|_| "예산 오류 래치 잠금 오류".to_string())?
            .clone()
        {
            return Err(format!(
                "이전 사용량/예산 저장 실패로 후속 API 호출이 차단되었습니다({latch_err}). 저장소 복구 후 다시 시도하세요."
            ));
        }
        let spent = self
            .usage_history_store
            .monthly_budget_spent_usd(month_key)
            .map_err(|e| format!("사용량/예산 데이터 읽기 실패로 API 호출을 차단했습니다: {e}"))?;
        check_budget_spent_usd(
            spent,
            month_key,
            cfg.monthly_budget_usd,
            cfg.budget_warn_percent,
            self.pricing.default_krw_per_usd,
        )
    }

    fn compute_dashboard(&self) -> Result<UsageDashboardStats, String> {
        let cfg = self.current_config();
        let month_key = current_month_key();
        let _guard = self
            .sync_merge_lock
            .lock()
            .map_err(|_| "사용량 통계 잠금 오류".to_string())?;
        let events = self
            .usage_history_store
            .list_usage_events()
            .map_err(|e| e.to_string())?;
        let ledger_spent = self
            .usage_history_store
            .monthly_budget_spent_usd(&month_key)
            .map_err(|e| e.to_string())?;
        Ok(aggregate_usage_dashboard(
            &events,
            ledger_spent,
            &current_date_prefix(),
            &month_key,
            cfg.monthly_budget_usd,
            cfg.budget_warn_percent,
            self.pricing.default_krw_per_usd,
        ))
    }

    fn sync_service_state(&self, app: &AppHandle) -> SyncServiceState {
        let app_clone = app.clone();
        let last_synced_at = Arc::clone(&self.last_synced_at);
        SyncServiceState {
            dictionary: self.dictionary_store.clone(),
            usage_history: self.usage_history_store.clone(),
            sync_token_store: Arc::clone(&self.sync_token_store),
            config: Arc::clone(&self.config),
            merge_lock: Arc::clone(&self.sync_merge_lock),
            on_sync_applied: Some(Arc::new(move || {
                if let Ok(mut guard) = last_synced_at.lock() {
                    *guard = Some(chrono::Utc::now().to_rfc3339());
                }
                let _ = app_clone.emit(DATA_UPDATED_EVENT_NAME, true);
            })),
        }
    }
}

fn emit_recording_state(app: &AppHandle, is_recording: bool) {
    let _ = app.emit(STATE_EVENT_NAME, is_recording);
}

fn show_error_overlay(state: &AppState, app: &AppHandle, message: String) {
    state.overlay.show_state(
        app,
        OverlayStatePayload {
            phase: OverlayPhase::Error,
            message,
            rms: 0.0,
            elapsed_secs: 0.0,
            remaining_secs: 0,
            countdown_active: false,
        },
    );
}

fn register_configured_hotkey(app: &AppHandle, cfg: &AppConfig) -> Result<String, String> {
    let state = app.state::<AppState>();
    let app_start = app.clone();
    let app_stop = app.clone();
    let app_toggle = app.clone();
    let app_arm_vad = app.clone();
    state.hotkeys.register_hotkey(
        app,
        &cfg.hotkey,
        cfg.trigger_mode,
        move || handle_start_recording(&app_start),
        move || handle_stop_recording(&app_stop),
        move || handle_toggle_recording(&app_toggle),
        move || {
            app_arm_vad
                .state::<AppState>()
                .vad_armed
                .store(true, Ordering::SeqCst);
        },
    )
}

pub fn handle_start_recording(app: &AppHandle) {
    let state = app.state::<AppState>();
    if state.shutting_down.load(Ordering::SeqCst) || state.processing.load(Ordering::SeqCst) {
        return;
    }
    if state.recorder.active_session_id().is_none() {
        start_recording(app);
    }
}

pub fn handle_stop_recording(app: &AppHandle) {
    let state = app.state::<AppState>();
    if state.shutting_down.load(Ordering::SeqCst) || state.processing.load(Ordering::SeqCst) {
        return;
    }
    if let Some(session_id) = state.recorder.active_session_id() {
        finish_recording_for_session(app, session_id);
    }
}

pub fn handle_toggle_recording(app: &AppHandle) {
    let state = app.state::<AppState>();
    let _transition_guard = state.recording_transition_lock.lock();

    if state.shutting_down.load(Ordering::SeqCst) || state.processing.load(Ordering::SeqCst) {
        return;
    }

    if let Some(session_id) = state.recorder.active_session_id() {
        finish_recording_for_session(app, session_id);
    } else {
        start_recording(app);
    }
}

fn start_recording(app: &AppHandle) {
    let state = app.state::<AppState>();

    if state.shutting_down.load(Ordering::SeqCst) {
        state.hotkeys.notify_recording_stopped();
        return;
    }

    let cfg = state.current_config();

    // Fail-closed budget hard cap guard before recording starts (serialized with sync_merge_lock)
    if let Err(budget_msg) = state.check_budget_fail_closed(&cfg, &current_month_key()) {
        state.hotkeys.notify_recording_stopped();
        show_error_overlay(&state, app, budget_msg);
        return;
    }

    match state.secret_store.get_api_key() {
        Ok(Some(_)) => {}
        Ok(None) => {
            state.hotkeys.notify_recording_stopped();
            show_error_overlay(
                &state,
                app,
                "Gemini API 키가 설정되지 않았습니다. 설정에서 입력해 주세요.".to_string(),
            );
            return;
        }
        Err(e) => {
            state.hotkeys.notify_recording_stopped();
            show_error_overlay(&state, app, e.to_string());
            return;
        }
    }

    let target = capture_foreground_target();
    if let Ok(mut guard) = state.active_target.lock() {
        *guard = target;
    }

    let session_id = state.recording_session_id.fetch_add(1, Ordering::SeqCst) + 1;

    let app_for_cancel = app.clone();
    let esc_warning = state
        .hotkeys
        .register_cancel_esc(app, move || {
            handle_cancel_recording(&app_for_cancel);
        })
        .err();

    let base_recording_msg = if esc_warning.is_some() {
        "녹음 중 · Esc 등록 실패(단축키로 종료)".to_string()
    } else {
        "녹음 중 · Esc 취소".to_string()
    };

    let app_for_level = app.clone();
    let app_for_auto_stop = app.clone();
    let max_secs = cfg.max_recording_secs;
    let level_msg_default = base_recording_msg.clone();

    let preferred_device = cfg.selected_mic_device.clone();
    let armed_initial = cfg.trigger_mode == crate::storage::TriggerMode::Toggle;
    state.vad_armed.store(armed_initial, Ordering::SeqCst);
    let vad_config = if cfg.vad_auto_stop_enabled && cfg.trigger_mode != crate::storage::TriggerMode::PushToTalk {
        Some(crate::audio::VadAutoStopConfig {
            silence_secs: cfg.vad_silence_secs,
            armed: Arc::clone(&state.vad_armed),
        })
    } else {
        None
    };

    let start_res = state.recorder.start(
        session_id,
        max_secs,
        preferred_device,
        vad_config,
        move |level| {
            let st = app_for_level.state::<AppState>();
            if st.recording_session_id.load(Ordering::SeqCst) != session_id {
                return;
            }
            let msg = if level.countdown_active {
                format!("녹음 중 · {}초 후 자동 종료", level.remaining_secs)
            } else {
                level_msg_default.clone()
            };
            st.overlay.update_level(
                &app_for_level,
                OverlayStatePayload {
                    phase: OverlayPhase::Recording,
                    message: msg,
                    rms: level.rms,
                    elapsed_secs: level.elapsed_secs,
                    remaining_secs: level.remaining_secs,
                    countdown_active: level.countdown_active,
                },
            );
        },
        move || {
            let handle = app_for_auto_stop.clone();
            tauri::async_runtime::spawn(async move {
                let st = handle.state::<AppState>();
                let _transition_guard = st.recording_transition_lock.lock();
                finish_recording_for_session(&handle, session_id);
            });
        },
    );

    if let Err(err) = start_res {
        state.hotkeys.unregister_cancel_esc(app);
        state.hotkeys.notify_recording_stopped();
        show_error_overlay(&state, app, err.to_string());
        return;
    }

    emit_recording_state(app, true);
    state.overlay.show_state(
        app,
        OverlayStatePayload {
            phase: OverlayPhase::Recording,
            message: base_recording_msg,
            rms: 0.0,
            elapsed_secs: 0.0,
            remaining_secs: max_secs,
            countdown_active: false,
        },
    );
}

pub fn handle_cancel_recording(app: &AppHandle) {
    let state = app.state::<AppState>();
    state.recording_session_id.fetch_add(1, Ordering::SeqCst);
    state.hotkeys.unregister_cancel_esc(app);
    state.hotkeys.notify_recording_stopped();
    if state.recorder.cancel() {
        emit_recording_state(app, false);
        state.overlay.hide(app);
    }
}

fn finish_recording_for_session(app: &AppHandle, expected_session_id: u64) {
    let state = app.state::<AppState>();

    if state
        .processing
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }

    // Atomically verify session ID and take active capture inside AudioRecorder's single lock
    let recorded = match state.recorder.stop_for_session(expected_session_id) {
        Ok(Some(audio)) => audio,
        Ok(None) => {
            state.processing.store(false, Ordering::SeqCst);
            return;
        }
        Err(err) => {
            state.hotkeys.unregister_cancel_esc(app);
            state.hotkeys.notify_recording_stopped();
            state.processing.store(false, Ordering::SeqCst);
            emit_recording_state(app, false);
            show_error_overlay(&state, app, err.to_string());
            return;
        }
    };

    state.hotkeys.unregister_cancel_esc(app);
    state.hotkeys.notify_recording_stopped();
    emit_recording_state(app, false);

    let cfg = state.current_config();
    let target = state
        .active_target
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();

    let audio_duration_sec = (recorded.pcm_16khz_mono.len() as f64) / 16_000.0;

    let app_handle = app.clone();
    tauri::async_runtime::spawn(async move {
        let st = app_handle.state::<AppState>();

        let trimmed =
            match trim_silence_vad(recorded.pcm_16khz_mono.as_slice(), VadConfig::default()) {
                VadResult::Speech { samples, .. } => samples,
                VadResult::NoSpeech => {
                    st.processing.store(false, Ordering::SeqCst);
                    show_error_overlay(&st, &app_handle, "음성이 감지되지 않았습니다.".to_string());
                    return;
                }
            };

        let wav_bytes = encode_wav_16khz_mono(trimmed.as_slice());
        drop(trimmed);
        drop(recorded);

        // Fail-closed budget hard-cap guard immediately before STT API call (0 network requests if exceeded/corrupt)
        let month_key_for_call = current_month_key();
        let pre_budget = match st.check_budget_fail_closed(&cfg, &month_key_for_call) {
            Ok(b) => b,
            Err(budget_msg) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(&st, &app_handle, budget_msg);
                return;
            }
        };

        let api_key = match st.secret_store.get_api_key() {
            Ok(Some(k)) => k,
            Ok(None) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(
                    &st,
                    &app_handle,
                    "Gemini API 키가 설정되지 않았습니다.".to_string(),
                );
                return;
            }
            Err(e) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(&st, &app_handle, e.to_string());
                return;
            }
        };

        st.overlay.show_state(
            &app_handle,
            OverlayStatePayload {
                phase: OverlayPhase::Transcribing,
                message: "음성 인식 중...".to_string(),
                rms: 0.0,
                elapsed_secs: 0.0,
                remaining_secs: 0,
                countdown_active: false,
            },
        );

        let stt = match GeminiSttProvider::with_registry_and_shutdown(
            api_key.clone(),
            st.remote_files.clone(),
            st.shutdown_tx.subscribe(),
        ) {
            Ok(p) => p,
            Err(e) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(
                    &st,
                    &app_handle,
                    redact_secrets(&e.to_string(), Some(&api_key)),
                );
                return;
            }
        };
        let polisher = match GeminiPolisherProvider::new(api_key.clone()) {
            Ok(p) => p,
            Err(e) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(
                    &st,
                    &app_handle,
                    redact_secrets(&e.to_string(), Some(&api_key)),
                );
                return;
            }
        };

        let effective_mode = cfg.resolve_polish_mode(
            target.process_name.as_deref(),
            target.window_title.as_deref(),
        );
        let stt_vocab = st.dictionary_store.stt_custom_vocabulary();
        let polisher_vocab = st.dictionary_store.polisher_vocabulary();

        let event_id = Uuid::new_v4().to_string();
        let provisional_stt_key = format!("{event_id}:stt");

        let pipeline = DictationPipeline::new(stt, polisher, st.pricing.clone());
        let app_for_guard = app_handle.clone();
        let app_for_stage = app_handle.clone();
        let month_key_guard = month_key_for_call.clone();
        let prov_key_guard = provisional_stt_key.clone();
        let cfg_guard = cfg.clone();

        let pipeline_res = pipeline
            .run_with_guards(
                SttRequest {
                    audio_wav: wav_bytes,
                    mime_type: "audio/wav".to_string(),
                    custom_vocabulary: stt_vocab,
                },
                effective_mode,
                cfg.polisher_model,
                target.process_name.clone(),
                polisher_vocab,
                move |stt_cost_usd| {
                    // Record STT cost into persistent budget ledger and re-check monthly cap BEFORE Polisher call
                    let guard_state = app_for_guard.state::<AppState>();
                    let _lock = guard_state.sync_merge_lock.lock().map_err(|_| {
                        "예산 잠금 오류 — 2단계 교정을 생략하고 원문을 입력했습니다.".to_string()
                    })?;
                    let updated_spent = guard_state
                        .usage_history_store
                        .upsert_ledger_cost(&prov_key_guard, &month_key_guard, stt_cost_usd)
                        .map_err(|e| format!("예산 원장 저장 실패({e}) — 2단계 교정을 생략했습니다."))?;
                    check_budget_spent_usd(
                        updated_spent,
                        &month_key_guard,
                        cfg_guard.monthly_budget_usd,
                        cfg_guard.budget_warn_percent,
                        guard_state.pricing.default_krw_per_usd,
                    )
                    .map(|_| ())
                    .map_err(|_| {
                        format!(
                            "이번 달 예산 한도(${:.2})에 도달하여 2단계 교정을 생략하고 원문을 입력했습니다.",
                            cfg_guard.monthly_budget_usd
                        )
                    })
                },
                move || {
                    let stage_state = app_for_stage.state::<AppState>();
                    stage_state.overlay.show_state(
                        &app_for_stage,
                        OverlayStatePayload {
                            phase: OverlayPhase::Polishing,
                            message: "문장 교정 중...".to_string(),
                            rms: 0.0,
                            elapsed_secs: 0.0,
                            remaining_secs: 0,
                            countdown_active: false,
                        },
                    );
                },
            )
            .await;

        let output = match pipeline_res {
            Ok(out) => out,
            Err(err) => {
                st.processing.store(false, Ordering::SeqCst);
                let safe_msg = redact_secrets(&err.to_string(), Some(&api_key));
                show_error_overlay(&st, &app_handle, safe_msg);
                return;
            }
        };

        // Persist finalized budget ledger + anonymous UsageEvent (always) + text-only HistoryItem (if save_history == true)
        let now = Local::now();
        let created_at = now.to_rfc3339();
        let month_key = month_key_for_call;
        let status_str = if output.polisher_fallback {
            "polisher_fallback".to_string()
        } else {
            "ok".to_string()
        };

        let usage_event = UsageEvent {
            event_id: event_id.clone(),
            device_id: cfg.device_id.clone(),
            created_at: created_at.clone(),
            month_key: month_key.clone(),
            platform: "windows".to_string(),
            target_app: target.process_name.clone(),
            mode: output.mode.as_str().to_string(),
            model: output.polisher_model.as_str().to_string(),
            word_count: output.word_count,
            char_count: output.char_count,
            audio_duration_sec,
            stt_latency_ms: output.stt_latency_ms,
            polish_latency_ms: output.polish_latency_ms,
            stt_input_tokens: output.stt_usage.input_tokens,
            stt_output_tokens: output.stt_usage.output_tokens,
            polish_input_tokens: output.polish_usage.input_tokens,
            polish_output_tokens: output.polish_usage.output_tokens,
            estimated_cost_usd: output.cost.total_usd,
            status: status_str.clone(),
        };

        let history_item = HistoryItem {
            event_id: event_id.clone(),
            device_id: cfg.device_id.clone(),
            created_at: created_at.clone(),
            platform: "windows".to_string(),
            target_app: target.process_name.clone(),
            mode: output.mode.as_str().to_string(),
            model: output.polisher_model.as_str().to_string(),
            raw_text: output.raw_text.clone(),
            polished_text: output.final_text.clone(),
            word_count: output.word_count,
            char_count: output.char_count,
            stt_input_tokens: output.stt_usage.input_tokens,
            stt_output_tokens: output.stt_usage.output_tokens,
            polish_input_tokens: output.polish_usage.input_tokens,
            polish_output_tokens: output.polish_usage.output_tokens,
            estimated_cost_usd: output.cost.total_usd,
            estimated_cost_krw: output.cost.total_krw,
            total_latency_ms: output.total_latency_ms,
            status: status_str,
        };

        let storage_persist_err: Option<String> = match st.sync_merge_lock.lock() {
            Ok(_guard) => {
                let mut err_acc: Option<String> = None;
                if let Err(err) = st.usage_history_store.finalize_ledger_cost(
                    &provisional_stt_key,
                    &event_id,
                    &month_key,
                    output.cost.total_usd,
                ) {
                    err_acc = Some(format!("예산 원장 저장 실패: {err}"));
                }
                if let Err(err) = st.usage_history_store.record_dictation(
                    usage_event,
                    Some(history_item),
                    cfg.save_history,
                ) {
                    err_acc = Some(format!("사용량/기록 저장 실패: {err}"));
                }
                if let Ok(mut latch) = st.budget_write_failed.lock() {
                    *latch = err_acc.clone();
                }
                err_acc
            }
            Err(_) => {
                let msg = "사용량/예산 저장 잠금 오류가 발생했습니다.".to_string();
                if let Ok(mut latch) = st.budget_write_failed.lock() {
                    *latch = Some(msg.clone());
                }
                Some(msg)
            }
        };

        let text_to_inject = output.final_text.clone();
        let target_clone = target.clone();
        let input_method = cfg.input_method;
        let term_mode = cfg.terminal_paste_mode;
        let paste_override = cfg.resolve_paste_mode_override(
            target.process_name.as_deref(),
            target.window_title.as_deref(),
        );
        let injection = tokio::task::spawn_blocking(move || {
            inject_text_with_override(
                &text_to_inject,
                &target_clone,
                input_method,
                term_mode,
                paste_override,
            )
        })
        .await
        .unwrap_or(InjectionOutcome {
            method: "injection_failed".to_string(),
            clipboard_only: false,
            failed: true,
            notice: Some("텍스트 입력 처리 중 오류가 발생했습니다.".to_string()),
            clipboard_restored: false,
        });

        let overlay_phase = if injection.failed || storage_persist_err.is_some() {
            OverlayPhase::Error
        } else {
            OverlayPhase::Done
        };

        let budget_warn_msg = if pre_budget.level == BudgetLevel::Warning {
            pre_budget.message.clone()
        } else {
            None
        };

        let overlay_msg = if let Some(perr) = &storage_persist_err {
            perr.clone()
        } else if let Some(notice) = &injection.notice {
            notice.clone()
        } else if let Some(warn) = &output.warning {
            warn.clone()
        } else if let Some(bwarn) = &budget_warn_msg {
            bwarn.clone()
        } else {
            "입력 완료".to_string()
        };

        st.overlay.show_state(
            &app_handle,
            OverlayStatePayload {
                phase: overlay_phase,
                message: overlay_msg,
                rms: 0.0,
                elapsed_secs: 0.0,
                remaining_secs: 0,
                countdown_active: false,
            },
        );

        let summary = LastDictationSummary {
            output,
            injection,
            timestamp_iso: created_at,
        };
        if let Ok(mut guard) = st.last_result.lock() {
            *guard = Some(summary.clone());
        }
        let _ = app_handle.emit(RESULT_EVENT_NAME, &summary);
        let _ = app_handle.emit(DATA_UPDATED_EVENT_NAME, true);

        st.processing.store(false, Ordering::SeqCst);
    });
}

async fn graceful_shutdown_and_flush(app: &AppHandle) {
    let state = app.state::<AppState>();
    // 1. Signal shutdown with send_replace(true) so the state persists even with 0 active receivers
    state.shutting_down.store(true, Ordering::SeqCst);
    state.shutdown_tx.send_replace(true);
    state.hotkeys.shutdown(app);
    state.sync_server.stop();
    let _ = state.recorder.cancel();

    // Immediately scrub any active pairing code from the Windows clipboard if sequence + marker match
    if let Some(pairing_token) = state
        .active_pairing_clipboard
        .lock()
        .ok()
        .and_then(|mut g| g.take())
    {
        let _ = clear_pairing_clipboard_if_matches(&pairing_token);
    }

    // 2. Wait up to SHUTDOWN_DRAIN_TIMEOUT_SECS (exceeding finalize grace + DELETE retries)
    //    so any in-flight finalize response registers and deletes its remote file before exit
    let deadline =
        tokio::time::Instant::now() + std::time::Duration::from_secs(SHUTDOWN_DRAIN_TIMEOUT_SECS);
    while state.processing.load(Ordering::SeqCst) && tokio::time::Instant::now() < deadline {
        tokio::time::sleep(std::time::Duration::from_millis(50)).await;
    }

    // 3. Flush any remaining tracked remote Gemini Files API objects
    let pending = state.remote_files.snapshot();
    if pending.is_empty() {
        return;
    }
    let Ok(Some(api_key)) = state.secret_store.get_api_key() else {
        return;
    };
    let Ok(client) = reqwest::Client::builder()
        .timeout(std::time::Duration::from_secs(5))
        .build()
    else {
        return;
    };
    for file_name in pending {
        delete_remote_file_with_retry(
            &client,
            DEFAULT_GEMINI_BASE_URL,
            api_key.as_str(),
            &file_name,
            Some(&state.remote_files),
        )
        .await;
    }
}

#[tauri::command]
fn get_app_snapshot(state: State<'_, AppState>) -> Result<AppSnapshot, String> {
    let config = state.current_config();
    let config_error = state
        .config_load_error
        .lock()
        .ok()
        .and_then(|g| g.clone());
    let api_key = state
        .secret_store
        .get_api_key()
        .map_err(|e| e.to_string())?;
    let api_key_configured = api_key.is_some();
    let api_key_masked = api_key.as_ref().map(|k| mask_api_key(k.as_str()));
    let hotkey_warning = check_korean_hotkey_warning(&config.hotkey);
    let last_result = state.last_result.lock().ok().and_then(|g| g.clone());

    let latch_error = state
        .budget_write_failed
        .lock()
        .ok()
        .and_then(|g| g.clone());
    let (dashboard, dashboard_error) = match state.compute_dashboard() {
        Ok(stats) => (
            stats,
            latch_error.map(|e| {
                format!(
                    "이전 사용량/예산 저장 실패로 후속 API 호출이 차단되었습니다({e}). 아래 버튼으로 복구할 수 있습니다."
                )
            }),
        ),
        Err(err) => (
            aggregate_usage_dashboard(
                &[],
                0.0,
                &current_date_prefix(),
                &current_month_key(),
                config.monthly_budget_usd,
                config.budget_warn_percent,
                state.pricing.default_krw_per_usd,
            ),
            Some(format!(
                "사용량/예산 데이터 파일이 손상되어 API 호출이 차단되었습니다({err}). 아래 버튼으로 백업 후 복구할 수 있습니다."
            )),
        ),
    };

    Ok(AppSnapshot {
        config,
        config_error,
        dashboard_error,
        api_key_configured,
        api_key_masked,
        mic_status: AudioRecorder::check_microphone_status(
            state.current_config().selected_mic_device.as_deref(),
        ),
        is_recording: state.recorder.is_recording(),
        hotkey_warning,
        last_result,
        dashboard,
    })
}

#[tauri::command]
fn save_api_key(state: State<'_, AppState>, api_key: String) -> Result<String, String> {
    state
        .secret_store
        .save_api_key(&api_key)
        .map_err(|e| e.to_string())?;
    Ok(mask_api_key(&api_key))
}

#[tauri::command]
fn delete_api_key(state: State<'_, AppState>) -> Result<(), String> {
    state
        .secret_store
        .delete_api_key()
        .map_err(|e| e.to_string())
}

#[tauri::command]
async fn update_config(
    app: AppHandle,
    state: State<'_, AppState>,
    config: AppConfig,
) -> Result<ConfigUpdateResponse, String> {
    let prev = state.current_config();
    let sanitized = config.sanitized();
    let hotkey_changed =
        sanitized.hotkey != prev.hotkey || sanitized.trigger_mode != prev.trigger_mode;
    let sync_port_changed = sanitized.sync_port != prev.sync_port;

    if hotkey_changed {
        register_configured_hotkey(&app, &sanitized)?;
    }

    let saved = match state.config_store.save(&sanitized) {
        Ok(s) => s,
        Err(err) => {
            if hotkey_changed {
                if let Err(rb_err) = register_configured_hotkey(&app, &prev) {
                    return Err(format!(
                        "{err} (이전 단축키 '{}' 복구도 실패했습니다: {rb_err})",
                        prev.hotkey
                    ));
                }
            }
            return Err(err.to_string());
        }
    };

    if let Ok(mut guard) = state.config.lock() {
        *guard = saved.clone();
    }
    if let Ok(mut err_guard) = state.config_load_error.lock() {
        *err_guard = None;
    }

    if sync_port_changed {
        let sync_state = state.sync_service_state(&app);
        let _ = state
            .sync_server
            .start_or_restart(saved.sync_port, sync_state)
            .await;
    }

    let hotkey_warning = check_korean_hotkey_warning(&saved.hotkey);
    Ok(ConfigUpdateResponse {
        config: saved,
        hotkey_warning,
    })
}

#[tauri::command]
fn check_mic_status(state: State<'_, AppState>) -> MicStatus {
    AudioRecorder::check_microphone_status(state.current_config().selected_mic_device.as_deref())
}

#[tauri::command]
fn list_mic_devices() -> Vec<String> {
    crate::audio::list_input_devices()
}

#[tauri::command]
fn toggle_recording(app: AppHandle) {
    handle_toggle_recording(&app);
}

#[tauri::command]
fn cancel_recording(app: AppHandle) {
    handle_cancel_recording(&app);
}

// --- Personal Dictionary Commands ---

#[tauri::command]
fn list_dictionary(state: State<'_, AppState>) -> Result<Vec<DictionaryEntry>, String> {
    state
        .dictionary_store
        .list_active()
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn upsert_dictionary_entry(
    state: State<'_, AppState>,
    input: DictionaryUpsertInput,
) -> Result<DictionaryEntry, String> {
    let _guard = state
        .sync_merge_lock
        .lock()
        .map_err(|_| "사전 잠금 오류".to_string())?;
    state
        .dictionary_store
        .upsert_entry(input)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn delete_dictionary_entry(state: State<'_, AppState>, id: String) -> Result<bool, String> {
    let _guard = state
        .sync_merge_lock
        .lock()
        .map_err(|_| "사전 잠금 오류".to_string())?;
    state
        .dictionary_store
        .delete_entry(&id)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn export_dictionary_json(state: State<'_, AppState>) -> Result<String, String> {
    state
        .dictionary_store
        .export_v1_json()
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn import_dictionary_json(
    state: State<'_, AppState>,
    json_text: String,
    mode: DictionaryImportMode,
) -> Result<DictionaryMergeReport, String> {
    let _guard = state
        .sync_merge_lock
        .lock()
        .map_err(|_| "사전 잠금 오류".to_string())?;
    state
        .dictionary_store
        .import_v1_json(&json_text, mode)
        .map_err(|e| e.to_string())
}

// --- Usage Dashboard & History Commands ---

#[tauri::command]
fn get_usage_dashboard(state: State<'_, AppState>) -> Result<UsageDashboardStats, String> {
    state.compute_dashboard()
}

#[tauri::command]
fn list_history(state: State<'_, AppState>) -> Result<Vec<HistoryItem>, String> {
    state
        .usage_history_store
        .list_history_items()
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn delete_history_item(state: State<'_, AppState>, event_id: String) -> Result<bool, String> {
    let _guard = state
        .sync_merge_lock
        .lock()
        .map_err(|_| "기록 잠금 오류".to_string())?;
    state
        .usage_history_store
        .delete_history_item(&event_id)
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn clear_history(state: State<'_, AppState>) -> Result<(), String> {
    let _guard = state
        .sync_merge_lock
        .lock()
        .map_err(|_| "기록 잠금 오류".to_string())?;
    state
        .usage_history_store
        .clear_history()
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn reset_usage_stats(state: State<'_, AppState>) -> Result<UsageDashboardStats, String> {
    {
        let _guard = state
            .sync_merge_lock
            .lock()
            .map_err(|_| "통계 잠금 오류".to_string())?;
        state
            .usage_history_store
            .reset_usage_stats()
            .map_err(|e| e.to_string())?;
    }
    state.compute_dashboard()
}

#[tauri::command]
fn recover_usage_storage(state: State<'_, AppState>) -> Result<String, String> {
    let backups = {
        let _guard = state
            .sync_merge_lock
            .lock()
            .map_err(|_| "복구 잠금 오류".to_string())?;
        let backed = state
            .usage_history_store
            .recover_corrupt_usage_files()
            .map_err(|e| e.to_string())?;
        if let Ok(mut latch) = state.budget_write_failed.lock() {
            *latch = None;
        }
        backed
    };
    if backups.is_empty() {
        Ok("사용량·예산 저장소 상태가 정상이며 오류 잠금을 해제했습니다.".to_string())
    } else {
        Ok(format!(
            "손상된 파일을 백업({})한 뒤 사용량·예산 저장소를 복구했습니다.",
            backups.join(", ")
        ))
    }
}

#[tauri::command]
fn copy_text_to_clipboard(text: String) -> Result<(), String> {
    // Copy history text safely with Win+V exclusion (no auto-clear since user intentionally copied text)
    copy_secret_with_auto_clear(&text, 0).map(|_| ())
}

// --- Tailscale Sync & Safe Pairing Commands ---

#[tauri::command]
fn get_sync_status(state: State<'_, AppState>) -> Result<SyncStatusInfo, String> {
    let cfg = state.current_config();
    let token_masked = state
        .sync_token_store
        .get_api_key()
        .map_err(|e| e.to_string())?
        .map(|t| mask_api_key(t.as_str()));
    let tailscale = detect_tailscale_status();
    let running_port = state.sync_server.running_port();
    let last_synced_at = state.last_synced_at.lock().ok().and_then(|g| g.clone());
    Ok(SyncStatusInfo {
        server_running: running_port.is_some(),
        port: running_port.unwrap_or(cfg.sync_port),
        last_error: state.sync_server.last_error(),
        token_masked,
        tailscale,
        device_id: cfg.device_id,
        last_synced_at,
    })
}

#[tauri::command]
fn regenerate_sync_token_cmd(state: State<'_, AppState>) -> Result<String, String> {
    let fresh = regenerate_sync_token(state.sync_token_store.as_ref())?;
    Ok(mask_api_key(fresh.as_str()))
}

#[tauri::command]
fn copy_pairing_code(state: State<'_, AppState>) -> Result<String, String> {
    let cfg = state.current_config();
    let token = ensure_sync_token(state.sync_token_store.as_ref())?;
    let ts = detect_tailscale_status();
    let host = ts
        .tailscale_ip
        .or(ts.dns_name)
        .unwrap_or_else(|| "127.0.0.1".to_string());
    let port = state.sync_server.running_port().unwrap_or(cfg.sync_port);
    let uri = build_pairing_uri(&host, port, token.as_str(), &cfg.device_id);
    let clipboard_token = copy_secret_with_auto_clear(&uri, PAIRING_CLIPBOARD_CLEAR_SECS)?;
    if let Ok(mut guard) = state.active_pairing_clipboard.lock() {
        *guard = Some(clipboard_token);
    }
    Ok(format!(
        "페어링 연결 코드가 복사되었습니다(Win+V 제외 · {PAIRING_CLIPBOARD_CLEAR_SECS}초 후 및 앱 종료 시 자동 삭제)."
    ))
}

#[tauri::command]
fn get_pairing_qr_svg(state: State<'_, AppState>) -> Result<String, String> {
    let cfg = state.current_config();
    if !cfg.allow_remote_qr {
        return Err("QR 코드 표시가 비활성화되어 있습니다. 먼저 QR 표시 토글을 켜주세요.".to_string());
    }
    let token = ensure_sync_token(state.sync_token_store.as_ref())?;
    let ts = detect_tailscale_status();
    let host = ts
        .tailscale_ip
        .or(ts.dns_name)
        .unwrap_or_else(|| "127.0.0.1".to_string());
    let port = state.sync_server.running_port().unwrap_or(cfg.sync_port);
    let uri = build_pairing_uri(&host, port, token.as_str(), &cfg.device_id);
    render_pairing_qr_svg(&uri)
}

#[tauri::command]
fn set_window_content_protected(window: WebviewWindow, protected: bool) -> Result<(), String> {
    window
        .set_content_protected(protected)
        .map_err(|e| format!("화면 캡처 보호 설정 실패: {e}"))
}

fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    let open_item = MenuItem::with_id(app, "open_settings", "설정 열기", true, None::<&str>)?;
    let toggle_item =
        MenuItem::with_id(app, "toggle_recording", "녹음 시작 / 중지", true, None::<&str>)?;
    let quit_item = MenuItem::with_id(app, "quit", "종료", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&open_item, &toggle_item, &quit_item])?;

    let mut builder = TrayIconBuilder::new()
        .menu(&menu)
        .tooltip("Voiscribe — 음성 입력")
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open_settings" => {
                let _ = open_settings_window(app.clone());
            }
            "toggle_recording" => {
                handle_toggle_recording(app);
            }
            "quit" => {
                let app_exit = app.clone();
                tauri::async_runtime::spawn(async move {
                    graceful_shutdown_and_flush(&app_exit).await;
                    app_exit.exit(0);
                });
            }
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                let app = tray.app_handle();
                if let Some(win) = app.get_webview_window("main") {
                    let _ = win.show();
                    let _ = win.unminimize();
                    let _ = win.set_focus();
                }
            }
        });

    if let Some(icon) = app.default_window_icon().cloned() {
        builder = builder.icon(icon);
    }

    builder.build(app)?;
    Ok(())
}

#[tauri::command]
async fn open_settings_window(app: AppHandle) -> Result<(), String> {
    if let Some(win) = app.get_webview_window("settings") {
        let _ = win.unminimize();
        let _ = win.show();
        let _ = win.set_focus();
        return Ok(());
    }
    tauri::WebviewWindowBuilder::new(
        &app,
        "settings",
        tauri::WebviewUrl::App("settings.html".into()),
    )
    .title("Voiscribe 설정")
    .inner_size(840.0, 620.0)
    .min_inner_size(680.0, 500.0)
    .resizable(true)
    .build()
    .map_err(|e| format!("설정 창을 열지 못했습니다: {e}"))?;
    Ok(())
}

#[tauri::command]
fn get_overlay_state(app: AppHandle, state: State<'_, AppState>) -> OverlayStatePayload {
    state.overlay.on_frontend_ready(&app)
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let _ = tracing_subscriber::fmt()
        .with_env_filter(tracing_subscriber::EnvFilter::from_default_env())
        .try_init();

    let app_state = AppState::initialize();

    tauri::Builder::default()
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .manage(app_state)
        .setup(|app| {
            let handle = app.handle();
            let state = handle.state::<AppState>();

            state.overlay.configure_window(handle);

            let cfg = state.current_config();
            if let Err(err) = register_configured_hotkey(handle, &cfg) {
                tracing::warn!("initial global hotkey registration failed: {err}");
            }

            // Start Tailscale local sync host
            let sync_port = cfg.sync_port;
            let sync_state = state.sync_service_state(handle);
            let sync_manager = Arc::clone(&state.sync_server);
            tauri::async_runtime::spawn(async move {
                if let Err(err) = sync_manager.start_or_restart(sync_port, sync_state).await {
                    tracing::warn!("initial sync server startup failed: {err}");
                }
            });

            if let Err(err) = setup_tray(handle) {
                tracing::warn!("system tray setup failed: {err}");
            }

            Ok(())
        })
        .on_window_event(|window, event| {
            if window.label() == "main" {
                if let WindowEvent::CloseRequested { api, .. } = event {
                    let _ = window.hide();
                    api.prevent_close();
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            get_app_snapshot,
            save_api_key,
            delete_api_key,
            update_config,
            check_mic_status,
            list_mic_devices,
            toggle_recording,
            cancel_recording,
            list_dictionary,
            upsert_dictionary_entry,
            delete_dictionary_entry,
            export_dictionary_json,
            import_dictionary_json,
            get_usage_dashboard,
            list_history,
            delete_history_item,
            clear_history,
            reset_usage_stats,
            recover_usage_storage,
            copy_text_to_clipboard,
            get_sync_status,
            regenerate_sync_token_cmd,
            copy_pairing_code,
            get_overlay_state,
            get_pairing_qr_svg,
            set_window_content_protected,
            open_settings_window
        ])
        .run(tauri::generate_context!())
        .expect("error while running voiscribe desktop application");
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn corrupt_config_forces_sync_history_off_fail_closed() {
        let dir = tempdir().expect("tempdir");
        let cfg_path = dir.path().join("config.json");
        std::fs::write(&cfg_path, "{invalid json").unwrap();

        let store = ConfigStore::new(cfg_path);
        let (cfg, err) = load_config_fail_closed(&store);
        assert!(!cfg.sync_history);
        assert!(err.is_some());
    }

    #[test]
    fn budget_write_failed_latch_blocks_subsequent_calls_until_cleared() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig::default();
        let (shutdown_tx, _rx) = tokio::sync::watch::channel(false);
        let state = AppState {
            config_store: ConfigStore::new(dir.path().join("config.json")),
            config: Arc::new(Mutex::new(cfg.clone())),
            config_load_error: Mutex::new(None),
            budget_write_failed: Mutex::new(Some("disk full".into())),
            secret_store: Arc::new(crate::storage::MemorySecretStore::new()),
            sync_token_store: Arc::new(crate::storage::MemorySecretStore::new()),
            dictionary_store: DictionaryStore::new(dir.path().join("dictionary.json")),
            usage_history_store: UsageHistoryStore::new(dir.path().to_path_buf()),
            sync_server: Arc::new(SyncServerManager::new()),
            sync_merge_lock: Arc::new(Mutex::new(())),
            last_synced_at: Arc::new(Mutex::new(None)),
            vad_armed: Arc::new(AtomicBool::new(false)),
            recording_transition_lock: Mutex::new(()),
            recorder: Arc::new(AudioRecorder::new()),
            hotkeys: Arc::new(HotkeyManager::new()),
            overlay: Arc::new(OverlayController::new()),
            pricing: PricingTable::load_embedded(),
            remote_files: RemoteFileRegistry::new(),
            active_target: Mutex::new(ForegroundTarget::default()),
            recording_session_id: AtomicU64::new(0),
            processing: AtomicBool::new(false),
            shutting_down: AtomicBool::new(false),
            shutdown_tx,
            last_result: Mutex::new(None),
            active_pairing_clipboard: Mutex::new(None),
        };

        let blocked = state.check_budget_fail_closed(&cfg, "2026-12");
        assert!(blocked.is_err());
        assert!(blocked.unwrap_err().contains("disk full"));

        *state.budget_write_failed.lock().unwrap() = None;
        assert!(state.check_budget_fail_closed(&cfg, "2026-12").is_ok());
    }
}
