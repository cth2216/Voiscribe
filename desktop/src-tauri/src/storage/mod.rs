pub mod config;
pub mod credentials;
pub mod dictionary;
pub mod history;

use std::fs::{self, File};
use std::io::Write;
use std::path::Path;

use uuid::Uuid;

pub use config::{
    is_safe_endpoint_id, AppConfig, AppRule, ConfigStore, CustomEndpoint, InputMethod, PolishMode,
    PolisherModel, ReasoningLevel, SttApiModel, SttBackend, TerminalPasteMode, TriggerMode, V1Install,
    LEGACY_CUSTOM_ENDPOINT_ID,
};
pub use credentials::{
    mask_api_key, CredentialSlot, MemorySecretStore, SecretStore, WindowsCredentialStore,
    SYNC_TOKEN_CREDENTIAL_TARGET,
};
pub use dictionary::{
    build_polisher_vocabulary, build_stt_custom_vocabulary, validate_and_normalize_entry,
    DictionaryDocument, DictionaryEntry, DictionaryImportMode, DictionaryMergeReport,
    DictionaryStore, DictionaryUpsertInput, MAX_DICTIONARY_JSON_BYTES,
};
pub use history::{
    current_date_prefix, current_month_key, validate_history_item, validate_usage_event,
    BudgetLedger, HistoryItem, UsageEvent, UsageHistoryStore, MAX_HISTORY_ITEMS,
};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("설정 파일 입출력 오류: {0}")]
    Io(#[from] std::io::Error),
    #[error("설정 JSON 직렬화 오류: {0}")]
    Json(#[from] serde_json::Error),
    #[error("자격 증명 저장소 오류: {0}")]
    Credential(String),
    #[error("데이터 검증 오류: {0}")]
    Validation(String),
}

/// Atomically writes `bytes` to `path` via a sibling temp file + `sync_all` + atomic replace.
pub fn atomic_write(path: &Path, bytes: &[u8]) -> Result<(), StorageError> {
    let parent = path.parent().ok_or_else(|| {
        StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "대상 파일의 상위 디렉터리를 확인할 수 없습니다.",
        ))
    })?;
    fs::create_dir_all(parent)?;

    let file_name = path
        .file_name()
        .and_then(|n| n.to_str())
        .unwrap_or("data");
    let tmp_path = parent.join(format!(".{file_name}.tmp.{}", Uuid::new_v4()));

    {
        let mut f = File::create(&tmp_path)?;
        f.write_all(bytes)?;
        f.sync_all()?;
    }

    if let Err(err) = replace_file_atomic(&tmp_path, path) {
        let _ = fs::remove_file(&tmp_path);
        return Err(StorageError::Io(err));
    }
    Ok(())
}

#[cfg(windows)]
fn replace_file_atomic(tmp_path: &Path, target_path: &Path) -> std::io::Result<()> {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::{
        MoveFileExW, MOVEFILE_REPLACE_EXISTING, MOVEFILE_WRITE_THROUGH,
    };

    fn to_wide(p: &Path) -> Vec<u16> {
        OsStr::new(p).encode_wide().chain(Some(0)).collect()
    }

    let src = to_wide(tmp_path);
    let dst = to_wide(target_path);
    let ok = unsafe {
        MoveFileExW(
            src.as_ptr(),
            dst.as_ptr(),
            MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH,
        )
    };
    if ok == 0 {
        Err(std::io::Error::last_os_error())
    } else {
        Ok(())
    }
}

#[cfg(not(windows))]
fn replace_file_atomic(tmp_path: &Path, target_path: &Path) -> std::io::Result<()> {
    fs::rename(tmp_path, target_path)
}
