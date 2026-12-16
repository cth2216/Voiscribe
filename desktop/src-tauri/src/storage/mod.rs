pub mod config;
pub mod credentials;
pub mod dictionary;
pub mod history;

pub use config::{
    AppConfig, AppRule, ConfigStore, PolishMode, PolisherModel, TerminalPasteMode, TriggerMode,
};
pub use credentials::{
    mask_api_key, MemorySecretStore, SecretStore, WindowsCredentialStore,
    SYNC_TOKEN_CREDENTIAL_TARGET,
};
pub use dictionary::{
    build_polisher_vocabulary, build_stt_custom_vocabulary, DictionaryDocument, DictionaryEntry,
    DictionaryImportMode, DictionaryMergeReport, DictionaryStore, DictionaryUpsertInput,
};
pub use history::{
    current_date_prefix, current_month_key, HistoryItem, UsageEvent, UsageHistoryStore,
    MAX_HISTORY_ITEMS,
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
