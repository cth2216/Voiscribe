use std::sync::RwLock;

use serde::{Deserialize, Serialize};
use zeroize::Zeroizing;

use super::config::{is_safe_endpoint_id, LEGACY_CUSTOM_ENDPOINT_ID};
use super::StorageError;

pub const CREDENTIAL_SERVICE: &str = "com.cth2216.voiscribe";
pub const SYNC_TOKEN_CREDENTIAL_TARGET: &str = "com.cth2216.voiscribe/sync_bearer_token";

/// One stored API key per provider, shared by its transcription and polishing models.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum CredentialSlot {
    Gemini,
    #[serde(rename = "openai")]
    OpenAi,
    Groq,
    Anthropic,
    /// Key of the migrated `legacy-custom` profile; other profiles use `for_custom_endpoint`.
    CustomPolisher,
}

impl CredentialSlot {
    pub const ALL: [Self; 5] = [
        Self::Gemini,
        Self::OpenAi,
        Self::Groq,
        Self::Anthropic,
        Self::CustomPolisher,
    ];

    pub fn label(&self) -> &'static str {
        match self {
            Self::Gemini => "Gemini",
            Self::OpenAi => "OpenAI",
            Self::Groq => "Groq",
            Self::Anthropic => "Anthropic",
            Self::CustomPolisher => "커스텀 교정 서버",
        }
    }

    /// The Gemini name is the one v1 wrote, so existing keys keep working.
    fn key_name(&self) -> &'static str {
        match self {
            Self::Gemini => "gemini_api_key",
            Self::OpenAi => "openai_api_key",
            Self::Groq => "groq_api_key",
            Self::Anthropic => "anthropic_api_key",
            Self::CustomPolisher => "custom_polisher_api_key",
        }
    }
}

pub trait SecretStore: Send + Sync {
    fn save_api_key(&self, api_key: &str) -> Result<(), StorageError>;
    fn get_api_key(&self) -> Result<Option<Zeroizing<String>>, StorageError>;
    fn delete_api_key(&self) -> Result<(), StorageError>;
}

pub fn mask_api_key(key: &str) -> String {
    let trimmed = key.trim();
    let chars: Vec<char> = trimmed.chars().collect();
    if chars.len() <= 8 {
        return "••••••••".to_string();
    }
    let prefix: String = chars[..4].iter().collect();
    let suffix: String = chars[chars.len() - 4..].iter().collect();
    format!("{prefix}••••••••{suffix}")
}

#[derive(Debug, Default)]
pub struct MemorySecretStore {
    inner: RwLock<Option<Zeroizing<String>>>,
}

impl MemorySecretStore {
    pub fn new() -> Self {
        Self::default()
    }
}

impl SecretStore for MemorySecretStore {
    fn save_api_key(&self, api_key: &str) -> Result<(), StorageError> {
        let trimmed = api_key.trim();
        if trimmed.is_empty() {
            return Err(StorageError::Credential("API 키가 비어 있습니다.".into()));
        }
        let mut guard = self
            .inner
            .write()
            .map_err(|_| StorageError::Credential("메모리 잠금 오류".into()))?;
        *guard = Some(Zeroizing::new(trimmed.to_string()));
        Ok(())
    }

    fn get_api_key(&self) -> Result<Option<Zeroizing<String>>, StorageError> {
        let guard = self
            .inner
            .read()
            .map_err(|_| StorageError::Credential("메모리 잠금 오류".into()))?;
        Ok(guard.clone())
    }

    fn delete_api_key(&self) -> Result<(), StorageError> {
        let mut guard = self
            .inner
            .write()
            .map_err(|_| StorageError::Credential("메모리 잠금 오류".into()))?;
        *guard = None;
        Ok(())
    }
}

#[derive(Debug, Default)]
pub struct WindowsCredentialStore {
    target_name: String,
}

impl WindowsCredentialStore {
    pub fn for_slot(slot: CredentialSlot) -> Self {
        Self {
            target_name: format!("{CREDENTIAL_SERVICE}/{}", slot.key_name()),
        }
    }

    pub fn for_custom_endpoint(id: &str) -> Result<Self, StorageError> {
        if !is_safe_endpoint_id(id) {
            return Err(StorageError::Credential(
                "커스텀 엔드포인트 ID가 올바르지 않습니다.".into(),
            ));
        }
        // The migrated profile keeps its original credential, so no key has to be moved.
        if id == LEGACY_CUSTOM_ENDPOINT_ID {
            return Ok(Self::for_slot(CredentialSlot::CustomPolisher));
        }
        Ok(Self {
            target_name: format!("{CREDENTIAL_SERVICE}/custom_endpoint_{id}"),
        })
    }

    pub fn for_sync_token() -> Self {
        Self {
            target_name: SYNC_TOKEN_CREDENTIAL_TARGET.to_string(),
        }
    }

    pub fn target_name(&self) -> &str {
        &self.target_name
    }
}

#[cfg(windows)]
mod win_impl {
    use std::ffi::OsStr;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;

    use windows_sys::Win32::Foundation::{GetLastError, ERROR_NOT_FOUND};
    use windows_sys::Win32::Security::Credentials::{
        CredDeleteW, CredFree, CredReadW, CredWriteW, CREDENTIALW, CRED_PERSIST_LOCAL_MACHINE,
        CRED_TYPE_GENERIC,
    };
    use zeroize::Zeroizing;

    use super::{SecretStore, StorageError, WindowsCredentialStore, CREDENTIAL_SERVICE};

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(Some(0)).collect()
    }

    struct CredGuard(*mut CREDENTIALW);

    impl Drop for CredGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    CredFree(self.0.cast());
                }
            }
        }
    }

    impl SecretStore for WindowsCredentialStore {
        fn save_api_key(&self, api_key: &str) -> Result<(), StorageError> {
            let trimmed = api_key.trim();
            if trimmed.is_empty() {
                return Err(StorageError::Credential("API 키가 비어 있습니다.".into()));
            }
            let mut target = to_wide_null(&self.target_name);
            let mut user = to_wide_null(CREDENTIAL_SERVICE);
            let mut blob = Zeroizing::new(trimmed.as_bytes().to_vec());

            let cred = CREDENTIALW {
                Flags: 0,
                Type: CRED_TYPE_GENERIC,
                TargetName: target.as_mut_ptr(),
                Comment: ptr::null_mut(),
                LastWritten: windows_sys::Win32::Foundation::FILETIME {
                    dwLowDateTime: 0,
                    dwHighDateTime: 0,
                },
                CredentialBlobSize: blob.len() as u32,
                CredentialBlob: blob.as_mut_ptr(),
                Persist: CRED_PERSIST_LOCAL_MACHINE,
                AttributeCount: 0,
                Attributes: ptr::null_mut(),
                TargetAlias: ptr::null_mut(),
                UserName: user.as_mut_ptr(),
            };

            let ok = unsafe { CredWriteW(&cred, 0) };
            if ok == 0 {
                let code = unsafe { GetLastError() };
                return Err(StorageError::Credential(format!(
                    "Windows 자격 증명 저장 실패 (Win32 오류 코드: {code})"
                )));
            }
            Ok(())
        }

        fn get_api_key(&self) -> Result<Option<Zeroizing<String>>, StorageError> {
            let target = to_wide_null(&self.target_name);
            let mut cred_ptr: *mut CREDENTIALW = ptr::null_mut();

            let ok = unsafe { CredReadW(target.as_ptr(), CRED_TYPE_GENERIC, 0, &mut cred_ptr) };
            if ok == 0 {
                let code = unsafe { GetLastError() };
                if code == ERROR_NOT_FOUND {
                    return Ok(None);
                }
                return Err(StorageError::Credential(format!(
                    "Windows 자격 증명 조회 실패 (Win32 오류 코드: {code})"
                )));
            }

            let _guard = CredGuard(cred_ptr);
            unsafe {
                let cred = &*cred_ptr;
                if cred.CredentialBlob.is_null() || cred.CredentialBlobSize == 0 {
                    Ok(None)
                } else {
                    let slice = std::slice::from_raw_parts(
                        cred.CredentialBlob,
                        cred.CredentialBlobSize as usize,
                    );
                    let raw = Zeroizing::new(slice.to_vec());
                    let text = std::str::from_utf8(&raw).map_err(|_| {
                        StorageError::Credential("저장된 API 키 형식이 손상되었습니다.".into())
                    })?;
                    Ok(Some(Zeroizing::new(text.to_owned())))
                }
            }
        }

        fn delete_api_key(&self) -> Result<(), StorageError> {
            let target = to_wide_null(&self.target_name);
            let ok = unsafe { CredDeleteW(target.as_ptr(), CRED_TYPE_GENERIC, 0) };
            if ok == 0 {
                let code = unsafe { GetLastError() };
                if code == ERROR_NOT_FOUND {
                    return Ok(());
                }
                return Err(StorageError::Credential(format!(
                    "Windows 자격 증명 삭제 실패 (Win32 오류 코드: {code})"
                )));
            }
            Ok(())
        }
    }
}

#[cfg(not(windows))]
impl SecretStore for WindowsCredentialStore {
    fn save_api_key(&self, _api_key: &str) -> Result<(), StorageError> {
        Err(StorageError::Credential(
            "Windows 자격 증명 관리자는 Windows에서만 지원됩니다.".into(),
        ))
    }

    fn get_api_key(&self) -> Result<Option<Zeroizing<String>>, StorageError> {
        Ok(None)
    }

    fn delete_api_key(&self) -> Result<(), StorageError> {
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn memory_secret_store_lifecycle() {
        let store = MemorySecretStore::new();
        assert!(store.get_api_key().expect("empty").is_none());

        store
            .save_api_key("  fake-gemini-key-12345678  ")
            .expect("save");
        let got = store.get_api_key().expect("get").expect("some");
        assert_eq!(got.as_str(), "fake-gemini-key-12345678");
        assert_eq!(mask_api_key(got.as_str()), "fake••••••••5678");

        store.delete_api_key().expect("delete");
        assert!(store.get_api_key().expect("after delete").is_none());
    }

    #[test]
    fn slots_have_distinct_targets_and_gemini_keeps_the_v1_name() {
        assert_eq!(
            WindowsCredentialStore::for_slot(CredentialSlot::Gemini).target_name(),
            "com.cth2216.voiscribe/gemini_api_key"
        );
        let targets: std::collections::HashSet<String> = CredentialSlot::ALL
            .iter()
            .map(|s| WindowsCredentialStore::for_slot(*s).target_name().to_string())
            .collect();
        assert_eq!(targets.len(), CredentialSlot::ALL.len());
    }

    #[test]
    fn custom_endpoints_have_their_own_targets_and_reject_unsafe_ids() {
        let target = |id: &str| {
            WindowsCredentialStore::for_custom_endpoint(id).map(|s| s.target_name().to_string())
        };
        assert_eq!(
            target("groq-llm").unwrap(),
            "com.cth2216.voiscribe/custom_endpoint_groq-llm"
        );
        assert_eq!(
            target("legacy-custom").unwrap(),
            "com.cth2216.voiscribe/custom_polisher_api_key"
        );
        for id in ["", "../gemini_api_key", "A", "a b", "한글"] {
            assert!(target(id).is_err(), "{id}");
        }
    }

    #[test]
    fn mask_short_key_never_leaks() {
        assert_eq!(mask_api_key("12345678"), "••••••••");
        assert_eq!(mask_api_key("abc"), "••••••••");
    }
}
