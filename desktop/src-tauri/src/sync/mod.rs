use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr};
use std::sync::{Arc, Mutex};

use axum::extract::{ConnectInfo, DefaultBodyLimit, Request, State};
use axum::http::{header, HeaderMap, StatusCode};
use axum::middleware::{self, Next};
use axum::response::{IntoResponse, Response};
use axum::routing::{get, post};
use axum::{Json, Router};
use chrono::{DateTime, FixedOffset, Utc};
use qrcode::{Color, QrCode};
use reqwest::Url;
use serde::{Deserialize, Serialize};
use subtle::ConstantTimeEq;
use tokio::net::TcpListener;
use tokio::sync::oneshot;
use zeroize::Zeroizing;

use crate::storage::{
    current_month_key, validate_and_normalize_entry, validate_history_item, validate_usage_event,
    AppConfig, DictionaryEntry, DictionaryStore, HistoryItem, SecretStore, UsageEvent,
    UsageHistoryStore,
};

pub const SYNC_SCHEMA_VERSION: u32 = 1;
pub const MAX_SYNC_BODY_BYTES: usize = 5 * 1024 * 1024; // 5 MiB request hard cap
pub const SAFE_SYNC_RESPONSE_BYTES: usize = 4 * 1024 * 1024; // 4 MiB response safe budget
pub const PAIRING_CLIPBOARD_CLEAR_SECS: u64 = 60;

/// Checks whether a peer IP belongs to loopback (`127.0.0.1`, `::1`),
/// Tailscale IPv4 CGNAT (`100.64.0.0/10`), or Tailscale IPv6 (`fd7a:115c:a1e0::/48`).
pub fn is_allowed_sync_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_allowed_ipv4(v4),
        IpAddr::V6(v6) => {
            if let Some(mapped_v4) = v6.to_ipv4_mapped() {
                return is_allowed_ipv4(mapped_v4);
            }
            is_allowed_ipv6(v6)
        }
    }
}

fn is_allowed_ipv4(v4: Ipv4Addr) -> bool {
    if v4.is_loopback() {
        return true;
    }
    let octets = v4.octets();
    // 100.64.0.0/10 -> first octet 100, top 2 bits of second octet == 01 (64..=127)
    octets[0] == 100 && (octets[1] & 0b1100_0000) == 64
}

fn is_allowed_ipv6(v6: Ipv6Addr) -> bool {
    if v6.is_loopback() {
        return true;
    }
    let segs = v6.segments();
    // fd7a:115c:a1e0::/48
    segs[0] == 0xfd7a && segs[1] == 0x115c && segs[2] == 0xa1e0
}

/// Generates a cryptographically secure 256-bit (64 hex chars) Bearer token.
pub fn generate_sync_token() -> Result<Zeroizing<String>, String> {
    let mut bytes = Zeroizing::new([0u8; 32]);
    getrandom::getrandom(bytes.as_mut())
        .map_err(|e| format!("보안 동기화 토큰 생성 실패: {e}"))?;
    let mut hex = String::with_capacity(64);
    for b in bytes.iter() {
        hex.push_str(&format!("{b:02x}"));
    }
    Ok(Zeroizing::new(hex))
}

/// Constant-time Bearer token verification using `subtle::ConstantTimeEq`.
pub fn verify_bearer_token(auth_header: Option<&str>, expected_token: &str) -> bool {
    let Some(header_val) = auth_header else {
        return false;
    };
    let Some(provided) = header_val.strip_prefix("Bearer ") else {
        return false;
    };
    let provided = provided.trim();
    if provided.is_empty() || expected_token.is_empty() {
        return false;
    }
    bool::from(provided.as_bytes().ct_eq(expected_token.as_bytes()))
}

pub fn ensure_sync_token(store: &dyn SecretStore) -> Result<Zeroizing<String>, String> {
    if let Some(existing) = store.get_api_key().map_err(|e| e.to_string())? {
        if !existing.trim().is_empty() {
            return Ok(existing);
        }
    }
    let fresh = generate_sync_token()?;
    store
        .save_api_key(fresh.as_str())
        .map_err(|e| e.to_string())?;
    Ok(fresh)
}

pub fn regenerate_sync_token(store: &dyn SecretStore) -> Result<Zeroizing<String>, String> {
    let fresh = generate_sync_token()?;
    store
        .save_api_key(fresh.as_str())
        .map_err(|e| e.to_string())?;
    Ok(fresh)
}

pub fn build_pairing_uri(host: &str, port: u16, token: &str, device_id: &str) -> String {
    let mut uri = Url::parse("voiscribe://pair").expect("static pairing URI must be valid");
    uri.query_pairs_mut()
        .append_pair("host", host.trim())
        .append_pair("port", &port.to_string())
        .append_pair("token", token.trim())
        .append_pair("deviceId", device_id.trim());
    uri.into()
}

/// QR geometry only, so the webview draws it without receiving any markup.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct PairingQr {
    /// Modules per side, without the quiet zone.
    pub size: usize,
    /// SVG path data covering the dark modules, one unit per module.
    pub path: String,
}

pub fn render_pairing_qr(uri: &str) -> Result<PairingQr, String> {
    let code = QrCode::new(uri.as_bytes()).map_err(|e| format!("QR 코드 생성 실패: {e}"))?;
    let size = code.width();
    let path = code
        .to_colors()
        .iter()
        .enumerate()
        .filter(|(_, color)| **color == Color::Dark)
        .map(|(i, _)| format!("M{} {}h1v1h-1z", i % size, i / size))
        .collect();
    Ok(PairingQr { size, path })
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TailscaleStatus {
    pub connected: bool,
    pub tailscale_ip: Option<String>,
    pub host_name: Option<String>,
    pub dns_name: Option<String>,
    pub detail: String,
}

pub fn detect_tailscale_status() -> TailscaleStatus {
    let mut cmd = std::process::Command::new("tailscale");
    cmd.args(["status", "--json"]);
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        cmd.creation_flags(CREATE_NO_WINDOW);
    }

    let output = match cmd.output() {
        Ok(out) => out,
        Err(_) => {
            return TailscaleStatus {
                connected: false,
                tailscale_ip: None,
                host_name: None,
                dns_name: None,
                detail: "Tailscale CLI를 찾을 수 없습니다. Tailscale 설치 및 로그인 상태를 확인하세요."
                    .to_string(),
            };
        }
    };

    if !output.status.success() {
        return TailscaleStatus {
            connected: false,
            tailscale_ip: None,
            host_name: None,
            dns_name: None,
            detail: "Tailscale이 연결되어 있지 않습니다.".to_string(),
        };
    }

    let Ok(val) = serde_json::from_slice::<serde_json::Value>(&output.stdout) else {
        return TailscaleStatus {
            connected: false,
            tailscale_ip: None,
            host_name: None,
            dns_name: None,
            detail: "Tailscale 상태 응답을 해석할 수 없습니다.".to_string(),
        };
    };

    let backend_state = val
        .get("BackendState")
        .and_then(|v| v.as_str())
        .unwrap_or("Unknown");
    let self_node = val.get("Self");
    let tailscale_ip = self_node
        .and_then(|s| s.get("TailscaleIPs"))
        .and_then(|arr| arr.as_array())
        .and_then(|arr| {
            arr.iter()
                .filter_map(|v| v.as_str())
                .find(|ip| ip.parse::<Ipv4Addr>().is_ok())
                .or_else(|| arr.first().and_then(|v| v.as_str()))
        })
        .map(str::to_string);
    let host_name = self_node
        .and_then(|s| s.get("HostName"))
        .and_then(|v| v.as_str())
        .map(str::to_string);
    let dns_name = self_node
        .and_then(|s| s.get("DNSName"))
        .and_then(|v| v.as_str())
        .map(|s| s.trim_end_matches('.').to_string());

    let connected = backend_state.eq_ignore_ascii_case("Running") && tailscale_ip.is_some();
    let detail = if connected {
        format!(
            "Tailscale 연결됨 ({})",
            tailscale_ip.as_deref().unwrap_or("IP 확인 불가")
        )
    } else {
        format!("Tailscale 상태: {backend_state}")
    };

    TailscaleStatus {
        connected,
        tailscale_ip,
        host_name,
        dns_name,
        detail,
    }
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SyncPageCursor {
    pub created_at: String,
    pub event_id: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct SyncPayload {
    pub schema_version: u32,
    pub device_id: String,
    pub sent_at: String,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub since_created_at: Option<String>,
    #[serde(default = "default_true")]
    pub include_usage: bool,
    #[serde(default = "default_true")]
    pub include_history: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub usage_before_cursor: Option<SyncPageCursor>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub history_before_cursor: Option<SyncPageCursor>,
    #[serde(default)]
    pub truncated: bool,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub next_usage_cursor: Option<SyncPageCursor>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub next_history_cursor: Option<SyncPageCursor>,
    #[serde(default, skip_serializing_if = "HashMap::is_empty")]
    pub monthly_budget_totals: HashMap<String, f64>,
    #[serde(default)]
    pub dictionary: Vec<DictionaryEntry>,
    #[serde(default)]
    pub usage_events: Vec<UsageEvent>,
    #[serde(default)]
    pub history_items: Vec<HistoryItem>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SyncHealthResponse {
    pub status: String,
    pub schema_version: u32,
    pub device_id: String,
    pub sync_history_enabled: bool,
    pub timestamp: String,
}

#[derive(Clone)]
pub struct SyncServiceState {
    pub dictionary: DictionaryStore,
    pub usage_history: UsageHistoryStore,
    pub sync_token_store: Arc<dyn SecretStore>,
    pub config: Arc<Mutex<AppConfig>>,
    pub merge_lock: Arc<Mutex<()>>,
    pub on_sync_applied: Option<Arc<dyn Fn() + Send + Sync>>,
}

pub(crate) fn authorize_request(
    peer: SocketAddr,
    headers: &HeaderMap,
    token_store: &dyn SecretStore,
) -> Result<(), Response> {
    if !is_allowed_sync_ip(peer.ip()) {
        return Err((
            StatusCode::FORBIDDEN,
            "Forbidden: only Tailscale or loopback addresses are allowed",
        )
            .into_response());
    }

    let expected = match token_store.get_api_key() {
        Ok(Some(t)) => t,
        _ => {
            return Err((
                StatusCode::UNAUTHORIZED,
                "Unauthorized: sync token not configured",
            )
                .into_response());
        }
    };

    let auth_header = headers
        .get(header::AUTHORIZATION)
        .and_then(|v| v.to_str().ok());

    if !verify_bearer_token(auth_header, expected.as_str()) {
        return Err((StatusCode::UNAUTHORIZED, "Unauthorized: invalid bearer token").into_response());
    }

    Ok(())
}

/// Runs BEFORE any body / JSON extractor so unauthorized or non-Tailscale peers are rejected
/// immediately with 403/401 without parsing request bodies.
async fn sync_auth_middleware(
    ConnectInfo(peer): ConnectInfo<SocketAddr>,
    State(state): State<SyncServiceState>,
    req: Request,
    next: Next,
) -> Response {
    if let Err(resp) = authorize_request(peer, req.headers(), state.sync_token_store.as_ref()) {
        return resp;
    }
    next.run(req).await
}

fn parse_rfc3339_millis(ts: &str) -> Option<i64> {
    DateTime::<FixedOffset>::parse_from_rfc3339(ts.trim())
        .ok()
        .map(|dt| dt.timestamp_millis())
}

fn is_strictly_before_cursor(created_at: &str, event_id: &str, cursor: &SyncPageCursor) -> bool {
    let item_ms = parse_rfc3339_millis(created_at).unwrap_or(i64::MIN);
    let cursor_ms = parse_rfc3339_millis(&cursor.created_at).unwrap_or(i64::MAX);
    (item_ms, event_id) < (cursor_ms, cursor.event_id.as_str())
}

fn exclusive_upper_cursor_for(created_at: &str) -> SyncPageCursor {
    let next_ms = parse_rfc3339_millis(created_at)
        .unwrap_or(0)
        .saturating_add(1);
    let ts = DateTime::from_timestamp_millis(next_ms)
        .map(|dt| dt.to_rfc3339())
        .unwrap_or_else(|| "9999-12-31T23:59:59.999Z".to_string());
    SyncPageCursor {
        created_at: ts,
        event_id: String::new(),
    }
}

/// Sorts both streams deterministically by `(created_at DESC, event_id DESC)`, filters using
/// independent per-stream strict `< cursor` cursors (`usage_before_cursor` / `history_before_cursor`)
/// while always retaining current-month budget events, and trims oldest items to stay under `max_bytes`.
/// Returns independent `next_usage_cursor` / `next_history_cursor` whenever either stream is truncated.
#[allow(clippy::too_many_arguments)]
pub(crate) fn build_bounded_sync_response(
    device_id: String,
    since_created_at: Option<&str>,
    include_usage: bool,
    include_history: bool,
    usage_before_cursor: Option<&SyncPageCursor>,
    history_before_cursor: Option<&SyncPageCursor>,
    current_month: &str,
    monthly_budget_totals: HashMap<String, f64>,
    dictionary: Vec<DictionaryEntry>,
    mut usage_events: Vec<UsageEvent>,
    mut history_items: Vec<HistoryItem>,
    max_bytes: usize,
) -> Result<Vec<u8>, StatusCode> {
    if !include_usage {
        usage_events.clear();
    }
    if !include_history {
        history_items.clear();
    }

    // Deterministic (created_at DESC, event_id DESC) ordering for both streams
    usage_events.sort_by(|a, b| {
        let ka = (parse_rfc3339_millis(&a.created_at).unwrap_or(0), a.event_id.as_str());
        let kb = (parse_rfc3339_millis(&b.created_at).unwrap_or(0), b.event_id.as_str());
        kb.cmp(&ka)
    });
    history_items.sort_by(|a, b| {
        let ka = (parse_rfc3339_millis(&a.created_at).unwrap_or(0), a.event_id.as_str());
        let kb = (parse_rfc3339_millis(&b.created_at).unwrap_or(0), b.event_id.as_str());
        kb.cmp(&ka)
    });

    if let Some(cursor_ms) = since_created_at.and_then(parse_rfc3339_millis) {
        usage_events.retain(|ev| {
            ev.month_key == current_month
                || parse_rfc3339_millis(&ev.created_at).unwrap_or(i64::MAX) >= cursor_ms
        });
        history_items.retain(|item| {
            parse_rfc3339_millis(&item.created_at).unwrap_or(i64::MAX) >= cursor_ms
        });
    }

    if let Some(u_cur) = usage_before_cursor {
        usage_events.retain(|ev| {
            ev.month_key == current_month
                || is_strictly_before_cursor(&ev.created_at, &ev.event_id, u_cur)
        });
    }

    if let Some(h_cur) = history_before_cursor {
        history_items.retain(|item| is_strictly_before_cursor(&item.created_at, &item.event_id, h_cur));
    }

    let mut payload = SyncPayload {
        schema_version: SYNC_SCHEMA_VERSION,
        device_id,
        sent_at: Utc::now().to_rfc3339(),
        since_created_at: since_created_at.map(str::to_string),
        include_usage,
        include_history,
        usage_before_cursor: usage_before_cursor.cloned(),
        history_before_cursor: history_before_cursor.cloned(),
        truncated: false,
        next_usage_cursor: None,
        next_history_cursor: None,
        monthly_budget_totals,
        dictionary,
        usage_events,
        history_items,
    };

    let mut trimmed_history = false;
    let mut newest_trimmed_history_ts: Option<String> = None;
    let mut trimmed_usage = false;
    let mut newest_trimmed_usage_ts: Option<String> = None;

    loop {
        if trimmed_history {
            payload.next_history_cursor = match payload.history_items.last() {
                Some(last_kept) => Some(SyncPageCursor {
                    created_at: last_kept.created_at.clone(),
                    event_id: last_kept.event_id.clone(),
                }),
                None => history_before_cursor.cloned().or_else(|| {
                    newest_trimmed_history_ts
                        .as_deref()
                        .map(exclusive_upper_cursor_for)
                }),
            };
        }
        if trimmed_usage {
            let last_kept_non_cur = payload
                .usage_events
                .iter()
                .rev()
                .find(|ev| ev.month_key != current_month);
            payload.next_usage_cursor = match last_kept_non_cur {
                Some(last_kept) => Some(SyncPageCursor {
                    created_at: last_kept.created_at.clone(),
                    event_id: last_kept.event_id.clone(),
                }),
                None => usage_before_cursor.cloned().or_else(|| {
                    newest_trimmed_usage_ts
                        .as_deref()
                        .map(exclusive_upper_cursor_for)
                }),
            };
        }

        let bytes = serde_json::to_vec(&payload).map_err(|_| StatusCode::INTERNAL_SERVER_ERROR)?;
        if bytes.len() <= max_bytes {
            return Ok(bytes);
        }

        // 1. Trim oldest history_items first (list is sorted DESC)
        if let Some(removed) = payload.history_items.pop() {
            payload.truncated = true;
            trimmed_history = true;
            newest_trimmed_history_ts = Some(removed.created_at);
            continue;
        }

        // 2. Trim oldest non-current-month usage_events while NEVER dropping current-month budget events
        if let Some(pos) = payload
            .usage_events
            .iter()
            .rposition(|ev| ev.month_key != current_month)
        {
            let removed = payload.usage_events.remove(pos);
            payload.truncated = true;
            trimmed_usage = true;
            newest_trimmed_usage_ts = Some(removed.created_at);
            continue;
        }

        // Current-month events + dictionary alone exceed max_bytes -> fail explicitly rather than dropping budget data
        return Err(StatusCode::PAYLOAD_TOO_LARGE);
    }
}

async fn handle_health(State(state): State<SyncServiceState>) -> Response {
    // Fail-closed on config lock error (never default sync_history_enabled to true)
    let Ok(cfg) = state.config.lock() else {
        return (StatusCode::INTERNAL_SERVER_ERROR, "Config state unavailable").into_response();
    };
    let device_id = cfg.device_id.clone();
    let sync_history_enabled = cfg.sync_history;
    drop(cfg);

    Json(SyncHealthResponse {
        status: "ok".to_string(),
        schema_version: SYNC_SCHEMA_VERSION,
        device_id,
        sync_history_enabled,
        timestamp: Utc::now().to_rfc3339(),
    })
    .into_response()
}

async fn handle_sync(
    State(state): State<SyncServiceState>,
    Json(incoming): Json<SyncPayload>,
) -> Response {
    if incoming.schema_version != SYNC_SCHEMA_VERSION {
        return (
            StatusCode::BAD_REQUEST,
            format!("Unsupported sync schemaVersion: {}", incoming.schema_version),
        )
            .into_response();
    }

    // Fail-closed on config lock error so history is never exposed accidentally
    let (device_id, sync_history_enabled) = match state.config.lock() {
        Ok(cfg) => (cfg.device_id.clone(), cfg.sync_history),
        Err(_) => {
            return (StatusCode::INTERNAL_SERVER_ERROR, "Config state unavailable").into_response();
        }
    };

    // Validate ALL incoming collections BEFORE mutating any store (no partial commits on 400)
    for entry in &incoming.dictionary {
        if let Err(err) = validate_and_normalize_entry(entry) {
            return (StatusCode::BAD_REQUEST, format!("Dictionary validation error: {err}"))
                .into_response();
        }
    }
    for ev in &incoming.usage_events {
        if let Err(err) = validate_usage_event(ev) {
            return (StatusCode::BAD_REQUEST, format!("Usage validation error: {err}"))
                .into_response();
        }
    }
    if sync_history_enabled {
        for item in &incoming.history_items {
            if let Err(err) = validate_history_item(item) {
                return (StatusCode::BAD_REQUEST, format!("History validation error: {err}"))
                    .into_response();
            }
        }
    }

    let (merged_dictionary, merged_usage, merged_history, monthly_budget_totals) = {
        let Ok(_guard) = state.merge_lock.lock() else {
            return (StatusCode::INTERNAL_SERVER_ERROR, "Sync lock poisoned").into_response();
        };

        if let Err(err) = state.dictionary.merge_entries(&incoming.dictionary) {
            return (StatusCode::BAD_REQUEST, format!("Dictionary merge error: {err}"))
                .into_response();
        }
        if let Err(err) = state
            .usage_history
            .merge_usage_events(&incoming.usage_events)
        {
            let status = match err {
                crate::storage::StorageError::Validation(_) => StatusCode::BAD_REQUEST,
                _ => StatusCode::INTERNAL_SERVER_ERROR,
            };
            return (status, format!("Usage merge error: {err}")).into_response();
        }
        if sync_history_enabled {
            if let Err(err) = state
                .usage_history
                .merge_history_items(&incoming.history_items)
            {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("History merge error: {err}"),
                )
                    .into_response();
            }
        }

        let merged_dictionary = match state.dictionary.list_all_with_tombstones() {
            Ok(d) => d,
            Err(e) => {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Dictionary read error: {e}"),
                )
                    .into_response();
            }
        };
        let merged_usage = match state.usage_history.list_usage_events() {
            Ok(u) => u,
            Err(e) => {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Usage read error: {e}"),
                )
                    .into_response();
            }
        };
        let merged_history = if sync_history_enabled {
            match state.usage_history.list_history_items() {
                Ok(h) => h,
                Err(e) => {
                    return (
                        StatusCode::INTERNAL_SERVER_ERROR,
                        format!("History read error: {e}"),
                    )
                        .into_response();
                }
            }
        } else {
            Vec::new()
        };
        let monthly_budget_totals = match state.usage_history.monthly_budget_totals_map() {
            Ok(m) => m,
            Err(e) => {
                return (
                    StatusCode::INTERNAL_SERVER_ERROR,
                    format!("Budget ledger read error: {e}"),
                )
                    .into_response();
            }
        };

        (
            merged_dictionary,
            merged_usage,
            merged_history,
            monthly_budget_totals,
        )
    };

    let serialized = match build_bounded_sync_response(
        device_id,
        incoming.since_created_at.as_deref(),
        incoming.include_usage,
        incoming.include_history && sync_history_enabled,
        incoming.usage_before_cursor.as_ref(),
        incoming.history_before_cursor.as_ref(),
        &current_month_key(),
        monthly_budget_totals,
        merged_dictionary,
        merged_usage,
        merged_history,
        SAFE_SYNC_RESPONSE_BYTES,
    ) {
        Ok(b) => b,
        Err(status) => {
            return (status, "Failed to build bounded sync response").into_response();
        }
    };

    let has_more_pages = serialized
        .windows(b"\"nextUsageCursor\"".len())
        .any(|w| w == b"\"nextUsageCursor\"")
        || serialized
            .windows(b"\"nextHistoryCursor\"".len())
            .any(|w| w == b"\"nextHistoryCursor\"");
    if !has_more_pages && (incoming.include_usage || incoming.include_history) {
        if let Some(cb) = &state.on_sync_applied {
            cb();
        }
    }

    (
        StatusCode::OK,
        [(header::CONTENT_TYPE, "application/json")],
        serialized,
    )
        .into_response()
}

pub fn build_sync_router(state: SyncServiceState) -> Router {
    Router::new()
        .route("/api/v1/health", get(handle_health))
        .route("/api/v1/sync", post(handle_sync))
        .layer(DefaultBodyLimit::max(MAX_SYNC_BODY_BYTES))
        .layer(middleware::from_fn_with_state(
            state.clone(),
            sync_auth_middleware,
        ))
        .with_state(state)
}

#[derive(Default)]
pub struct SyncServerManager {
    shutdown_txs: Mutex<Vec<oneshot::Sender<()>>>,
    bound_port: Mutex<Option<u16>>,
    last_error: Mutex<Option<String>>,
}

impl SyncServerManager {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn running_port(&self) -> Option<u16> {
        self.bound_port.lock().ok().and_then(|g| *g)
    }

    pub fn last_error(&self) -> Option<String> {
        self.last_error.lock().ok().and_then(|g| g.clone())
    }

    pub fn stop(&self) {
        if let Ok(mut guard) = self.shutdown_txs.lock() {
            for tx in guard.drain(..) {
                let _ = tx.send(());
            }
        }
        if let Ok(mut guard) = self.bound_port.lock() {
            *guard = None;
        }
    }

    pub async fn start_or_restart(
        &self,
        port: u16,
        state: SyncServiceState,
    ) -> Result<u16, String> {
        self.stop();

        // Bind IPv4 listener first
        let v4_addr = SocketAddr::from((Ipv4Addr::UNSPECIFIED, port));
        let v4_listener = match TcpListener::bind(v4_addr).await {
            Ok(l) => l,
            Err(err) => {
                let msg = format!("동기화 서버 포트({port}) 바인딩 실패: {err}");
                if let Ok(mut g) = self.last_error.lock() {
                    *g = Some(msg.clone());
                }
                return Err(msg);
            }
        };

        let actual_port = v4_listener.local_addr().map(|a| a.port()).unwrap_or(port);

        // Also bind IPv6 listener on the same port so `::1` and Tailscale IPv6 (`fd7a:115c:a1e0::/48`) work.
        // External non-Tailscale IPs on both IPv4 and IPv6 are unconditionally rejected with 403 by `sync_auth_middleware`.
        let v6_addr = SocketAddr::from((Ipv6Addr::UNSPECIFIED, actual_port));
        let v6_listener = TcpListener::bind(v6_addr).await.ok();

        let mut txs = Vec::new();

        let (tx4, rx4) = oneshot::channel::<()>();
        txs.push(tx4);
        let router4 = build_sync_router(state.clone());
        tokio::spawn(async move {
            let server = axum::serve(
                v4_listener,
                router4.into_make_service_with_connect_info::<SocketAddr>(),
            )
            .with_graceful_shutdown(async move {
                let _ = rx4.await;
            });
            if let Err(err) = server.await {
                tracing::warn!("sync IPv4 server stopped with error: {err}");
            }
        });

        if let Some(listener6) = v6_listener {
            let (tx6, rx6) = oneshot::channel::<()>();
            txs.push(tx6);
            let router6 = build_sync_router(state);
            tokio::spawn(async move {
                let server = axum::serve(
                    listener6,
                    router6.into_make_service_with_connect_info::<SocketAddr>(),
                )
                .with_graceful_shutdown(async move {
                    let _ = rx6.await;
                });
                if let Err(err) = server.await {
                    tracing::warn!("sync IPv6 server stopped with error: {err}");
                }
            });
        }

        if let Ok(mut g) = self.shutdown_txs.lock() {
            *g = txs;
        }
        if let Ok(mut g) = self.bound_port.lock() {
            *g = Some(actual_port);
        }
        if let Ok(mut g) = self.last_error.lock() {
            *g = None;
        }

        Ok(actual_port)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::storage::{DictionaryUpsertInput, MemorySecretStore};
    use tempfile::tempdir;

    #[test]
    fn pairing_uri_escapes_values_so_they_cannot_add_parameters() {
        let evil = "node1&host=100.64.9.9&port=80&token=stolen#x";
        let uri = build_pairing_uri(" fd7a:115c:a1e0::1 ", 18420, "tok&en=1", evil);
        assert!(uri.starts_with("voiscribe://pair?host=fd7a%3A115c%3Aa1e0%3A%3A1&port=18420&"));
        let pairs: Vec<(String, String)> =
            Url::parse(&uri).unwrap().query_pairs().into_owned().collect();
        let expected = [
            ("host", "fd7a:115c:a1e0::1"),
            ("port", "18420"),
            ("token", "tok&en=1"),
            ("deviceId", evil),
        ];
        assert_eq!(pairs, expected.map(|(k, v)| (k.to_string(), v.to_string())));

        // Ordinary values look the same as before, so v2.0.0 phones can still pair.
        assert_eq!(
            build_pairing_uri("100.100.10.5", 18420, "0123abcd", "win-vivo"),
            "voiscribe://pair?host=100.100.10.5&port=18420&token=0123abcd&deviceId=win-vivo"
        );
    }

    #[test]
    fn pairing_qr_is_plain_geometry() {
        let qr = render_pairing_qr("voiscribe://pair?host=%3Cscript%3E").unwrap();
        assert!(qr.size >= 21);
        // The top-left finder pattern starts with seven dark modules, then a light one.
        assert!(qr.path.starts_with("M0 0h1v1h-1zM1 0h1v1h-1z"));
        assert!(qr.path.contains("M6 0h") && !qr.path.contains("M7 0h"));
        assert!(qr.path.chars().all(|c| c.is_ascii_digit() || "Mhvz -".contains(c)));
    }

    #[test]
    fn tailscale_ip_filter_allows_only_cgnat_ula_and_loopback() {
        assert!(is_allowed_sync_ip("127.0.0.1".parse().unwrap()));
        assert!(is_allowed_sync_ip("::1".parse().unwrap()));
        assert!(is_allowed_sync_ip("100.64.0.1".parse().unwrap()));
        assert!(is_allowed_sync_ip("100.100.42.7".parse().unwrap()));
        assert!(is_allowed_sync_ip("100.127.255.254".parse().unwrap()));
        assert!(is_allowed_sync_ip("::ffff:100.80.1.2".parse().unwrap()));
        assert!(is_allowed_sync_ip("fd7a:115c:a1e0::1".parse().unwrap()));

        assert!(!is_allowed_sync_ip("100.63.255.255".parse().unwrap()));
        assert!(!is_allowed_sync_ip("100.128.0.1".parse().unwrap()));
        assert!(!is_allowed_sync_ip("192.168.1.10".parse().unwrap()));
        assert!(!is_allowed_sync_ip("10.0.0.5".parse().unwrap()));
        assert!(!is_allowed_sync_ip("8.8.8.8".parse().unwrap()));
        assert!(!is_allowed_sync_ip("fd7a:115c:a1e1::1".parse().unwrap()));
    }

    #[test]
    fn constant_time_bearer_token_verification() {
        let token = generate_sync_token().expect("generate token");
        assert_eq!(token.len(), 64);

        let header = format!("Bearer {}", token.as_str());
        assert!(verify_bearer_token(Some(&header), token.as_str()));
        assert!(!verify_bearer_token(None, token.as_str()));
        assert!(!verify_bearer_token(Some("Basic abc"), token.as_str()));
        assert!(!verify_bearer_token(Some("Bearer wrong"), token.as_str()));

        let mut flipped = token.as_str().to_string();
        let last = flipped.pop().unwrap();
        flipped.push(if last == 'a' { 'b' } else { 'a' });
        assert!(!verify_bearer_token(
            Some(&format!("Bearer {flipped}")),
            token.as_str()
        ));
    }

    #[tokio::test]
    async fn sync_endpoint_enforces_middleware_before_json_supports_ipv6_and_merges_idempotently() {
        let dir = tempdir().expect("tempdir");
        let dict_store = DictionaryStore::new(dir.path().join("dictionary.json"));
        let usage_store = UsageHistoryStore::new(dir.path().to_path_buf());
        let token_store = Arc::new(MemorySecretStore::new());
        let token = ensure_sync_token(token_store.as_ref()).expect("sync token");

        dict_store
            .upsert_entry(DictionaryUpsertInput {
                id: Some("win-1".into()),
                term: "voiscribe".into(),
                aliases: vec!["보이스크라이브".into()],
                category: Some("app".into()),
                note: None,
            })
            .unwrap();

        let cfg = Arc::new(Mutex::new(AppConfig {
            device_id: "win-device".into(),
            sync_history: true,
            ..Default::default()
        }));

        let state = SyncServiceState {
            dictionary: dict_store.clone(),
            usage_history: usage_store.clone(),
            sync_token_store: token_store,
            config: cfg,
            merge_lock: Arc::new(Mutex::new(())),
            on_sync_applied: None,
        };

        let server = SyncServerManager::new();
        let port = server.start_or_restart(0, state).await.expect("bind port 0");
        let base_url = format!("http://127.0.0.1:{port}");
        let client = reqwest::Client::new();

        // 1. Unauthenticated POST with invalid JSON MUST return 401 (middleware runs BEFORE Json extractor)
        let unauth_bad_json = client
            .post(format!("{base_url}/api/v1/sync"))
            .header("Content-Type", "application/json")
            .body("{not valid json")
            .send()
            .await
            .unwrap();
        assert_eq!(unauth_bad_json.status().as_u16(), 401);

        // 2. Authenticated health over IPv4 & IPv6 loopback
        let auth_header = format!("Bearer {}", token.as_str());
        let ok_health = client
            .get(format!("{base_url}/api/v1/health"))
            .header("Authorization", &auth_header)
            .send()
            .await
            .unwrap();
        assert_eq!(ok_health.status().as_u16(), 200);

        if let Ok(v6_health) = client
            .get(format!("http://[::1]:{port}/api/v1/health"))
            .header("Authorization", &auth_header)
            .send()
            .await
        {
            assert_eq!(v6_health.status().as_u16(), 200);
        }

        // 3. Invalid negative cost usage_event alongside valid dictionary tombstone MUST return 400
        //    AND leave zero partial mutation (dictionary entry "win-1" must NOT be deleted!)
        let bad_payload = SyncPayload {
            schema_version: 1,
            device_id: "android-s24".into(),
            sent_at: Utc::now().to_rfc3339(),
            since_created_at: None,
            include_usage: true,
            include_history: true,
            usage_before_cursor: None,
            history_before_cursor: None,
            truncated: false,
            next_usage_cursor: None,
            next_history_cursor: None,
            monthly_budget_totals: HashMap::new(),
            dictionary: vec![DictionaryEntry {
                id: "win-1".into(),
                term: "voiscribe".into(),
                aliases: vec!["보이스크라이브".into()],
                category: Some("app".into()),
                note: None,
                updated_at: "2099-12-17T03:00:00Z".into(),
                deleted_at: Some("2099-12-17T03:00:00Z".into()),
            }],
            usage_events: vec![UsageEvent {
                event_id: "ev-bad".into(),
                device_id: "android-s24".into(),
                created_at: "2026-12-17T03:00:00Z".into(),
                month_key: "2026-12".into(),
                platform: "android".into(),
                target_app: None,
                mode: "light".into(),
                model: "gemini-3.8-flash".into(),
                word_count: 1,
                char_count: 2,
                audio_duration_sec: 1.0,
                stt_latency_ms: 100,
                polish_latency_ms: 50,
                stt_input_tokens: 10,
                stt_output_tokens: 5,
                polish_input_tokens: 5,
                polish_output_tokens: 5,
                estimated_cost_usd: -5.0,
                status: "ok".into(),
            }],
            history_items: vec![],
        };
        let bad_resp = client
            .post(format!("{base_url}/api/v1/sync"))
            .header("Authorization", &auth_header)
            .json(&bad_payload)
            .send()
            .await
            .unwrap();
        assert_eq!(bad_resp.status().as_u16(), 400);
        // Verify zero partial mutation: win-1 is still active!
        assert_eq!(dict_store.list_active().unwrap().len(), 1);

        // 4. Valid bi-directional sync merges Android entries + usage + history idempotently
        let android_payload = SyncPayload {
            schema_version: 1,
            device_id: "android-s24".into(),
            sent_at: Utc::now().to_rfc3339(),
            since_created_at: None,
            include_usage: true,
            include_history: true,
            usage_before_cursor: None,
            history_before_cursor: None,
            truncated: false,
            next_usage_cursor: None,
            next_history_cursor: None,
            monthly_budget_totals: HashMap::new(),
            dictionary: vec![DictionaryEntry {
                id: "and-1".into(),
                term: "Tailscale".into(),
                aliases: vec!["테일스케일".into()],
                category: Some("app".into()),
                note: None,
                updated_at: "2026-12-17T03:00:00Z".into(),
                deleted_at: None,
            }],
            usage_events: vec![UsageEvent {
                event_id: "ev-and-1".into(),
                device_id: "android-s24".into(),
                created_at: "2026-12-17T03:00:00Z".into(),
                month_key: "2026-12".into(),
                platform: "android".into(),
                target_app: Some("com.kakao.talk".into()),
                mode: "light".into(),
                model: "gemini-3.8-flash".into(),
                word_count: 15,
                char_count: 45,
                audio_duration_sec: 4.0,
                stt_latency_ms: 350,
                polish_latency_ms: 150,
                stt_input_tokens: 600,
                stt_output_tokens: 40,
                polish_input_tokens: 120,
                polish_output_tokens: 35,
                estimated_cost_usd: 0.004,
                status: "ok".into(),
            }],
            history_items: vec![HistoryItem {
                event_id: "ev-and-1".into(),
                device_id: "android-s24".into(),
                created_at: "2026-12-17T03:00:00Z".into(),
                platform: "android".into(),
                target_app: Some("com.kakao.talk".into()),
                mode: "light".into(),
                model: "gemini-3.8-flash".into(),
                raw_text: "어 테일스케일 테스트".into(),
                polished_text: "Tailscale 테스트".into(),
                word_count: 2,
                char_count: 13,
                stt_input_tokens: 600,
                stt_output_tokens: 40,
                polish_input_tokens: 120,
                polish_output_tokens: 35,
                estimated_cost_usd: 0.004,
                estimated_cost_krw: 5.8,
                total_latency_ms: 500,
                status: "ok".into(),
            }],
        };

        let resp1 = client
            .post(format!("{base_url}/api/v1/sync"))
            .header("Authorization", &auth_header)
            .json(&android_payload)
            .send()
            .await
            .unwrap();
        assert_eq!(resp1.status().as_u16(), 200);
        let raw_body = resp1.text().await.unwrap();
        assert!(!raw_body.contains("apiKey"));
        assert!(!raw_body.contains("gemini_api_key"));
        let merged1: SyncPayload = serde_json::from_str(&raw_body).unwrap();
        assert_eq!(merged1.dictionary.len(), 2);
        assert_eq!(merged1.usage_events.len(), 1);
        assert_eq!(merged1.history_items.len(), 1);

        // Re-send is idempotent
        let resp2 = client
            .post(format!("{base_url}/api/v1/sync"))
            .header("Authorization", &auth_header)
            .json(&android_payload)
            .send()
            .await
            .unwrap();
        assert_eq!(resp2.status().as_u16(), 200);
        let merged2: SyncPayload = resp2.json().await.unwrap();
        assert_eq!(merged2.dictionary.len(), 2);
        assert_eq!(merged2.usage_events.len(), 1);
        assert_eq!(merged2.history_items.len(), 1);

        server.stop();
    }

    #[test]
    fn mixed_stream_pagination_recovers_all_history_and_usage_without_cursor_overwrite() {
        // 8 recent history items (Dec 17) + 12 older non-current-month usage events (Nov) + 1 current-month event.
        // Tight 4 KiB cap forces page 1 to trim ALL history AND some older usage events.
        // Separate per-stream cursors must recover every single item from both streams without loss.
        let mut history = Vec::new();
        for i in 0..8 {
            history.push(HistoryItem {
                event_id: format!("h-{i:02}"),
                device_id: "d".into(),
                created_at: format!("2026-12-17T00:{:02}:00Z", i),
                platform: "windows".into(),
                target_app: None,
                mode: "light".into(),
                model: "gemini-3.8-flash".into(),
                raw_text: "x".repeat(250),
                polished_text: "y".repeat(250),
                word_count: 1,
                char_count: 250,
                stt_input_tokens: 10,
                stt_output_tokens: 10,
                polish_input_tokens: 10,
                polish_output_tokens: 10,
                estimated_cost_usd: 0.01,
                estimated_cost_krw: 14.5,
                total_latency_ms: 100,
                status: "ok".into(),
            });
        }

        let mut usage = Vec::new();
        for i in 0..12 {
            usage.push(UsageEvent {
                event_id: format!("u-old-{i:02}"),
                device_id: "d".into(),
                created_at: format!("2026-11-10T00:{:02}:00Z", i),
                month_key: "2026-11".into(),
                platform: "windows".into(),
                target_app: Some("Code.exe".into()),
                mode: "coding".into(),
                model: "gemini-3.8-flash".into(),
                word_count: 10,
                char_count: 40,
                audio_duration_sec: 3.0,
                stt_latency_ms: 100,
                polish_latency_ms: 50,
                stt_input_tokens: 100,
                stt_output_tokens: 20,
                polish_input_tokens: 50,
                polish_output_tokens: 20,
                estimated_cost_usd: 0.02,
                status: "ok".into(),
            });
        }
        usage.push(UsageEvent {
            event_id: "u-cur".into(),
            device_id: "d".into(),
            created_at: "2026-12-17T01:00:00Z".into(),
            month_key: "2026-12".into(),
            platform: "windows".into(),
            target_app: None,
            mode: "light".into(),
            model: "gemini-3.8-flash".into(),
            word_count: 1,
            char_count: 5,
            audio_duration_sec: 1.0,
            stt_latency_ms: 100,
            polish_latency_ms: 50,
            stt_input_tokens: 10,
            stt_output_tokens: 5,
            polish_input_tokens: 5,
            polish_output_tokens: 5,
            estimated_cost_usd: 0.5,
            status: "ok".into(),
        });

        let mut ledger_totals = HashMap::new();
        ledger_totals.insert("2026-12".to_string(), 9.25);

        let mut collected_history = std::collections::HashSet::new();
        let mut collected_usage = std::collections::HashSet::new();
        let mut include_usage = true;
        let mut include_history = true;
        let mut u_cursor: Option<SyncPageCursor> = None;
        let mut h_cursor: Option<SyncPageCursor> = None;
        let mut pages = 0;

        loop {
            pages += 1;
            assert!(pages <= 20, "mixed stream pagination must converge");
            let bytes = build_bounded_sync_response(
                "d".into(),
                None,
                include_usage,
                include_history,
                u_cursor.as_ref(),
                h_cursor.as_ref(),
                "2026-12",
                ledger_totals.clone(),
                vec![],
                usage.clone(),
                history.clone(),
                3600,
            )
            .expect("bounded mixed response");
            assert!(bytes.len() <= 3600);
            let parsed: SyncPayload = serde_json::from_slice(&bytes).unwrap();
            assert!((parsed.monthly_budget_totals["2026-12"] - 9.25).abs() < 1e-9);
            if include_usage {
                assert!(parsed.usage_events.iter().any(|e| e.event_id == "u-cur"));
            } else {
                assert!(parsed.usage_events.is_empty());
            }

            for item in &parsed.history_items {
                assert!(
                    collected_history.insert(item.event_id.clone()),
                    "duplicate history item returned across pages: {}",
                    item.event_id
                );
            }
            for ev in &parsed.usage_events {
                if ev.month_key != "2026-12" {
                    assert!(
                        collected_usage.insert(ev.event_id.clone()),
                        "duplicate historical usage item returned across pages: {}",
                        ev.event_id
                    );
                } else {
                    collected_usage.insert(ev.event_id.clone());
                }
            }

            if !parsed.truncated {
                break;
            }
            // Drive next page purely from server-returned cursors & stream completion flags
            if let Some(next_u) = parsed.next_usage_cursor {
                include_usage = true;
                u_cursor = Some(next_u);
            } else {
                include_usage = false;
                u_cursor = None;
            }
            if let Some(next_h) = parsed.next_history_cursor {
                include_history = true;
                h_cursor = Some(next_h);
            } else {
                include_history = false;
                h_cursor = None;
            }
        }

        assert!(pages >= 2);
        assert_eq!(collected_history.len(), 8);
        assert_eq!(collected_usage.len(), 13);
        for i in 0..8 {
            assert!(collected_history.contains(&format!("h-{i:02}")));
        }
        for i in 0..12 {
            assert!(collected_usage.contains(&format!("u-old-{i:02}")));
        }
    }

    #[test]
    fn same_millisecond_pagination_converges_without_repeating_pages() {
        let same_ts = "2026-12-17T00:00:00.000Z";
        let mut history = Vec::new();
        for i in 0..10 {
            history.push(HistoryItem {
                event_id: format!("same-{i:02}"),
                device_id: "d".into(),
                created_at: same_ts.into(),
                platform: "windows".into(),
                target_app: None,
                mode: "light".into(),
                model: "gemini-3.8-flash".into(),
                raw_text: "a".repeat(350),
                polished_text: "b".repeat(350),
                word_count: 1,
                char_count: 350,
                stt_input_tokens: 10,
                stt_output_tokens: 10,
                polish_input_tokens: 10,
                polish_output_tokens: 10,
                estimated_cost_usd: 0.01,
                estimated_cost_krw: 14.5,
                total_latency_ms: 100,
                status: "ok".into(),
            });
        }

        let mut seen = std::collections::HashSet::new();
        let mut h_cursor: Option<SyncPageCursor> = None;
        let mut pages = 0;

        loop {
            pages += 1;
            assert!(pages <= 10, "same-ms pagination must not loop");
            let bytes = build_bounded_sync_response(
                "d".into(),
                None,
                false,
                true,
                None,
                h_cursor.as_ref(),
                "2026-12",
                HashMap::new(),
                vec![],
                vec![],
                history.clone(),
                3600,
            )
            .expect("same-ms page");
            let parsed: SyncPayload = serde_json::from_slice(&bytes).unwrap();
            for item in &parsed.history_items {
                // Strict `< cursor` guarantees zero duplicate items across pages
                assert!(
                    seen.insert(item.event_id.clone()),
                    "duplicate item returned across pages: {}",
                    item.event_id
                );
            }
            if !parsed.truncated {
                break;
            }
            h_cursor = parsed.next_history_cursor;
            assert!(h_cursor.is_some());
        }

        assert!(pages >= 2);
        assert_eq!(seen.len(), 10);
    }

    #[test]
    fn authorize_request_returns_403_for_non_tailscale_ip() {
        let token_store = MemorySecretStore::new();
        let token = ensure_sync_token(&token_store).unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(
            header::AUTHORIZATION,
            format!("Bearer {}", token.as_str()).parse().unwrap(),
        );
        let public_peer: SocketAddr = "8.8.8.8:44321".parse().unwrap();
        let err_resp = authorize_request(public_peer, &headers, &token_store)
            .expect_err("non-tailscale IP must be rejected");
        assert_eq!(err_resp.status(), StatusCode::FORBIDDEN);
    }
}
