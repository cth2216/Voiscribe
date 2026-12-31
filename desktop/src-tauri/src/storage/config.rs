use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{atomic_write, CredentialSlot, StorageError};

pub const MIN_RECORDING_SECS: u32 = 30;
pub const MAX_RECORDING_SECS: u32 = 600;
pub const DEFAULT_RECORDING_SECS: u32 = 180;
pub const DEFAULT_HOTKEY: &str = "Ctrl+Shift+Space";
pub const DEFAULT_MONTHLY_BUDGET_USD: f64 = 10.0;
pub const MIN_MONTHLY_BUDGET_USD: f64 = 1.0;
pub const MAX_MONTHLY_BUDGET_USD: f64 = 500.0;
pub const DEFAULT_BUDGET_WARN_PERCENT: u8 = 80;
pub const DEFAULT_SYNC_PORT: u16 = 18420;
pub const MIN_SYNC_PORT: u16 = 1024;
/// Absent from v1 files, so its absence is what triggers the v1 migration.
pub const CONFIG_VERSION: u32 = 2;
pub const DEFAULT_LOCAL_MODEL_ID: &str = "tinyasr-ko";
/// Profile made from the single custom server that earlier v2 builds stored.
pub const LEGACY_CUSTOM_ENDPOINT_ID: &str = "legacy-custom";
pub const DEFAULT_CALLS_PER_MINUTE: u32 = 10;
pub const DEFAULT_CALLS_PER_DAY: u32 = 200;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum SttBackend {
    #[default]
    Local,
    Api,
}

/// Serialized names double as pricing table keys.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum SttApiModel {
    #[default]
    #[serde(rename = "gemini-transcribe-1")]
    GeminiTranscribe1,
    #[serde(rename = "groq/whisper-large-v3-turbo")]
    GroqWhisperLargeV3Turbo,
    #[serde(rename = "openai/gpt-transcribe")]
    OpenAiGptTranscribe,
    #[serde(rename = "openai/gpt-4o-mini-transcribe")]
    OpenAiGpt4oMiniTranscribe,
    #[serde(rename = "openai/whisper-1")]
    OpenAiWhisper1,
}

impl SttApiModel {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::GeminiTranscribe1 => "gemini-transcribe-1",
            Self::GroqWhisperLargeV3Turbo => "groq/whisper-large-v3-turbo",
            Self::OpenAiGptTranscribe => "openai/gpt-transcribe",
            Self::OpenAiGpt4oMiniTranscribe => "openai/gpt-4o-mini-transcribe",
            Self::OpenAiWhisper1 => "openai/whisper-1",
        }
    }

    pub fn credential_slot(&self) -> CredentialSlot {
        match self {
            Self::GeminiTranscribe1 => CredentialSlot::Gemini,
            Self::GroqWhisperLargeV3Turbo => CredentialSlot::Groq,
            _ => CredentialSlot::OpenAi,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum PolisherModel {
    #[serde(rename = "gemini-3.8-flash")]
    Gemini38Flash,
    #[default]
    #[serde(rename = "gemini-3.5-flash-lite")]
    Gemini35FlashLite,
    #[serde(rename = "openai/gpt-6-luna")]
    OpenAiGpt6Luna,
    #[serde(rename = "anthropic/claude-haiku-5-5")]
    ClaudeHaiku55,
    #[serde(rename = "anthropic/claude-sonnet-5-6")]
    ClaudeSonnet56,
    /// The `custom_endpoints` profile named by `selected_custom_endpoint_id`.
    #[serde(rename = "custom")]
    Custom,
}

impl PolisherModel {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Gemini38Flash => "gemini-3.8-flash",
            Self::Gemini35FlashLite => "gemini-3.5-flash-lite",
            Self::OpenAiGpt6Luna => "openai/gpt-6-luna",
            Self::ClaudeHaiku55 => "anthropic/claude-haiku-5-5",
            Self::ClaudeSonnet56 => "anthropic/claude-sonnet-5-6",
            Self::Custom => "custom",
        }
    }

    pub fn credential_slot(&self) -> CredentialSlot {
        match self {
            Self::Gemini38Flash | Self::Gemini35FlashLite => CredentialSlot::Gemini,
            Self::OpenAiGpt6Luna => CredentialSlot::OpenAi,
            Self::ClaudeHaiku55 | Self::ClaudeSonnet56 => CredentialSlot::Anthropic,
            Self::Custom => CredentialSlot::CustomPolisher,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum PolishMode {
    Raw,
    Auto,
    #[default]
    Light,
    Coding,
    Formal,
}

impl PolishMode {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Raw => "raw",
            Self::Auto => "auto",
            Self::Light => "light",
            Self::Coding => "coding",
            Self::Formal => "formal",
        }
    }
}

/// How much the polisher model may think. `Default` sends no reasoning parameter at all.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum ReasoningLevel {
    #[default]
    Default,
    Minimal,
    Low,
    Medium,
    High,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum InputMethod {
    #[default]
    DirectTyping,
    ClipboardPaste,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum TerminalPasteMode {
    CtrlV,
    #[default]
    CtrlShiftV,
    ShiftInsert,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum TriggerMode {
    #[default]
    Toggle,
    PushToTalk,
    Both,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppRule {
    pub id: String,
    pub process_name: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub title_contains: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub polish_mode: Option<PolishMode>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub paste_mode: Option<TerminalPasteMode>,
}

impl AppRule {
    pub fn matches(&self, process_name: Option<&str>, window_title: Option<&str>) -> bool {
        let Some(proc) = process_name else {
            return false;
        };
        if !proc.eq_ignore_ascii_case(self.process_name.trim()) {
            return false;
        }
        match self
            .title_contains
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
        {
            None => true,
            Some(needle) => window_title
                .map(|title| title.to_lowercase().contains(&needle.to_lowercase()))
                .unwrap_or(false),
        }
    }

    pub fn has_title_filter(&self) -> bool {
        self.title_contains
            .as_deref()
            .map(|s| !s.trim().is_empty())
            .unwrap_or(false)
    }
}

pub fn default_app_rules() -> Vec<AppRule> {
    vec![
        AppRule {
            id: "preset-orca".into(),
            process_name: "orca.exe".into(),
            title_contains: None,
            polish_mode: Some(PolishMode::Coding),
            paste_mode: None,
        },
        AppRule {
            id: "preset-antigravity".into(),
            process_name: "Antigravity.exe".into(),
            title_contains: None,
            polish_mode: Some(PolishMode::Coding),
            paste_mode: None,
        },
        AppRule {
            id: "preset-windows-terminal".into(),
            process_name: "WindowsTerminal.exe".into(),
            title_contains: None,
            polish_mode: Some(PolishMode::Coding),
            paste_mode: Some(TerminalPasteMode::CtrlShiftV),
        },
        AppRule {
            id: "preset-vscode".into(),
            process_name: "Code.exe".into(),
            title_contains: None,
            polish_mode: Some(PolishMode::Coding),
            paste_mode: None,
        },
        AppRule {
            id: "preset-chrome-gmail".into(),
            process_name: "chrome.exe".into(),
            title_contains: Some("Gmail".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-chrome-outlook".into(),
            process_name: "chrome.exe".into(),
            title_contains: Some("Outlook".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-edge-gmail".into(),
            process_name: "msedge.exe".into(),
            title_contains: Some("Gmail".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-edge-outlook".into(),
            process_name: "msedge.exe".into(),
            title_contains: Some("Outlook".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-firefox-gmail".into(),
            process_name: "firefox.exe".into(),
            title_contains: Some("Gmail".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-firefox-outlook".into(),
            process_name: "firefox.exe".into(),
            title_contains: Some("Outlook".into()),
            polish_mode: Some(PolishMode::Formal),
            paste_mode: None,
        },
        AppRule {
            id: "preset-mintty".into(),
            process_name: "mintty.exe".into(),
            title_contains: None,
            polish_mode: None,
            paste_mode: Some(TerminalPasteMode::ShiftInsert),
        },
        AppRule {
            id: "preset-wezterm".into(),
            process_name: "wezterm-gui.exe".into(),
            title_contains: None,
            polish_mode: None,
            paste_mode: Some(TerminalPasteMode::CtrlShiftV),
        },
        AppRule {
            id: "preset-alacritty".into(),
            process_name: "alacritty.exe".into(),
            title_contains: None,
            polish_mode: None,
            paste_mode: Some(TerminalPasteMode::CtrlShiftV),
        },
    ]
}

/// One user-named OpenAI-compatible server. Its API key lives in the credential store under `id`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CustomEndpoint {
    #[serde(default)]
    pub id: String,
    pub name: String,
    pub base_url: String,
    #[serde(default)]
    pub model: String,
}

impl CustomEndpoint {
    pub fn trimmed(self) -> Self {
        Self {
            id: self.id,
            name: self.name.trim().to_string(),
            base_url: self.base_url.trim().trim_end_matches('/').to_string(),
            model: self.model.trim().to_string(),
        }
    }
}

/// IDs become credential names, so only `[a-z0-9_-]` is accepted.
pub fn is_safe_endpoint_id(id: &str) -> bool {
    (1..=64).contains(&id.len())
        && id
            .bytes()
            .all(|b| matches!(b, b'a'..=b'z' | b'0'..=b'9' | b'_' | b'-'))
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    #[serde(default)]
    pub config_version: u32,
    #[serde(default)]
    pub stt_backend: SttBackend,
    #[serde(default)]
    pub stt_api_model: SttApiModel,
    /// Changed only by installing a model, never through `update_config`.
    #[serde(default = "default_local_model_id")]
    pub local_model_id: String,
    /// Changed only by the custom endpoint commands, never through `update_config`.
    #[serde(default)]
    pub custom_endpoints: Vec<CustomEndpoint>,
    #[serde(default)]
    pub selected_custom_endpoint_id: Option<String>,
    /// Read only to migrate the former single custom server; `sanitized` empties it.
    #[serde(default, skip_serializing)]
    pub custom_polisher_base_url: String,
    #[serde(default, skip_serializing)]
    pub custom_polisher_model: String,
    #[serde(default)]
    pub sync_enabled: bool,
    #[serde(default)]
    pub autostart_enabled: bool,
    #[serde(default = "default_calls_per_minute")]
    pub calls_per_minute_limit: u32,
    #[serde(default = "default_calls_per_day")]
    pub calls_per_day_limit: u32,
    #[serde(default)]
    pub polisher_model: PolisherModel,
    #[serde(default)]
    pub polish_reasoning_level: ReasoningLevel,
    #[serde(default)]
    pub polish_mode: PolishMode,
    #[serde(default = "default_hotkey")]
    pub hotkey: String,
    #[serde(default)]
    pub trigger_mode: TriggerMode,
    #[serde(default = "default_max_recording_secs")]
    pub max_recording_secs: u32,
    #[serde(default)]
    pub input_method: InputMethod,
    #[serde(default)]
    pub terminal_paste_mode: TerminalPasteMode,
    #[serde(default)]
    pub app_rules_enabled: bool,
    #[serde(default = "default_app_rules")]
    pub app_rules: Vec<AppRule>,
    #[serde(default = "default_save_history")]
    pub save_history: bool,
    #[serde(default = "default_monthly_budget_usd")]
    pub monthly_budget_usd: f64,
    #[serde(default = "default_budget_warn_percent")]
    pub budget_warn_percent: u8,
    #[serde(default = "default_sync_port")]
    pub sync_port: u16,
    #[serde(default = "default_sync_history")]
    pub sync_history: bool,
    #[serde(default)]
    pub allow_remote_qr: bool,
    #[serde(default = "default_device_id")]
    pub device_id: String,
    #[serde(default = "default_vad_auto_stop_enabled")]
    pub vad_auto_stop_enabled: bool,
    #[serde(default = "default_vad_silence_secs")]
    pub vad_silence_secs: f32,
    #[serde(default)]
    pub selected_mic_device: Option<String>,
}

fn default_local_model_id() -> String {
    DEFAULT_LOCAL_MODEL_ID.to_string()
}

fn default_calls_per_minute() -> u32 {
    DEFAULT_CALLS_PER_MINUTE
}

fn default_calls_per_day() -> u32 {
    DEFAULT_CALLS_PER_DAY
}

fn default_hotkey() -> String {
    DEFAULT_HOTKEY.to_string()
}

fn default_max_recording_secs() -> u32 {
    DEFAULT_RECORDING_SECS
}

fn default_save_history() -> bool {
    true
}

fn default_monthly_budget_usd() -> f64 {
    DEFAULT_MONTHLY_BUDGET_USD
}

fn default_budget_warn_percent() -> u8 {
    DEFAULT_BUDGET_WARN_PERCENT
}

fn default_sync_port() -> u16 {
    DEFAULT_SYNC_PORT
}

fn default_sync_history() -> bool {
    true
}

const MAX_DEVICE_ID_LEN: usize = 64;

fn default_device_id() -> String {
    Uuid::new_v4().to_string()
}

fn default_vad_auto_stop_enabled() -> bool {
    true
}

fn default_vad_silence_secs() -> f32 {
    1.8
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            config_version: CONFIG_VERSION,
            stt_backend: SttBackend::default(),
            stt_api_model: SttApiModel::default(),
            local_model_id: default_local_model_id(),
            custom_endpoints: Vec::new(),
            selected_custom_endpoint_id: None,
            custom_polisher_base_url: String::new(),
            custom_polisher_model: String::new(),
            sync_enabled: false,
            autostart_enabled: false,
            calls_per_minute_limit: DEFAULT_CALLS_PER_MINUTE,
            calls_per_day_limit: DEFAULT_CALLS_PER_DAY,
            polisher_model: PolisherModel::default(),
            polish_reasoning_level: ReasoningLevel::default(),
            polish_mode: PolishMode::Raw,
            hotkey: default_hotkey(),
            trigger_mode: TriggerMode::default(),
            max_recording_secs: default_max_recording_secs(),
            input_method: InputMethod::default(),
            terminal_paste_mode: TerminalPasteMode::default(),
            app_rules_enabled: false,
            app_rules: default_app_rules(),
            save_history: default_save_history(),
            monthly_budget_usd: default_monthly_budget_usd(),
            budget_warn_percent: default_budget_warn_percent(),
            sync_port: default_sync_port(),
            sync_history: default_sync_history(),
            allow_remote_qr: false,
            device_id: default_device_id(),
            vad_auto_stop_enabled: default_vad_auto_stop_enabled(),
            vad_silence_secs: default_vad_silence_secs(),
            selected_mic_device: None,
        }
    }
}

impl AppConfig {
    pub fn sanitized(mut self) -> Self {
        self.config_version = CONFIG_VERSION;
        if self.local_model_id.trim().is_empty() {
            self.local_model_id = default_local_model_id();
        }
        let legacy = CustomEndpoint {
            id: LEGACY_CUSTOM_ENDPOINT_ID.to_string(),
            name: "커스텀".to_string(),
            base_url: std::mem::take(&mut self.custom_polisher_base_url),
            model: std::mem::take(&mut self.custom_polisher_model),
        }
        .trimmed();
        if self.custom_endpoints.is_empty() && !legacy.base_url.is_empty() {
            self.selected_custom_endpoint_id = Some(legacy.id.clone());
            self.custom_endpoints.push(legacy);
        }
        let mut seen = std::collections::HashSet::new();
        self.custom_endpoints
            .retain(|e| is_safe_endpoint_id(&e.id) && seen.insert(e.id.clone()));
        // Never falls back to another profile: the transcript must not reach a server nobody picked.
        if self.selected_custom_endpoint().is_none() {
            self.selected_custom_endpoint_id = None;
        }
        self.calls_per_minute_limit = self.calls_per_minute_limit.clamp(1, 60);
        self.calls_per_day_limit = self.calls_per_day_limit.clamp(1, 5_000);
        self.max_recording_secs = self
            .max_recording_secs
            .clamp(MIN_RECORDING_SECS, MAX_RECORDING_SECS);
        if self.hotkey.trim().is_empty() {
            self.hotkey = default_hotkey();
        } else {
            self.hotkey = self.hotkey.trim().to_string();
        }
        if !self.monthly_budget_usd.is_finite() {
            self.monthly_budget_usd = DEFAULT_MONTHLY_BUDGET_USD;
        } else {
            self.monthly_budget_usd = self
                .monthly_budget_usd
                .clamp(MIN_MONTHLY_BUDGET_USD, MAX_MONTHLY_BUDGET_USD);
        }
        self.budget_warn_percent = self.budget_warn_percent.clamp(10, 99);
        if self.sync_port < MIN_SYNC_PORT {
            self.sync_port = DEFAULT_SYNC_PORT;
        }
        // Filtered, not regenerated: `load` does not save, so a fresh id would change on every start.
        self.device_id = self
            .device_id
            .chars()
            .filter(|c| c.is_ascii_alphanumeric() || matches!(c, '.' | '_' | '-'))
            .take(MAX_DEVICE_ID_LEN)
            .collect();
        if self.device_id.is_empty() {
            self.device_id = default_device_id();
        }
        if !self.vad_silence_secs.is_finite() {
            self.vad_silence_secs = default_vad_silence_secs();
        } else {
            self.vad_silence_secs = self.vad_silence_secs.clamp(0.8, 5.0);
        }
        self.selected_mic_device = self
            .selected_mic_device
            .and_then(|s| {
                let t = s.trim().to_string();
                if t.is_empty() { None } else { Some(t) }
            });
        self.app_rules = self
            .app_rules
            .into_iter()
            .filter_map(|mut rule| {
                let proc_trimmed = rule.process_name.trim().to_string();
                if proc_trimmed.is_empty() {
                    return None;
                }
                rule.process_name = proc_trimmed;
                if rule.id.trim().is_empty() {
                    rule.id = Uuid::new_v4().to_string();
                } else {
                    rule.id = rule.id.trim().to_string();
                }
                rule.title_contains = rule
                    .title_contains
                    .map(|t| t.trim().to_string())
                    .filter(|t| !t.is_empty());
                Some(rule)
            })
            .collect();
        self
    }

    pub fn selected_custom_endpoint(&self) -> Option<&CustomEndpoint> {
        let id = self.selected_custom_endpoint_id.as_deref()?;
        self.custom_endpoints.iter().find(|e| e.id == id)
    }

    /// Resolves the effective polish mode for the captured foreground window.
    /// When `app_rules_enabled == false`, always returns the user's selected `polish_mode`.
    pub fn resolve_polish_mode(
        &self,
        process_name: Option<&str>,
        window_title: Option<&str>,
    ) -> PolishMode {
        if !self.app_rules_enabled {
            return self.polish_mode;
        }
        // Prefer more specific rules (with title_contains) over process-only rules
        if let Some(rule) = self
            .app_rules
            .iter()
            .find(|r| r.has_title_filter() && r.polish_mode.is_some() && r.matches(process_name, window_title))
        {
            if let Some(mode) = rule.polish_mode {
                return mode;
            }
        }
        if let Some(rule) = self
            .app_rules
            .iter()
            .find(|r| !r.has_title_filter() && r.polish_mode.is_some() && r.matches(process_name, window_title))
        {
            if let Some(mode) = rule.polish_mode {
                return mode;
            }
        }
        self.polish_mode
    }

    /// Resolves per-app paste mode override.
    /// Consistent with `app_rules_enabled`: returns `None` whenever `app_rules_enabled == false`,
    /// falling back cleanly to the global `terminal_paste_mode`.
    pub fn resolve_paste_mode_override(
        &self,
        process_name: Option<&str>,
        window_title: Option<&str>,
    ) -> Option<TerminalPasteMode> {
        if !self.app_rules_enabled {
            return None;
        }
        if let Some(rule) = self
            .app_rules
            .iter()
            .find(|r| r.has_title_filter() && r.paste_mode.is_some() && r.matches(process_name, window_title))
        {
            return rule.paste_mode;
        }
        self.app_rules
            .iter()
            .find(|r| !r.has_title_filter() && r.paste_mode.is_some() && r.matches(process_name, window_title))
            .and_then(|r| r.paste_mode)
    }
}

/// What an existing v1 install was using, needed only while migrating its config.
#[derive(Debug, Clone, Copy, Default)]
pub struct V1Install {
    pub has_gemini_key: bool,
    pub was_paired: bool,
}

#[derive(Debug, Clone)]
pub struct ConfigStore {
    path: PathBuf,
}

impl ConfigStore {
    pub fn new(path: PathBuf) -> Self {
        Self { path }
    }

    pub fn default_location() -> Result<Self, StorageError> {
        let base = dirs::config_dir().ok_or_else(|| {
            StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::NotFound,
                "APPDATA 경로를 찾을 수 없습니다",
            ))
        })?;
        Ok(Self::new(base.join("voiscribe").join("config.json")))
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn load(&self) -> Result<AppConfig, StorageError> {
        self.load_or_migrate(V1Install::default)
    }

    /// `v1_install` runs only when the file predates `configVersion`.
    pub fn load_or_migrate(
        &self,
        v1_install: impl FnOnce() -> V1Install,
    ) -> Result<AppConfig, StorageError> {
        if !self.path.exists() {
            let cfg = AppConfig::default();
            let _ = self.save(&cfg);
            return Ok(cfg);
        }
        let raw = fs::read_to_string(&self.path)?;
        let mut parsed: AppConfig = serde_json::from_str(&raw)?;
        if parsed.config_version == 0 {
            let v1 = v1_install();
            if v1.has_gemini_key {
                parsed.stt_backend = SttBackend::Api;
                parsed.stt_api_model = SttApiModel::GeminiTranscribe1;
            } else {
                // Never worked without a key, so it starts on the free v2 defaults.
                parsed.polish_mode = PolishMode::Raw;
            }
            parsed.sync_enabled = v1.was_paired;
            return self.save(&parsed);
        }
        Ok(parsed.sanitized())
    }

    pub fn save(&self, config: &AppConfig) -> Result<AppConfig, StorageError> {
        let sanitized = config.clone().sanitized();
        let json = serde_json::to_string_pretty(&sanitized)?;
        atomic_write(&self.path, json.as_bytes())?;
        Ok(sanitized)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn config_roundtrip_and_clamping() {
        let dir = tempdir().expect("tempdir");
        let store = ConfigStore::new(dir.path().join("voiscribe").join("config.json"));

        let initial = store.load().expect("default load");
        assert!(!initial.app_rules_enabled);
        assert!(initial.save_history);
        assert_eq!(initial.trigger_mode, TriggerMode::Toggle);
        assert_eq!(initial.input_method, InputMethod::DirectTyping);
        assert!((initial.monthly_budget_usd - 10.0).abs() < 1e-9);
        assert_eq!(initial.budget_warn_percent, 80);
        assert_eq!(initial.sync_port, 18420);
        assert!(!initial.allow_remote_qr);
        assert!(!initial.device_id.is_empty());

        let cfg = AppConfig {
            polisher_model: PolisherModel::Gemini35FlashLite,
            polish_mode: PolishMode::Coding,
            hotkey: "Alt+Shift+V".into(),
            trigger_mode: TriggerMode::Both,
            max_recording_secs: 9999,
            terminal_paste_mode: TerminalPasteMode::ShiftInsert,
            monthly_budget_usd: 9999.0,
            sync_port: 80,
            device_id: initial.device_id.clone(),
            ..Default::default()
        };
        let saved = store.save(&cfg).expect("save");
        assert_eq!(saved.max_recording_secs, MAX_RECORDING_SECS);
        assert!((saved.monthly_budget_usd - MAX_MONTHLY_BUDGET_USD).abs() < 1e-9);
        assert_eq!(saved.sync_port, DEFAULT_SYNC_PORT);

        let loaded = store.load().expect("reload");
        assert_eq!(loaded, saved);

        let raw = fs::read_to_string(store.path()).expect("read raw");
        assert!(!raw.contains("apiKey"));
        assert!(!raw.contains("api_key"));
    }

    #[test]
    fn device_id_keeps_only_safe_characters() {
        let sanitize = |id: &str| {
            AppConfig {
                device_id: id.into(),
                ..Default::default()
            }
            .sanitized()
            .device_id
        };
        assert_eq!(sanitize(" Win_vivo-1.a "), "Win_vivo-1.a");
        assert_eq!(sanitize("n1&host=100.64.9.9"), "n1host100.64.9.9");
        assert_eq!(sanitize(&"a".repeat(100)), "a".repeat(64));
        assert!(!sanitize("&=한글").is_empty());
        let uuid = default_device_id();
        assert_eq!(sanitize(&uuid), uuid);
    }

    #[test]
    fn new_install_defaults_are_free_and_offline() {
        let dir = tempdir().expect("tempdir");
        let store = ConfigStore::new(dir.path().join("config.json"));
        let cfg = store
            .load_or_migrate(|| panic!("a new install must not migrate"))
            .expect("load");
        assert_eq!(cfg.stt_backend, SttBackend::Local);
        assert_eq!(cfg.local_model_id, "tinyasr-ko");
        assert_eq!(cfg.polish_mode, PolishMode::Raw);
        assert_eq!(cfg.polisher_model, PolisherModel::Gemini35FlashLite);
        assert_eq!(cfg.polish_reasoning_level, ReasoningLevel::Default);
        assert!(!cfg.sync_enabled);
        assert!(!cfg.autostart_enabled);
        assert_eq!(cfg.calls_per_minute_limit, 10);
        assert_eq!(cfg.calls_per_day_limit, 200);
    }

    #[test]
    fn v1_config_migrates_once_and_keeps_existing_behaviour() {
        let v1_json = r#"{"polisherModel":"gemini-3.5-flash-lite","polishMode":"coding","hotkey":"F9"}"#;
        let cases = [
            (true, true, SttBackend::Api, PolishMode::Coding),
            (true, false, SttBackend::Api, PolishMode::Coding),
            (false, false, SttBackend::Local, PolishMode::Raw),
        ];
        for (has_gemini_key, was_paired, backend, mode) in cases {
            let dir = tempdir().expect("tempdir");
            let store = ConfigStore::new(dir.path().join("config.json"));
            fs::write(store.path(), v1_json).unwrap();
            let cfg = store
                .load_or_migrate(|| V1Install {
                    has_gemini_key,
                    was_paired,
                })
                .expect("migrate");
            assert_eq!(cfg.stt_backend, backend);
            assert_eq!(cfg.stt_api_model, SttApiModel::GeminiTranscribe1);
            assert_eq!(cfg.polish_mode, mode);
            assert_eq!(cfg.sync_enabled, was_paired);
            assert_eq!(cfg.hotkey, "F9");
            assert_eq!(cfg.polisher_model, PolisherModel::Gemini35FlashLite);

            let again = store
                .load_or_migrate(|| panic!("must migrate only once"))
                .expect("reload");
            assert_eq!(again, cfg);
        }

        // v1 defaulted a missing polishMode to light, so an upgrade keeps that.
        let dir = tempdir().expect("tempdir");
        let store = ConfigStore::new(dir.path().join("config.json"));
        fs::write(store.path(), "{}").unwrap();
        let cfg = store
            .load_or_migrate(|| V1Install {
                has_gemini_key: true,
                was_paired: false,
            })
            .expect("migrate");
        assert_eq!(cfg.polish_mode, PolishMode::Light);
    }

    #[test]
    fn v2_0_config_keeps_its_models_and_gets_the_default_reasoning_level() {
        let dir = tempdir().expect("tempdir");
        let store = ConfigStore::new(dir.path().join("config.json"));
        for (polisher, stt) in [
            ("gemini-3.8-flash", "openai/gpt-4o-mini-transcribe"),
            ("anthropic/claude-sonnet-5-6", "openai/whisper-1"),
        ] {
            fs::write(
                store.path(),
                format!(
                    r#"{{"configVersion":2,"sttBackend":"api","sttApiModel":"{stt}","polisherModel":"{polisher}","polishMode":"formal"}}"#
                ),
            )
            .unwrap();
            let cfg = store.load().expect("load");
            assert_eq!(cfg.polisher_model.as_str(), polisher);
            assert_eq!(cfg.stt_api_model.as_str(), stt);
            assert_eq!(cfg.polish_mode, PolishMode::Formal);
            assert_eq!(cfg.polish_reasoning_level, ReasoningLevel::Default);
        }
    }

    #[test]
    fn auto_mode_and_reasoning_levels_use_their_wire_names_and_roundtrip() {
        assert_eq!(PolishMode::Auto.as_str(), "auto");
        for (level, name) in [
            (ReasoningLevel::Default, "default"),
            (ReasoningLevel::Minimal, "minimal"),
            (ReasoningLevel::Low, "low"),
            (ReasoningLevel::Medium, "medium"),
            (ReasoningLevel::High, "high"),
        ] {
            let cfg = AppConfig {
                polish_mode: PolishMode::Auto,
                polish_reasoning_level: level,
                ..Default::default()
            };
            let json = serde_json::to_value(&cfg).unwrap();
            assert_eq!(json["polishMode"], "auto");
            assert_eq!(json["polishReasoningLevel"], name);
            assert_eq!(serde_json::from_value::<AppConfig>(json).unwrap(), cfg);
        }
    }

    #[test]
    fn single_custom_server_becomes_the_first_profile_only_once() {
        let dir = tempdir().expect("tempdir");
        let store = ConfigStore::new(dir.path().join("config.json"));
        fs::write(
            store.path(),
            r#"{"configVersion":2,"polisherModel":"custom","customPolisherBaseUrl":"http://localhost:11434/v1/","customPolisherModel":"qwen3:8b"}"#,
        )
        .unwrap();
        let mut cfg = store.load().expect("migrate");
        assert_eq!(cfg.polisher_model, PolisherModel::Custom);
        assert_eq!(
            cfg.selected_custom_endpoint(),
            Some(&CustomEndpoint {
                id: "legacy-custom".into(),
                name: "커스텀".into(),
                base_url: "http://localhost:11434/v1".into(),
                model: "qwen3:8b".into(),
            })
        );
        assert_eq!(store.save(&cfg).unwrap(), cfg);
        assert_eq!(store.load().unwrap(), cfg);

        cfg.custom_endpoints.clear();
        store.save(&cfg).unwrap();
        let emptied = store.load().unwrap();
        assert!(emptied.custom_endpoints.is_empty());
        assert_eq!(emptied.selected_custom_endpoint_id, None);
    }

    #[test]
    fn unsafe_or_duplicate_endpoint_ids_are_dropped() {
        let endpoint = |id: &str| CustomEndpoint {
            id: id.into(),
            name: "서버".into(),
            base_url: "https://llm.example.com/v1".into(),
            model: "m".into(),
        };
        let cfg = AppConfig {
            custom_endpoints: ["ok_1-a", "ok_1-a", "../x", "UPPER", ""].map(endpoint).to_vec(),
            selected_custom_endpoint_id: Some("../x".into()),
            ..Default::default()
        }
        .sanitized();
        assert_eq!(cfg.custom_endpoints, vec![endpoint("ok_1-a")]);
        assert_eq!(cfg.selected_custom_endpoint_id, None);
        assert!(!is_safe_endpoint_id(&"a".repeat(65)));
        assert!(is_safe_endpoint_id(&Uuid::new_v4().to_string()));
    }

    #[test]
    fn serialized_model_ids_match_as_str() {
        for m in [
            SttApiModel::GeminiTranscribe1,
            SttApiModel::GroqWhisperLargeV3Turbo,
            SttApiModel::OpenAiGptTranscribe,
            SttApiModel::OpenAiGpt4oMiniTranscribe,
            SttApiModel::OpenAiWhisper1,
        ] {
            assert_eq!(serde_json::to_value(m).unwrap(), m.as_str());
        }
        for m in [
            PolisherModel::Gemini38Flash,
            PolisherModel::Gemini35FlashLite,
            PolisherModel::OpenAiGpt6Luna,
            PolisherModel::ClaudeHaiku55,
            PolisherModel::ClaudeSonnet56,
            PolisherModel::Custom,
        ] {
            assert_eq!(serde_json::to_value(m).unwrap(), m.as_str());
        }
    }

    #[test]
    fn app_rules_respect_default_off_and_match_presets_when_enabled() {
        let mut cfg = AppConfig {
            polish_mode: PolishMode::Light,
            ..Default::default()
        };
        assert!(!cfg.app_rules_enabled);

        // When OFF, always returns user's selected polish_mode
        assert_eq!(
            cfg.resolve_polish_mode(Some("orca.exe"), Some("Orca IDE")),
            PolishMode::Light
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("chrome.exe"), Some("Inbox - Gmail")),
            PolishMode::Light
        );

        // When OFF, neither per-app polish mode nor per-app paste override applies
        assert_eq!(
            cfg.resolve_paste_mode_override(Some("mintty.exe"), None),
            None
        );
        assert_eq!(
            cfg.resolve_paste_mode_override(Some("WindowsTerminal.exe"), None),
            None
        );

        // When ON, preset rules (both polish mode and paste override) apply
        cfg.app_rules_enabled = true;
        assert_eq!(
            cfg.resolve_paste_mode_override(Some("mintty.exe"), None),
            Some(TerminalPasteMode::ShiftInsert)
        );
        assert_eq!(
            cfg.resolve_paste_mode_override(Some("WindowsTerminal.exe"), None),
            Some(TerminalPasteMode::CtrlShiftV)
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("orca.exe"), None),
            PolishMode::Coding
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("Antigravity.exe"), None),
            PolishMode::Coding
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("Code.exe"), Some("main.rs")),
            PolishMode::Coding
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("chrome.exe"), Some("받은편지함 - Gmail - Chrome")),
            PolishMode::Formal
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("msedge.exe"), Some("Mail - Outlook")),
            PolishMode::Formal
        );
        assert_eq!(
            cfg.resolve_polish_mode(Some("chrome.exe"), Some("YouTube")),
            PolishMode::Light
        );
    }

    #[test]
    fn input_method_defaults_to_direct_typing_when_missing_and_roundtrips() {
        // Legacy config.json without inputMethod field deserializes safely to DirectTyping
        let legacy_json = r#"{
            "polisherModel": "gemini-3.8-flash",
            "polishMode": "light",
            "hotkey": "Ctrl+Shift+Space"
        }"#;
        let parsed: AppConfig = serde_json::from_str(legacy_json).expect("legacy json");
        assert_eq!(parsed.input_method, InputMethod::DirectTyping);

        // Explicit clipboard_paste roundtrip
        let mut cfg = AppConfig::default();
        assert_eq!(cfg.input_method, InputMethod::DirectTyping);
        cfg.input_method = InputMethod::ClipboardPaste;
        let json = serde_json::to_string(&cfg).expect("serialize");
        assert!(json.contains(r#""inputMethod":"clipboard_paste""#));
        let reloaded: AppConfig = serde_json::from_str(&json).expect("deserialize");
        assert_eq!(reloaded.input_method, InputMethod::ClipboardPaste);

        // Direct typing serialization check
        let direct_json = serde_json::to_string(&AppConfig::default()).expect("serialize default");
        assert!(direct_json.contains(r#""inputMethod":"direct_typing""#));
    }
}
