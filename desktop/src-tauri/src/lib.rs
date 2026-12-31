pub mod audio;
pub mod budget;
pub mod hotkey;
pub mod injector;
pub mod overlay;
pub mod providers;
pub mod storage;
pub mod sync;
pub mod update;

use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::collections::{BTreeMap, HashMap};
use std::sync::{Arc, Mutex};

use chrono::Local;
use serde::Serialize;
use tauri::menu::{Menu, MenuItem};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{AppHandle, Emitter, Manager, State, WebviewWindow, WindowEvent};
use tauri_plugin_autostart::ManagerExt;
use uuid::Uuid;
use zeroize::Zeroizing;

use crate::audio::{
    trim_silence_vad, AudioRecorder, MicStatus, VadConfig, VadResult,
};
use crate::budget::{
    aggregate_usage_dashboard, check_budget_spent_usd, BudgetLevel, BudgetStatus, CallLimiter,
    UsageDashboardStats,
};
use crate::hotkey::{check_korean_hotkey_warning, HotkeyManager};
use crate::injector::{
    capture_foreground_target, clear_pairing_clipboard_if_matches, copy_secret_with_auto_clear,
    inject_text_with_override, ForegroundTarget, InjectionOutcome, PairingClipboardToken,
};
use crate::overlay::{OverlayController, OverlayPhase, OverlayStatePayload};
use crate::providers::local::{
    LocalModelInfo, LocalModelManager, LocalRuntime, LocalSttProvider, MODEL_PROGRESS_EVENT_NAME,
};
use crate::providers::{
    build_api_stt, build_polisher, delete_remote_file_with_retry, polish_is_billable,
    redact_secrets, validate_custom_base_url, DictationOutput, DictationPipeline, PolisherProvider,
    PricingTable, ProviderError, RemoteFileRegistry, SttProvider, SttRequest, UnavailablePolisher,
    DEFAULT_GEMINI_BASE_URL, SHUTDOWN_DRAIN_TIMEOUT_SECS,
};
use crate::storage::{
    current_date_prefix, current_month_key, mask_api_key, AppConfig, ConfigStore, CredentialSlot,
    CustomEndpoint, DictionaryEntry, DictionaryImportMode, DictionaryMergeReport, DictionaryStore,
    DictionaryUpsertInput, HistoryItem, PolishMode, PolisherModel, SecretStore, StorageError,
    SttBackend, UsageEvent, UsageHistoryStore, V1Install, WindowsCredentialStore,
};
use crate::sync::{
    build_pairing_uri, detect_tailscale_status, ensure_sync_token, regenerate_sync_token,
    render_pairing_qr, PairingQr, SyncServerManager, SyncServiceState, TailscaleStatus,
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
    pub api_keys: Vec<ApiKeyStatus>,
    /// Masked key per custom endpoint ID; an endpoint without a key is absent.
    pub custom_endpoint_keys: BTreeMap<String, String>,
    /// Why recording cannot start yet (missing model or key), or `None` when it can.
    pub setup_issue: Option<String>,
    pub mic_status: MicStatus,
    pub is_recording: bool,
    pub hotkey_warning: Option<String>,
    pub last_result: Option<LastDictationSummary>,
    pub dashboard: UsageDashboardStats,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ApiKeyStatus {
    pub slot: CredentialSlot,
    pub configured: bool,
    pub masked: Option<String>,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalModelsStatus {
    pub models: Vec<LocalModelInfo>,
    pub active_model_id: String,
    pub installing_model_id: Option<String>,
    pub storage_dir: String,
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
    pub enabled: bool,
    pub server_running: bool,
    pub port: u16,
    pub last_error: Option<String>,
    pub token_masked: Option<String>,
    pub tailscale: TailscaleStatus,
    pub device_id: String,
    pub last_synced_at: Option<String>,
}

type EndpointSecretStores =
    Box<dyn Fn(&str) -> Result<Arc<dyn SecretStore>, StorageError> + Send + Sync>;

pub struct AppState {
    pub config_store: ConfigStore,
    pub config: Arc<Mutex<AppConfig>>,
    pub config_load_error: Mutex<Option<String>>,
    pub budget_write_failed: Mutex<Option<String>>,
    pub secret_stores: HashMap<CredentialSlot, Arc<dyn SecretStore>>,
    pub endpoint_secret_stores: EndpointSecretStores,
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
    pub call_limiter: CallLimiter,
    pub local_models: Arc<LocalModelManager>,
    pub local_runtime: Arc<LocalRuntime>,
    /// Cancel flag of the current on-device transcription; replaced for every recording.
    pub local_cancel: Mutex<Arc<AtomicBool>>,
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
fn load_config_fail_closed(
    config_store: &ConfigStore,
    v1_install: impl FnOnce() -> V1Install,
) -> (AppConfig, Option<String>) {
    match config_store.load_or_migrate(v1_install) {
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

/// v1 created a sync token on every install, so a token proves nothing. Records that came from
/// another device do.
fn has_synced_records(store: &UsageHistoryStore) -> bool {
    store
        .list_usage_events()
        .is_ok_and(|events| events.iter().any(|e| e.platform != "windows"))
        || store
            .list_history_items()
            .is_ok_and(|items| items.iter().any(|i| i.platform != "windows"))
}

impl AppState {
    pub fn initialize() -> Self {
        let config_store = ConfigStore::default_location().unwrap_or_else(|_| {
            ConfigStore::new(std::env::temp_dir().join("voiscribe").join("config.json"))
        });
        let secret_stores: HashMap<CredentialSlot, Arc<dyn SecretStore>> = CredentialSlot::ALL
            .into_iter()
            .map(|slot| {
                let store: Arc<dyn SecretStore> = Arc::new(WindowsCredentialStore::for_slot(slot));
                (slot, store)
            })
            .collect();
        let usage_history_store = UsageHistoryStore::default_location()
            .unwrap_or_else(|_| UsageHistoryStore::new(std::env::temp_dir().join("voiscribe")));
        let (config, config_load_error) = load_config_fail_closed(&config_store, || V1Install {
            // The migration is permanent, so an unreadable key must not count as "no key".
            has_gemini_key: !matches!(
                secret_stores[&CredentialSlot::Gemini].get_api_key(),
                Ok(None)
            ),
            was_paired: has_synced_records(&usage_history_store),
        });
        let call_limiter = CallLimiter::new(config_store.path().with_file_name("api_calls.json"));
        let dictionary_store = DictionaryStore::default_location().unwrap_or_else(|_| {
            DictionaryStore::new(
                std::env::temp_dir()
                    .join("voiscribe")
                    .join("dictionary.json"),
            )
        });
        let sync_token_store: Arc<dyn SecretStore> =
            Arc::new(WindowsCredentialStore::for_sync_token());

        let (shutdown_tx, _rx) = tokio::sync::watch::channel(false);

        Self {
            config_store,
            config: Arc::new(Mutex::new(config)),
            config_load_error: Mutex::new(config_load_error),
            budget_write_failed: Mutex::new(None),
            secret_stores,
            endpoint_secret_stores: Box::new(|id| {
                Ok(Arc::new(WindowsCredentialStore::for_custom_endpoint(id)?))
            }),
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
            call_limiter,
            local_models: Arc::new(LocalModelManager::default_location()),
            local_runtime: Arc::new(LocalRuntime::new()),
            local_cancel: Mutex::new(Arc::new(AtomicBool::new(false))),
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

    fn api_key(&self, slot: CredentialSlot) -> Result<Option<Zeroizing<String>>, String> {
        self.secret_stores[&slot]
            .get_api_key()
            .map_err(|e| e.to_string())
    }

    fn endpoint_api_key(&self, id: &str) -> Result<Option<Zeroizing<String>>, String> {
        (self.endpoint_secret_stores)(id)
            .and_then(|store| store.get_api_key())
            .map_err(|e| e.to_string())
    }

    /// Key for the polisher `cfg` selects; `None` when it has none.
    fn polisher_api_key(&self, cfg: &AppConfig) -> Result<Option<Zeroizing<String>>, String> {
        match (cfg.polisher_model, cfg.selected_custom_endpoint()) {
            (PolisherModel::Custom, Some(endpoint)) => {
                // A recording can outlive an edit. Read the key under the same lock as saves.
                let current = self.config.lock().map_err(|_| "설정 잠금 오류")?;
                if !current.custom_endpoints.contains(endpoint) {
                    return Err("커스텀 엔드포인트가 변경되었습니다.".into());
                }
                self.endpoint_api_key(&endpoint.id)
            }
            (PolisherModel::Custom, None) => Ok(None),
            (model, _) => self.api_key(model.credential_slot()),
        }
    }

    /// Refuses `base_url` when the endpoint's stored key belongs to another server.
    fn check_endpoint_server(
        &self,
        cfg: &AppConfig,
        id: &str,
        base_url: &str,
    ) -> Result<(), String> {
        let saved = cfg
            .custom_endpoints
            .iter()
            .find(|e| e.id == id)
            .ok_or("커스텀 엔드포인트를 찾을 수 없습니다. 목록을 다시 확인해 주세요.")?;
        let same_server =
            validate_custom_base_url(&saved.base_url).ok() == Some(validate_custom_base_url(base_url)?);
        if !same_server && self.endpoint_api_key(id)?.is_some() {
            return Err("서버 주소를 변경하려면 먼저 이 엔드포인트의 API 키를 삭제해 주세요.".into());
        }
        Ok(())
    }

    /// Adds the endpoint when `endpoint.id` is empty, otherwise replaces it. A blank `api_key`
    /// leaves the stored key as it is.
    fn save_custom_endpoint(
        &self,
        endpoint: CustomEndpoint,
        api_key: &str,
    ) -> Result<AppConfig, String> {
        let mut endpoint = endpoint.trimmed();
        if endpoint.name.is_empty() {
            return Err("커스텀 엔드포인트 이름을 입력해 주세요.".into());
        }
        validate_custom_base_url(&endpoint.base_url)?;
        if endpoint.model.is_empty() {
            return Err("모델을 선택하거나 모델명을 직접 입력해 주세요.".into());
        }
        let mut current = self
            .config
            .lock()
            .map_err(|_| "설정 잠금 오류".to_string())?;
        let mut next = current.clone();
        if endpoint.id.is_empty() {
            endpoint.id = Uuid::new_v4().to_string();
            if next.polisher_model != PolisherModel::Custom {
                next.selected_custom_endpoint_id
                    .get_or_insert_with(|| endpoint.id.clone());
            }
            next.custom_endpoints.push(endpoint.clone());
        } else {
            self.check_endpoint_server(&current, &endpoint.id, &endpoint.base_url)?;
            for saved in next.custom_endpoints.iter_mut().filter(|e| e.id == endpoint.id) {
                *saved = endpoint.clone();
            }
        }
        // The address goes first: a failed save must not leave the new key bound to the old server.
        let saved = self.config_store.save(&next).map_err(|e| e.to_string())?;
        if !api_key.trim().is_empty() {
            let stored = (self.endpoint_secret_stores)(&endpoint.id)
                .and_then(|store| store.save_api_key(api_key));
            if let Err(err) = stored {
                self.config_store
                    .save(&current)
                    .map_err(|e| format!("{err} (이전 설정 복구도 실패했습니다: {e})"))?;
                return Err(err.to_string());
            }
        }
        *current = saved.clone();
        Ok(saved)
    }

    /// The key goes first, so a failure never leaves a key without an endpoint to delete it from.
    fn delete_custom_endpoint(&self, id: &str) -> Result<AppConfig, String> {
        let mut current = self
            .config
            .lock()
            .map_err(|_| "설정 잠금 오류".to_string())?;
        (self.endpoint_secret_stores)(id)
            .and_then(|store| store.delete_api_key())
            .map_err(|e| e.to_string())?;
        let mut next = current.clone();
        next.custom_endpoints.retain(|e| e.id != id);
        let saved = self.config_store.save(&next).map_err(|e| e.to_string())?;
        *current = saved.clone();
        Ok(saved)
    }

    /// Key for a connection test: the typed one, or the one stored for this exact server.
    fn connection_test_key(
        &self,
        id: Option<&str>,
        base_url: &str,
        typed: Zeroizing<String>,
    ) -> Result<Option<Zeroizing<String>>, String> {
        if let Some(id) = id {
            let current = self.config.lock().map_err(|_| "설정 잠금 오류")?;
            self.check_endpoint_server(&current, id, base_url)?;
            if typed.trim().is_empty() {
                return self.endpoint_api_key(id);
            }
        }
        Ok(Some(typed))
    }

    fn required_api_key(&self, slot: CredentialSlot) -> Result<Zeroizing<String>, String> {
        self.api_key(slot)?.ok_or_else(|| {
            format!(
                "{} API 키가 설정되지 않았습니다. 설정에서 입력해 주세요.",
                slot.label()
            )
        })
    }

    /// Error to show when transcription is not set up: the local model or the API key is missing.
    fn check_stt_ready(&self, cfg: &AppConfig) -> Result<(), String> {
        match cfg.stt_backend {
            SttBackend::Local => self.local_models.ensure_installed(&cfg.local_model_id),
            SttBackend::Api => self
                .required_api_key(cfg.stt_api_model.credential_slot())
                .map(|_| ()),
        }
    }

    /// Everything that must hold before recording starts. On-device transcription is free, so it
    /// skips the budget and call limits; billable polishing is checked again before it is sent.
    fn check_can_record(&self, cfg: &AppConfig, month_key: &str) -> Result<(), String> {
        if cfg.stt_backend == SttBackend::Api {
            self.check_budget_fail_closed(cfg, month_key)?;
            self.call_limiter.check(
                cfg.calls_per_minute_limit,
                cfg.calls_per_day_limit,
                Local::now(),
            )?;
        }
        self.check_stt_ready(cfg)
    }

    fn acquire_api_call(&self, cfg: &AppConfig) -> Result<(), String> {
        self.call_limiter.acquire(
            cfg.calls_per_minute_limit,
            cfg.calls_per_day_limit,
            Local::now(),
        )
    }

    /// Records the transcription cost, then decides whether polishing may be sent.
    fn authorize_polish(
        &self,
        cfg: &AppConfig,
        mode: PolishMode,
        ledger_key: &str,
        month_key: &str,
        stt_cost_usd: f64,
    ) -> Result<(), String> {
        {
            let _lock = self.sync_merge_lock.lock().map_err(|_| {
                "예산 잠금 오류 — 2단계 교정을 생략하고 원문을 입력했습니다.".to_string()
            })?;
            let recorded = self
                .usage_history_store
                .upsert_ledger_cost(ledger_key, month_key, stt_cost_usd);
            if !polish_is_billable(cfg, mode) {
                return Ok(());
            }
            recorded
                .map_err(|e| format!("예산 원장 저장 실패({e}) — 2단계 교정을 생략했습니다."))?;
        }
        self.check_budget_fail_closed(cfg, month_key)
            .map_err(|e| format!("2단계 교정을 생략하고 원문을 입력했습니다: {e}"))?;
        self.acquire_api_call(cfg)
            .map_err(|e| format!("2단계 교정을 생략하고 원문을 입력했습니다: {e}"))
    }

    fn cancel_local_inference(&self) {
        if let Ok(flag) = self.local_cancel.lock() {
            flag.store(true, Ordering::SeqCst);
        }
    }

    fn api_key_statuses(&self) -> Result<Vec<ApiKeyStatus>, String> {
        CredentialSlot::ALL
            .into_iter()
            .map(|slot| {
                let key = self.api_key(slot)?;
                Ok(ApiKeyStatus {
                    slot,
                    configured: key.is_some(),
                    masked: key.map(|k| mask_api_key(&k)),
                })
            })
            .collect()
    }

    fn sync_status(&self) -> Result<SyncStatusInfo, String> {
        let cfg = self.current_config();
        // While sync is off, neither the Tailscale CLI nor the token store is touched.
        let (token_masked, tailscale) = if cfg.sync_enabled {
            let token = self
                .sync_token_store
                .get_api_key()
                .map_err(|e| e.to_string())?;
            (token.map(|t| mask_api_key(&t)), detect_tailscale_status())
        } else {
            let off = TailscaleStatus {
                connected: false,
                tailscale_ip: None,
                host_name: None,
                dns_name: None,
                detail: "동기화가 꺼져 있습니다.".to_string(),
            };
            (None, off)
        };
        let running_port = self.sync_server.running_port();
        Ok(SyncStatusInfo {
            enabled: cfg.sync_enabled,
            server_running: running_port.is_some(),
            port: running_port.unwrap_or(cfg.sync_port),
            last_error: self.sync_server.last_error(),
            token_masked,
            tailscale,
            device_id: cfg.device_id,
            last_synced_at: self.last_synced_at.lock().ok().and_then(|g| g.clone()),
        })
    }

    fn require_sync_enabled(&self) -> Result<AppConfig, String> {
        let cfg = self.current_config();
        if cfg.sync_enabled {
            Ok(cfg)
        } else {
            Err("동기화가 꺼져 있습니다. 먼저 설정에서 동기화를 켜 주세요.".to_string())
        }
    }

    /// Makes the sync server match the config: running with a token, or stopped with neither.
    async fn apply_sync_setting(
        &self,
        cfg: &AppConfig,
        service: impl FnOnce() -> SyncServiceState,
    ) -> Result<(), String> {
        if !cfg.sync_enabled {
            self.sync_server.stop();
            return Ok(());
        }
        ensure_sync_token(self.sync_token_store.as_ref())?;
        self.sync_server
            .start_or_restart(cfg.sync_port, service())
            .await
            .map(|_| ())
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

    if let Err(msg) = state.check_can_record(&cfg, &current_month_key()) {
        state.hotkeys.notify_recording_stopped();
        show_error_overlay(&state, app, msg);
        return;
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
    state.cancel_local_inference();
    state.hotkeys.unregister_cancel_esc(app);
    state.hotkeys.notify_recording_stopped();
    if state.recorder.cancel() {
        emit_recording_state(app, false);
        state.overlay.hide(app);
    }
}

/// Keeps Esc bound to "cancel" until dropped.
struct EscCancelGuard(AppHandle);

impl Drop for EscCancelGuard {
    fn drop(&mut self) {
        self.0
            .state::<AppState>()
            .hotkeys
            .unregister_cancel_esc(&self.0);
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

    let cfg = state.current_config();
    // On-device inference can be slow, so Esc keeps working until it ends.
    let is_local = cfg.stt_backend == SttBackend::Local;
    let local_cancel = Arc::new(AtomicBool::new(false));
    if let Ok(mut current) = state.local_cancel.lock() {
        *current = Arc::clone(&local_cancel);
    }
    let esc_guard = is_local.then(|| EscCancelGuard(app.clone()));
    if !is_local {
        state.hotkeys.unregister_cancel_esc(app);
    }
    state.hotkeys.notify_recording_stopped();
    emit_recording_state(app, false);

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

        drop(recorded);

        let effective_mode = cfg.resolve_polish_mode(
            target.process_name.as_deref(),
            target.window_title.as_deref(),
        );
        let month_key_for_call = current_month_key();
        let stt = match prepare_stt(&st, &cfg, &month_key_for_call, local_cancel) {
            Ok(p) => p,
            Err(msg) => {
                st.processing.store(false, Ordering::SeqCst);
                show_error_overlay(&st, &app_handle, redact_secrets(&msg, None));
                return;
            }
        };
        let polisher = prepare_polisher(&st, &cfg, effective_mode);
        // Only shown as a warning; the paths that can cost money check the budget themselves.
        let pre_budget = (!is_local || polish_is_billable(&cfg, effective_mode))
            .then(|| st.check_budget_fail_closed(&cfg, &month_key_for_call).ok())
            .flatten();

        st.overlay.show_state(
            &app_handle,
            OverlayStatePayload {
                phase: OverlayPhase::Transcribing,
                message: if is_local {
                    "로컬 인식 중 · Esc 취소".to_string()
                } else {
                    "음성 인식 중...".to_string()
                },
                rms: 0.0,
                elapsed_secs: 0.0,
                remaining_secs: 0,
                countdown_active: false,
            },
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
                    pcm_16khz_mono: trimmed,
                    custom_vocabulary: stt_vocab,
                },
                effective_mode,
                cfg.polisher_model,
                target.process_name.clone(),
                polisher_vocab,
                move |stt_cost_usd| {
                    // Record STT cost into persistent budget ledger and re-check monthly cap BEFORE Polisher call
                    app_for_guard.state::<AppState>().authorize_polish(
                        &cfg_guard,
                        effective_mode,
                        &prov_key_guard,
                        &month_key_guard,
                        stt_cost_usd,
                    )
                },
                move || {
                    drop(esc_guard);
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
            Err(ProviderError::Cancelled) if is_local => {
                st.processing.store(false, Ordering::SeqCst);
                st.overlay.hide(&app_handle);
                return;
            }
            Err(err) => {
                st.processing.store(false, Ordering::SeqCst);
                let safe_msg = redact_secrets(&err.to_string(), None);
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

        // Raw dictations never reach the polisher, so they are attributed to the STT model.
        let model = if output.mode == PolishMode::Raw {
            output.stt_model.clone()
        } else {
            output.polisher_model.as_str().to_string()
        };

        let usage_event = UsageEvent {
            event_id: event_id.clone(),
            device_id: cfg.device_id.clone(),
            created_at: created_at.clone(),
            month_key: month_key.clone(),
            platform: "windows".to_string(),
            target_app: target.process_name.clone(),
            mode: output.mode.as_str().to_string(),
            model: model.clone(),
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
            model,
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
                // Never cleared here: a free local dictation can succeed while an earlier paid
                // one is still missing from the ledger. Only `recover_usage_storage` clears it.
                if err_acc.is_some() {
                    if let Ok(mut latch) = st.budget_write_failed.lock() {
                        *latch = err_acc.clone();
                    }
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

        let budget_warn_msg = pre_budget
            .filter(|b| b.level == BudgetLevel::Warning)
            .and_then(|b| b.message);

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

fn prepare_stt(
    state: &AppState,
    cfg: &AppConfig,
    month_key: &str,
    local_cancel: Arc<AtomicBool>,
) -> Result<Box<dyn SttProvider>, String> {
    if cfg.stt_backend == SttBackend::Local {
        let local = LocalSttProvider::new(
            Arc::clone(&state.local_runtime),
            Arc::clone(&state.local_models),
            &cfg.local_model_id,
            local_cancel,
        )
        .map_err(|e| e.to_string())?;
        return Ok(Box::new(local));
    }
    // Checked again here because sync or another dictation may have spent since recording started.
    state.check_budget_fail_closed(cfg, month_key)?;
    let api_key = state.required_api_key(cfg.stt_api_model.credential_slot())?;
    let stt = build_api_stt(
        cfg.stt_api_model,
        api_key,
        state.remote_files.clone(),
        state.shutdown_tx.subscribe(),
    )
    .map_err(|e| e.to_string())?;
    state.acquire_api_call(cfg)?;
    Ok(stt)
}

fn prepare_polisher(
    state: &AppState,
    cfg: &AppConfig,
    mode: PolishMode,
) -> Box<dyn PolisherProvider> {
    if mode == PolishMode::Raw {
        return Box::new(UnavailablePolisher("교정이 꺼져 있습니다.".to_string()));
    }
    match state.polisher_api_key(cfg) {
        Ok(key) => build_polisher(cfg, key),
        Err(msg) => Box::new(UnavailablePolisher(msg)),
    }
}

async fn graceful_shutdown_and_flush(app: &AppHandle) {
    let state = app.state::<AppState>();
    // 1. Signal shutdown with send_replace(true) so the state persists even with 0 active receivers
    state.shutting_down.store(true, Ordering::SeqCst);
    state.shutdown_tx.send_replace(true);
    state.hotkeys.shutdown(app);
    state.sync_server.stop();
    let _ = state.recorder.cancel();
    state.cancel_local_inference();
    state.local_models.cancel_install();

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
    let Ok(Some(api_key)) = state.api_key(CredentialSlot::Gemini) else {
        return;
    };
    let Ok(client) = reqwest::Client::builder()
        .retry(reqwest::retry::never())
        .redirect(reqwest::redirect::Policy::none())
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
    let api_keys = state.api_key_statuses()?;
    let api_key_masked = api_keys
        .iter()
        .find(|k| k.slot == CredentialSlot::Gemini)
        .and_then(|k| k.masked.clone());
    let api_key_configured = api_key_masked.is_some();
    let mut custom_endpoint_keys = BTreeMap::new();
    for endpoint in &config.custom_endpoints {
        if let Some(key) = state.endpoint_api_key(&endpoint.id)? {
            custom_endpoint_keys.insert(endpoint.id.clone(), mask_api_key(&key));
        }
    }
    let setup_issue = state.check_stt_ready(&config).err();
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
        api_keys,
        custom_endpoint_keys,
        setup_issue,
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
    save_provider_api_key(state, CredentialSlot::Gemini, api_key)
}

#[tauri::command]
fn save_provider_api_key(
    state: State<'_, AppState>,
    slot: CredentialSlot,
    api_key: String,
) -> Result<String, String> {
    let api_key = Zeroizing::new(api_key);
    if slot == CredentialSlot::CustomPolisher {
        return Err("커스텀 키는 엔드포인트 설정에서 저장해 주세요.".into());
    }
    state.secret_stores[&slot]
        .save_api_key(&api_key)
        .map_err(|e| e.to_string())?;
    Ok(mask_api_key(&api_key))
}

#[tauri::command]
fn delete_api_key(state: State<'_, AppState>) -> Result<(), String> {
    delete_provider_api_key(state, CredentialSlot::Gemini)
}

#[tauri::command]
fn delete_provider_api_key(
    state: State<'_, AppState>,
    slot: CredentialSlot,
) -> Result<(), String> {
    state.secret_stores[&slot]
        .delete_api_key()
        .map_err(|e| e.to_string())
}

#[tauri::command]
fn get_api_key_statuses(state: State<'_, AppState>) -> Result<Vec<ApiKeyStatus>, String> {
    state.api_key_statuses()
}

#[tauri::command]
fn save_custom_endpoint(
    state: State<'_, AppState>,
    endpoint: CustomEndpoint,
    api_key: String,
) -> Result<AppConfig, String> {
    state.save_custom_endpoint(endpoint, &Zeroizing::new(api_key))
}

/// Deletes the endpoint together with its stored API key.
#[tauri::command]
fn delete_custom_endpoint(state: State<'_, AppState>, id: String) -> Result<AppConfig, String> {
    state.delete_custom_endpoint(&id)
}

#[tauri::command]
fn delete_custom_endpoint_key(state: State<'_, AppState>, id: String) -> Result<(), String> {
    (state.endpoint_secret_stores)(&id)
        .and_then(|store| store.delete_api_key())
        .map_err(|e| e.to_string())
}

/// Tests a custom server without saving anything and returns the models it offers.
#[tauri::command]
async fn list_custom_models(
    state: State<'_, AppState>,
    id: Option<String>,
    base_url: String,
    api_key: String,
) -> Result<Vec<String>, String> {
    let api_key = state.connection_test_key(id.as_deref(), &base_url, Zeroizing::new(api_key))?;
    providers::list_custom_models(&base_url, api_key)
        .await
        .map_err(|e| e.to_string())
}

// --- Local Model Commands ---

#[tauri::command]
fn list_local_models(state: State<'_, AppState>) -> LocalModelsStatus {
    LocalModelsStatus {
        models: state.local_models.list(),
        active_model_id: state.current_config().local_model_id,
        installing_model_id: state.local_models.installing_model_id(),
        storage_dir: state.local_models.root().display().to_string(),
    }
}

/// Resolves once the model is installed, active, and the previous one is deleted.
#[tauri::command]
async fn install_local_model(
    app: AppHandle,
    state: State<'_, AppState>,
    model_id: String,
) -> Result<AppConfig, String> {
    let app_for_progress = app.clone();
    state
        .local_models
        .install(&model_id, move |progress| {
            let _ = app_for_progress.emit(MODEL_PROGRESS_EVENT_NAME, &progress);
        })
        .await?;

    let saved = {
        let mut current = state
            .config
            .lock()
            .map_err(|_| "설정 잠금 오류".to_string())?;
        let next = AppConfig {
            local_model_id: model_id,
            ..current.clone()
        };
        let saved = state.config_store.save(&next).map_err(|e| e.to_string())?;
        *current = saved.clone();
        saved
    };
    let runtime = Arc::clone(&state.local_runtime);
    let models = Arc::clone(&state.local_models);
    let keep = saved.local_model_id.clone();
    // Unloading waits for a dictation that is still using the previous model.
    let cleanup = tokio::task::spawn_blocking(move || {
        runtime.unload();
        models.remove_others(&keep)
    })
    .await;
    if !matches!(cleanup, Ok(Ok(()))) {
        // The new model already works; a leftover folder can be deleted from the list.
        tracing::warn!("previous local model was not fully removed: {cleanup:?}");
    }
    let _ = app.emit(DATA_UPDATED_EVENT_NAME, true);
    Ok(saved)
}

#[tauri::command]
fn cancel_local_model_install(state: State<'_, AppState>) -> bool {
    state.local_models.cancel_install()
}

#[tauri::command]
async fn delete_local_model(
    app: AppHandle,
    state: State<'_, AppState>,
    model_id: String,
) -> Result<(), String> {
    if state.processing.load(Ordering::SeqCst) {
        return Err("음성을 처리하는 중에는 모델을 삭제할 수 없습니다.".to_string());
    }
    let runtime = Arc::clone(&state.local_runtime);
    let models = Arc::clone(&state.local_models);
    tokio::task::spawn_blocking(move || {
        runtime.unload();
        models.remove(&model_id)
    })
    .await
    .map_err(|_| "모델을 삭제하지 못했습니다.".to_string())??;
    let _ = app.emit(DATA_UPDATED_EVENT_NAME, true);
    Ok(())
}

// --- Autostart Commands ---

fn apply_autostart(app: &AppHandle, enabled: bool) -> Result<(), String> {
    let autolaunch = app.autolaunch();
    // Disabling an entry that does not exist is an error on Windows.
    if autolaunch.is_enabled().unwrap_or(!enabled) == enabled {
        return Ok(());
    }
    let result = if enabled {
        autolaunch.enable()
    } else {
        autolaunch.disable()
    };
    result.map_err(|e| format!("Windows 시작 시 자동 실행 설정을 바꾸지 못했습니다: {e}"))
}

/// What Windows will actually do, which can differ from the saved setting.
#[tauri::command]
fn get_autostart_enabled(app: AppHandle) -> Result<bool, String> {
    app.autolaunch().is_enabled().map_err(|e| e.to_string())
}

#[tauri::command]
async fn set_autostart_enabled(
    app: AppHandle,
    state: State<'_, AppState>,
    enabled: bool,
) -> Result<ConfigUpdateResponse, String> {
    let config = AppConfig {
        autostart_enabled: enabled,
        ..state.current_config()
    };
    update_config(app, state, config).await
}

#[tauri::command]
async fn update_config(
    app: AppHandle,
    state: State<'_, AppState>,
    config: AppConfig,
) -> Result<ConfigUpdateResponse, String> {
    let prev = state.current_config();
    // A settings page opened before an install would otherwise point back at a deleted model.
    // Endpoints change only through their own commands, which guard the stored keys.
    let sanitized = AppConfig {
        local_model_id: prev.local_model_id.clone(),
        custom_endpoints: prev.custom_endpoints.clone(),
        // Only the disk loader may migrate the old single-server fields.
        custom_polisher_base_url: String::new(),
        custom_polisher_model: String::new(),
        ..config
    }
    .sanitized();
    let hotkey_changed =
        sanitized.hotkey != prev.hotkey || sanitized.trigger_mode != prev.trigger_mode;
    let sync_changed = sanitized.sync_enabled != prev.sync_enabled
        || sanitized.sync_enabled && sanitized.sync_port != prev.sync_port;
    if sanitized.autostart_enabled != prev.autostart_enabled {
        apply_autostart(&app, sanitized.autostart_enabled)?;
    }

    if hotkey_changed {
        register_configured_hotkey(&app, &sanitized)?;
    }

    let save_result = {
        let mut current = state.config.lock().map_err(|_| "설정 잠금 오류")?;
        // An endpoint edit or model install may have completed during OS integration.
        let next = AppConfig {
            local_model_id: current.local_model_id.clone(),
            custom_endpoints: current.custom_endpoints.clone(),
            ..sanitized
        };
        let result = state.config_store.save(&next);
        if let Ok(saved) = &result {
            *current = saved.clone();
        }
        result
    };
    let saved = match save_result {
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

    if let Ok(mut err_guard) = state.config_load_error.lock() {
        *err_guard = None;
    }

    if sync_changed {
        // The settings are saved either way; the sync page shows why the server is not running.
        if let Err(err) = state
            .apply_sync_setting(&saved, || state.sync_service_state(&app))
            .await
        {
            tracing::warn!("sync server did not start: {err}");
        }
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
fn list_history(state: State<'_, AppState>, limit: Option<usize>) -> Result<Vec<HistoryItem>, String> {
    let mut items = state
        .usage_history_store
        .list_history_items()
        .map_err(|e| e.to_string())?;
    if let Some(limit) = limit {
        items.truncate(limit);
    }
    Ok(items)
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
    state.sync_status()
}

#[tauri::command]
fn regenerate_sync_token_cmd(state: State<'_, AppState>) -> Result<String, String> {
    state.require_sync_enabled()?;
    let fresh = regenerate_sync_token(state.sync_token_store.as_ref())?;
    Ok(mask_api_key(fresh.as_str()))
}

#[tauri::command]
fn copy_pairing_code(state: State<'_, AppState>) -> Result<String, String> {
    let cfg = state.require_sync_enabled()?;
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
fn get_pairing_qr(state: State<'_, AppState>) -> Result<PairingQr, String> {
    let cfg = state.require_sync_enabled()?;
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
    render_pairing_qr(&uri)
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
                let app_open = app.clone();
                tauri::async_runtime::spawn(async move {
                    let _ = open_settings_window(app_open).await;
                });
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
        .plugin(tauri_plugin_autostart::Builder::new().build())
        .manage(app_state)
        .setup(|app| {
            let handle = app.handle();
            let state = handle.state::<AppState>();

            state.overlay.configure_window(handle);

            let cfg = state.current_config();
            if let Err(err) = register_configured_hotkey(handle, &cfg) {
                tracing::warn!("initial global hotkey registration failed: {err}");
            }

            let sync_app = handle.clone();
            tauri::async_runtime::spawn(async move {
                let state = sync_app.state::<AppState>();
                if let Err(err) = state
                    .apply_sync_setting(&cfg, || state.sync_service_state(&sync_app))
                    .await
                {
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
            save_provider_api_key,
            delete_provider_api_key,
            get_api_key_statuses,
            save_custom_endpoint,
            delete_custom_endpoint,
            delete_custom_endpoint_key,
            list_custom_models,
            list_local_models,
            install_local_model,
            cancel_local_model_install,
            delete_local_model,
            get_autostart_enabled,
            set_autostart_enabled,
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
            get_pairing_qr,
            update::check_app_update,
            update::open_release_page,
            set_window_content_protected,
            open_settings_window
        ])
        .run(tauri::generate_context!())
        .expect("error while running voiscribe desktop application");
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::providers::common::test_support::{
        spawn_mock_server, MockResponse, RecordedHttpRequest,
    };
    use tempfile::tempdir;

    #[test]
    fn corrupt_config_forces_sync_history_off_fail_closed() {
        let dir = tempdir().expect("tempdir");
        let cfg_path = dir.path().join("config.json");
        std::fs::write(&cfg_path, "{invalid json").unwrap();

        let store = ConfigStore::new(cfg_path);
        let (cfg, err) = load_config_fail_closed(&store, V1Install::default);
        assert!(!cfg.sync_history);
        assert!(!cfg.sync_enabled);
        assert!(err.is_some());
    }

    fn test_state(dir: &std::path::Path, cfg: &AppConfig) -> AppState {
        let (shutdown_tx, _rx) = tokio::sync::watch::channel(false);
        AppState {
            config_store: ConfigStore::new(dir.join("config.json")),
            config: Arc::new(Mutex::new(cfg.clone())),
            config_load_error: Mutex::new(None),
            budget_write_failed: Mutex::new(None),
            secret_stores: CredentialSlot::ALL
                .into_iter()
                .map(|slot| {
                    let store: Arc<dyn SecretStore> =
                        Arc::new(crate::storage::MemorySecretStore::new());
                    (slot, store)
                })
                .collect(),
            endpoint_secret_stores: {
                let stores = Mutex::new(HashMap::<String, Arc<dyn SecretStore>>::new());
                Box::new(move |id| {
                    WindowsCredentialStore::for_custom_endpoint(id)?;
                    Ok(Arc::clone(stores.lock().unwrap().entry(id.into()).or_insert_with(
                        || Arc::new(crate::storage::MemorySecretStore::new()),
                    )))
                })
            },
            sync_token_store: Arc::new(crate::storage::MemorySecretStore::new()),
            dictionary_store: DictionaryStore::new(dir.join("dictionary.json")),
            usage_history_store: UsageHistoryStore::new(dir.to_path_buf()),
            sync_server: Arc::new(SyncServerManager::new()),
            sync_merge_lock: Arc::new(Mutex::new(())),
            last_synced_at: Arc::new(Mutex::new(None)),
            vad_armed: Arc::new(AtomicBool::new(false)),
            recording_transition_lock: Mutex::new(()),
            recorder: Arc::new(AudioRecorder::new()),
            hotkeys: Arc::new(HotkeyManager::new()),
            overlay: Arc::new(OverlayController::new()),
            pricing: PricingTable::load_embedded(),
            call_limiter: CallLimiter::new(dir.join("api_calls.json")),
            local_models: Arc::new(LocalModelManager::new(dir.join("models"))),
            local_runtime: Arc::new(LocalRuntime::new()),
            local_cancel: Mutex::new(Arc::new(AtomicBool::new(false))),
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

    /// Placeholder files with the right sizes, which is all the installed check looks at.
    fn fake_install(state: &AppState, model_id: &str) {
        let dir = state.local_models.model_dir(model_id);
        std::fs::create_dir_all(&dir).unwrap();
        for (name, size) in [("ko.tzf", 42_241_406), ("silero_vad.onnx", 2_204_103)] {
            let file = std::fs::File::create(dir.join(name)).unwrap();
            file.set_len(size).unwrap();
        }
    }

    fn spend(state: &AppState, usd: f64) {
        state
            .usage_history_store
            .upsert_ledger_cost("spent", "2026-12", usd)
            .unwrap();
    }

    #[test]
    fn local_recording_needs_only_an_installed_model() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig::default();
        let state = test_state(dir.path(), &cfg);
        assert!(state
            .check_can_record(&cfg, "2026-12")
            .unwrap_err()
            .contains("모델을 설치"));

        fake_install(&state, "tinyasr-ko");
        assert!(state.check_can_record(&cfg, "2026-12").is_ok());
        assert!(prepare_stt(&state, &cfg, "2026-12", Arc::default()).is_ok());

        // No key, no budget left, a failed ledger write and an exhausted call limit change nothing.
        spend(&state, 999.0);
        *state.budget_write_failed.lock().unwrap() = Some("disk full".into());
        let cfg = AppConfig {
            calls_per_day_limit: 0,
            ..cfg
        };
        assert!(state.check_can_record(&cfg, "2026-12").is_ok());
        assert!(prepare_stt(&state, &cfg, "2026-12", Arc::default()).is_ok());
        assert!(!dir.path().join("api_calls.json").exists());
    }

    #[test]
    fn api_recording_needs_its_own_providers_key_budget_and_call_quota() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig {
            stt_backend: SttBackend::Api,
            stt_api_model: crate::storage::SttApiModel::GroqWhisperLargeV3Turbo,
            calls_per_day_limit: 1,
            ..AppConfig::default()
        };
        let state = test_state(dir.path(), &cfg);
        state.secret_stores[&CredentialSlot::Gemini]
            .save_api_key("AIzaFakeKey1234567890")
            .unwrap();
        assert!(state
            .check_can_record(&cfg, "2026-12")
            .unwrap_err()
            .contains("Groq API 키"));

        state.secret_stores[&CredentialSlot::Groq]
            .save_api_key("gsk_FakeKey1234567890")
            .unwrap();
        assert!(state.check_can_record(&cfg, "2026-12").is_ok());
        assert!(prepare_stt(&state, &cfg, "2026-12", Arc::default()).is_ok());
        assert!(state
            .check_can_record(&cfg, "2026-12")
            .unwrap_err()
            .contains("1회 한도"));

        let cfg = AppConfig {
            calls_per_day_limit: 200,
            ..cfg
        };
        assert!(state.check_can_record(&cfg, "2026-12").is_ok());
        spend(&state, 10.0);
        assert!(state.check_can_record(&cfg, "2026-12").is_err());
        assert!(prepare_stt(&state, &cfg, "2026-12", Arc::default()).is_err());
    }

    #[test]
    fn polishing_is_blocked_by_budget_and_call_limit_only_when_billable() {
        let dir = tempdir().expect("tempdir");
        let paid = AppConfig {
            polisher_model: PolisherModel::OpenAiGpt6Luna,
            calls_per_minute_limit: 1,
            ..AppConfig::default()
        };
        let state = test_state(dir.path(), &paid);
        let ask = |cfg: &AppConfig, mode, cost| {
            state.authorize_polish(cfg, mode, "event:stt", "2026-12", cost)
        };
        assert!(ask(&paid, PolishMode::Light, 0.25).is_ok());
        let spent = state
            .usage_history_store
            .monthly_budget_spent_usd("2026-12")
            .unwrap();
        assert!((spent - 0.25).abs() < 1e-9);
        assert!(ask(&paid, PolishMode::Light, 0.25)
            .unwrap_err()
            .contains("분당 1회"));

        let custom = |url: &str| AppConfig {
            polisher_model: PolisherModel::Custom,
            custom_endpoints: vec![endpoint("a", url)],
            selected_custom_endpoint_id: Some("a".into()),
            calls_per_minute_limit: 60,
            ..AppConfig::default()
        };
        spend(&state, 10.0);
        assert!(ask(&custom("https://llm.example.com/v1"), PolishMode::Light, 0.0)
            .unwrap_err()
            .contains("예산"));
        *state.budget_write_failed.lock().unwrap() = Some("disk full".into());
        assert!(ask(&custom("http://localhost:11434/v1"), PolishMode::Light, 0.0).is_ok());
        assert!(ask(&paid, PolishMode::Raw, 0.0).is_ok());
    }

    fn endpoint(id: &str, base_url: &str) -> CustomEndpoint {
        CustomEndpoint {
            id: id.into(),
            name: "내 Ollama".into(),
            base_url: base_url.into(),
            model: "qwen3:8b".into(),
        }
    }

    #[test]
    fn custom_endpoints_can_be_added_edited_and_deleted_with_their_keys() {
        let dir = tempdir().expect("tempdir");
        let state = test_state(dir.path(), &AppConfig::default());
        let key = |id: &str| state.endpoint_api_key(id).unwrap().map(|k| k.to_string());

        let blank_name = CustomEndpoint {
            name: "  ".into(),
            ..endpoint("", "http://localhost:11434")
        };
        assert!(state.save_custom_endpoint(blank_name, "").is_err());
        assert!(state
            .save_custom_endpoint(endpoint("", "http://llm.example.com/v1"), "")
            .is_err());
        assert!(state
            .save_custom_endpoint(endpoint("missing", "http://localhost:11434"), "")
            .is_err());

        let first = state
            .save_custom_endpoint(endpoint("", "http://localhost:11434/v1/"), "")
            .unwrap()
            .custom_endpoints[0]
            .clone();
        let cfg = state
            .save_custom_endpoint(endpoint("", "https://a.example.com/v1"), "sk-fake-a")
            .unwrap();
        let second = cfg.custom_endpoints[1].clone();
        assert_eq!(first.base_url, "http://localhost:11434/v1");
        assert_ne!(first.id, second.id);
        assert_eq!(cfg.selected_custom_endpoint_id.as_ref(), Some(&first.id));
        assert_eq!(key(&first.id), None);
        assert_eq!(key(&second.id).as_deref(), Some("sk-fake-a"));

        let renamed = CustomEndpoint {
            name: "OpenRouter".into(),
            ..second.clone()
        };
        let cfg = state.save_custom_endpoint(renamed.clone(), "").unwrap();
        assert_eq!(cfg.custom_endpoints, vec![first.clone(), renamed]);
        assert_eq!(key(&second.id).as_deref(), Some("sk-fake-a"));

        state.delete_custom_endpoint(&second.id).unwrap();
        assert_eq!(key(&second.id), None);
        let cfg = state.delete_custom_endpoint(&first.id).unwrap();
        assert!(cfg.custom_endpoints.is_empty());
        assert_eq!(cfg.selected_custom_endpoint_id, None);
        assert_eq!(state.config_store.load().unwrap(), cfg);
    }

    #[test]
    fn adding_an_endpoint_after_deletion_keeps_custom_polishing_unconfigured() {
        let dir = tempdir().unwrap();
        let cfg = AppConfig {
            polisher_model: PolisherModel::Custom,
            selected_custom_endpoint_id: Some("old".into()),
            custom_endpoints: vec![endpoint("old", "https://old.example.com")],
            ..AppConfig::default()
        };
        let state = test_state(dir.path(), &cfg);
        state.delete_custom_endpoint("old").unwrap();
        let saved = state
            .save_custom_endpoint(endpoint("", "https://new.example.com"), "")
            .unwrap();
        assert!(saved.selected_custom_endpoint().is_none());
        assert!(state.polisher_api_key(&cfg).is_err());
    }

    #[test]
    fn a_stored_endpoint_key_never_follows_a_changed_server() {
        let dir = tempdir().expect("tempdir");
        let state = test_state(dir.path(), &AppConfig::default());
        let saved = state
            .save_custom_endpoint(endpoint("", "https://a.example.com"), "sk-fake-a")
            .unwrap()
            .custom_endpoints[0]
            .clone();
        let test_key = |id, url: &str, typed: &str| {
            state
                .connection_test_key(id, url, Zeroizing::new(typed.into()))
                .map(|k| k.map(|k| k.to_string()).unwrap_or_default())
        };
        let id = Some(saved.id.as_str());
        // A bare host and its /v1 root are the same server.
        assert_eq!(test_key(id, "https://a.example.com/v1", "").unwrap(), "sk-fake-a");
        assert_eq!(test_key(id, "https://a.example.com", "sk-new").unwrap(), "sk-new");
        assert!(test_key(id, "https://b.example.com/v1", "").is_err());
        assert_eq!(test_key(None, "https://b.example.com/v1", "").unwrap(), "");

        let stale = AppConfig {
            polisher_model: PolisherModel::Custom,
            ..state.current_config()
        };
        let moved = endpoint(&saved.id, "https://b.example.com/v1");
        assert!(state.save_custom_endpoint(moved.clone(), "sk-fake-b").is_err());
        assert_eq!(state.current_config().custom_endpoints, vec![saved.clone()]);
        (state.endpoint_secret_stores)(&saved.id)
            .unwrap()
            .delete_api_key()
            .unwrap();
        let cfg = state.save_custom_endpoint(moved.clone(), "sk-fake-b").unwrap();
        assert!(state.polisher_api_key(&stale).is_err());
        assert_eq!(cfg.custom_endpoints, vec![moved]);
        assert_eq!(test_key(id, "https://b.example.com/v1", "").unwrap(), "sk-fake-b");
    }

    #[tokio::test]
    async fn polishing_uses_the_selected_endpoint_and_its_own_key() {
        let reply = |_: &RecordedHttpRequest, _: &str| {
            MockResponse::json(200, r#"{"choices":[{"message":{"content":"교정"}}]}"#.to_string())
        };
        let (url_a, reqs_a) = spawn_mock_server(reply).await;
        let (url_b, reqs_b) = spawn_mock_server(reply).await;
        let dir = tempdir().expect("tempdir");
        let state = test_state(dir.path(), &AppConfig::default());
        state
            .save_custom_endpoint(endpoint("", &url_a), "sk-fake-a")
            .unwrap();
        let second = CustomEndpoint {
            model: "model-b".into(),
            ..endpoint("", &url_b)
        };
        let mut cfg = state.save_custom_endpoint(second, "sk-fake-b").unwrap();
        cfg.polisher_model = PolisherModel::Custom;
        cfg.selected_custom_endpoint_id = Some(cfg.custom_endpoints[1].id.clone());
        let request = || crate::providers::PolishRequest {
            raw_text: "원문".into(),
            mode: PolishMode::Light,
            model: PolisherModel::Custom,
            app_context: None,
            custom_vocabulary: vec![],
        };
        prepare_polisher(&state, &cfg, PolishMode::Light)
            .polish(request())
            .await
            .expect("polish");
        assert!(reqs_a.lock().unwrap().is_empty());
        let req = reqs_b.lock().unwrap().pop().unwrap();
        assert_eq!(req.headers["authorization"], "Bearer sk-fake-b");
        assert!(req.body.contains("\"model-b\""));

        cfg.selected_custom_endpoint_id = None;
        let err = prepare_polisher(&state, &cfg, PolishMode::Light)
            .polish(request())
            .await
            .expect_err("nothing selected");
        assert!(matches!(err, ProviderError::Setup(msg) if msg.contains("API 연결")));
    }

    #[tokio::test]
    async fn missing_polisher_key_still_types_the_raw_text() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig {
            polisher_model: PolisherModel::ClaudeHaiku55,
            ..AppConfig::default()
        };
        let state = test_state(dir.path(), &cfg);
        let err = prepare_polisher(&state, &cfg, PolishMode::Light)
            .polish(crate::providers::PolishRequest {
                raw_text: "원문".into(),
                mode: PolishMode::Light,
                model: cfg.polisher_model,
                app_context: None,
                custom_vocabulary: vec![],
            })
            .await
            .expect_err("no key");
        assert!(matches!(err, ProviderError::Setup(msg) if msg.contains("Anthropic")));
    }

    #[tokio::test]
    async fn sync_off_starts_no_server_and_creates_no_token() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig::default();
        let state = test_state(dir.path(), &cfg);
        state
            .apply_sync_setting(&cfg, || panic!("must not build the sync service"))
            .await
            .unwrap();
        assert!(state.sync_server.running_port().is_none());
        assert!(state.sync_token_store.get_api_key().unwrap().is_none());
        assert!(state.require_sync_enabled().is_err());

        let status = state.sync_status().unwrap();
        assert!(!status.enabled && !status.server_running && !status.tailscale.connected);
        // The CLI probe always reports something else, so this text shows it was skipped.
        assert_eq!(status.tailscale.detail, "동기화가 꺼져 있습니다.");
        assert!(status.token_masked.is_none());
    }

    #[test]
    fn only_records_from_another_device_count_as_paired() {
        let dir = tempdir().expect("tempdir");
        let store = UsageHistoryStore::new(dir.path().to_path_buf());
        assert!(!has_synced_records(&store));
        let sample: serde_json::Value = serde_json::from_str(include_str!(
            "../../../shared/fixtures/sync_payload_sample.v1.json"
        ))
        .unwrap();
        let events: Vec<UsageEvent> =
            serde_json::from_value(sample["usageEvents"].clone()).unwrap();
        let (own, synced): (Vec<_>, Vec<_>) =
            events.into_iter().partition(|e| e.platform == "windows");
        store.merge_usage_events(&own).unwrap();
        assert!(!has_synced_records(&store));
        assert!(!synced.is_empty());
        store.merge_usage_events(&synced).unwrap();
        assert!(has_synced_records(&store));
    }

    #[test]
    fn budget_write_failed_latch_blocks_subsequent_calls_until_cleared() {
        let dir = tempdir().expect("tempdir");
        let cfg = AppConfig::default();
        let state = test_state(dir.path(), &cfg);
        *state.budget_write_failed.lock().unwrap() = Some("disk full".into());

        let blocked = state.check_budget_fail_closed(&cfg, "2026-12");
        assert!(blocked.is_err());
        assert!(blocked.unwrap_err().contains("disk full"));

        *state.budget_write_failed.lock().unwrap() = None;
        assert!(state.check_budget_fail_closed(&cfg, "2026-12").is_ok());
    }
}
