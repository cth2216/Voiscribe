use std::fs::{self, File, OpenOptions};
use std::io::{Read, Write};
use std::path::{Path, PathBuf};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use reqwest::{header, Client, StatusCode};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use tokio::sync::watch;
use uuid::Uuid;

pub const MODEL_PROGRESS_EVENT_NAME: &str = "voiscribe://model-progress";
const EMBEDDED_MANIFEST_JSON: &str =
    include_str!("../../../../../shared/schema/local_models.v1.json");
const STAGING_DIR: &str = ".download";
const PROGRESS_INTERVAL: Duration = Duration::from_millis(200);
const CANCELLED: &str = "모델 다운로드를 취소했습니다. 다시 설치하면 이어받습니다.";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum EngineKind {
    Tinyasr,
    Whisper,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum FileRole {
    Model,
    Vad,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Compression {
    None,
    Gzip,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelFile {
    role: FileRole,
    url: String,
    pub file_name: String,
    compression: Compression,
    size_bytes: u64,
    sha256: String,
    installed_size_bytes: u64,
    installed_sha256: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Attribution {
    pub name: String,
    pub license: String,
    pub notice: String,
    pub url: String,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalModel {
    pub id: String,
    pub display_name: String,
    pub engine: EngineKind,
    pub languages: Vec<String>,
    pub files: Vec<ModelFile>,
    pub attributions: Vec<Attribution>,
}

impl LocalModel {
    pub fn file(&self, role: FileRole) -> Option<&ModelFile> {
        self.files.iter().find(|f| f.role == role)
    }

    fn download_bytes(&self) -> u64 {
        self.files.iter().map(|f| f.size_bytes).sum()
    }

    fn installed_bytes(&self) -> u64 {
        self.files.iter().map(|f| f.installed_size_bytes).sum()
    }
}

#[derive(Deserialize)]
struct Manifest {
    models: Vec<LocalModel>,
}

pub fn catalog() -> &'static [LocalModel] {
    static MANIFEST: OnceLock<Manifest> = OnceLock::new();
    &MANIFEST
        .get_or_init(|| {
            serde_json::from_str(EMBEDDED_MANIFEST_JSON)
                .expect("embedded shared/schema/local_models.v1.json must be valid")
        })
        .models
}

pub fn find_model(model_id: &str) -> Result<&'static LocalModel, String> {
    catalog()
        .iter()
        .find(|m| m.id == model_id)
        .ok_or_else(|| format!("알 수 없는 로컬 모델입니다: {model_id}"))
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LocalModelInfo {
    pub id: String,
    pub display_name: String,
    pub engine: EngineKind,
    pub languages: Vec<String>,
    pub download_bytes: u64,
    pub installed_bytes: u64,
    pub installed: bool,
    /// Bytes already on disk from an interrupted download.
    pub partial_bytes: u64,
    pub attributions: Vec<Attribution>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum InstallPhase {
    Downloading,
    Verifying,
    Completed,
    Cancelled,
    Failed,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelProgress {
    pub model_id: String,
    pub phase: InstallPhase,
    pub downloaded_bytes: u64,
    pub total_bytes: u64,
    pub message: Option<String>,
}

struct ActiveInstall {
    model_id: String,
    cancel: watch::Sender<bool>,
}

pub struct LocalModelManager {
    root: PathBuf,
    active: Mutex<Option<ActiveInstall>>,
    free_bytes: fn(&Path) -> std::io::Result<u64>,
}

/// Clears the "install running" marker on every exit path.
struct ActiveGuard<'a>(&'a LocalModelManager);

impl Drop for ActiveGuard<'_> {
    fn drop(&mut self) {
        *self.0.active() = None;
    }
}

impl LocalModelManager {
    pub fn new(root: PathBuf) -> Self {
        Self {
            root,
            active: Mutex::new(None),
            free_bytes: free_disk_bytes,
        }
    }

    pub fn default_location() -> Self {
        let base = dirs::data_local_dir().unwrap_or_else(std::env::temp_dir);
        Self::new(base.join("voiscribe").join("models"))
    }

    fn active(&self) -> std::sync::MutexGuard<'_, Option<ActiveInstall>> {
        self.active.lock().unwrap_or_else(|e| e.into_inner())
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    pub fn model_dir(&self, model_id: &str) -> PathBuf {
        self.root.join(model_id)
    }

    fn staging_dir(&self, model_id: &str) -> PathBuf {
        self.root.join(STAGING_DIR).join(model_id)
    }

    fn has_files(&self, model: &LocalModel) -> bool {
        let dir = self.model_dir(&model.id);
        model
            .files
            .iter()
            .all(|f| file_len(&dir.join(&f.file_name)) == f.installed_size_bytes)
    }

    /// Compares sizes only: hashes are checked at install time and again when the model is loaded.
    pub fn is_installed(&self, model_id: &str) -> bool {
        find_model(model_id).is_ok_and(|m| self.has_files(m))
    }

    pub fn ensure_installed(&self, model_id: &str) -> Result<(), String> {
        if self.is_installed(model_id) {
            return Ok(());
        }
        Err("로컬 음성 인식 모델이 없습니다. 설정 → 음성 전사에서 모델을 설치해 주세요.".to_string())
    }

    pub fn list(&self) -> Vec<LocalModelInfo> {
        catalog()
            .iter()
            .map(|m| {
                let staging = self.staging_dir(&m.id);
                LocalModelInfo {
                    id: m.id.clone(),
                    display_name: m.display_name.clone(),
                    engine: m.engine,
                    languages: m.languages.clone(),
                    download_bytes: m.download_bytes(),
                    installed_bytes: m.installed_bytes(),
                    installed: self.has_files(m),
                    partial_bytes: m
                        .files
                        .iter()
                        .map(|f| {
                            if staging.join(&f.file_name).exists() {
                                f.size_bytes
                            } else {
                                file_len(&part_path(&staging, f))
                            }
                        })
                        .sum(),
                    attributions: m.attributions.clone(),
                }
            })
            .collect()
    }

    pub fn installing_model_id(&self) -> Option<String> {
        self.active().as_ref().map(|a| a.model_id.clone())
    }

    /// Returns false when nothing is being installed.
    pub fn cancel_install(&self) -> bool {
        match self.active().as_ref() {
            Some(active) => {
                active.cancel.send_replace(true);
                true
            }
            None => false,
        }
    }

    /// Downloads, verifies and moves a model into place next to the current one.
    /// Until this returns `Ok`, the current model stays untouched.
    pub async fn install(
        &self,
        model_id: &str,
        on_progress: impl Fn(ModelProgress) + Send + Sync,
    ) -> Result<(), String> {
        self.install_model(find_model(model_id)?, on_progress).await
    }

    async fn install_model(
        &self,
        model: &LocalModel,
        on_progress: impl Fn(ModelProgress) + Send + Sync,
    ) -> Result<(), String> {
        let (cancel, cancelled) = watch::channel(false);
        {
            let mut active = self.active();
            if active.is_some() {
                return Err("다른 모델을 설치하는 중입니다.".to_string());
            }
            *active = Some(ActiveInstall {
                model_id: model.id.clone(),
                cancel,
            });
        }
        let _guard = ActiveGuard(self);

        let total_bytes = model.download_bytes();
        let report = |phase, downloaded_bytes, message| {
            on_progress(ModelProgress {
                model_id: model.id.clone(),
                phase,
                downloaded_bytes,
                total_bytes,
                message,
            })
        };
        let result = if self.has_files(model) {
            Ok(())
        } else {
            self.fetch_and_place(model, cancelled.clone(), &report).await
        };
        match &result {
            Ok(()) => report(InstallPhase::Completed, total_bytes, None),
            Err(msg) => {
                let phase = if *cancelled.borrow() {
                    InstallPhase::Cancelled
                } else {
                    InstallPhase::Failed
                };
                report(phase, 0, Some(msg.clone()));
            }
        }
        result
    }

    async fn fetch_and_place(
        &self,
        model: &LocalModel,
        cancelled: watch::Receiver<bool>,
        report: &(impl Fn(InstallPhase, u64, Option<String>) + Send + Sync),
    ) -> Result<(), String> {
        let staging = self.staging_dir(&model.id);
        fs::create_dir_all(&staging).map_err(io_error)?;

        let free = (self.free_bytes)(&self.root).map_err(io_error)?;
        let needed = model.installed_bytes() * 2;
        if free < needed {
            return Err(format!(
                "디스크 여유 공간이 부족합니다. {}MB가 필요하지만 {}MB만 남아 있습니다.",
                needed / 1_000_000,
                free / 1_000_000
            ));
        }

        let client = Client::builder()
            .https_only(!cfg!(test))
            .connect_timeout(Duration::from_secs(15))
            .read_timeout(Duration::from_secs(60))
            .build()
            .map_err(|_| network_error())?;

        let mut done_bytes = 0;
        for file in &model.files {
            let target = staging.join(&file.file_name);
            // A previous interrupted installation may have left stale files in staging.
            if target.exists() {
                let path = target.clone();
                let expected = (file.installed_size_bytes, file.installed_sha256.clone());
                tokio::task::spawn_blocking(move || {
                    let mut input = File::open(&path)?;
                    let actual = copy_hashed(&mut input, &mut std::io::sink(), expected.0)?;
                    drop(input);
                    if actual != expected {
                        fs::remove_file(path)?;
                    }
                    Ok::<_, std::io::Error>(())
                })
                .await
                .map_err(|_| integrity_error())?
                .map_err(io_error)?;
            }
            if !target.exists() {
                let part = part_path(&staging, file);
                download(&client, file, &part, cancelled.clone(), |bytes| {
                    report(InstallPhase::Downloading, done_bytes + bytes, None)
                })
                .await?;
                report(InstallPhase::Verifying, done_bytes + file.size_bytes, None);
                let spec = file.clone();
                tokio::task::spawn_blocking(move || verify_and_unpack(&spec, &part, &target))
                    .await
                    .map_err(|_| "모델 파일을 검증하지 못했습니다.".to_string())??;
            }
            done_bytes += file.size_bytes;
            if *cancelled.borrow() {
                return Err(CANCELLED.to_string());
            }
        }

        let dir = self.model_dir(&model.id);
        if dir.exists() {
            // Only an incomplete folder gets here, because a complete one returns early.
            fs::remove_dir_all(&dir).map_err(io_error)?;
        }
        fs::rename(&staging, &dir).map_err(io_error)
    }

    /// Deletes every downloaded model except `keep`. The caller must have unloaded them.
    pub fn remove_others(&self, keep: &str) -> Result<(), String> {
        for model in catalog().iter().filter(|m| m.id != keep) {
            self.remove(&model.id)?;
        }
        Ok(())
    }

    /// Deletes a model and any partial download of it. The caller must have unloaded it.
    pub fn remove(&self, model_id: &str) -> Result<(), String> {
        find_model(model_id)?;
        if self.installing_model_id().as_deref() == Some(model_id) {
            return Err("설치 중인 모델은 삭제할 수 없습니다. 먼저 설치를 취소해 주세요.".to_string());
        }
        for dir in [self.model_dir(model_id), self.staging_dir(model_id)] {
            if !dir.exists() {
                continue;
            }
            // Renaming first means a half-finished delete never looks like an installed model.
            let trash = self
                .root
                .join(STAGING_DIR)
                .join(format!("trash-{}", Uuid::new_v4()));
            fs::create_dir_all(self.root.join(STAGING_DIR)).map_err(io_error)?;
            fs::rename(&dir, &trash).map_err(io_error)?;
            fs::remove_dir_all(&trash).map_err(io_error)?;
        }
        Ok(())
    }
}

/// Re-checks installed files against the manifest. Hashes every byte, so call it only when loading a model.
pub(super) fn verify_installed(model: &LocalModel, dir: &Path) -> std::io::Result<()> {
    for file in &model.files {
        let mut input = File::open(dir.join(&file.file_name))?;
        let actual = copy_hashed(&mut input, &mut std::io::sink(), file.installed_size_bytes)?;
        if actual != (file.installed_size_bytes, file.installed_sha256.clone()) {
            return Err(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                format!("{} does not match its pinned SHA-256", file.file_name),
            ));
        }
    }
    Ok(())
}

fn part_path(staging: &Path, file: &ModelFile) -> PathBuf {
    staging.join(format!("{}.part", file.file_name))
}

fn file_len(path: &Path) -> u64 {
    fs::metadata(path).map_or(0, |m| m.len())
}

fn io_error(err: std::io::Error) -> String {
    format!("모델 파일을 처리하지 못했습니다: {err}")
}

fn network_error() -> String {
    "모델을 내려받지 못했습니다. 인터넷 연결을 확인하고 다시 시도하면 이어받습니다.".to_string()
}

/// Downloads into `part`, continuing from whatever is already there.
async fn download(
    client: &Client,
    file: &ModelFile,
    part: &Path,
    mut cancelled: watch::Receiver<bool>,
    on_bytes: impl Fn(u64),
) -> Result<(), String> {
    let mut have = file_len(part);
    if have > file.size_bytes {
        fs::remove_file(part).map_err(io_error)?;
        have = 0;
    }
    if have == file.size_bytes {
        return Ok(());
    }

    let transfer = async {
        let mut request = client.get(&file.url);
        if have > 0 {
            request = request.header(header::RANGE, format!("bytes={have}-"));
        }
        let mut resp = request.send().await.map_err(|_| network_error())?;
        let resumed = resp.status() == StatusCode::PARTIAL_CONTENT
            && resp
                .headers()
                .get(header::CONTENT_RANGE)
                .and_then(|v| v.to_str().ok())
                .is_some_and(|v| v.starts_with(&format!("bytes {have}-")));
        if !resumed {
            if resp.status() != StatusCode::OK {
                return Err(format!(
                    "모델 서버가 요청을 거부했습니다 (HTTP {}). 잠시 후 다시 시도해 주세요.",
                    resp.status().as_u16()
                ));
            }
            // The server ignored the range and is sending the whole file.
            have = 0;
        }
        let mut out = OpenOptions::new()
            .create(true)
            .write(true)
            .append(resumed)
            .truncate(!resumed)
            .open(part)
            .map_err(io_error)?;

        on_bytes(have);
        let mut last_report = Instant::now();
        while let Some(chunk) = resp.chunk().await.map_err(|_| network_error())? {
            have += chunk.len() as u64;
            if have > file.size_bytes {
                break;
            }
            out.write_all(&chunk).map_err(io_error)?;
            if last_report.elapsed() >= PROGRESS_INTERVAL {
                on_bytes(have);
                last_report = Instant::now();
            }
        }
        out.sync_all().map_err(io_error)?;
        if have < file.size_bytes {
            return Err(network_error());
        }
        if have > file.size_bytes {
            drop(out);
            let _ = fs::remove_file(part);
            return Err(integrity_error());
        }
        Ok(())
    };
    tokio::select! {
        result = transfer => result,
        _ = cancelled.wait_for(|c| *c) => Err(CANCELLED.to_string()),
    }
}

fn integrity_error() -> String {
    "내려받은 모델 파일이 원본과 다릅니다(SHA-256 불일치). 다시 설치해 주세요.".to_string()
}

/// Checks the downloaded bytes, then produces the installed file and checks that too.
fn verify_and_unpack(file: &ModelFile, part: &Path, target: &Path) -> Result<(), String> {
    let mut source = File::open(part).map_err(io_error)?;
    let downloaded = copy_hashed(&mut source, &mut std::io::sink(), u64::MAX).map_err(io_error)?;
    if downloaded != (file.size_bytes, file.sha256.clone()) {
        let _ = fs::remove_file(part);
        return Err(integrity_error());
    }
    drop(source);
    if file.compression == Compression::None {
        return fs::rename(part, target).map_err(io_error);
    }

    let unpacked = target.with_extension("unpacking");
    let mut gz = flate2::read::GzDecoder::new(File::open(part).map_err(io_error)?);
    let mut out = File::create(&unpacked).map_err(io_error)?;
    let result = copy_hashed(&mut gz, &mut out, file.installed_size_bytes).map_err(io_error)?;
    out.sync_all().map_err(io_error)?;
    drop((gz, out));
    if result != (file.installed_size_bytes, file.installed_sha256.clone()) {
        let _ = fs::remove_file(&unpacked);
        let _ = fs::remove_file(part);
        return Err(integrity_error());
    }
    fs::rename(&unpacked, target).map_err(io_error)?;
    fs::remove_file(part).map_err(io_error)
}

/// Streams `from` into `to`, stopping once more than `max` bytes came through.
fn copy_hashed(
    from: &mut impl Read,
    to: &mut impl Write,
    max: u64,
) -> std::io::Result<(u64, String)> {
    let mut hasher = Sha256::new();
    let mut buf = vec![0u8; 1024 * 1024];
    let mut total = 0;
    while total <= max {
        let n = from.read(&mut buf)?;
        if n == 0 {
            break;
        }
        hasher.update(&buf[..n]);
        to.write_all(&buf[..n])?;
        total += n as u64;
    }
    Ok((total, format!("{:x}", hasher.finalize())))
}

#[cfg(windows)]
fn free_disk_bytes(dir: &Path) -> std::io::Result<u64> {
    use std::os::windows::ffi::OsStrExt;
    use windows_sys::Win32::Storage::FileSystem::GetDiskFreeSpaceExW;

    let wide: Vec<u16> = dir.as_os_str().encode_wide().chain(Some(0)).collect();
    let mut free = 0u64;
    let ok = unsafe {
        GetDiskFreeSpaceExW(
            wide.as_ptr(),
            &mut free,
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        )
    };
    if ok == 0 {
        Err(std::io::Error::last_os_error())
    } else {
        Ok(free)
    }
}

#[cfg(not(windows))]
fn free_disk_bytes(_dir: &Path) -> std::io::Result<u64> {
    Ok(u64::MAX)
}

#[cfg(test)]
mod tests {
    use std::sync::Arc;

    use tempfile::tempdir;

    use super::*;
    use crate::providers::common::test_support::{spawn_mock_server, MockResponse};

    fn sha(bytes: &[u8]) -> String {
        format!("{:x}", Sha256::digest(bytes))
    }

    fn gzip(bytes: &[u8]) -> Vec<u8> {
        let mut enc = flate2::write::GzEncoder::new(Vec::new(), flate2::Compression::default());
        enc.write_all(bytes).unwrap();
        enc.finish().unwrap()
    }

    /// Same shape as TinyASR: one gzip file and one plain file.
    fn test_model(base: &str, id: &str, model: &[u8], vad: &[u8]) -> LocalModel {
        let gz = gzip(model);
        LocalModel {
            id: id.into(),
            display_name: id.into(),
            engine: EngineKind::Tinyasr,
            languages: vec!["ko".into()],
            attributions: vec![],
            files: vec![
                ModelFile {
                    role: FileRole::Model,
                    url: format!("{base}/model.gz"),
                    file_name: "model.bin".into(),
                    compression: Compression::Gzip,
                    size_bytes: gz.len() as u64,
                    sha256: sha(&gz),
                    installed_size_bytes: model.len() as u64,
                    installed_sha256: sha(model),
                },
                ModelFile {
                    role: FileRole::Vad,
                    url: format!("{base}/vad"),
                    file_name: "vad.bin".into(),
                    compression: Compression::None,
                    size_bytes: vad.len() as u64,
                    sha256: sha(vad),
                    installed_size_bytes: vad.len() as u64,
                    installed_sha256: sha(vad),
                },
            ],
        }
    }

    const MODEL: &[u8] = b"model weights model weights model weights";
    const VAD: &[u8] = b"voice activity detector";

    fn respond(path: &str, range: Option<&String>) -> MockResponse {
        let body = match path {
            "/model.gz" => gzip(MODEL),
            _ => VAD.to_vec(),
        };
        let from: usize = range
            .and_then(|r| r.strip_prefix("bytes=")?.strip_suffix('-')?.parse().ok())
            .unwrap_or(0);
        MockResponse {
            status: if range.is_some() { 206 } else { 200 },
            headers: vec![(
                "Content-Range".into(),
                format!("bytes {from}-{}/{}", body.len() - 1, body.len()),
            )],
            body: body[from..].to_vec(),
        }
    }

    #[tokio::test]
    async fn installs_verifies_unpacks_and_reports_progress() {
        let (base, _) = spawn_mock_server(|r, _| respond(&r.path, None)).await;
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().join("models"));
        let model = test_model(&base, "m", MODEL, VAD);
        let events = Mutex::new(Vec::new());
        mgr.install_model(&model, |p| events.lock().unwrap().push(p))
            .await
            .expect("install");

        assert_eq!(fs::read(mgr.model_dir("m").join("model.bin")).unwrap(), MODEL);
        assert_eq!(fs::read(mgr.model_dir("m").join("vad.bin")).unwrap(), VAD);
        assert_eq!(fs::read_dir(mgr.model_dir("m")).unwrap().count(), 2);
        assert!(!mgr.staging_dir("m").exists());
        assert!(mgr.has_files(&model));
        verify_installed(&model, &mgr.model_dir("m")).expect("intact files");
        assert!(mgr.installing_model_id().is_none());
        let events = events.into_inner().unwrap();
        assert!(events.iter().any(|e| e.phase == InstallPhase::Verifying));
        let last = events.last().unwrap();
        assert_eq!(last.phase, InstallPhase::Completed);
        assert_eq!(last.downloaded_bytes, last.total_bytes);
    }

    #[test]
    fn same_size_tampering_is_caught_before_loading() {
        let dir = tempdir().unwrap();
        let model = test_model("http://unused", "m", MODEL, VAD);
        fs::write(dir.path().join("model.bin"), MODEL).unwrap();
        fs::write(dir.path().join("vad.bin"), VAD).unwrap();
        verify_installed(&model, dir.path()).expect("intact files");

        let mut tampered = VAD.to_vec();
        tampered[0] ^= 1;
        fs::write(dir.path().join("vad.bin"), &tampered).unwrap();
        assert!(verify_installed(&model, dir.path()).is_err());
        let err = super::super::load_engine(&model, dir.path()).err().unwrap();
        assert!(err.to_string().contains("다시 설치"));

        fs::remove_file(dir.path().join("vad.bin")).unwrap();
        assert!(verify_installed(&model, dir.path()).is_err());
    }

    #[tokio::test]
    async fn replaces_corrupt_staged_files_even_when_size_matches() {
        let (base, _) = spawn_mock_server(|r, _| respond(&r.path, None)).await;
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().join("models"));
        let model = test_model(&base, "m", MODEL, VAD);
        fs::create_dir_all(mgr.staging_dir("m")).unwrap();
        fs::write(mgr.staging_dir("m").join("model.bin"), vec![0; MODEL.len()]).unwrap();
        mgr.install_model(&model, |_| {}).await.unwrap();
        assert_eq!(fs::read(mgr.model_dir("m").join("model.bin")).unwrap(), MODEL);
    }

    #[tokio::test]
    async fn resumes_a_partial_download_with_a_range_request() {
        for server_supports_range in [true, false] {
            let (base, reqs) = spawn_mock_server(move |r, _| {
                respond(
                    &r.path,
                    r.headers.get("range").filter(|_| server_supports_range),
                )
            })
            .await;
            let dir = tempdir().unwrap();
            let mgr = LocalModelManager::new(dir.path().to_path_buf());
            let model = test_model(&base, "m", MODEL, VAD);
            fs::create_dir_all(mgr.staging_dir("m")).unwrap();
            let part = part_path(&mgr.staging_dir("m"), &model.files[0]);
            fs::write(&part, &gzip(MODEL)[..9]).unwrap();

            mgr.install_model(&model, |_| {}).await.expect("install");
            assert_eq!(fs::read(mgr.model_dir("m").join("model.bin")).unwrap(), MODEL);
            let reqs = reqs.lock().unwrap();
            assert_eq!(reqs[0].headers["range"], "bytes=9-");
            assert!(!reqs[1].headers.contains_key("range"));
        }
    }

    #[tokio::test]
    async fn corrupt_download_is_rejected_and_the_next_try_starts_clean() {
        let (base, _) = spawn_mock_server(|r, _| {
            let mut resp = respond(&r.path, None);
            if r.path == "/vad" {
                resp.body[0] ^= 1;
            }
            resp
        })
        .await;
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().to_path_buf());
        fs::create_dir_all(mgr.model_dir("old")).unwrap();
        fs::write(mgr.model_dir("old").join("keep.bin"), b"old").unwrap();
        let model = test_model(&base, "m", MODEL, VAD);
        let last = Mutex::new(None);
        let err = mgr
            .install_model(&model, |p| *last.lock().unwrap() = Some(p.phase))
            .await
            .expect_err("must reject");
        assert!(err.contains("SHA-256"));
        assert_eq!(*last.lock().unwrap(), Some(InstallPhase::Failed));
        assert!(!mgr.model_dir("m").exists());
        assert!(!part_path(&mgr.staging_dir("m"), &model.files[1]).exists());
        assert!(mgr.model_dir("old").join("keep.bin").exists());
    }

    #[tokio::test]
    async fn wrong_unpacked_content_is_rejected() {
        let (base, _) = spawn_mock_server(|r, _| respond(&r.path, None)).await;
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().to_path_buf());
        let mut model = test_model(&base, "m", MODEL, VAD);
        model.files[0].installed_sha256 = sha(b"something else");
        assert!(mgr.install_model(&model, |_| {}).await.is_err());
        // A gzip that expands past the expected size must not fill the disk.
        let mut model = test_model(&base, "m", MODEL, VAD);
        model.files[0].installed_size_bytes = 3;
        assert!(mgr.install_model(&model, |_| {}).await.is_err());
        assert!(!mgr.model_dir("m").exists());
    }

    #[tokio::test]
    async fn refuses_when_free_space_is_below_twice_the_model_size() {
        let (base, reqs) = spawn_mock_server(|r, _| respond(&r.path, None)).await;
        let dir = tempdir().unwrap();
        let mut mgr = LocalModelManager::new(dir.path().to_path_buf());
        mgr.free_bytes = |_| Ok((MODEL.len() + VAD.len()) as u64 * 2 - 1);
        let model = test_model(&base, "m", MODEL, VAD);
        let err = mgr.install_model(&model, |_| {}).await.expect_err("full");
        assert!(err.contains("여유 공간"));
        assert!(reqs.lock().unwrap().is_empty());
        mgr.free_bytes = |_| Ok((MODEL.len() + VAD.len()) as u64 * 2);
        mgr.install_model(&model, |_| {}).await.expect("fits");
        assert!(free_disk_bytes(dir.path()).unwrap() > 0);
    }

    #[tokio::test]
    async fn cancel_interrupts_a_stalled_download_and_keeps_the_partial_file() {
        // Accepts the connection, sends the headers and a few bytes, then goes silent.
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let base = format!("http://{}", listener.local_addr().unwrap());
        let gz = gzip(MODEL);
        let head = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n", gz.len());
        tokio::spawn(async move {
            use tokio::io::{AsyncReadExt, AsyncWriteExt};
            let (mut sock, _) = listener.accept().await.unwrap();
            let _ = sock.read(&mut [0u8; 2048]).await;
            let _ = sock.write_all(head.as_bytes()).await;
            let _ = sock.write_all(&gz[..5]).await;
            std::future::pending::<()>().await;
        });
        let dir = tempdir().unwrap();
        let mgr = Arc::new(LocalModelManager::new(dir.path().to_path_buf()));
        let model = test_model(&base, "m", MODEL, VAD);
        let part = part_path(&mgr.staging_dir("m"), &model.files[0]);
        let last = Arc::new(Mutex::new(None));
        let job = tokio::spawn({
            let (mgr, model, last) = (Arc::clone(&mgr), model.clone(), Arc::clone(&last));
            async move {
                mgr.install_model(&model, |p| *last.lock().unwrap() = Some(p.phase))
                    .await
            }
        });
        while file_len(&part) < 5 {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
        assert!(mgr.install_model(&model, |_| {}).await.is_err(), "one at a time");
        assert!(mgr.cancel_install());
        assert!(job.await.unwrap().is_err());
        assert_eq!(*last.lock().unwrap(), Some(InstallPhase::Cancelled));
        assert_eq!(file_len(&part), 5);
        assert!(!mgr.cancel_install());
    }

    /// Real servers: `cargo test --lib real_download -- --ignored --nocapture` (about 40 MB).
    #[tokio::test]
    #[ignore]
    async fn real_download_can_be_cancelled_and_resumed() {
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().to_path_buf());
        let first = mgr
            .install("tinyasr-ko", |p| {
                if p.downloaded_bytes > 5_000_000 {
                    mgr.cancel_install();
                }
            })
            .await;
        assert_eq!(first.unwrap_err(), CANCELLED);
        let kept = mgr.list()[0].partial_bytes;
        assert!(kept > 5_000_000);

        let resumed_from = Mutex::new(None);
        mgr.install("tinyasr-ko", |p| {
            resumed_from.lock().unwrap().get_or_insert(p.downloaded_bytes);
        })
        .await
        .expect("resume");
        assert_eq!(*resumed_from.lock().unwrap(), Some(kept));
        assert!(mgr.is_installed("tinyasr-ko"));
    }

    #[test]
    fn listing_removing_and_installed_checks_follow_the_files() {
        let dir = tempdir().unwrap();
        let mgr = LocalModelManager::new(dir.path().to_path_buf());
        assert_eq!(mgr.list().len(), 3);
        assert!(mgr.list().iter().all(|m| !m.installed && m.partial_bytes == 0));
        assert!(mgr.ensure_installed("tinyasr-ko").unwrap_err().contains("설치"));

        for id in ["tinyasr-ko", "whisper-small-q5"] {
            fs::create_dir_all(mgr.model_dir(id)).unwrap();
            for f in &find_model(id).unwrap().files {
                let out = File::create(mgr.model_dir(id).join(&f.file_name)).unwrap();
                out.set_len(f.installed_size_bytes).unwrap();
            }
            assert!(mgr.is_installed(id));
        }
        mgr.remove_others("whisper-small-q5").unwrap();
        assert!(!mgr.is_installed("tinyasr-ko"));
        assert!(mgr.is_installed("whisper-small-q5"));
        mgr.remove("whisper-small-q5").unwrap();
        assert!(!mgr.model_dir("whisper-small-q5").exists());
        for bad in ["..", "", "../voiscribe"] {
            assert!(mgr.remove(bad).is_err());
            assert!(!mgr.is_installed(bad));
        }
    }
}
