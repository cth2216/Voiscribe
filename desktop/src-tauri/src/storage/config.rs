use std::fs;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

use super::StorageError;

pub const MIN_RECORDING_SECS: u32 = 30;
pub const MAX_RECORDING_SECS: u32 = 600;
pub const DEFAULT_RECORDING_SECS: u32 = 180;
pub const DEFAULT_HOTKEY: &str = "Ctrl+Shift+Space";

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
pub enum TerminalPasteMode {
    CtrlV,
    #[default]
    CtrlShiftV,
    ShiftInsert,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AppConfig {
    #[serde(default)]
    pub polisher_model: PolisherModel,
    #[serde(default)]
    pub polish_mode: PolishMode,
    #[serde(default = "default_hotkey")]
    pub hotkey: String,
    #[serde(default = "default_max_recording_secs")]
    pub max_recording_secs: u32,
    #[serde(default)]
    pub terminal_paste_mode: TerminalPasteMode,
}

fn default_hotkey() -> String {
    DEFAULT_HOTKEY.to_string()
}

fn default_max_recording_secs() -> u32 {
    DEFAULT_RECORDING_SECS
}

impl Default for AppConfig {
    fn default() -> Self {
        Self {
            polisher_model: PolisherModel::default(),
            polish_mode: PolishMode::default(),
            hotkey: default_hotkey(),
            max_recording_secs: default_max_recording_secs(),
            terminal_paste_mode: TerminalPasteMode::default(),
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
        self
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
            return Ok(AppConfig::default());
        }
        let raw = fs::read_to_string(&self.path)?;
        let parsed: AppConfig = serde_json::from_str(&raw)?;
        Ok(parsed.sanitized())
    }

    pub fn save(&self, config: &AppConfig) -> Result<AppConfig, StorageError> {
        let sanitized = config.clone().sanitized();
        if let Some(parent) = self.path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(&sanitized)?;
        fs::write(&self.path, json)?;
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

        assert_eq!(store.load().expect("default load"), AppConfig::default());

        let cfg = AppConfig {
            polisher_model: PolisherModel::Gemini35FlashLite,
            polish_mode: PolishMode::Coding,
            hotkey: "Alt+Shift+V".into(),
            max_recording_secs: 9999,
            terminal_paste_mode: TerminalPasteMode::ShiftInsert,
        };
        let saved = store.save(&cfg).expect("save");
        assert_eq!(saved.max_recording_secs, MAX_RECORDING_SECS);

        let loaded = store.load().expect("reload");
        assert_eq!(loaded, saved);

        let raw = fs::read_to_string(store.path()).expect("read raw");
        assert!(!raw.contains("apiKey"));
        assert!(!raw.contains("api_key"));
    }
}
