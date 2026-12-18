use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use serde::Serialize;
use tauri::{AppHandle, Emitter, Manager, PhysicalPosition, Runtime, WebviewWindow};

pub const OVERLAY_WINDOW_LABEL: &str = "overlay";
pub const OVERLAY_EVENT_NAME: &str = "voiscribe://overlay-state";
pub const DONE_HIDE_DELAY_MS: u64 = 2_000;
pub const DONE_NOTICE_HIDE_DELAY_MS: u64 = 3_000;
pub const ERROR_HIDE_DELAY_MS: u64 = 3_000;

#[derive(Debug, Clone, Copy, Serialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
pub enum OverlayPhase {
    Hidden,
    Recording,
    Transcribing,
    Polishing,
    Done,
    Error,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct OverlayStatePayload {
    pub phase: OverlayPhase,
    pub message: String,
    pub rms: f32,
    pub elapsed_secs: f32,
    pub remaining_secs: u32,
    pub countdown_active: bool,
}

impl Default for OverlayStatePayload {
    fn default() -> Self {
        Self {
            phase: OverlayPhase::Hidden,
            message: String::new(),
            rms: 0.0,
            elapsed_secs: 0.0,
            remaining_secs: 0,
            countdown_active: false,
        }
    }
}

#[derive(Default)]
pub struct OverlayController {
    generation: Arc<AtomicU64>,
    current_state: Arc<Mutex<OverlayStatePayload>>,
}

impl OverlayController {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn current_state(&self) -> OverlayStatePayload {
        self.current_state
            .lock()
            .map(|guard| guard.clone())
            .unwrap_or_default()
    }

    pub fn configure_window<R: Runtime>(&self, app: &AppHandle<R>) {
        if let Some(win) = app.get_webview_window(OVERLAY_WINDOW_LABEL) {
            apply_non_activating_styles(&win);
            position_top_center(&win);
        }
    }

    pub fn show_state<R: Runtime>(&self, app: &AppHandle<R>, payload: OverlayStatePayload) {
        let gen = self.generation.fetch_add(1, Ordering::SeqCst) + 1;
        if let Ok(mut guard) = self.current_state.lock() {
            *guard = payload.clone();
        }
        if let Some(win) = app.get_webview_window(OVERLAY_WINDOW_LABEL) {
            apply_non_activating_styles(&win);
            position_top_center(&win);
            let _ = win.emit(OVERLAY_EVENT_NAME, &payload);
            show_without_focus(&win);

            let is_transient_error = payload.message.contains("음성이 감지되지 않았습니다")
                || payload.message.contains("경고")
                || payload.message.contains("기본 마이크");

            let is_actionable_error =
                payload.phase == OverlayPhase::Error && !is_transient_error;
            let _ = win.set_ignore_cursor_events(!is_actionable_error);

            let auto_hide_ms = match payload.phase {
                OverlayPhase::Done => {
                    if payload.message == "입력 완료" {
                        Some(DONE_HIDE_DELAY_MS)
                    } else {
                        Some(DONE_NOTICE_HIDE_DELAY_MS)
                    }
                }
                OverlayPhase::Error => {
                    if is_transient_error {
                        Some(ERROR_HIDE_DELAY_MS)
                    } else {
                        None
                    }
                }
                _ => None,
            };

            if let Some(delay_ms) = auto_hide_ms {
                let gen_ref = Arc::clone(&self.generation);
                let state_ref = Arc::clone(&self.current_state);
                let app_handle = app.clone();
                tauri::async_runtime::spawn(async move {
                    tokio::time::sleep(Duration::from_millis(delay_ms)).await;
                    if gen_ref.load(Ordering::SeqCst) == gen {
                        let hidden_payload = OverlayStatePayload::default();
                        if let Ok(mut guard) = state_ref.lock() {
                            *guard = hidden_payload.clone();
                        }
                        if let Some(w) = app_handle.get_webview_window(OVERLAY_WINDOW_LABEL) {
                            let _ = w.emit(OVERLAY_EVENT_NAME, &hidden_payload);
                            tokio::time::sleep(Duration::from_millis(200)).await;
                            if gen_ref.load(Ordering::SeqCst) == gen {
                                let _ = w.hide();
                            }
                        }
                    }
                });
            }
        }
    }

    pub fn update_level<R: Runtime>(&self, app: &AppHandle<R>, payload: OverlayStatePayload) {
        if let Ok(mut guard) = self.current_state.lock() {
            *guard = payload.clone();
        }
        if let Some(win) = app.get_webview_window(OVERLAY_WINDOW_LABEL) {
            let _ = win.emit(OVERLAY_EVENT_NAME, &payload);
        }
    }

    pub fn on_frontend_ready<R: Runtime>(&self, app: &AppHandle<R>) -> OverlayStatePayload {
        let state = self.current_state();
        if state.phase != OverlayPhase::Hidden {
            if let Some(win) = app.get_webview_window(OVERLAY_WINDOW_LABEL) {
                apply_non_activating_styles(&win);
                position_top_center(&win);
                show_without_focus(&win);
                let _ = win.emit(OVERLAY_EVENT_NAME, &state);
            }
        }
        state
    }

    pub fn hide<R: Runtime>(&self, app: &AppHandle<R>) {
        self.generation.fetch_add(1, Ordering::SeqCst);
        if let Ok(mut guard) = self.current_state.lock() {
            *guard = OverlayStatePayload::default();
        }
        if let Some(win) = app.get_webview_window(OVERLAY_WINDOW_LABEL) {
            let _ = win.hide();
        }
    }
}

fn position_top_center<R: Runtime>(win: &WebviewWindow<R>) {
    if let Ok(Some(monitor)) = win.primary_monitor() {
        let size = monitor.size();
        let pos = monitor.position();
        let win_w = 210i32;
        let x = pos.x + ((size.width as i32 - win_w) / 2);
        let y = pos.y + 28;
        let _ = win.set_position(PhysicalPosition::new(x, y));
    }
}

#[cfg(windows)]
fn apply_non_activating_styles<R: Runtime>(win: &WebviewWindow<R>) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        GetWindowLongPtrW, SetWindowLongPtrW, SetWindowPos, GWL_EXSTYLE, SWP_FRAMECHANGED,
        SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE, SWP_NOZORDER, WS_EX_NOACTIVATE,
        WS_EX_TOOLWINDOW, WS_EX_TOPMOST,
    };

    if let Ok(hwnd) = win.hwnd() {
        let hwnd_raw = hwnd.0;
        unsafe {
            let ex_style = GetWindowLongPtrW(hwnd_raw, GWL_EXSTYLE);
            let desired = ex_style
                | (WS_EX_NOACTIVATE as isize)
                | (WS_EX_TOOLWINDOW as isize)
                | (WS_EX_TOPMOST as isize);
            if desired != ex_style {
                SetWindowLongPtrW(hwnd_raw, GWL_EXSTYLE, desired);
                SetWindowPos(
                    hwnd_raw,
                    std::ptr::null_mut(),
                    0,
                    0,
                    0,
                    0,
                    SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE | SWP_FRAMECHANGED,
                );
            }
        }
    }
}

#[cfg(windows)]
fn show_without_focus<R: Runtime>(win: &WebviewWindow<R>) {
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        SetWindowPos, ShowWindow, HWND_TOPMOST, SWP_NOACTIVATE, SWP_NOMOVE, SWP_NOSIZE,
        SWP_SHOWWINDOW, SW_SHOWNOACTIVATE,
    };

    let _ = win.show();
    let _ = win.set_always_on_top(true);

    if let Ok(hwnd) = win.hwnd() {
        let hwnd_raw = hwnd.0;
        unsafe {
            ShowWindow(hwnd_raw, SW_SHOWNOACTIVATE);
            SetWindowPos(
                hwnd_raw,
                HWND_TOPMOST,
                0,
                0,
                0,
                0,
                SWP_NOMOVE | SWP_NOSIZE | SWP_NOACTIVATE | SWP_SHOWWINDOW,
            );
        }
    }
}

#[cfg(not(windows))]
fn apply_non_activating_styles<R: Runtime>(_win: &WebviewWindow<R>) {}

#[cfg(not(windows))]
fn show_without_focus<R: Runtime>(win: &WebviewWindow<R>) {
    let _ = win.show();
}
