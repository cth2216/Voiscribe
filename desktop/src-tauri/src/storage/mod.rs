pub mod config;
pub mod credentials;

pub use config::{AppConfig, ConfigStore, PolishMode, PolisherModel, TerminalPasteMode};
pub use credentials::{mask_api_key, MemorySecretStore, SecretStore, WindowsCredentialStore};

use thiserror::Error;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("설정 파일 입출력 오류: {0}")]
    Io(#[from] std::io::Error),
    #[error("설정 JSON 직렬화 오류: {0}")]
    Json(#[from] serde_json::Error),
    #[error("자격 증명 저장소 오류: {0}")]
    Credential(String),
}
