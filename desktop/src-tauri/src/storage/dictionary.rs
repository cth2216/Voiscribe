use std::cmp::Ordering;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

use chrono::{DateTime, FixedOffset, Utc};
use serde::{Deserialize, Serialize};
use uuid::Uuid;

use super::{atomic_write, StorageError};

pub const DICTIONARY_SCHEMA_VERSION: u32 = 1;
pub const MAX_DICTIONARY_VOCAB_FOR_API: usize = 1_000;
pub const MAX_DICTIONARY_JSON_BYTES: usize = 2 * 1024 * 1024; // 2 MiB
pub const MAX_TERM_LEN: usize = 120;
pub const MAX_CATEGORY_LEN: usize = 64;
pub const MAX_NOTE_LEN: usize = 300;

pub const VALID_CATEGORIES: &[&str] = &["person", "school", "research", "app", "dev", "other"];

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DictionaryEntry {
    pub id: String,
    pub term: String,
    #[serde(default)]
    pub aliases: Vec<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub category: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub note: Option<String>,
    pub updated_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub deleted_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct DictionaryDocument {
    pub schema_version: u32,
    pub updated_at: String,
    pub entries: Vec<DictionaryEntry>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DictionaryUpsertInput {
    pub id: Option<String>,
    pub term: String,
    #[serde(default)]
    pub aliases: Vec<String>,
    pub category: Option<String>,
    pub note: Option<String>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DictionaryImportMode {
    Merge,
    Overwrite,
}

#[derive(Debug, Clone, Default, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct DictionaryMergeReport {
    pub inserted: usize,
    pub updated: usize,
    pub skipped: usize,
    pub total_active: usize,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct RawImportEntry {
    id: String,
    term: String,
    #[serde(default)]
    aliases: Vec<String>,
    #[serde(default)]
    category: Option<String>,
    #[serde(default)]
    note: Option<String>,
    /// Optional for PLAN 7.1 JSON compatibility; falls back to document `updatedAt` or current UTC.
    #[serde(default)]
    updated_at: Option<String>,
    #[serde(default)]
    deleted_at: Option<String>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct RawImportDocument {
    schema_version: u32,
    updated_at: String,
    entries: Vec<RawImportEntry>,
}

fn now_rfc3339() -> String {
    Utc::now().to_rfc3339()
}

fn parse_rfc3339(s: &str) -> Result<DateTime<FixedOffset>, StorageError> {
    DateTime::parse_from_rfc3339(s)
        .map_err(|_| StorageError::Validation(format!("잘못된 ISO 8601 시각 형식입니다: {s}")))
}

fn effective_lww_timestamp(entry: &DictionaryEntry) -> Option<DateTime<FixedOffset>> {
    let upd = parse_rfc3339(&entry.updated_at).ok();
    let del = entry
        .deleted_at
        .as_deref()
        .and_then(|d| parse_rfc3339(d).ok());
    match (upd, del) {
        (Some(u), Some(d)) => Some(u.max(d)),
        (Some(u), None) => Some(u),
        (None, Some(d)) => Some(d),
        (None, None) => None,
    }
}

/// LWW comparison using `max(updated_at, deleted_at)`.
/// On exact timestamp tie, deletion (`deleted_at.is_some()`) wins over active entry.
fn should_replace_lww(incoming: &DictionaryEntry, existing: &DictionaryEntry) -> bool {
    let cmp = match (
        effective_lww_timestamp(incoming),
        effective_lww_timestamp(existing),
    ) {
        (Some(inc), Some(ex)) => inc.cmp(&ex),
        _ => incoming.updated_at.cmp(&existing.updated_at),
    };
    match cmp {
        Ordering::Greater => true,
        Ordering::Less => false,
        Ordering::Equal => incoming.deleted_at.is_some() && existing.deleted_at.is_none(),
    }
}

fn sanitize_line(s: &str) -> String {
    s.replace(['\r', '\n'], " ").trim().to_string()
}

pub fn validate_and_normalize_entry(entry: &DictionaryEntry) -> Result<DictionaryEntry, StorageError> {
    let id = entry.id.trim().to_string();
    if id.is_empty() {
        return Err(StorageError::Validation("사전 항목 ID가 비어 있습니다.".into()));
    }

    let term = sanitize_line(&entry.term);
    if term.is_empty() || term.chars().count() > MAX_TERM_LEN {
        return Err(StorageError::Validation(format!(
            "용어(term)는 1~{MAX_TERM_LEN}자여야 합니다."
        )));
    }

    let mut seen_aliases = HashSet::new();
    let mut aliases = Vec::new();
    for a in &entry.aliases {
        let trimmed = sanitize_line(a);
        if trimmed.is_empty() {
            continue;
        }
        if trimmed.chars().count() > MAX_TERM_LEN {
            return Err(StorageError::Validation(format!(
                "별칭(alias)은 최대 {MAX_TERM_LEN}자까지 입력할 수 있습니다."
            )));
        }
        if seen_aliases.insert(trimmed.clone()) {
            aliases.push(trimmed);
        }
    }

    let category = match entry.category.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(c) => {
            if c.chars().count() > MAX_CATEGORY_LEN {
                return Err(StorageError::Validation(format!(
                    "분류(category)는 최대 {MAX_CATEGORY_LEN}자까지 입력할 수 있습니다."
                )));
            }
            Some(c.to_string())
        }
        None => None,
    };

    let note = match entry.note.as_deref().map(sanitize_line).filter(|s| !s.is_empty()) {
        Some(n) => {
            if n.chars().count() > MAX_NOTE_LEN {
                return Err(StorageError::Validation(format!(
                    "메모(note)는 최대 {MAX_NOTE_LEN}자까지 입력할 수 있습니다."
                )));
            }
            Some(n)
        }
        None => None,
    };

    let updated_at = entry.updated_at.trim().to_string();
    parse_rfc3339(&updated_at)?;

    let deleted_at = match entry.deleted_at.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        Some(d) => {
            parse_rfc3339(d)?;
            Some(d.to_string())
        }
        None => None,
    };

    Ok(DictionaryEntry {
        id,
        term,
        aliases,
        category,
        note,
        updated_at,
        deleted_at,
    })
}

pub fn validate_dictionary_document(doc: &DictionaryDocument) -> Result<DictionaryDocument, StorageError> {
    if doc.schema_version != DICTIONARY_SCHEMA_VERSION {
        return Err(StorageError::Validation(format!(
            "지원하지 않는 사전 스키마 버전입니다: {} (기대값: {DICTIONARY_SCHEMA_VERSION})",
            doc.schema_version
        )));
    }
    parse_rfc3339(doc.updated_at.trim())?;

    let mut entries = Vec::with_capacity(doc.entries.len());
    for entry in &doc.entries {
        entries.push(validate_and_normalize_entry(entry)?);
    }

    Ok(DictionaryDocument {
        schema_version: DICTIONARY_SCHEMA_VERSION,
        updated_at: doc.updated_at.trim().to_string(),
        entries,
    })
}

/// Formats active dictionary entries for `GeminiSttProvider` (`custom_vocabulary`, max 1,000 terms).
pub fn build_stt_custom_vocabulary(entries: &[DictionaryEntry]) -> Vec<String> {
    let mut seen = HashSet::new();
    let mut out = Vec::new();
    for entry in entries {
        if entry.deleted_at.is_some() {
            continue;
        }
        let term = entry.term.trim();
        if term.is_empty() {
            continue;
        }
        if seen.insert(term.to_string()) {
            out.push(term.to_string());
            if out.len() >= MAX_DICTIONARY_VOCAB_FOR_API {
                break;
            }
        }
    }
    out
}

/// Formats active dictionary entries with `term + aliases + note` for `GeminiPolisherProvider`.
pub fn build_polisher_vocabulary(entries: &[DictionaryEntry]) -> Vec<String> {
    let mut out = Vec::new();
    for entry in entries {
        if entry.deleted_at.is_some() {
            continue;
        }
        let term = sanitize_line(&entry.term);
        if term.is_empty() {
            continue;
        }
        let mut details = Vec::new();
        if !entry.aliases.is_empty() {
            details.push(format!("별칭: {}", entry.aliases.join("/")));
        }
        if let Some(note) = entry.note.as_deref().map(sanitize_line).filter(|s| !s.is_empty()) {
            details.push(format!("메모: {note}"));
        }
        let formatted = if details.is_empty() {
            term
        } else {
            format!("{term} ({})", details.join(" | "))
        };
        out.push(formatted);
        if out.len() >= MAX_DICTIONARY_VOCAB_FOR_API {
            break;
        }
    }
    out
}

#[derive(Debug, Clone)]
pub struct DictionaryStore {
    path: PathBuf,
}

impl DictionaryStore {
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
        Ok(Self::new(base.join("voiscribe").join("dictionary.json")))
    }

    pub fn path(&self) -> &Path {
        &self.path
    }

    pub fn load_document(&self) -> Result<DictionaryDocument, StorageError> {
        if !self.path.exists() {
            return Ok(DictionaryDocument {
                schema_version: DICTIONARY_SCHEMA_VERSION,
                updated_at: now_rfc3339(),
                entries: Vec::new(),
            });
        }
        let raw = fs::read_to_string(&self.path)?;
        let parsed: DictionaryDocument = serde_json::from_str(&raw)?;
        Ok(parsed)
    }

    pub fn save_document(&self, doc: &DictionaryDocument) -> Result<(), StorageError> {
        let json = serde_json::to_string_pretty(doc)?;
        atomic_write(&self.path, json.as_bytes())
    }

    pub fn list_active(&self) -> Result<Vec<DictionaryEntry>, StorageError> {
        let mut active: Vec<DictionaryEntry> = self
            .load_document()?
            .entries
            .into_iter()
            .filter(|e| e.deleted_at.is_none())
            .collect();
        active.sort_by_key(|a| a.term.to_lowercase());
        Ok(active)
    }

    pub fn list_all_with_tombstones(&self) -> Result<Vec<DictionaryEntry>, StorageError> {
        Ok(self.load_document()?.entries)
    }

    pub fn upsert_entry(&self, input: DictionaryUpsertInput) -> Result<DictionaryEntry, StorageError> {
        let now = now_rfc3339();
        let id = input
            .id
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string)
            .unwrap_or_else(|| Uuid::new_v4().to_string());

        let candidate = validate_and_normalize_entry(&DictionaryEntry {
            id: id.clone(),
            term: input.term,
            aliases: input.aliases,
            category: input.category,
            note: input.note,
            updated_at: now.clone(),
            deleted_at: None,
        })?;

        let mut doc = self.load_document()?;
        if let Some(existing) = doc.entries.iter_mut().find(|e| e.id == id) {
            *existing = candidate.clone();
        } else {
            doc.entries.push(candidate.clone());
        }
        doc.updated_at = now;
        self.save_document(&doc)?;
        Ok(candidate)
    }

    /// Tombstone soft-delete so LWW sync propagates deletions across devices.
    pub fn delete_entry(&self, id: &str) -> Result<bool, StorageError> {
        let mut doc = self.load_document()?;
        let now = now_rfc3339();
        let mut found = false;
        if let Some(entry) = doc.entries.iter_mut().find(|e| e.id == id) {
            entry.deleted_at = Some(now.clone());
            entry.updated_at = now.clone();
            found = true;
        }
        if found {
            doc.updated_at = now;
            self.save_document(&doc)?;
        }
        Ok(found)
    }

    /// LWW bi-directional merge by `id` and `updated_at`, preserving `deleted_at` tombstones.
    pub fn merge_entries(
        &self,
        incoming: &[DictionaryEntry],
    ) -> Result<DictionaryMergeReport, StorageError> {
        let mut doc = self.load_document()?;
        let mut by_id: HashMap<String, DictionaryEntry> = doc
            .entries
            .into_iter()
            .map(|e| (e.id.clone(), e))
            .collect();

        let mut report = DictionaryMergeReport::default();

        for raw_entry in incoming {
            let entry = validate_and_normalize_entry(raw_entry)?;
            match by_id.get(&entry.id) {
                None => {
                    by_id.insert(entry.id.clone(), entry);
                    report.inserted += 1;
                }
                Some(existing) => {
                    if should_replace_lww(&entry, existing) {
                        by_id.insert(entry.id.clone(), entry);
                        report.updated += 1;
                    } else {
                        report.skipped += 1;
                    }
                }
            }
        }

        let mut merged: Vec<DictionaryEntry> = by_id.into_values().collect();
        merged.sort_by(|a, b| a.id.cmp(&b.id));
        report.total_active = merged.iter().filter(|e| e.deleted_at.is_none()).count();

        doc.entries = merged;
        doc.updated_at = now_rfc3339();
        self.save_document(&doc)?;
        Ok(report)
    }

    pub fn export_v1_json(&self) -> Result<String, StorageError> {
        let active = self.list_active()?;
        let doc = DictionaryDocument {
            schema_version: DICTIONARY_SCHEMA_VERSION,
            updated_at: now_rfc3339(),
            entries: active,
        };
        Ok(serde_json::to_string_pretty(&doc)?)
    }

    pub fn import_v1_json(
        &self,
        json_text: &str,
        mode: DictionaryImportMode,
    ) -> Result<DictionaryMergeReport, StorageError> {
        if json_text.len() > MAX_DICTIONARY_JSON_BYTES {
            return Err(StorageError::Validation(
                "사전 JSON 파일 크기가 2MiB 상한을 초과했습니다.".into(),
            ));
        }
        let parsed: RawImportDocument = serde_json::from_str(json_text)?;
        let fallback_updated_at = if parsed.updated_at.trim().is_empty() {
            now_rfc3339()
        } else {
            parsed.updated_at.trim().to_string()
        };
        let converted = DictionaryDocument {
            schema_version: parsed.schema_version,
            updated_at: fallback_updated_at.clone(),
            entries: parsed
                .entries
                .into_iter()
                .map(|raw| DictionaryEntry {
                    id: raw.id,
                    term: raw.term,
                    aliases: raw.aliases,
                    category: raw.category,
                    note: raw.note,
                    updated_at: raw
                        .updated_at
                        .filter(|s| !s.trim().is_empty())
                        .unwrap_or_else(|| fallback_updated_at.clone()),
                    deleted_at: raw.deleted_at,
                })
                .collect(),
        };
        let validated = validate_dictionary_document(&converted)?;

        match mode {
            DictionaryImportMode::Merge => self.merge_entries(&validated.entries),
            DictionaryImportMode::Overwrite => {
                let mut current = self.load_document()?;
                let now = now_rfc3339();
                let incoming_ids: HashSet<String> =
                    validated.entries.iter().map(|e| e.id.clone()).collect();

                // Preserve tombstones for previously existing local entries removed by overwrite
                let mut next_entries: Vec<DictionaryEntry> = Vec::new();
                for mut old in current.entries.drain(..) {
                    if !incoming_ids.contains(&old.id) {
                        if old.deleted_at.is_none() {
                            old.deleted_at = Some(now.clone());
                            old.updated_at = now.clone();
                        }
                        next_entries.push(old);
                    }
                }

                let inserted = validated.entries.len();
                next_entries.extend(validated.entries);
                let total_active = next_entries
                    .iter()
                    .filter(|e| e.deleted_at.is_none())
                    .count();

                let doc = DictionaryDocument {
                    schema_version: DICTIONARY_SCHEMA_VERSION,
                    updated_at: now,
                    entries: next_entries,
                };
                self.save_document(&doc)?;

                Ok(DictionaryMergeReport {
                    inserted,
                    updated: 0,
                    skipped: 0,
                    total_active,
                })
            }
        }
    }

    pub fn stt_custom_vocabulary(&self) -> Vec<String> {
        self.list_all_with_tombstones()
            .map(|entries| build_stt_custom_vocabulary(&entries))
            .unwrap_or_default()
    }

    pub fn polisher_vocabulary(&self) -> Vec<String> {
        self.list_all_with_tombstones()
            .map(|entries| build_polisher_vocabulary(&entries))
            .unwrap_or_default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::tempdir;

    #[test]
    fn dictionary_crud_tombstone_and_gemini_vocab_builders() {
        let dir = tempdir().expect("tempdir");
        let store = DictionaryStore::new(dir.path().join("dictionary.json"));

        let created = store
            .upsert_entry(DictionaryUpsertInput {
                id: None,
                term: "voiscribe".into(),
                aliases: vec!["보이스크라이브".into(), "보이스크라이브".into(), "보이스 스크라이브".into()],
                category: Some("app".into()),
                note: Some("소문자 영어 유지".into()),
            })
            .expect("create");

        assert_eq!(created.aliases.len(), 2);
        assert_eq!(store.list_active().unwrap().len(), 1);

        let stt_vocab = store.stt_custom_vocabulary();
        assert_eq!(stt_vocab, vec!["voiscribe".to_string()]);

        let polisher_vocab = store.polisher_vocabulary();
        assert_eq!(polisher_vocab.len(), 1);
        assert!(polisher_vocab[0].contains("voiscribe"));
        assert!(polisher_vocab[0].contains("보이스크라이브"));
        assert!(polisher_vocab[0].contains("소문자 영어 유지"));

        // Soft delete creates tombstone and excludes from active/Gemini vocab
        assert!(store.delete_entry(&created.id).unwrap());
        assert!(store.list_active().unwrap().is_empty());
        assert!(store.stt_custom_vocabulary().is_empty());
        let all = store.list_all_with_tombstones().unwrap();
        assert_eq!(all.len(), 1);
        assert!(all[0].deleted_at.is_some());
    }

    #[test]
    fn dictionary_lww_merge_preserves_newer_and_tombstones() {
        let dir = tempdir().expect("tempdir");
        let store = DictionaryStore::new(dir.path().join("dictionary.json"));

        let base_entry = DictionaryEntry {
            id: "id-1".into(),
            term: "Orca".into(),
            aliases: vec!["오르카".into()],
            category: Some("dev".into()),
            note: None,
            updated_at: "2026-12-17T01:00:00Z".into(),
            deleted_at: None,
        };
        store.merge_entries(&[base_entry]).unwrap();

        // Older update should be skipped
        let older = DictionaryEntry {
            id: "id-1".into(),
            term: "OLD".into(),
            aliases: vec![],
            category: None,
            note: None,
            updated_at: "2026-12-17T00:30:00Z".into(),
            deleted_at: None,
        };
        let rep1 = store.merge_entries(&[older]).unwrap();
        assert_eq!(rep1.skipped, 1);
        assert_eq!(store.list_active().unwrap()[0].term, "Orca");

        // Newer tombstone deletes entry
        let newer_tombstone = DictionaryEntry {
            id: "id-1".into(),
            term: "Orca".into(),
            aliases: vec!["오르카".into()],
            category: Some("dev".into()),
            note: None,
            updated_at: "2026-12-17T02:00:00Z".into(),
            deleted_at: Some("2026-12-17T02:00:00Z".into()),
        };
        let rep2 = store.merge_entries(&[newer_tombstone]).unwrap();
        assert_eq!(rep2.updated, 1);
        assert_eq!(rep2.total_active, 0);
        assert!(store.list_all_with_tombstones().unwrap()[0].deleted_at.is_some());
    }

    #[test]
    fn dictionary_v1_json_export_import_and_schema_validation() {
        let dir = tempdir().expect("tempdir");
        let store = DictionaryStore::new(dir.path().join("dictionary.json"));

        store
            .upsert_entry(DictionaryUpsertInput {
                id: Some("entry-a".into()),
                term: "Antigravity".into(),
                aliases: vec!["안티그래비티".into()],
                category: Some("dev".into()),
                note: Some("파스칼케이스".into()),
            })
            .unwrap();

        let exported = store.export_v1_json().unwrap();
        assert!(exported.contains("\"schemaVersion\": 1"));
        assert!(exported.contains("Antigravity"));

        // Invalid schemaVersion rejected
        let bad_version = r#"{"schemaVersion": 2, "updatedAt": "2026-12-17T01:00:00Z", "entries": []}"#;
        assert!(store.import_v1_json(bad_version, DictionaryImportMode::Merge).is_err());

        // Unknown field rejected
        let bad_field = r#"{"schemaVersion": 1, "updatedAt": "2026-12-17T01:00:00Z", "extra": true, "entries": []}"#;
        assert!(store.import_v1_json(bad_field, DictionaryImportMode::Merge).is_err());

        // Valid overwrite import replaces active entries while tombstoning old ones
        let incoming = r#"{
          "schemaVersion": 1,
          "updatedAt": "2026-12-17T03:00:00Z",
          "entries": [
            {
              "id": "entry-b",
              "term": "Tailscale",
              "aliases": ["테일스케일"],
              "category": "app",
              "note": "VPN",
              "updatedAt": "2026-12-17T03:00:00Z"
            }
          ]
        }"#;
        let rep = store
            .import_v1_json(incoming, DictionaryImportMode::Overwrite)
            .unwrap();
        assert_eq!(rep.total_active, 1);
        assert_eq!(store.list_active().unwrap()[0].term, "Tailscale");

        // PLAN 7.1 compatibility: entry without updatedAt defaults to top-level updatedAt
        let plan71_json = r#"{
          "schemaVersion": 1,
          "updatedAt": "2026-12-17T04:00:00Z",
          "entries": [
            {
              "id": "entry-plan71",
              "term": "voiscribe",
              "aliases": ["보이스크라이브"],
              "category": "app",
              "note": "PLAN 7.1 format"
            }
          ]
        }"#;
        let rep71 = store
            .import_v1_json(plan71_json, DictionaryImportMode::Merge)
            .unwrap();
        assert_eq!(rep71.inserted, 1);

        // Reject > 2MiB dictionary JSON before parsing
        let huge = " ".repeat(MAX_DICTIONARY_JSON_BYTES + 1);
        assert!(store.import_v1_json(&huge, DictionaryImportMode::Merge).is_err());

        // LWW tie-breaker: equal timestamp prefers deletion (tombstone) over active
        let active_tie = DictionaryEntry {
            id: "tie-1".into(),
            term: "TieTerm".into(),
            aliases: vec![],
            category: None,
            note: None,
            updated_at: "2026-12-17T05:00:00Z".into(),
            deleted_at: None,
        };
        let delete_tie = DictionaryEntry {
            id: "tie-1".into(),
            term: "TieTerm".into(),
            aliases: vec![],
            category: None,
            note: None,
            updated_at: "2026-12-17T05:00:00Z".into(),
            deleted_at: Some("2026-12-17T05:00:00Z".into()),
        };
        store
            .merge_entries(std::slice::from_ref(&active_tie))
            .unwrap();
        store.merge_entries(&[delete_tie]).unwrap();
        assert!(store
            .list_active()
            .unwrap()
            .iter()
            .all(|e| e.id != "tie-1"));
        // Re-merging active with same timestamp must NOT resurrect deleted entry
        let rep_tie = store.merge_entries(&[active_tie]).unwrap();
        assert_eq!(rep_tie.skipped, 1);
    }
}
