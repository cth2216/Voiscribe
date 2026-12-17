use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{atomic_write, StorageError};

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

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
pub enum PolisherModel {
    #[default]
    #[serde(rename = "gemini-3.8-flash")]
    Gemini38Flash,
    #[serde(rename = "gemini-3.5-flash-lite")]
    Gemini35FlashLite,
}

impl PolisherModel {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Gemini38Flash => "gemini-3.8-flash",
            Self::Gemini35FlashLite => "gemini-3.5-flash-lite",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize, Default)]
#[serde(rename_all = "snake_case")]
pub enum PolishMode {
    Raw,
    #[default]
    Light,
    Coding,
    Formal,
}

impl PolishMode {
    pub fn as_str(&self) -> &'static str {
        match self {
            Self::Raw => "raw",
            Self::Light => "light",
            Self::Coding => "coding",
            Self::Formal => "formal",
        }
    }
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

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    #[serde(default)]
    pub polisher_model: PolisherModel,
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
            polisher_model: PolisherModel::default(),
            polish_mode: PolishMode::default(),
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
        if self.device_id.trim().is_empty() {
            self.device_id = default_device_id();
        } else {
            self.device_id = self.device_id.trim().to_string();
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
        if !self.path.exists() {
            let cfg = AppConfig::default();
            let _ = self.save(&cfg);
            return Ok(cfg);
        }
        let raw = fs::read_to_string(&self.path)?;
        let parsed: AppConfig = serde_json::from_str(&raw)?;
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
