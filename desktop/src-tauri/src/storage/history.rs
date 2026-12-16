use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

use chrono::{DateTime, FixedOffset, Local};
use serde::{Deserialize, Serialize};

use super::StorageError;

pub const MAX_HISTORY_ITEMS: usize = 200;

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UsageEvent {
    pub event_id: String,
    pub device_id: String,
    pub created_at: String,
    pub month_key: String,
    pub platform: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_app: Option<String>,
    pub mode: String,
    pub model: String,
    pub word_count: u32,
    pub char_count: u32,
    pub audio_duration_sec: f64,
    pub stt_latency_ms: u64,
    pub polish_latency_ms: u64,
    pub stt_input_tokens: u64,
    pub stt_output_tokens: u64,
    pub polish_input_tokens: u64,
    pub polish_output_tokens: u64,
    pub estimated_cost_usd: f64,
    pub status: String,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HistoryItem {
    pub event_id: String,
    pub device_id: String,
    pub created_at: String,
    pub platform: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub target_app: Option<String>,
    pub mode: String,
    pub model: String,
    pub raw_text: String,
    pub polished_text: String,
    pub word_count: u32,
    pub char_count: u32,
    pub stt_input_tokens: u64,
    pub stt_output_tokens: u64,
    pub polish_input_tokens: u64,
    pub polish_output_tokens: u64,
    pub estimated_cost_usd: f64,
    pub estimated_cost_krw: f64,
    pub total_latency_ms: u64,
    pub status: String,
}

fn sort_key_desc(ts: &str) -> i64 {
    DateTime::<FixedOffset>::parse_from_rfc3339(ts)
        .map(|dt| dt.timestamp_millis())
        .unwrap_or(0)
}

#[derive(Debug, Clone)]
pub struct UsageHistoryStore {
    usage_path: PathBuf,
    history_path: PathBuf,
}

impl UsageHistoryStore {
    pub fn new(base_dir: PathBuf) -> Self {
        Self {
            usage_path: base_dir.join("usage_events.json"),
            history_path: base_dir.join("history_items.json"),
        }
    }

    pub fn default_location() -> Result<Self, StorageError> {
        let base = dirs::config_dir().ok_or_else(|| {
            StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::NotFound,
                "APPDATA 경로를 찾을 수 없습니다",
            ))
        })?;
        Ok(Self::new(base.join("voiscribe")))
    }

    pub fn usage_path(&self) -> &Path {
        &self.usage_path
    }

    pub fn history_path(&self) -> &Path {
        &self.history_path
    }

    pub fn list_usage_events(&self) -> Result<Vec<UsageEvent>, StorageError> {
        if !self.usage_path.exists() {
            return Ok(Vec::new());
        }
        let raw = fs::read_to_string(&self.usage_path)?;
        let events: Vec<UsageEvent> = serde_json::from_str(&raw)?;
        Ok(events)
    }

    fn save_usage_events(&self, events: &[UsageEvent]) -> Result<(), StorageError> {
        if let Some(parent) = self.usage_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(events)?;
        fs::write(&self.usage_path, json)?;
        Ok(())
    }

    pub fn list_history_items(&self) -> Result<Vec<HistoryItem>, StorageError> {
        if !self.history_path.exists() {
            return Ok(Vec::new());
        }
        let raw = fs::read_to_string(&self.history_path)?;
        let mut items: Vec<HistoryItem> = serde_json::from_str(&raw)?;
        items.sort_by_key(|a| std::cmp::Reverse(sort_key_desc(&a.created_at)));
        items.truncate(MAX_HISTORY_ITEMS);
        Ok(items)
    }

    fn save_history_items(&self, items: &[HistoryItem]) -> Result<(), StorageError> {
        if let Some(parent) = self.history_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let json = serde_json::to_string_pretty(items)?;
        fs::write(&self.history_path, json)?;
        Ok(())
    }

    /// Records an anonymous `UsageEvent` (always persisted for dashboard & $10 hard cap)
    /// and optionally stores the text-only `HistoryItem` when `save_history == true` (capped at 200).
    pub fn record_dictation(
        &self,
        event: UsageEvent,
        history_item: Option<HistoryItem>,
        save_history: bool,
    ) -> Result<(), StorageError> {
        self.merge_usage_events(&[event])?;
        if save_history {
            if let Some(item) = history_item {
                self.merge_history_items(&[item])?;
            }
        }
        Ok(())
    }

    /// Idempotent union merge by `event_id` (deduplicates PC + Android events).
    pub fn merge_usage_events(&self, incoming: &[UsageEvent]) -> Result<usize, StorageError> {
        let existing = self.list_usage_events()?;
        let mut by_id: HashMap<String, UsageEvent> = existing
            .into_iter()
            .map(|e| (e.event_id.clone(), e))
            .collect();

        let mut inserted = 0usize;
        for ev in incoming {
            if ev.event_id.trim().is_empty() {
                continue;
            }
            if !by_id.contains_key(&ev.event_id) {
                by_id.insert(ev.event_id.clone(), ev.clone());
                inserted += 1;
            }
        }

        let mut all: Vec<UsageEvent> = by_id.into_values().collect();
        all.sort_by_key(|a| std::cmp::Reverse(sort_key_desc(&a.created_at)));
        self.save_usage_events(&all)?;
        Ok(inserted)
    }

    /// Idempotent merge by `event_id`, keeping newest 200 text-only items.
    pub fn merge_history_items(&self, incoming: &[HistoryItem]) -> Result<usize, StorageError> {
        let existing = self.list_history_items()?;
        let mut by_id: HashMap<String, HistoryItem> = existing
            .into_iter()
            .map(|i| (i.event_id.clone(), i))
            .collect();

        let mut inserted = 0usize;
        for item in incoming {
            if item.event_id.trim().is_empty() {
                continue;
            }
            if !by_id.contains_key(&item.event_id) {
                by_id.insert(item.event_id.clone(), item.clone());
                inserted += 1;
            }
        }

        let mut all: Vec<HistoryItem> = by_id.into_values().collect();
        all.sort_by_key(|a| std::cmp::Reverse(sort_key_desc(&a.created_at)));
        all.truncate(MAX_HISTORY_ITEMS);
        self.save_history_items(&all)?;
        Ok(inserted)
    }

    pub fn delete_history_item(&self, event_id: &str) -> Result<bool, StorageError> {
        let mut items = self.list_history_items()?;
        let before = items.len();
        items.retain(|i| i.event_id != event_id);
        let removed = items.len() != before;
        if removed {
            self.save_history_items(&items)?;
        }
        Ok(removed)
    }

    pub fn clear_history(&self) -> Result<(), StorageError> {
        self.save_history_items(&[])
    }

    pub fn reset_usage_stats(&self) -> Result<(), StorageError> {
        self.save_usage_events(&[])
    }

    pub fn monthly_cost_usd(&self, month_key: &str) -> Result<f64, StorageError> {
        let events = self.list_usage_events()?;
        Ok(events
            .iter()
            .filter(|e| e.month_key == month_key)
            .map(|e| e.estimated_cost_usd)
            .sum())
    }
}

pub fn current_month_key() -> String {
    Local::now().format("%Y-%m").to_string()
}

pub fn current_date_prefix() -> String {
    Local::now().format("%Y-%m-%d").to_string()
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    fn sample_event(id: &str, month: &str, created_at: &str, cost: f64, words: u32) -> UsageEvent {
        UsageEvent {
            event_id: id.into(),
            device_id: "dev-win".into(),
            created_at: created_at.into(),
            month_key: month.into(),
            platform: "windows".into(),
            target_app: Some("Code.exe".into()),
            mode: "coding".into(),
            model: "gemini-3.8-flash".into(),
            word_count: words,
            char_count: words * 4,
            audio_duration_sec: 5.5,
            stt_latency_ms: 400,
            polish_latency_ms: 200,
            stt_input_tokens: 1000,
            stt_output_tokens: 50,
            polish_input_tokens: 200,
            polish_output_tokens: 40,
            estimated_cost_usd: cost,
            status: "ok".into(),
        }
    }

    fn sample_history(id: &str, created_at: &str) -> HistoryItem {
        HistoryItem {
            event_id: id.into(),
            device_id: "dev-win".into(),
            created_at: created_at.into(),
            platform: "windows".into(),
            target_app: Some("Code.exe".into()),
            mode: "coding".into(),
            model: "gemini-3.8-flash".into(),
            raw_text: format!("raw-{id}"),
            polished_text: format!("polished-{id}"),
            word_count: 5,
            char_count: 20,
            stt_input_tokens: 1000,
            stt_output_tokens: 50,
            polish_input_tokens: 200,
            polish_output_tokens: 40,
            estimated_cost_usd: 0.01,
            estimated_cost_krw: 14.5,
            total_latency_ms: 600,
            status: "ok".into(),
        }
    }

    #[test]
    fn history_caps_at_200_and_save_history_off_keeps_anonymous_usage() {
        let dir = tempdir().expect("tempdir");
        let store = UsageHistoryStore::new(dir.path().to_path_buf());

        // Insert 205 items -> history capped at 200, usage keeps all 205
        let mut events = Vec::new();
        let mut items = Vec::new();
        for i in 0..205 {
            let ts = format!("2026-12-17T00:{:02}:{:02}Z", i / 60, i % 60);
            let id = format!("ev-{i:03}");
            events.push(sample_event(&id, "2026-12", &ts, 0.01, 10));
            items.push(sample_history(&id, &ts));
        }
        store.merge_usage_events(&events).unwrap();
        store.merge_history_items(&items).unwrap();

        let hist = store.list_history_items().unwrap();
        assert_eq!(hist.len(), MAX_HISTORY_ITEMS);
        assert_eq!(hist[0].event_id, "ev-204"); // newest first
        assert_eq!(store.list_usage_events().unwrap().len(), 205);

        // With save_history == false, anonymous usage event still recorded, history unchanged
        let extra_ev = sample_event("ev-off", "2026-12", "2026-12-17T05:00:00Z", 0.50, 25);
        let extra_hist = sample_history("ev-off", "2026-12-17T05:00:00Z");
        store
            .record_dictation(extra_ev, Some(extra_hist), false)
            .unwrap();

        assert_eq!(store.list_usage_events().unwrap().len(), 206);
        assert!(store
            .list_history_items()
            .unwrap()
            .iter()
            .all(|h| h.event_id != "ev-off"));

        // Duplicate merge is idempotent
        let dup = sample_event("ev-off", "2026-12", "2026-12-17T05:00:00Z", 0.50, 25);
        assert_eq!(store.merge_usage_events(&[dup]).unwrap(), 0);
        assert_eq!(store.list_usage_events().unwrap().len(), 206);
    }
}
