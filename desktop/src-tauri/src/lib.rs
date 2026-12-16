pub mod audio;
pub mod hotkey;
pub mod injector;
pub mod overlay;
pub mod providers;
pub mod storage;

use std::sync::atomic::{AtomicBool, Ordering};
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
    redact_secrets, DictationOutput, DictationPipeline, GeminiPolisherProvider, GeminiSttProvider,
    PricingTable, SttRequest,
};
use crate::storage::{
    mask_api_key, AppConfig, ConfigStore, PolishMode, SecretStore, WindowsCredentialStore,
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
    pub active_target: Mutex<ForegroundTarget>,
    pub processing: AtomicBool,
    pub last_result: Mutex<Option<LastDictationSummary>>,
}

impl AppState {
    pub fn initialize() -> Self {
        let config_store = ConfigStore::default_location().unwrap_or_else(|_| {
            ConfigStore::new(std::env::temp_dir().join("voiscribe").join("config.json"))
        });
        let config = config_store.load().unwrap_or_default();

        Self {
            config_store,
            config: Mutex::new(config),
            secret_store: Arc::new(WindowsCredentialStore::new()),
            recorder: Arc::new(AudioRecorder::new()),
            hotkeys: Arc::new(HotkeyManager::new()),
            overlay: Arc::new(OverlayController::new()),
            pricing: PricingTable::load_embedded(),
            active_target: Mutex::new(ForegroundTarget::default()),
            processing: AtomicBool::new(false),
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

    if state.processing.load(Ordering::SeqCst) {
        return;
    }

    if state.recorder.is_recording() {
        finish_recording_and_transcribe(app);
    } else {
        start_recording(app);
    }
}

fn start_recording(app: &AppHandle) {
    let state = app.state::<AppState>();

    // Ensure API key exists before recording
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

    let app_for_level = app.clone();
    let app_for_auto_stop = app.clone();
    let max_secs = cfg.max_recording_secs;

    let start_res = state.recorder.start(
        max_secs,
        move |level| {
            let st = app_for_level.state::<AppState>();
            let msg = if level.countdown_active {
                format!("녹음 중 · {}초 후 자동 종료", level.remaining_secs)
            } else {
                "녹음 중 · Esc 취소".to_string()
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
                finish_recording_and_transcribe(&handle);
            });
        },
    );

    if let Err(err) = start_res {
        show_error_overlay(&state, app, err.to_string());
        return;
    }

    let app_for_cancel = app.clone();
    state.hotkeys.register_cancel_esc(app, move || {
        handle_cancel_recording(&app_for_cancel);
    });

    emit_recording_state(app, true);
    state.overlay.show_state(
        app,
        OverlayStatePayload {
            phase: OverlayPhase::Recording,
            message: "녹음 중 · Esc 취소".to_string(),
            rms: 0.0,
            elapsed_secs: 0.0,
            remaining_secs: max_secs,
            countdown_active: false,
        },
    );
}

pub fn handle_cancel_recording(app: &AppHandle) {
    let state = app.state::<AppState>();
    state.hotkeys.unregister_cancel_esc(app);
    if state.recorder.cancel() {
        emit_recording_state(app, false);
        state.overlay.hide(app);
    }
}

fn finish_recording_and_transcribe(app: &AppHandle) {
    let state = app.state::<AppState>();
    state.hotkeys.unregister_cancel_esc(app);

    if state
        .processing
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return;
    }

    let recorded = match state.recorder.stop() {
        Ok(audio) => audio,
        Err(err) => {
            state.processing.store(false, Ordering::SeqCst);
            emit_recording_state(app, false);
            show_error_overlay(&state, app, err.to_string());
            return;
        }
    };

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

        let stt = match GeminiSttProvider::new(api_key.clone()) {
            Ok(p) => p,
            Err(e) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(&st, &app_handle, redact_secrets(&e.to_string(), Some(&api_key)));
                return;
            }
        };
        let polisher = match GeminiPolisherProvider::new(api_key.clone()) {
            Ok(p) => p,
            Err(e) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(&st, &app_handle, redact_secrets(&e.to_string(), Some(&api_key)));
                return;
            }
        };

        if cfg.polish_mode != PolishMode::Raw {
            // Inform user that 2-stage pipeline is running
            st.overlay.show_state(
                &app_handle,
                OverlayStatePayload {
                    phase: OverlayPhase::Polishing,
                    message: "전사 및 문장 교정 중...".to_string(),
                    rms: 0.0,
                    elapsed_secs: 0.0,
                    remaining_secs: 0,
                    countdown_active: false,
                },
            );
        }

        let pipeline = DictationPipeline::new(stt, polisher, st.pricing.clone());
        let pipeline_res = pipeline
            .run(
                SttRequest {
                    audio_wav: wav_bytes,
                    mime_type: "audio/wav".to_string(),
                    custom_vocabulary: Vec::new(),
                },
                cfg.polish_mode,
                cfg.polisher_model,
                target.process_name.clone(),
                Vec::new(),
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
            method: "clipboard_only".to_string(),
            clipboard_only: true,
            notice: Some("클립보드에 복사됨 (Ctrl+V)".to_string()),
            clipboard_restored: false,
        });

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
                phase: OverlayPhase::Done,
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

    if sanitized.hotkey != prev.hotkey {
        let app_clone = app.clone();
        state
            .hotkeys
            .register_toggle(&app, &sanitized.hotkey, move || {
                handle_toggle_recording(&app_clone);
            })?;
    }

    let saved = state
        .config_store
        .save(&sanitized)
        .map_err(|e| e.to_string())?;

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
                app.exit(0);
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
