pub mod audio;
pub mod hotkey;
pub mod injector;
pub mod overlay;
pub mod providers;
pub mod storage;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

use serde::Serialize;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, WindowEvent};

use crate::audio::{
    encode_wav_16khz_mono, trim_silence_vad, AudioRecorder, MicStatus, VadConfig, VadResult,
};
use crate::hotkey::{check_korean_hotkey_warning, HotkeyManager};
use crate::injector::{capture_foreground_target, inject_text, ForegroundTarget, InjectionOutcome};
use crate::overlay::{OverlayController, OverlayPhase, OverlayStatePayload};
use crate::providers::{
    delete_remote_file_with_retry, redact_secrets, DictationOutput, DictationPipeline,
    GeminiPolisherProvider, GeminiSttProvider, PricingTable, RemoteFileRegistry, SttRequest,
    DEFAULT_GEMINI_BASE_URL, SHUTDOWN_DRAIN_TIMEOUT_SECS,
};
use crate::storage::{
    mask_api_key, AppConfig, ConfigStore, SecretStore, WindowsCredentialStore,
};

pub const RESULT_EVENT_NAME: &str = "voiscribe://dictation-result";
pub const STATE_EVENT_NAME: &str = "voiscribe://recording-state";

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
    pub api_key_configured: bool,
    pub api_key_masked: Option<String>,
    pub mic_status: MicStatus,
    pub is_recording: bool,
    pub hotkey_warning: Option<String>,
    pub last_result: Option<LastDictationSummary>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ConfigUpdateResponse {
    pub config: AppConfig,
    pub hotkey_warning: Option<String>,
}

pub struct AppState {
    pub config_store: ConfigStore,
    pub config: Mutex<AppConfig>,
    pub secret_store: Arc<dyn SecretStore>,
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
}

impl AppState {
    pub fn initialize() -> Self {
        let config_store = ConfigStore::default_location().unwrap_or_else(|_| {
            ConfigStore::new(std::env::temp_dir().join("voiscribe").join("config.json"))
        });
        let config = config_store.load().unwrap_or_default();
        let (shutdown_tx, _rx) = tokio::sync::watch::channel(false);

        Self {
            config_store,
            config: Mutex::new(config),
            secret_store: Arc::new(WindowsCredentialStore::new()),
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
        }
    }

    fn current_config(&self) -> AppConfig {
        self.config.lock().map(|g| g.clone()).unwrap_or_default()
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

pub fn handle_toggle_recording(app: &AppHandle) {
    let state = app.state::<AppState>();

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
        return;
    }

    match state.secret_store.get_api_key() {
        Ok(Some(_)) => {}
        Ok(None) => {
            show_error_overlay(
                &state,
                app,
                "Gemini API 키가 설정되지 않았습니다. 설정에서 입력해 주세요.".to_string(),
            );
            return;
        }
        Err(e) => {
            show_error_overlay(&state, app, e.to_string());
            return;
        }
    }

    let cfg = state.current_config();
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

    let start_res = state.recorder.start(
        session_id,
        max_secs,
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
                finish_recording_for_session(&handle, session_id);
            });
        },
    );

    if let Err(err) = start_res {
        state.hotkeys.unregister_cancel_esc(app);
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
            state.processing.store(false, Ordering::SeqCst);
            emit_recording_state(app, false);
            show_error_overlay(&state, app, err.to_string());
            return;
        }
    };

    state.hotkeys.unregister_cancel_esc(app);
    emit_recording_state(app, false);

    let cfg = state.current_config();
    let target = state
        .active_target
        .lock()
        .map(|g| g.clone())
        .unwrap_or_default();

    let app_handle = app.clone();
    tauri::async_runtime::spawn(async move {
        let st = app_handle.state::<AppState>();

        let trimmed = match trim_silence_vad(recorded.pcm_16khz_mono.as_slice(), VadConfig::default())
        {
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

        let pipeline = DictationPipeline::new(stt, polisher, st.pricing.clone());
        let app_for_stage = app_handle.clone();
        // Phase 1 boundary: custom_vocabulary is intentionally empty here and will be populated
        // from the Personal Dictionary CRUD store in Phase 2.
        let pipeline_res = pipeline
            .run_with_stage_callback(
                SttRequest {
                    audio_wav: wav_bytes,
                    mime_type: "audio/wav".to_string(),
                    custom_vocabulary: Vec::new(),
                },
                cfg.polish_mode,
                cfg.polisher_model,
                target.process_name.clone(),
                Vec::new(),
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

        let text_to_inject = output.final_text.clone();
        let target_clone = target.clone();
        let term_mode = cfg.terminal_paste_mode;
        let injection = tokio::task::spawn_blocking(move || {
            inject_text(&text_to_inject, &target_clone, term_mode)
        })
        .await
        .unwrap_or(InjectionOutcome {
            method: "injection_failed".to_string(),
            clipboard_only: false,
            failed: true,
            notice: Some("텍스트 입력 처리 중 오류가 발생했습니다.".to_string()),
            clipboard_restored: false,
        });

        let overlay_phase = if injection.failed {
            OverlayPhase::Error
        } else {
            OverlayPhase::Done
        };

        let overlay_msg = if let Some(notice) = &injection.notice {
            notice.clone()
        } else if let Some(warn) = &output.warning {
            warn.clone()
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
            timestamp_iso: chrono::Local::now().to_rfc3339(),
        };
        if let Ok(mut guard) = st.last_result.lock() {
            *guard = Some(summary.clone());
        }
        let _ = app_handle.emit(RESULT_EVENT_NAME, &summary);

        st.processing.store(false, Ordering::SeqCst);
    });
}

async fn graceful_shutdown_and_flush(app: &AppHandle) {
    let state = app.state::<AppState>();
    // 1. Signal shutdown with send_replace(true) so the state persists even with 0 active receivers
    state.shutting_down.store(true, Ordering::SeqCst);
    state.shutdown_tx.send_replace(true);
    state.hotkeys.unregister_cancel_esc(app);
    let _ = state.recorder.cancel();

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
    let api_key = state
        .secret_store
        .get_api_key()
        .map_err(|e| e.to_string())?;
    let api_key_configured = api_key.is_some();
    let api_key_masked = api_key.as_ref().map(|k| mask_api_key(k.as_str()));
    let hotkey_warning = check_korean_hotkey_warning(&config.hotkey);
    let last_result = state.last_result.lock().ok().and_then(|g| g.clone());

    Ok(AppSnapshot {
        config,
        api_key_configured,
        api_key_masked,
        mic_status: AudioRecorder::check_microphone_status(),
        is_recording: state.recorder.is_recording(),
        hotkey_warning,
        last_result,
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
fn update_config(
    app: AppHandle,
    state: State<'_, AppState>,
    config: AppConfig,
) -> Result<ConfigUpdateResponse, String> {
    let prev = state.current_config();
    let sanitized = config.sanitized();
    let hotkey_changed = sanitized.hotkey != prev.hotkey;

    if hotkey_changed {
        let app_clone = app.clone();
        state
            .hotkeys
            .register_toggle(&app, &sanitized.hotkey, move || {
                handle_toggle_recording(&app_clone);
            })?;
    }

    let saved = match state.config_store.save(&sanitized) {
        Ok(s) => s,
        Err(err) => {
            // Roll back hotkey registration if persisting config.json failed and report rollback failure if any
            if hotkey_changed {
                let app_rollback = app.clone();
                if let Err(rb_err) =
                    state
                        .hotkeys
                        .register_toggle(&app, &prev.hotkey, move || {
                            handle_toggle_recording(&app_rollback);
                        })
                {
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

    let hotkey_warning = check_korean_hotkey_warning(&saved.hotkey);
    Ok(ConfigUpdateResponse {
        config: saved,
        hotkey_warning,
    })
}

#[tauri::command]
fn check_mic_status() -> MicStatus {
    AudioRecorder::check_microphone_status()
}

#[tauri::command]
fn toggle_recording(app: AppHandle) {
    handle_toggle_recording(&app);
}

#[tauri::command]
fn cancel_recording(app: AppHandle) {
    handle_cancel_recording(&app);
}

fn setup_tray(app: &AppHandle) -> tauri::Result<()> {
    let open_item = MenuItem::with_id(app, "open_settings", "설정 열기", true, None::<&str>)?;
    let toggle_item =
        MenuItem::with_id(app, "toggle_recording", "녹음 시작 / 중지", true, None::<&str>)?;
    let quit_item = MenuItem::with_id(app, "quit", "종료", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&open_item, &toggle_item, &quit_item])?;

    let mut builder = TrayIconBuilder::new()
        .menu(&menu)
        .tooltip("voiscribe — 음성 입력")
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open_settings" => {
                if let Some(win) = app.get_webview_window("main") {
                    let _ = win.show();
                    let _ = win.unminimize();
                    let _ = win.set_focus();
                }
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
            let handle_for_hotkey = handle.clone();
            if let Err(err) = state
                .hotkeys
                .register_toggle(handle, &cfg.hotkey, move || {
                    handle_toggle_recording(&handle_for_hotkey);
                })
            {
                tracing::warn!("initial global hotkey registration failed: {err}");
            }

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
            toggle_recording,
            cancel_recording
        ])
        .run(tauri::generate_context!())
        .expect("error while running voiscribe desktop application");
}
