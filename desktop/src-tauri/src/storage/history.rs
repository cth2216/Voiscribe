use std::collections::HashMap;
use std::fs;
use std::path::{Path, PathBuf};

use chrono::{DateTime, FixedOffset, Local, Utc};
use serde::{Deserialize, Serialize};

use super::{atomic_write, StorageError};

pub const MAX_HISTORY_ITEMS: usize = 200;
const MAX_REASONABLE_EVENT_COST_USD: f64 = 10_000.0;
const MAX_REASONABLE_AUDIO_SECS: f64 = 86_400.0;
const MAX_REASONABLE_TOKENS: u64 = 100_000_000;
const MAX_REASONABLE_WORDS: u32 = 10_000_000;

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

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BudgetLedgerEntry {
    pub month_key: String,
    pub cost_usd: f64,
}

/// Separate persistent monthly budget ledger + stats reset watermark.
/// Resetting dashboard stats updates `stats_reset_at` and clears display `usage_events`,
/// while NEVER clearing `entries` so the monthly $10 hard cap cannot be bypassed.
#[derive(Debug, Clone, Default, PartialEq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BudgetLedger {
    #[serde(default)]
    pub entries: HashMap<String, BudgetLedgerEntry>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub stats_reset_at: Option<String>,
}

impl BudgetLedger {
    pub fn monthly_spent_usd(&self, month_key: &str) -> f64 {
        self.entries
            .values()
            .filter(|e| e.month_key == month_key)
            .map(|e| e.cost_usd)
            .sum()
    }

    pub fn monthly_totals_map(&self) -> HashMap<String, f64> {
        let mut totals: HashMap<String, f64> = HashMap::new();
        for entry in self.entries.values() {
            *totals.entry(entry.month_key.clone()).or_insert(0.0) += entry.cost_usd;
        }
        totals
    }
}

pub fn is_valid_month_key(month_key: &str) -> bool {
    let bytes = month_key.as_bytes();
    if bytes.len() != 7 || bytes[4] != b'-' {
        return false;
    }
    if !bytes[0..4].iter().all(u8::is_ascii_digit) || !bytes[5..7].iter().all(u8::is_ascii_digit) {
        return false;
    }
    let Ok(month) = month_key[5..7].parse::<u32>() else {
        return false;
    };
    (1..=12).contains(&month)
}

pub fn validate_usage_event(ev: &UsageEvent) -> Result<(), StorageError> {
    if ev.event_id.trim().is_empty() || ev.event_id.len() > 128 {
        return Err(StorageError::Validation("유효하지 않은 eventId입니다.".into()));
    }
    if ev.device_id.trim().is_empty() || ev.device_id.len() > 128 {
        return Err(StorageError::Validation("유효하지 않은 deviceId입니다.".into()));
    }
    DateTime::<FixedOffset>::parse_from_rfc3339(ev.created_at.trim()).map_err(|_| {
        StorageError::Validation(format!("잘못된 createdAt 형식입니다: {}", ev.created_at))
    })?;
    if !is_valid_month_key(&ev.month_key) {
        return Err(StorageError::Validation(format!(
            "잘못된 monthKey 형식입니다(YYYY-MM 필요): {}",
            ev.month_key
        )));
    }
    if !ev.estimated_cost_usd.is_finite()
        || ev.estimated_cost_usd < 0.0
        || ev.estimated_cost_usd > MAX_REASONABLE_EVENT_COST_USD
    {
        return Err(StorageError::Validation(
            "estimatedCostUsd는 0 이상의 유한한 값이어야 합니다.".into(),
        ));
    }
    if !ev.audio_duration_sec.is_finite()
        || ev.audio_duration_sec < 0.0
        || ev.audio_duration_sec > MAX_REASONABLE_AUDIO_SECS
    {
        return Err(StorageError::Validation(
            "audioDurationSec 값이 유효 범위를 벗어났습니다.".into(),
        ));
    }
    if ev.word_count > MAX_REASONABLE_WORDS
        || ev.char_count > MAX_REASONABLE_WORDS.saturating_mul(20)
        || ev.stt_input_tokens > MAX_REASONABLE_TOKENS
        || ev.stt_output_tokens > MAX_REASONABLE_TOKENS
        || ev.polish_input_tokens > MAX_REASONABLE_TOKENS
        || ev.polish_output_tokens > MAX_REASONABLE_TOKENS
    {
        return Err(StorageError::Validation(
            "사용량 토큰/단어 수치가 허용 범위를 초과했습니다.".into(),
        ));
    }
    Ok(())
}

pub fn validate_history_item(item: &HistoryItem) -> Result<(), StorageError> {
    if item.event_id.trim().is_empty() || item.event_id.len() > 128 {
        return Err(StorageError::Validation("유효하지 않은 history eventId입니다.".into()));
    }
    if item.device_id.trim().is_empty() || item.device_id.len() > 128 {
        return Err(StorageError::Validation("유효하지 않은 history deviceId입니다.".into()));
    }
    DateTime::<FixedOffset>::parse_from_rfc3339(item.created_at.trim()).map_err(|_| {
        StorageError::Validation(format!(
            "잘못된 history createdAt 형식입니다: {}",
            item.created_at
        ))
    })?;
    if !item.estimated_cost_usd.is_finite()
        || item.estimated_cost_usd < 0.0
        || !item.estimated_cost_krw.is_finite()
        || item.estimated_cost_krw < 0.0
    {
        return Err(StorageError::Validation(
            "history 비용 값이 유효하지 않습니다.".into(),
        ));
    }
    Ok(())
}

fn parse_ts_millis(ts: &str) -> Option<i64> {
    DateTime::<FixedOffset>::parse_from_rfc3339(ts)
        .ok()
        .map(|dt| dt.timestamp_millis())
}

fn sort_key_desc(ts: &str) -> i64 {
    parse_ts_millis(ts).unwrap_or(0)
}

fn is_before_reset(created_at: &str, reset_at: Option<&str>) -> bool {
    let Some(reset_str) = reset_at else {
        return false;
    };
    match (parse_ts_millis(created_at), parse_ts_millis(reset_str)) {
        (Some(ev_ms), Some(reset_ms)) => ev_ms < reset_ms,
        _ => false,
    }
}

#[derive(Debug, Clone)]
pub struct UsageHistoryStore {
    usage_path: PathBuf,
    history_path: PathBuf,
    ledger_path: PathBuf,
}

impl UsageHistoryStore {
    pub fn new(base_dir: PathBuf) -> Self {
        Self {
            usage_path: base_dir.join("usage_events.json"),
            history_path: base_dir.join("history_items.json"),
            ledger_path: base_dir.join("budget_ledger.json"),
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

    pub fn ledger_path(&self) -> &Path {
        &self.ledger_path
    }

    /// Reads `usage_events.json` fail-closed: only `NotFound` returns an empty list;
    /// any IO/parse failure propagates as `Err`.
    pub fn list_usage_events(&self) -> Result<Vec<UsageEvent>, StorageError> {
        match fs::read_to_string(&self.usage_path) {
            Ok(raw) => {
                let events: Vec<UsageEvent> = serde_json::from_str(&raw)?;
                Ok(events)
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(StorageError::Io(e)),
        }
    }

    fn save_usage_events(&self, events: &[UsageEvent]) -> Result<(), StorageError> {
        let json = serde_json::to_string_pretty(events)?;
        atomic_write(&self.usage_path, json.as_bytes())
    }

    /// Reads `budget_ledger.json` fail-closed (and migrates existing `usage_events.json` if ledger doesn't exist yet).
    pub fn load_budget_ledger(&self) -> Result<BudgetLedger, StorageError> {
        match fs::read_to_string(&self.ledger_path) {
            Ok(raw) => {
                let ledger: BudgetLedger = serde_json::from_str(&raw)?;
                Ok(ledger)
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {
                // Bootstrap ledger from existing usage_events if present (fail-closed on corrupt usage_events)
                let events = self.list_usage_events()?;
                let mut ledger = BudgetLedger::default();
                for ev in events {
                    validate_usage_event(&ev)?;
                    ledger.entries.insert(
                        ev.event_id,
                        BudgetLedgerEntry {
                            month_key: ev.month_key,
                            cost_usd: ev.estimated_cost_usd,
                        },
                    );
                }
                Ok(ledger)
            }
            Err(e) => Err(StorageError::Io(e)),
        }
    }

    fn save_budget_ledger(&self, ledger: &BudgetLedger) -> Result<(), StorageError> {
        let json = serde_json::to_string_pretty(ledger)?;
        atomic_write(&self.ledger_path, json.as_bytes())
    }

    /// Records a provisional or finalized cost entry into the budget ledger atomically.
    pub fn upsert_ledger_cost(
        &self,
        key: &str,
        month_key: &str,
        cost_usd: f64,
    ) -> Result<f64, StorageError> {
        if !is_valid_month_key(month_key)
            || !cost_usd.is_finite()
            || cost_usd < 0.0
            || cost_usd > MAX_REASONABLE_EVENT_COST_USD
        {
            return Err(StorageError::Validation("유효하지 않은 예산 원장 항목입니다.".into()));
        }
        let mut ledger = self.load_budget_ledger()?;
        ledger.entries.insert(
            key.to_string(),
            BudgetLedgerEntry {
                month_key: month_key.to_string(),
                cost_usd,
            },
        );
        let spent = ledger.monthly_spent_usd(month_key);
        self.save_budget_ledger(&ledger)?;
        Ok(spent)
    }

    /// Replaces a temporary stage key (e.g. `{event_id}:stt`) with the finalized `event_id` cost atomically.
    pub fn finalize_ledger_cost(
        &self,
        provisional_key: &str,
        final_event_id: &str,
        month_key: &str,
        total_cost_usd: f64,
    ) -> Result<(), StorageError> {
        if !is_valid_month_key(month_key)
            || !total_cost_usd.is_finite()
            || total_cost_usd < 0.0
            || total_cost_usd > MAX_REASONABLE_EVENT_COST_USD
        {
            return Err(StorageError::Validation("유효하지 않은 예산 원장 정산 항목입니다.".into()));
        }
        let mut ledger = self.load_budget_ledger()?;
        ledger.entries.remove(provisional_key);
        ledger.entries.insert(
            final_event_id.to_string(),
            BudgetLedgerEntry {
                month_key: month_key.to_string(),
                cost_usd: total_cost_usd,
            },
        );
        self.save_budget_ledger(&ledger)
    }

    pub fn list_history_items(&self) -> Result<Vec<HistoryItem>, StorageError> {
        match fs::read_to_string(&self.history_path) {
            Ok(raw) => {
                let mut items: Vec<HistoryItem> = serde_json::from_str(&raw)?;
                items.sort_by_key(|a| std::cmp::Reverse(sort_key_desc(&a.created_at)));
                items.truncate(MAX_HISTORY_ITEMS);
                Ok(items)
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(Vec::new()),
            Err(e) => Err(StorageError::Io(e)),
        }
    }

    fn save_history_items(&self, items: &[HistoryItem]) -> Result<(), StorageError> {
        let json = serde_json::to_string_pretty(items)?;
        atomic_write(&self.history_path, json.as_bytes())
    }

    /// Records an anonymous `UsageEvent` (updating both budget ledger and display stats)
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

    /// Validates all incoming events first, then updates `budget_ledger` (never bypassed by reset)
    /// and merges non-reset events into `usage_events.json` idempotently by `event_id`.
    pub fn merge_usage_events(&self, incoming: &[UsageEvent]) -> Result<usize, StorageError> {
        for ev in incoming {
            validate_usage_event(ev)?;
        }

        let mut ledger = self.load_budget_ledger()?;
        let existing = self.list_usage_events()?;
        let mut by_id: HashMap<String, UsageEvent> = existing
            .into_iter()
            .map(|e| (e.event_id.clone(), e))
            .collect();

        let mut inserted = 0usize;
        let mut ledger_changed = false;

        for ev in incoming {
            if !ledger.entries.contains_key(&ev.event_id) {
                ledger.entries.insert(
                    ev.event_id.clone(),
                    BudgetLedgerEntry {
                        month_key: ev.month_key.clone(),
                        cost_usd: ev.estimated_cost_usd,
                    },
                );
                ledger_changed = true;
            }

            // Do not resurrect display stats from before the user's last "통계 초기화"
            if is_before_reset(&ev.created_at, ledger.stats_reset_at.as_deref()) {
                continue;
            }

            if !by_id.contains_key(&ev.event_id) {
                by_id.insert(ev.event_id.clone(), ev.clone());
                inserted += 1;
            }
        }

        if ledger_changed {
            self.save_budget_ledger(&ledger)?;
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

    /// Clears display usage statistics and records `stats_reset_at` so re-syncing does not resurrect
    /// cleared display numbers, while PRESERVING `budget_ledger.entries` so the $10 monthly cap is never bypassed.
    pub fn reset_usage_stats(&self) -> Result<(), StorageError> {
        let mut ledger = self.load_budget_ledger()?;
        ledger.stats_reset_at = Some(Utc::now().to_rfc3339());
        self.save_budget_ledger(&ledger)?;
        self.save_usage_events(&[])
    }

    /// Returns authoritative monthly spent USD from `budget_ledger.json` AND verifies
    /// `usage_events.json` is readable/valid so corruption in either file fails closed.
    pub fn monthly_budget_spent_usd(&self, month_key: &str) -> Result<f64, StorageError> {
        let _ = self.list_usage_events()?;
        let ledger = self.load_budget_ledger()?;
        Ok(ledger.monthly_spent_usd(month_key))
    }

    pub fn monthly_budget_totals_map(&self) -> Result<HashMap<String, f64>, StorageError> {
        let ledger = self.load_budget_ledger()?;
        Ok(ledger.monthly_totals_map())
    }

    /// Selectively inspects `usage_events.json` and `budget_ledger.json` and ONLY backs up & resets
    /// files that actually fail to read or parse. Valid files (especially `budget_ledger.json`) are
    /// NEVER touched so monthly budget tracking is preserved.
    pub fn recover_corrupt_usage_files(&self) -> Result<Vec<String>, StorageError> {
        let stamp = Utc::now().timestamp();
        let mut backed_up = Vec::new();

        // 1. Check usage_events.json independently
        if self.usage_path.exists() && self.list_usage_events().is_err() {
            let bak_name = format!(
                "{}.corrupt.{stamp}.bak",
                self.usage_path
                    .file_name()
                    .and_then(|n| n.to_str())
                    .unwrap_or("usage_events.json")
            );
            let bak_path = self.usage_path.with_file_name(bak_name.clone());
            fs::rename(&self.usage_path, &bak_path)?;
            self.save_usage_events(&[])?;
            backed_up.push(bak_name);
        }

        // 2. Check budget_ledger.json independently (parse directly so valid ledger is never reset)
        if self.ledger_path.exists() {
            let ledger_corrupt = match fs::read_to_string(&self.ledger_path) {
                Ok(raw) => serde_json::from_str::<BudgetLedger>(&raw).is_err(),
                Err(_) => true,
            };
            if ledger_corrupt {
                let bak_name = format!(
                    "{}.corrupt.{stamp}.bak",
                    self.ledger_path
                        .file_name()
                        .and_then(|n| n.to_str())
                        .unwrap_or("budget_ledger.json")
                );
                let bak_path = self.ledger_path.with_file_name(bak_name.clone());
                fs::rename(&self.ledger_path, &bak_path)?;
                self.save_budget_ledger(&BudgetLedger::default())?;
                backed_up.push(bak_name);
            }
        }

        Ok(backed_up)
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
        assert_eq!(hist[0].event_id, "ev-204");
        assert_eq!(store.list_usage_events().unwrap().len(), 205);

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

        let dup = sample_event("ev-off", "2026-12", "2026-12-17T05:00:00Z", 0.50, 25);
        assert_eq!(store.merge_usage_events(&[dup]).unwrap(), 0);
        assert_eq!(store.list_usage_events().unwrap().len(), 206);
    }

    #[test]
    fn corrupt_usage_file_fails_closed_even_when_ledger_exists_and_recovers_with_backup() {
        let dir = tempdir().expect("tempdir");
        let store = UsageHistoryStore::new(dir.path().to_path_buf());

        // Populate both valid ledger and usage_events
        let ev = sample_event("e-ok", "2026-12", "2026-12-17T01:00:00Z", 1.5, 10);
        store.merge_usage_events(&[ev]).unwrap();
        assert!(store.ledger_path().exists());

        // Corrupt usage_events.json while budget_ledger.json remains valid
        fs::write(store.usage_path(), "{corrupt json").unwrap();
        assert!(store.list_usage_events().is_err());
        assert!(store.monthly_budget_spent_usd("2026-12").is_err());

        // Selective recovery backs up ONLY corrupt usage_events.json while preserving valid budget_ledger.json!
        let backups = store.recover_corrupt_usage_files().unwrap();
        assert_eq!(backups.len(), 1);
        assert!(backups[0].starts_with("usage_events.json.corrupt."));
        assert!((store.monthly_budget_spent_usd("2026-12").unwrap() - 1.5).abs() < 1e-9);
    }

    #[test]
    fn rejects_invalid_remote_usage_events_negative_nan_and_bad_month_key() {
        let dir = tempdir().expect("tempdir");
        let store = UsageHistoryStore::new(dir.path().to_path_buf());

        let neg = sample_event("e-neg", "2026-12", "2026-12-17T01:00:00Z", -1.0, 5);
        assert!(store.merge_usage_events(&[neg]).is_err());

        let nan_ev = sample_event("e-nan", "2026-12", "2026-12-17T01:00:00Z", f64::NAN, 5);
        assert!(store.merge_usage_events(&[nan_ev]).is_err());

        let bad_month = sample_event("e-mon", "2026-13", "2026-12-17T01:00:00Z", 0.1, 5);
        assert!(store.merge_usage_events(&[bad_month]).is_err());
    }

    #[test]
    fn reset_stats_preserves_monthly_budget_ledger_and_blocks_resurrection() {
        let dir = tempdir().expect("tempdir");
        let store = UsageHistoryStore::new(dir.path().to_path_buf());

        let past_ev = sample_event("ev-past", "2026-12", "2025-01-01T00:00:00Z", 9.50, 100);
        store
            .merge_usage_events(std::slice::from_ref(&past_ev))
            .unwrap();
        assert!((store.monthly_budget_spent_usd("2026-12").unwrap() - 9.50).abs() < 1e-9);

        // User clicks "통계 초기화"
        store.reset_usage_stats().unwrap();
        assert!(store.list_usage_events().unwrap().is_empty());
        // Budget ledger MUST still retain $9.50 so $10 cap cannot be bypassed!
        assert!((store.monthly_budget_spent_usd("2026-12").unwrap() - 9.50).abs() < 1e-9);

        // Re-syncing old event does not resurrect display stats, while still recording new old-timestamp cost in ledger
        let old_android = sample_event("ev-old-and", "2026-12", "2025-01-02T00:00:00Z", 0.60, 50);
        store.merge_usage_events(&[past_ev, old_android]).unwrap();
        assert!(store.list_usage_events().unwrap().is_empty());
        assert!((store.monthly_budget_spent_usd("2026-12").unwrap() - 10.10).abs() < 1e-9);
    }
}
