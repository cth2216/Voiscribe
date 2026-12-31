use serde::Serialize;

use crate::storage::{InputMethod, TerminalPasteMode};

pub const CLIPBOARD_RESTORE_DELAY_MS: u64 = 200;
pub const DIRECT_TYPING_BATCH_UNITS: usize = 128;
pub const DIRECT_TYPING_FALLBACK_NOTICE: &str =
    "직접 입력이 차단된 창입니다. 클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)";
pub const DIRECT_TYPING_INTERRUPTED_NOTICE: &str = "창이 전환되어 입력을 중단했습니다";
pub const DIRECT_TYPING_PARTIAL_FAIL_NOTICE: &str =
    "직접 입력 도중 오류가 발생해 입력을 중단했습니다";
pub const PASSWORD_FIELD_NOTICE: &str =
    "비밀번호 입력창에는 보안을 위해 입력하지 않습니다. 일반 입력창에서 다시 시도해 주세요.";
pub const MAX_CLIPBOARD_SNAPSHOT_BYTES: usize = 10 * 1024 * 1024; // 10 MiB
pub const CLIPBOARD_HISTORY_FORMAT_NAME: &str = "CanIncludeInClipboardHistory";
pub const CLIPBOARD_CLOUD_EXCLUDE_FORMAT_NAME: &str =
    "ExcludeClipboardContentFromMonitorProcessing";
pub const CLIPBOARD_HTML_FORMAT_NAME: &str = "HTML Format";
pub const PAIRING_MARKER_FORMAT_NAME: &str = "VoiscribePairingCodeMarker";

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PairingClipboardToken {
    pub sequence: u32,
    pub marker: [u8; 16],
}

const TERMINAL_PROCESS_NAMES: &[&str] = &[
    "windowsterminal.exe",
    "mintty.exe",
    "wezterm-gui.exe",
    "alacritty.exe",
    "cmd.exe",
    "powershell.exe",
    "pwsh.exe",
    "conemu64.exe",
    "hyper.exe",
];

#[derive(Debug, Clone, Default)]
pub struct ForegroundTarget {
    pub hwnd: isize,
    pub process_name: Option<String>,
    pub window_title: Option<String>,
    pub is_terminal: bool,
    pub is_elevated: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PasteShortcut {
    CtrlV,
    CtrlShiftV,
    ShiftInsert,
}

#[derive(Debug, Clone, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct InjectionOutcome {
    pub method: String,
    pub clipboard_only: bool,
    pub failed: bool,
    pub notice: Option<String>,
    pub clipboard_restored: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClipboardGuardFlags {
    pub exclude_history_format: &'static str,
    pub exclude_history_value: u32,
    pub exclude_cloud_monitor_format: &'static str,
    pub exclude_cloud_monitor_value: u32,
}

impl Default for ClipboardGuardFlags {
    fn default() -> Self {
        Self {
            exclude_history_format: CLIPBOARD_HISTORY_FORMAT_NAME,
            exclude_history_value: 0,
            exclude_cloud_monitor_format: CLIPBOARD_CLOUD_EXCLUDE_FORMAT_NAME,
            exclude_cloud_monitor_value: 0,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum BoundedReadResult {
    Found(Vec<u8>),
    NotPresent,
    ExceededLimit,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ClipboardFormatEntry {
    pub format_id: u32,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ClipboardSnapshot {
    pub entries: Vec<ClipboardFormatEntry>,
    pub total_bytes: usize,
    pub exceeded_limit: bool,
    pub was_originally_empty: bool,
}

impl ClipboardSnapshot {
    pub fn apply_read_result(
        &mut self,
        format_id: u32,
        read: BoundedReadResult,
        max_bytes: usize,
    ) {
        match read {
            BoundedReadResult::NotPresent => {}
            BoundedReadResult::ExceededLimit => {
                self.exceeded_limit = true;
            }
            BoundedReadResult::Found(bytes) => {
                if self.total_bytes.saturating_add(bytes.len()) > max_bytes {
                    self.exceeded_limit = true;
                    return;
                }
                self.total_bytes += bytes.len();
                self.entries.push(ClipboardFormatEntry { format_id, bytes });
            }
        }
    }

    pub fn finalize_empty_flag(&mut self, any_format_existed: bool) {
        self.was_originally_empty = !any_format_existed && !self.exceeded_limit;
    }

    pub fn can_restore_or_clear(&self) -> bool {
        !self.exceeded_limit && (!self.entries.is_empty() || self.was_originally_empty)
    }
}

/// Safely reads UTF-16LE bytes bounded by `global_size_bytes` without ever scanning past the buffer.
pub fn decode_bounded_utf16_bytes(raw_bytes: &[u8]) -> String {
    let u16_len = raw_bytes.len() / 2;
    let mut units = Vec::with_capacity(u16_len);
    for chunk in raw_bytes.as_chunks::<2>().0 {
        let unit = u16::from_le_bytes(*chunk);
        if unit == 0 {
            break;
        }
        units.push(unit);
    }
    String::from_utf16_lossy(&units)
}

pub fn is_terminal_process(process_name: Option<&str>) -> bool {
    let Some(name) = process_name else {
        return false;
    };
    let lower = name.to_ascii_lowercase();
    TERMINAL_PROCESS_NAMES.iter().any(|&t| t == lower)
}

pub fn resolve_paste_shortcut(
    is_terminal: bool,
    terminal_mode: TerminalPasteMode,
) -> PasteShortcut {
    resolve_paste_shortcut_with_override(is_terminal, terminal_mode, None)
}

pub fn resolve_paste_shortcut_with_override(
    is_terminal: bool,
    terminal_mode: TerminalPasteMode,
    app_override: Option<TerminalPasteMode>,
) -> PasteShortcut {
    if let Some(mode) = app_override {
        return match mode {
            TerminalPasteMode::CtrlV => PasteShortcut::CtrlV,
            TerminalPasteMode::CtrlShiftV => PasteShortcut::CtrlShiftV,
            TerminalPasteMode::ShiftInsert => PasteShortcut::ShiftInsert,
        };
    }
    if !is_terminal {
        return PasteShortcut::CtrlV;
    }
    match terminal_mode {
        TerminalPasteMode::CtrlV => PasteShortcut::CtrlV,
        TerminalPasteMode::CtrlShiftV => PasteShortcut::CtrlShiftV,
        TerminalPasteMode::ShiftInsert => PasteShortcut::ShiftInsert,
    }
}

pub fn should_restore_clipboard(
    expected_sequence: u32,
    current_sequence: u32,
    can_restore_or_clear: bool,
) -> bool {
    can_restore_or_clear && expected_sequence == current_sequence
}

pub const CF_TEXT_ID: u32 = 1;
pub const CF_OEMTEXT_ID: u32 = 7;
pub const CF_LOCALE_ID: u32 = 16;

/// Returns `true` if the clipboard contains any non-synthesized format outside `supported_formats`
/// (e.g. RTF, Office-specific formats), so we avoid destroying rich clipboard contents.
pub fn has_unsupported_clipboard_format(
    present_formats: &[u32],
    supported_formats: &[u32],
) -> bool {
    present_formats.iter().any(|&fmt| {
        fmt != 0
            && fmt != CF_TEXT_ID
            && fmt != CF_OEMTEXT_ID
            && fmt != CF_LOCALE_ID
            && !supported_formats.contains(&fmt)
    })
}

pub fn should_skip_auto_paste(target: &ForegroundTarget, current_foreground_hwnd: isize) -> bool {
    target.hwnd == 0 || target.is_elevated || current_foreground_hwnd != target.hwnd
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DirectTypingUnit {
    Return,
    Unicode(u16),
}

/// Converts text into ordered `DirectTypingUnit` batches for `SendInput`.
/// - `\r\n`, `\n`, and standalone `\r` are emitted as a single `DirectTypingUnit::Return` (`VK_RETURN`).
/// - Non-BMP characters (e.g. emoji) are encoded as UTF-16 surrogate pairs in high-then-low order
///   and are NEVER split across batch boundaries.
pub fn build_direct_typing_batches(
    text: &str,
    max_units_per_batch: usize,
) -> Vec<Vec<DirectTypingUnit>> {
    let batch_cap = max_units_per_batch.max(2);
    let mut batches: Vec<Vec<DirectTypingUnit>> = Vec::new();
    let mut current: Vec<DirectTypingUnit> = Vec::new();
    let mut chars = text.chars().peekable();
    let mut utf16_buf = [0u16; 2];

    while let Some(ch) = chars.next() {
        if ch == '\r' {
            if chars.peek() == Some(&'\n') {
                chars.next();
            }
            if current.len() + 1 > batch_cap && !current.is_empty() {
                batches.push(std::mem::take(&mut current));
            }
            current.push(DirectTypingUnit::Return);
            continue;
        }
        if ch == '\n' {
            if current.len() + 1 > batch_cap && !current.is_empty() {
                batches.push(std::mem::take(&mut current));
            }
            current.push(DirectTypingUnit::Return);
            continue;
        }

        let encoded = ch.encode_utf16(&mut utf16_buf);
        if current.len() + encoded.len() > batch_cap && !current.is_empty() {
            batches.push(std::mem::take(&mut current));
        }
        for &unit in encoded.iter() {
            current.push(DirectTypingUnit::Unicode(unit));
        }
    }

    if !current.is_empty() {
        batches.push(current);
    }
    batches
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum DirectTypingSendOutcome {
    Completed,
    FocusLostBeforeStart,
    FocusLostMidway,
    SendFailedBeforeStart,
    SendFailedMidway,
}

pub fn text_contains_newline(text: &str) -> bool {
    text.contains('\n') || text.contains('\r')
}

/// Returns `true` only when `KEYEVENTF_UNICODE` + `VK_RETURN` fallback is safe (single-line text).
/// Multiline text is never sent via `VK_RETURN` in any fallback path to avoid premature chat submission.
pub fn can_use_unicode_fallback(text: &str) -> bool {
    !text_contains_newline(text)
}

/// Prevents `VK_RETURN` from prematurely submitting messages in chat apps (KakaoTalk, Slack, Orca, etc.):
/// multiline text under `DirectTyping` automatically switches to the safe `ClipboardPaste` path
/// (Win+V excluded + 200ms clipboard restore), while single-line text stays 100% clipboard-free.
pub fn resolve_effective_input_method(configured: InputMethod, text: &str) -> InputMethod {
    if configured == InputMethod::DirectTyping && text_contains_newline(text) {
        InputMethod::ClipboardPaste
    } else {
        configured
    }
}

/// Sends direct-typing batches sequentially, re-verifying foreground window focus immediately
/// before EVERY batch so focus switch midway aborts immediately without leaking keystrokes.
/// `send_batch` returns the actual number of `INPUT` events sent (expected: `batch.len() * 2`).
/// Even on the first batch, a partial send (`0 < sent < batch.len() * 2`) returns
/// `SendFailedMidway` so full-text clipboard fallback is never triggered after partial input.
pub fn send_direct_typing_batches_checked<FFocus, FSend>(
    text: &str,
    max_units_per_batch: usize,
    mut is_target_still_focused: FFocus,
    mut send_batch: FSend,
) -> DirectTypingSendOutcome
where
    FFocus: FnMut() -> bool,
    FSend: FnMut(&[DirectTypingUnit]) -> usize,
{
    if text.is_empty() {
        return DirectTypingSendOutcome::Completed;
    }
    for (idx, batch) in build_direct_typing_batches(text, max_units_per_batch)
        .into_iter()
        .enumerate()
    {
        if !is_target_still_focused() {
            return if idx == 0 {
                DirectTypingSendOutcome::FocusLostBeforeStart
            } else {
                DirectTypingSendOutcome::FocusLostMidway
            };
        }
        let expected_events = batch.len() * 2;
        let sent_events = send_batch(&batch);
        if sent_events < expected_events {
            return if idx == 0 && sent_events == 0 {
                DirectTypingSendOutcome::SendFailedBeforeStart
            } else {
                DirectTypingSendOutcome::SendFailedMidway
            };
        }
    }
    DirectTypingSendOutcome::Completed
}

/// Sends direct-typing batches sequentially, stopping immediately if any batch fails.
pub fn send_direct_typing_batches<F>(
    text: &str,
    max_units_per_batch: usize,
    mut send_batch: F,
) -> bool
where
    F: FnMut(&[DirectTypingUnit]) -> bool,
{
    send_direct_typing_batches_checked(
        text,
        max_units_per_batch,
        || true,
        |batch| if send_batch(batch) { batch.len() * 2 } else { 0 },
    ) == DirectTypingSendOutcome::Completed
}

/// Executes direct-typing flow without touching the clipboard on the happy path.
/// - Target missing, UAC-elevated, unfocused before start, or first-batch `SendFailedBeforeStart`:
///   falls back to `copy_fallback`.
/// - `FocusLostMidway` or `SendFailedMidway` (after >= 1 batch was already typed): aborts immediately
///   WITHOUT copying the full text to the clipboard (preventing duplicate paste).
pub fn execute_direct_typing_flow<FSend, FFallback>(
    text: &str,
    target: &ForegroundTarget,
    current_foreground_hwnd: isize,
    send_direct: FSend,
    copy_fallback: FFallback,
) -> InjectionOutcome
where
    FSend: FnOnce(&str) -> DirectTypingSendOutcome,
    FFallback: FnOnce(&str) -> InjectionOutcome,
{
    if should_skip_auto_paste(target, current_foreground_hwnd) {
        return copy_fallback(text);
    }
    match send_direct(text) {
        DirectTypingSendOutcome::Completed => InjectionOutcome {
            method: "direct_typing".to_string(),
            clipboard_only: false,
            failed: false,
            notice: None,
            clipboard_restored: false,
        },
        DirectTypingSendOutcome::FocusLostMidway => InjectionOutcome {
            method: "direct_typing_interrupted".to_string(),
            clipboard_only: false,
            failed: true,
            notice: Some(DIRECT_TYPING_INTERRUPTED_NOTICE.to_string()),
            clipboard_restored: false,
        },
        DirectTypingSendOutcome::SendFailedMidway => InjectionOutcome {
            method: "direct_typing_interrupted".to_string(),
            clipboard_only: false,
            failed: true,
            notice: Some(DIRECT_TYPING_PARTIAL_FAIL_NOTICE.to_string()),
            clipboard_restored: false,
        },
        DirectTypingSendOutcome::FocusLostBeforeStart
        | DirectTypingSendOutcome::SendFailedBeforeStart => copy_fallback(text),
    }
}

#[cfg(windows)]
mod win_impl {
    use std::ffi::OsStr;
    use std::mem::size_of;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;
    use std::sync::mpsc;
    use std::thread;
    use std::time::Duration;

    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_INPROC_SERVER,
        COINIT_MULTITHREADED,
    };
    use windows::Win32::UI::Accessibility::{CUIAutomation, IUIAutomation, IUIAutomationElement};
    use windows_sys::Win32::Foundation::{
        CloseHandle, GetLastError, GlobalFree, ERROR_ACCESS_DENIED, HANDLE, HWND, LPARAM, LRESULT,
        WPARAM,
    };
    use windows_sys::Win32::Security::{
        GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY,
    };
    use windows_sys::Win32::System::DataExchange::{
        CloseClipboard, CountClipboardFormats, EmptyClipboard, EnumClipboardFormats,
        GetClipboardData, GetClipboardSequenceNumber, OpenClipboard, RegisterClipboardFormatW,
        SetClipboardData,
    };
    use windows_sys::Win32::System::Memory::{
        GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock, GMEM_MOVEABLE,
    };
    use windows_sys::Win32::System::Threading::{
        OpenProcess, OpenProcessToken, QueryFullProcessImageNameW,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
        SendInput, INPUT, INPUT_0, INPUT_KEYBOARD, KEYBDINPUT, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE,
        VK_CONTROL, VK_INSERT, VK_RETURN, VK_SHIFT, VK_V,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, GetForegroundWindow, GetGUIThreadInfo,
        GetWindowLongW, GetWindowTextLengthW, GetWindowTextW, GetWindowThreadProcessId,
        RealGetWindowClassW, RegisterClassW, ES_PASSWORD, GUITHREADINFO, GWL_STYLE, HWND_MESSAGE,
        WNDCLASSW,
    };

    use super::{
        can_use_unicode_fallback, execute_direct_typing_flow, has_unsupported_clipboard_format,
        is_terminal_process, resolve_effective_input_method, resolve_paste_shortcut_with_override,
        send_direct_typing_batches_checked, should_restore_clipboard, should_skip_auto_paste,
        BoundedReadResult, ClipboardGuardFlags, ClipboardSnapshot, DirectTypingSendOutcome,
        DirectTypingUnit, ForegroundTarget, InjectionOutcome, PairingClipboardToken, PasteShortcut,
        CLIPBOARD_HTML_FORMAT_NAME, CLIPBOARD_RESTORE_DELAY_MS, DIRECT_TYPING_BATCH_UNITS,
        DIRECT_TYPING_FALLBACK_NOTICE, MAX_CLIPBOARD_SNAPSHOT_BYTES, PAIRING_MARKER_FORMAT_NAME,
        PASSWORD_FIELD_NOTICE,
    };
    use crate::storage::{InputMethod, TerminalPasteMode};

    const CF_DIB: u32 = 8;
    const CF_UNICODETEXT: u32 = 13;
    const CF_HDROP: u32 = 15;

    enum AtomicWriteStatus {
        Written {
            snapshot: ClipboardSnapshot,
            sequence: u32,
        },
        SkippedOversizedOriginal,
    }

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(Some(0)).collect()
    }

    /// Fail-closed elevation check: any failure in `OpenProcessToken` or `GetTokenInformation`
    /// treats the target process as elevated so `SendInput` is never attempted against UIPI-protected windows.
    fn query_process_elevation_fail_closed(process_handle: HANDLE) -> bool {
        unsafe {
            let mut token: HANDLE = ptr::null_mut();
            if OpenProcessToken(process_handle, TOKEN_QUERY, &mut token) == 0 {
                return true;
            }
            let mut elevation = TOKEN_ELEVATION { TokenIsElevated: 0 };
            let mut ret_len: u32 = 0;
            let ok = GetTokenInformation(
                token,
                TokenElevation,
                (&mut elevation as *mut TOKEN_ELEVATION).cast(),
                size_of::<TOKEN_ELEVATION>() as u32,
                &mut ret_len,
            );
            CloseHandle(token);
            if ok == 0 {
                return true;
            }
            elevation.TokenIsElevated != 0
        }
    }

    fn read_window_title(hwnd: HWND) -> Option<String> {
        unsafe {
            let len = GetWindowTextLengthW(hwnd);
            if len <= 0 {
                return None;
            }
            let mut buf = vec![0u16; (len as usize).saturating_add(1)];
            let copied = GetWindowTextW(hwnd, buf.as_mut_ptr(), buf.len() as i32);
            if copied <= 0 {
                return None;
            }
            let title = String::from_utf16_lossy(&buf[..copied as usize])
                .trim()
                .to_string();
            if title.is_empty() {
                None
            } else {
                Some(title)
            }
        }
    }

    pub fn capture_foreground_target() -> ForegroundTarget {
        unsafe {
            let hwnd = GetForegroundWindow();
            if hwnd.is_null() {
                return ForegroundTarget::default();
            }
            let window_title = read_window_title(hwnd);
            let mut pid: u32 = 0;
            GetWindowThreadProcessId(hwnd, &mut pid);
            if pid == 0 {
                return ForegroundTarget {
                    hwnd: hwnd as isize,
                    window_title,
                    is_elevated: true, // Fail-closed when PID cannot be resolved
                    ..Default::default()
                };
            }

            let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if handle.is_null() {
                let err = GetLastError();
                return ForegroundTarget {
                    hwnd: hwnd as isize,
                    process_name: None,
                    window_title,
                    is_terminal: false,
                    is_elevated: err == ERROR_ACCESS_DENIED || err != 0,
                };
            }

            let is_elevated = query_process_elevation_fail_closed(handle);

            let mut buf = vec![0u16; 1024];
            let mut size = buf.len() as u32;
            let ok = QueryFullProcessImageNameW(handle, 0, buf.as_mut_ptr(), &mut size);
            CloseHandle(handle);

            let process_name = if ok != 0 && size > 0 {
                let full = String::from_utf16_lossy(&buf[..size as usize]);
                std::path::Path::new(&full)
                    .file_name()
                    .and_then(|n| n.to_str())
                    .map(|s| s.to_string())
            } else {
                None
            };

            let is_terminal = is_terminal_process(process_name.as_deref());
            ForegroundTarget {
                hwnd: hwnd as isize,
                process_name,
                window_title,
                is_terminal,
                is_elevated,
            }
        }
    }

    /// An unresponsive app must not hold up dictation: no answer in time counts as "not a password".
    const UIA_TIMEOUT: Duration = Duration::from_millis(250);

    /// True only for native edit controls that carry `ES_PASSWORD`.
    pub(super) fn is_password_edit(hwnd: HWND) -> bool {
        let mut buf = [0u16; 64];
        // The "real" class sees through superclassing (WinForms, VCL). The style bit means
        // something else for other classes, so the class has to match first.
        let len = unsafe { RealGetWindowClassW(hwnd, buf.as_mut_ptr(), buf.len() as u32) };
        let class = String::from_utf16_lossy(&buf[..len as usize]).to_ascii_lowercase();
        (class == "edit" || class.starts_with("richedit"))
            && unsafe { GetWindowLongW(hwnd, GWL_STYLE) } & ES_PASSWORD != 0
    }

    /// Asks UI Automation, which also covers browsers, WPF and other windowless controls.
    pub(super) fn uia_is_password(
        find: impl FnOnce(&IUIAutomation) -> windows::core::Result<IUIAutomationElement>
            + Send
            + 'static,
    ) -> bool {
        let (tx, rx) = mpsc::channel();
        thread::spawn(move || {
            let query = || unsafe {
                let uia: IUIAutomation =
                    CoCreateInstance(&CUIAutomation, None, CLSCTX_INPROC_SERVER)?;
                find(&uia)?.CurrentIsPassword()
            };
            let is_password = unsafe {
                if CoInitializeEx(None, COINIT_MULTITHREADED).is_err() {
                    return;
                }
                let result = query();
                CoUninitialize();
                result.is_ok_and(|b| b.as_bool())
            };
            let _ = tx.send(is_password);
        });
        rx.recv_timeout(UIA_TIMEOUT).unwrap_or(false)
    }

    /// True only when the focused control is positively identified as a password field.
    fn focused_control_is_password(foreground: HWND) -> bool {
        let focused = unsafe {
            let mut info: GUITHREADINFO = std::mem::zeroed();
            info.cbSize = size_of::<GUITHREADINFO>() as u32;
            let thread_id = GetWindowThreadProcessId(foreground, ptr::null_mut());
            if thread_id != 0 && GetGUIThreadInfo(thread_id, &mut info) != 0 {
                info.hwndFocus
            } else {
                ptr::null_mut()
            }
        };
        (!focused.is_null() && is_password_edit(focused))
            || uia_is_password(|uia| unsafe { uia.GetFocusedElement() })
    }

    unsafe extern "system" fn dummy_wnd_proc(
        hwnd: HWND,
        msg: u32,
        wparam: WPARAM,
        lparam: LPARAM,
    ) -> LRESULT {
        DefWindowProcW(hwnd, msg, wparam, lparam)
    }

    struct MessageOwnerWindow {
        hwnd: HWND,
    }

    impl MessageOwnerWindow {
        fn create() -> Option<Self> {
            unsafe {
                let class_name = to_wide_null("VoiscribeClipboardOwner");
                let wc = WNDCLASSW {
                    style: 0,
                    lpfnWndProc: Some(dummy_wnd_proc),
                    cbClsExtra: 0,
                    cbWndExtra: 0,
                    hInstance: ptr::null_mut(),
                    hIcon: ptr::null_mut(),
                    hCursor: ptr::null_mut(),
                    hbrBackground: ptr::null_mut(),
                    lpszMenuName: ptr::null(),
                    lpszClassName: class_name.as_ptr(),
                };
                RegisterClassW(&wc);
                let hwnd = CreateWindowExW(
                    0,
                    class_name.as_ptr(),
                    class_name.as_ptr(),
                    0,
                    0,
                    0,
                    0,
                    0,
                    HWND_MESSAGE,
                    ptr::null_mut(),
                    ptr::null_mut(),
                    ptr::null(),
                );
                if hwnd.is_null() {
                    None
                } else {
                    Some(Self { hwnd })
                }
            }
        }
    }

    impl Drop for MessageOwnerWindow {
        fn drop(&mut self) {
            if !self.hwnd.is_null() {
                unsafe {
                    DestroyWindow(self.hwnd);
                }
            }
        }
    }

    struct ClipboardLock;

    impl ClipboardLock {
        fn acquire(owner: HWND) -> Option<Self> {
            for _ in 0..8 {
                if unsafe { OpenClipboard(owner) } != 0 {
                    return Some(Self);
                }
                thread::sleep(Duration::from_millis(12));
            }
            None
        }
    }

    impl Drop for ClipboardLock {
        fn drop(&mut self) {
            unsafe {
                CloseClipboard();
            }
        }
    }

    /// Reads raw bytes for a clipboard format strictly bounded by `GlobalSize`,
    /// distinguishing `ExceededLimit` from `NotPresent`.
    fn read_clipboard_format_bounded(format: u32, max_bytes: usize) -> BoundedReadResult {
        unsafe {
            let handle = GetClipboardData(format);
            if handle.is_null() {
                return BoundedReadResult::NotPresent;
            }
            let size = GlobalSize(handle);
            if size == 0 {
                return BoundedReadResult::NotPresent;
            }
            if size > max_bytes {
                return BoundedReadResult::ExceededLimit;
            }
            let ptr = GlobalLock(handle) as *const u8;
            if ptr.is_null() {
                return BoundedReadResult::ExceededLimit;
            }
            let bytes = std::slice::from_raw_parts(ptr, size).to_vec();
            GlobalUnlock(handle);
            BoundedReadResult::Found(bytes)
        }
    }

    fn set_clipboard_bytes(format: u32, bytes: &[u8]) -> Result<(), String> {
        unsafe {
            let hmem = GlobalAlloc(GMEM_MOVEABLE, bytes.len());
            if hmem.is_null() {
                return Err("클립보드 메모리 할당 실패".into());
            }
            let dst = GlobalLock(hmem) as *mut u8;
            if dst.is_null() {
                GlobalFree(hmem);
                return Err("클립보드 메모리 잠금 실패".into());
            }
            ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len());
            GlobalUnlock(hmem);

            if SetClipboardData(format, hmem).is_null() {
                GlobalFree(hmem);
                return Err(format!("클립보드 포맷({format}) 기록 실패"));
            }
            Ok(())
        }
    }

    fn register_format_required(name: &str) -> Result<u32, String> {
        let wide = to_wide_null(name);
        let fmt = unsafe { RegisterClipboardFormatW(wide.as_ptr()) };
        if fmt == 0 {
            Err(format!("클립보드 포맷 등록 실패: {name}"))
        } else {
            Ok(fmt)
        }
    }

    fn restore_snapshot_locked(snapshot: &ClipboardSnapshot) -> bool {
        unsafe {
            if EmptyClipboard() == 0 {
                return false;
            }
        }
        if snapshot.was_originally_empty {
            return true;
        }
        let mut all_ok = true;
        for entry in &snapshot.entries {
            if set_clipboard_bytes(entry.format_id, &entry.bytes).is_err() {
                all_ok = false;
            }
        }
        all_ok
    }

    /// Captures a bounded multi-format snapshot (text, HTML, image, files, and existing privacy flags)
    /// while the caller already holds `ClipboardLock`.
    fn snapshot_clipboard_locked(
        hist_fmt: u32,
        cloud_fmt: u32,
        html_fmt: u32,
    ) -> ClipboardSnapshot {
        let mut snap = ClipboardSnapshot::default();
        let existing_count = unsafe { CountClipboardFormats() };
        let supported_formats = [
            CF_UNICODETEXT,
            html_fmt,
            CF_DIB,
            CF_HDROP,
            hist_fmt,
            cloud_fmt,
        ];

        // Enumerate all currently present formats; if any non-synthesized unsupported format
        // (e.g. RTF, Office-proprietary format) is present, mark incomplete so original clipboard is preserved.
        let mut present_formats = Vec::new();
        let mut current = 0u32;
        loop {
            let next = unsafe { EnumClipboardFormats(current) };
            if next == 0 {
                break;
            }
            present_formats.push(next);
            current = next;
        }

        if has_unsupported_clipboard_format(&present_formats, &supported_formats) {
            snap.exceeded_limit = true;
            snap.finalize_empty_flag(true);
            return snap;
        }

        for fmt in supported_formats {
            if fmt == 0 {
                continue;
            }
            let remaining = MAX_CLIPBOARD_SNAPSHOT_BYTES.saturating_sub(snap.total_bytes);
            let read_res = if remaining == 0 {
                // Check if this format exists; if so, it exceeds our cap
                if unsafe { GetClipboardData(fmt) }.is_null() {
                    BoundedReadResult::NotPresent
                } else {
                    BoundedReadResult::ExceededLimit
                }
            } else {
                read_clipboard_format_bounded(fmt, remaining)
            };
            snap.apply_read_result(fmt, read_res, MAX_CLIPBOARD_SNAPSHOT_BYTES);
            if snap.exceeded_limit {
                break;
            }
        }

        // If formats existed on the clipboard that we could not capture at all (e.g. opaque binary formats),
        // treat as incomplete so we don't silently destroy user clipboard data.
        if existing_count > 0 && snap.entries.is_empty() && !snap.exceeded_limit {
            snap.exceeded_limit = true;
        }
        snap.finalize_empty_flag(existing_count > 0);
        snap
    }

    /// Atomically snapshots the current clipboard and writes privacy flags BEFORE `CF_UNICODETEXT`
    /// inside a single `OpenClipboard` lock. On any write error, immediately restores the original
    /// snapshot inside the same lock before returning `Err`.
    fn atomic_snapshot_and_write(owner: HWND, text: &str) -> Result<AtomicWriteStatus, String> {
        let flags = ClipboardGuardFlags::default();
        let hist_fmt = register_format_required(flags.exclude_history_format)?;
        let cloud_fmt = register_format_required(flags.exclude_cloud_monitor_format)?;
        let html_fmt = unsafe {
            let w = to_wide_null(CLIPBOARD_HTML_FORMAT_NAME);
            RegisterClipboardFormatW(w.as_ptr())
        };

        let _lock =
            ClipboardLock::acquire(owner).ok_or_else(|| "클립보드를 열 수 없습니다.".to_string())?;

        let snapshot = snapshot_clipboard_locked(hist_fmt, cloud_fmt, html_fmt);
        if snapshot.exceeded_limit {
            // Never overwrite an oversized or uncapturable user clipboard
            return Ok(AtomicWriteStatus::SkippedOversizedOriginal);
        }

        unsafe {
            if EmptyClipboard() == 0 {
                return Err("클립보드 초기화 실패".into());
            }
        }

        let wide = to_wide_null(text);
        let byte_slice =
            unsafe { std::slice::from_raw_parts(wide.as_ptr() as *const u8, wide.len() * 2) };

        // Write privacy protection flags BEFORE CF_UNICODETEXT
        let write_all = set_clipboard_bytes(hist_fmt, &flags.exclude_history_value.to_le_bytes())
            .and_then(|()| {
                set_clipboard_bytes(cloud_fmt, &flags.exclude_cloud_monitor_value.to_le_bytes())
            })
            .and_then(|()| set_clipboard_bytes(CF_UNICODETEXT, byte_slice));

        if let Err(err) = write_all {
            let _ = restore_snapshot_locked(&snapshot);
            return Err(err);
        }

        let seq = unsafe { GetClipboardSequenceNumber() };
        Ok(AtomicWriteStatus::Written {
            snapshot,
            sequence: seq,
        })
    }

    /// Atomically verifies clipboard sequence number and restores the snapshot (or clears an
    /// originally empty clipboard) inside a single lock.
    fn atomic_verify_and_restore(
        owner: HWND,
        expected_seq: u32,
        snapshot: &ClipboardSnapshot,
    ) -> bool {
        if !snapshot.can_restore_or_clear() {
            return false;
        }
        let Some(_lock) = ClipboardLock::acquire(owner) else {
            return false;
        };

        let current_seq = unsafe { GetClipboardSequenceNumber() };
        if !should_restore_clipboard(expected_seq, current_seq, snapshot.can_restore_or_clear()) {
            return false;
        }

        restore_snapshot_locked(snapshot)
    }

    fn key_input(vk: u16, flags: u32) -> INPUT {
        INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: vk,
                    wScan: 0,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    fn send_paste_shortcut(shortcut: PasteShortcut) -> bool {
        let inputs: Vec<INPUT> = match shortcut {
            PasteShortcut::CtrlV => vec![
                key_input(VK_CONTROL, 0),
                key_input(VK_V, 0),
                key_input(VK_V, KEYEVENTF_KEYUP),
                key_input(VK_CONTROL, KEYEVENTF_KEYUP),
            ],
            PasteShortcut::CtrlShiftV => vec![
                key_input(VK_CONTROL, 0),
                key_input(VK_SHIFT, 0),
                key_input(VK_V, 0),
                key_input(VK_V, KEYEVENTF_KEYUP),
                key_input(VK_SHIFT, KEYEVENTF_KEYUP),
                key_input(VK_CONTROL, KEYEVENTF_KEYUP),
            ],
            PasteShortcut::ShiftInsert => vec![
                key_input(VK_SHIFT, 0),
                key_input(VK_INSERT, 0),
                key_input(VK_INSERT, KEYEVENTF_KEYUP),
                key_input(VK_SHIFT, KEYEVENTF_KEYUP),
            ],
        };

        let sent = unsafe {
            SendInput(
                inputs.len() as u32,
                inputs.as_ptr(),
                size_of::<INPUT>() as i32,
            )
        };
        sent as usize == inputs.len()
    }

    fn unicode_key_input(scan: u16, flags: u32) -> INPUT {
        INPUT {
            r#type: INPUT_KEYBOARD,
            Anonymous: INPUT_0 {
                ki: KEYBDINPUT {
                    wVk: 0,
                    wScan: scan,
                    dwFlags: flags,
                    time: 0,
                    dwExtraInfo: 0,
                },
            },
        }
    }

    fn send_unicode_direct_for_target(text: &str, target_hwnd: isize) -> DirectTypingSendOutcome {
        send_direct_typing_batches_checked(
            text,
            DIRECT_TYPING_BATCH_UNITS,
            || target_hwnd != 0 && unsafe { GetForegroundWindow() as isize } == target_hwnd,
            |batch| {
                let mut inputs = Vec::with_capacity(batch.len() * 2);
                for unit in batch {
                    match *unit {
                        DirectTypingUnit::Return => {
                            inputs.push(key_input(VK_RETURN, 0));
                            inputs.push(key_input(VK_RETURN, KEYEVENTF_KEYUP));
                        }
                        DirectTypingUnit::Unicode(code_unit) => {
                            inputs.push(unicode_key_input(code_unit, KEYEVENTF_UNICODE));
                            inputs.push(unicode_key_input(
                                code_unit,
                                KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                            ));
                        }
                    }
                }
                if inputs.is_empty() {
                    return 0;
                }
                let sent = unsafe {
                    SendInput(
                        inputs.len() as u32,
                        inputs.as_ptr(),
                        size_of::<INPUT>() as i32,
                    )
                };
                sent as usize
            },
        )
    }

    fn send_unicode_direct(text: &str, target_hwnd: isize) -> bool {
        send_unicode_direct_for_target(text, target_hwnd) == DirectTypingSendOutcome::Completed
    }

    fn copy_to_clipboard_fallback(text: &str, notice_msg: &str) -> InjectionOutcome {
        let owner_window = MessageOwnerWindow::create();
        let owner_hwnd = owner_window
            .as_ref()
            .map(|w| w.hwnd)
            .unwrap_or(ptr::null_mut());

        match atomic_snapshot_and_write(owner_hwnd, text) {
            Ok(AtomicWriteStatus::Written { .. }) => InjectionOutcome {
                method: "clipboard_only".to_string(),
                clipboard_only: true,
                failed: false,
                notice: Some(notice_msg.to_string()),
                clipboard_restored: false,
            },
            Ok(AtomicWriteStatus::SkippedOversizedOriginal) => InjectionOutcome {
                method: "clipboard_preserved_oversized".to_string(),
                clipboard_only: false,
                failed: true,
                notice: Some(
                    "기존 클립보드(10MB 초과/특수 포맷) 보호를 위해 덮어쓰기를 생략했습니다. 일반 입력창에서 다시 시도해 주세요."
                        .to_string(),
                ),
                clipboard_restored: true,
            },
            Err(err) => InjectionOutcome {
                method: "clipboard_failed".to_string(),
                clipboard_only: true,
                failed: true,
                notice: Some(format!("자동 입력 및 클립보드 복사 실패: {err}")),
                clipboard_restored: false,
            },
        }
    }

    pub fn inject_text(
        text: &str,
        target: &ForegroundTarget,
        terminal_mode: TerminalPasteMode,
    ) -> InjectionOutcome {
        inject_text_with_override(
            text,
            target,
            InputMethod::default(),
            terminal_mode,
            None,
        )
    }

    pub fn inject_text_with_override(
        text: &str,
        target: &ForegroundTarget,
        input_method: InputMethod,
        terminal_mode: TerminalPasteMode,
        app_paste_override: Option<TerminalPasteMode>,
    ) -> InjectionOutcome {
        let foreground = unsafe { GetForegroundWindow() };
        // A target that regains focus after skipping the password check must stay clipboard-only.
        let skip_input = should_skip_auto_paste(target, foreground as isize);
        if !skip_input && focused_control_is_password(foreground) {
            return InjectionOutcome {
                method: "blocked_password_field".to_string(),
                clipboard_only: false,
                failed: true,
                notice: Some(PASSWORD_FIELD_NOTICE.to_string()),
                clipboard_restored: false,
            };
        }

        let effective_method = resolve_effective_input_method(input_method, text);
        if effective_method == InputMethod::DirectTyping {
            if skip_input {
                return copy_to_clipboard_fallback(text, DIRECT_TYPING_FALLBACK_NOTICE);
            }
            let current_fg = unsafe { GetForegroundWindow() as isize };
            let target_hwnd = target.hwnd;
            return execute_direct_typing_flow(
                text,
                target,
                current_fg,
                |t| send_unicode_direct_for_target(t, target_hwnd),
                |t| copy_to_clipboard_fallback(t, DIRECT_TYPING_FALLBACK_NOTICE),
            );
        }

        let owner_window = MessageOwnerWindow::create();
        let owner_hwnd = owner_window
            .as_ref()
            .map(|w| w.hwnd)
            .unwrap_or(ptr::null_mut());

        let write_result = atomic_snapshot_and_write(owner_hwnd, text);
        let current_fg = unsafe { GetForegroundWindow() as isize };

        // If target HWND is unknown, UAC elevated (UIPI), or focus was lost:
        // NEVER invoke SendInput and DO NOT restore clipboard.
        if skip_input || should_skip_auto_paste(target, current_fg) {
            return match write_result {
                Ok(AtomicWriteStatus::Written { .. }) => InjectionOutcome {
                    method: "clipboard_only".to_string(),
                    clipboard_only: true,
                    failed: false,
                    notice: Some("클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)".to_string()),
                    clipboard_restored: false,
                },
                Ok(AtomicWriteStatus::SkippedOversizedOriginal) => InjectionOutcome {
                    method: "clipboard_preserved_oversized".to_string(),
                    clipboard_only: false,
                    failed: true,
                    notice: Some(
                        "기존 클립보드(10MB 초과/특수 포맷) 보호를 위해 덮어쓰기를 생략했습니다. 일반 입력창에서 다시 시도해 주세요."
                            .to_string(),
                    ),
                    clipboard_restored: true,
                },
                Err(err) => InjectionOutcome {
                    method: "clipboard_failed".to_string(),
                    clipboard_only: true,
                    failed: true,
                    notice: Some(format!("자동 입력 및 클립보드 복사 실패: {err}")),
                    clipboard_restored: false,
                },
            };
        }

        match write_result {
            Ok(AtomicWriteStatus::Written {
                snapshot,
                sequence: expected_seq,
            }) => {
                let shortcut = resolve_paste_shortcut_with_override(
                    target.is_terminal,
                    terminal_mode,
                    app_paste_override,
                );
                if send_paste_shortcut(shortcut) {
                    thread::sleep(Duration::from_millis(CLIPBOARD_RESTORE_DELAY_MS));
                    let restored = atomic_verify_and_restore(owner_hwnd, expected_seq, &snapshot);
                    return InjectionOutcome {
                        method: format!("paste_{shortcut:?}"),
                        clipboard_only: false,
                        failed: false,
                        notice: None,
                        clipboard_restored: restored,
                    };
                }

                if can_use_unicode_fallback(text) && send_unicode_direct(text, target.hwnd) {
                    let restored = atomic_verify_and_restore(owner_hwnd, expected_seq, &snapshot);
                    return InjectionOutcome {
                        method: "send_input_unicode".to_string(),
                        clipboard_only: false,
                        failed: false,
                        notice: None,
                        clipboard_restored: restored,
                    };
                }

                InjectionOutcome {
                    method: "clipboard_only".to_string(),
                    clipboard_only: true,
                    failed: false,
                    notice: Some("클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)".to_string()),
                    clipboard_restored: false,
                }
            }
            Ok(AtomicWriteStatus::SkippedOversizedOriginal) => {
                // Preserve oversized/uncapturable original clipboard; only type single-line text via KEYEVENTF_UNICODE
                if can_use_unicode_fallback(text) && send_unicode_direct(text, target.hwnd) {
                    InjectionOutcome {
                        method: "send_input_unicode_preserve_clipboard".to_string(),
                        clipboard_only: false,
                        failed: false,
                        notice: None,
                        clipboard_restored: true,
                    }
                } else {
                    let msg = if !can_use_unicode_fallback(text) {
                        "기존 클립보드 보호 중 여러 줄 직접 입력은 조기 전송 방지를 위해 생략했습니다."
                    } else {
                        "기존 클립보드 보호 중 직접 입력에 실패했습니다."
                    };
                    InjectionOutcome {
                        method: "injection_failed".to_string(),
                        clipboard_only: false,
                        failed: true,
                        notice: Some(msg.to_string()),
                        clipboard_restored: true,
                    }
                }
            }
            Err(_) => {
                if can_use_unicode_fallback(text) && send_unicode_direct(text, target.hwnd) {
                    InjectionOutcome {
                        method: "send_input_unicode".to_string(),
                        clipboard_only: false,
                        failed: false,
                        notice: None,
                        clipboard_restored: false,
                    }
                } else {
                    InjectionOutcome {
                        method: "injection_failed".to_string(),
                        clipboard_only: false,
                        failed: true,
                        notice: Some(
                            "텍스트 자동 입력 및 클립보드 복사에 실패했습니다.".to_string(),
                        ),
                        clipboard_restored: false,
                    }
                }
            }
        }
    }
    /// Verifies BOTH clipboard sequence number AND our unique pairing marker bytes before clearing.
    pub fn clear_pairing_clipboard_if_matches(token: &PairingClipboardToken) -> bool {
        let Ok(marker_fmt) = register_format_required(PAIRING_MARKER_FORMAT_NAME) else {
            return false;
        };
        let clear_owner = MessageOwnerWindow::create();
        let clear_hwnd = clear_owner
            .as_ref()
            .map(|w| w.hwnd)
            .unwrap_or(ptr::null_mut());
        let Some(_lock) = ClipboardLock::acquire(clear_hwnd) else {
            return false;
        };
        let current_seq = unsafe { GetClipboardSequenceNumber() };
        if !should_restore_clipboard(token.sequence, current_seq, true) {
            return false;
        }
        match read_clipboard_format_bounded(marker_fmt, token.marker.len()) {
            BoundedReadResult::Found(bytes) if bytes.as_slice() == token.marker => unsafe {
                EmptyClipboard() != 0
            },
            _ => false,
        }
    }

    /// Copies sensitive text (e.g. pairing code) to clipboard with Win+V history exclusion,
    /// writes a unique 16-byte marker format, and schedules automatic sequence+marker-verified clearing
    /// after `clear_after_secs`. Returns `PairingClipboardToken` so app shutdown can clear it immediately.
    pub fn copy_secret_with_auto_clear(
        text: &str,
        clear_after_secs: u64,
    ) -> Result<PairingClipboardToken, String> {
        let owner_window = MessageOwnerWindow::create();
        let owner_hwnd = owner_window
            .as_ref()
            .map(|w| w.hwnd)
            .unwrap_or(ptr::null_mut());

        let flags = ClipboardGuardFlags::default();
        let hist_fmt = register_format_required(flags.exclude_history_format)?;
        let cloud_fmt = register_format_required(flags.exclude_cloud_monitor_format)?;
        let marker_fmt = register_format_required(PAIRING_MARKER_FORMAT_NAME)?;

        let mut marker = [0u8; 16];
        getrandom::getrandom(&mut marker)
            .map_err(|e| format!("클립보드 마커 생성 실패: {e}"))?;

        let seq = {
            let _lock = ClipboardLock::acquire(owner_hwnd)
                .ok_or_else(|| "클립보드를 열 수 없습니다.".to_string())?;
            unsafe {
                if EmptyClipboard() == 0 {
                    return Err("클립보드 초기화 실패".into());
                }
            }
            let wide = to_wide_null(text);
            let byte_slice =
                unsafe { std::slice::from_raw_parts(wide.as_ptr() as *const u8, wide.len() * 2) };

            // Write privacy flags BEFORE CF_UNICODETEXT
            set_clipboard_bytes(hist_fmt, &flags.exclude_history_value.to_le_bytes())?;
            set_clipboard_bytes(cloud_fmt, &flags.exclude_cloud_monitor_value.to_le_bytes())?;
            set_clipboard_bytes(marker_fmt, &marker)?;
            set_clipboard_bytes(CF_UNICODETEXT, byte_slice)?;

            unsafe { GetClipboardSequenceNumber() }
        };

        let token = PairingClipboardToken {
            sequence: seq,
            marker,
        };

        if clear_after_secs > 0 {
            let token_for_timer = token.clone();
            thread::spawn(move || {
                thread::sleep(Duration::from_secs(clear_after_secs));
                let _ = clear_pairing_clipboard_if_matches(&token_for_timer);
            });
        }

        Ok(token)
    }
}

#[cfg(not(windows))]
mod win_impl {
    use super::{ForegroundTarget, InjectionOutcome, PairingClipboardToken};
    use crate::storage::{InputMethod, TerminalPasteMode};

    pub fn capture_foreground_target() -> ForegroundTarget {
        ForegroundTarget::default()
    }

    pub fn inject_text(
        _text: &str,
        _target: &ForegroundTarget,
        _terminal_mode: TerminalPasteMode,
    ) -> InjectionOutcome {
        InjectionOutcome {
            method: "unsupported_os".to_string(),
            clipboard_only: true,
            failed: false,
            notice: Some("클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)".to_string()),
            clipboard_restored: false,
        }
    }

    pub fn inject_text_with_override(
        text: &str,
        target: &ForegroundTarget,
        _input_method: InputMethod,
        terminal_mode: TerminalPasteMode,
        _app_paste_override: Option<TerminalPasteMode>,
    ) -> InjectionOutcome {
        inject_text(text, target, terminal_mode)
    }

    pub fn copy_secret_with_auto_clear(
        _text: &str,
        _clear_after_secs: u64,
    ) -> Result<PairingClipboardToken, String> {
        Err("Windows 클립보드 보안 복사는 Windows에서만 지원됩니다.".to_string())
    }

    pub fn clear_pairing_clipboard_if_matches(_token: &PairingClipboardToken) -> bool {
        false
    }
}

pub use win_impl::{
    capture_foreground_target, clear_pairing_clipboard_if_matches, copy_secret_with_auto_clear,
    inject_text, inject_text_with_override,
};

#[cfg(test)]
mod tests {
    use super::*;

    /// Hidden native controls, checked through both detection paths.
    #[cfg(windows)]
    #[test]
    fn only_password_edits_are_detected_as_password_fields() {
        use windows_sys::Win32::UI::WindowsAndMessaging::{
            CreateWindowExW, DestroyWindow, DispatchMessageW, PeekMessageW, ES_PASSWORD, MSG,
            PM_REMOVE,
        };
        let wide = |s: &str| s.encode_utf16().chain(Some(0)).collect::<Vec<u16>>();
        // A button carrying the same style bit must not be mistaken for a password field.
        for (class, style, expected) in [
            ("EDIT", ES_PASSWORD, true),
            ("EDIT", 0, false),
            ("BUTTON", ES_PASSWORD, false),
        ] {
            let hwnd = unsafe {
                CreateWindowExW(
                    0,
                    wide(class).as_ptr(),
                    std::ptr::null(),
                    style as u32,
                    0,
                    0,
                    100,
                    20,
                    std::ptr::null_mut(),
                    std::ptr::null_mut(),
                    std::ptr::null_mut(),
                    std::ptr::null(),
                )
            };
            assert!(!hwnd.is_null());
            assert_eq!(win_impl::is_password_edit(hwnd), expected, "{class} {style}");

            let raw = hwnd as isize;
            let uia = std::thread::spawn(move || {
                win_impl::uia_is_password(move |uia| unsafe {
                    uia.ElementFromHandle(windows::Win32::Foundation::HWND(raw as *mut _))
                })
            });
            // UI Automation talks to the control through this thread's message queue.
            while !uia.is_finished() {
                unsafe {
                    let mut msg: MSG = std::mem::zeroed();
                    while PeekMessageW(&mut msg, std::ptr::null_mut(), 0, 0, PM_REMOVE) != 0 {
                        DispatchMessageW(&msg);
                    }
                }
                std::thread::sleep(std::time::Duration::from_millis(1));
            }
            assert_eq!(uia.join().unwrap(), expected, "UIA {class} {style}");
            unsafe { DestroyWindow(hwnd) };
        }
    }

    #[test]
    fn clipboard_guard_flags_exclude_history_and_cloud_sync() {
        let flags = ClipboardGuardFlags::default();
        assert_eq!(flags.exclude_history_format, "CanIncludeInClipboardHistory");
        assert_eq!(flags.exclude_history_value, 0);
        assert_eq!(
            flags.exclude_cloud_monitor_format,
            "ExcludeClipboardContentFromMonitorProcessing"
        );
        assert_eq!(flags.exclude_cloud_monitor_value, 0);
    }

    #[test]
    fn bounded_utf16_decoding_handles_missing_null_terminator() {
        let raw = [0x41u8, 0x00, 0x42, 0x00];
        assert_eq!(decode_bounded_utf16_bytes(&raw), "AB");

        let with_null = [0x41u8, 0x00, 0x00, 0x00, 0x42, 0x00];
        assert_eq!(decode_bounded_utf16_bytes(&with_null), "A");
    }

    #[test]
    fn snapshot_distinguishes_exceeded_limit_and_originally_empty_clipboard() {
        // ExceededLimit directly marks snapshot as un-restorable
        let mut oversized = ClipboardSnapshot::default();
        oversized.apply_read_result(8, BoundedReadResult::ExceededLimit, 10);
        oversized.finalize_empty_flag(true);
        assert!(oversized.exceeded_limit);
        assert!(!oversized.can_restore_or_clear());

        // Originally empty clipboard is marked so paste cleanup empties dictated text
        let mut empty = ClipboardSnapshot::default();
        empty.apply_read_result(13, BoundedReadResult::NotPresent, 10);
        empty.finalize_empty_flag(false);
        assert!(empty.was_originally_empty);
        assert!(empty.can_restore_or_clear());

        // Multi-format cumulative overflow
        let mut multi = ClipboardSnapshot::default();
        multi.apply_read_result(13, BoundedReadResult::Found(vec![1u8; 6]), 10);
        assert!(multi.can_restore_or_clear());
        multi.apply_read_result(8, BoundedReadResult::Found(vec![2u8; 6]), 10);
        assert!(multi.exceeded_limit);
        assert!(!multi.can_restore_or_clear());
    }

    #[test]
    fn mixed_unsupported_formats_are_detected_while_synthesized_text_formats_are_allowed() {
        let supported = [13, 8, 15, 49161, 49162, 49163];
        // CF_UNICODETEXT(13) + synthesized CF_TEXT(1), CF_OEMTEXT(7), CF_LOCALE(16) -> safe to snapshot
        assert!(!has_unsupported_clipboard_format(
            &[13, 1, 7, 16, 49162],
            &supported
        ));
        // Mixed with RTF / Office custom format (e.g. 49200) -> must preserve original clipboard
        assert!(has_unsupported_clipboard_format(
            &[13, 1, 49200],
            &supported
        ));
    }

    #[test]
    fn skips_auto_paste_for_missing_hwnd_elevated_or_focus_loss() {
        let missing = ForegroundTarget::default();
        assert!(should_skip_auto_paste(&missing, 100));

        let elevated = ForegroundTarget {
            hwnd: 100,
            is_elevated: true,
            ..Default::default()
        };
        assert!(should_skip_auto_paste(&elevated, 100));

        let normal = ForegroundTarget {
            hwnd: 100,
            is_elevated: false,
            ..Default::default()
        };
        assert!(should_skip_auto_paste(&normal, 200));
        assert!(!should_skip_auto_paste(&normal, 100));
    }

    #[test]
    fn sequence_check_gates_clipboard_restore() {
        assert!(should_restore_clipboard(42, 42, true));
        assert!(!should_restore_clipboard(42, 43, true));
        assert!(!should_restore_clipboard(42, 42, false));
    }

    #[test]
    fn terminal_paste_shortcut_resolution() {
        assert!(is_terminal_process(Some("WindowsTerminal.exe")));
        assert!(is_terminal_process(Some("wezterm-gui.exe")));
        assert!(!is_terminal_process(Some("notepad.exe")));

        assert_eq!(
            resolve_paste_shortcut(false, TerminalPasteMode::CtrlShiftV),
            PasteShortcut::CtrlV
        );
        assert_eq!(
            resolve_paste_shortcut(true, TerminalPasteMode::CtrlShiftV),
            PasteShortcut::CtrlShiftV
        );
        assert_eq!(
            resolve_paste_shortcut(true, TerminalPasteMode::ShiftInsert),
            PasteShortcut::ShiftInsert
        );
        assert_eq!(
            resolve_paste_shortcut_with_override(
                false,
                TerminalPasteMode::CtrlV,
                Some(TerminalPasteMode::ShiftInsert)
            ),
            PasteShortcut::ShiftInsert
        );
    }

    #[test]
    fn direct_typing_batches_handle_newlines_korean_and_surrogate_pairs_without_splitting() {
        // \r\n -> single Return, \n -> single Return, emoji 😀 -> [0xD83D, 0xDE00] kept intact
        let text = "안녕\r\nA😀B\n끝";
        let batches = build_direct_typing_batches(text, 4);

        // Verify no batch exceeds capacity and no surrogate pair is split across batch boundaries
        let mut flat = Vec::new();
        for batch in &batches {
            assert!(batch.len() <= 4);
            let mut i = 0;
            while i < batch.len() {
                if let DirectTypingUnit::Unicode(u) = batch[i] {
                    if (0xD800..=0xDBFF).contains(&u) {
                        assert!(
                            i + 1 < batch.len(),
                            "high surrogate must never be split at batch boundary"
                        );
                        match batch[i + 1] {
                            DirectTypingUnit::Unicode(low) => {
                                assert!((0xDC00..=0xDFFF).contains(&low));
                            }
                            _ => panic!("expected low surrogate after high surrogate"),
                        }
                        i += 2;
                        continue;
                    }
                }
                i += 1;
            }
            flat.extend_from_slice(batch);
        }

        // Reconstruct string from flat units to verify exact order & newline normalization
        let mut utf16 = Vec::new();
        for unit in flat {
            match unit {
                DirectTypingUnit::Return => utf16.push(b'\n' as u16),
                DirectTypingUnit::Unicode(u) => utf16.push(u),
            }
        }
        assert_eq!(String::from_utf16(&utf16).expect("valid utf16"), "안녕\nA😀B\n끝");
    }

    #[test]
    fn direct_typing_batches_split_long_text_and_abort_on_send_failure() {
        let long_text = "가".repeat(300);
        let mut sent_batches = Vec::new();
        let ok = send_direct_typing_batches(&long_text, DIRECT_TYPING_BATCH_UNITS, |batch| {
            sent_batches.push(batch.len());
            true
        });
        assert!(ok);
        assert_eq!(sent_batches, vec![128, 128, 44]);

        // Abort on second batch failure
        let mut attempts = 0usize;
        let failed = send_direct_typing_batches(&long_text, DIRECT_TYPING_BATCH_UNITS, |_| {
            attempts += 1;
            attempts < 2
        });
        assert!(!failed);
        assert_eq!(attempts, 2);
    }

    #[test]
    fn direct_typing_flow_skips_clipboard_on_success_and_falls_back_on_uac_or_send_error() {
        let normal = ForegroundTarget {
            hwnd: 1234,
            is_elevated: false,
            ..Default::default()
        };
        let mut fallback_called = false;
        let outcome = execute_direct_typing_flow(
            "테스트",
            &normal,
            1234,
            |_| DirectTypingSendOutcome::Completed,
            |_| {
                fallback_called = true;
                unreachable!("clipboard fallback must not run when direct typing succeeds");
            },
        );
        assert_eq!(outcome.method, "direct_typing");
        assert!(!outcome.clipboard_only);
        assert!(!outcome.failed);
        assert!(!fallback_called);

        // UAC elevated window: SendInput must NEVER be called; clipboard fallback runs instead
        let elevated = ForegroundTarget {
            hwnd: 5678,
            is_elevated: true,
            ..Default::default()
        };
        let mut send_called = false;
        let uac_outcome = execute_direct_typing_flow(
            "관리자창",
            &elevated,
            5678,
            |_| {
                send_called = true;
                DirectTypingSendOutcome::Completed
            },
            |_| InjectionOutcome {
                method: "clipboard_only".to_string(),
                clipboard_only: true,
                failed: false,
                notice: Some(DIRECT_TYPING_FALLBACK_NOTICE.to_string()),
                clipboard_restored: false,
            },
        );
        assert!(!send_called);
        assert!(uac_outcome.clipboard_only);
        assert_eq!(
            uac_outcome.notice.as_deref(),
            Some(DIRECT_TYPING_FALLBACK_NOTICE)
        );

        // First-batch SendInput failure (0 chars typed): falls back cleanly to clipboard copy with Korean notice
        let fail_outcome = execute_direct_typing_flow(
            "실패테스트",
            &normal,
            1234,
            |_| DirectTypingSendOutcome::SendFailedBeforeStart,
            |_| InjectionOutcome {
                method: "clipboard_only".to_string(),
                clipboard_only: true,
                failed: false,
                notice: Some(DIRECT_TYPING_FALLBACK_NOTICE.to_string()),
                clipboard_restored: false,
            },
        );
        assert!(fail_outcome.clipboard_only);
        assert!(!fail_outcome.failed);
        assert_eq!(
            fail_outcome.notice.as_deref(),
            Some(DIRECT_TYPING_FALLBACK_NOTICE)
        );
    }

    #[test]
    fn direct_typing_send_failure_midway_aborts_without_clipboard_fallback() {
        let long_text = "가".repeat(300); // 3 batches
        let mut attempts = 0usize;
        let send_outcome = send_direct_typing_batches_checked(
            &long_text,
            DIRECT_TYPING_BATCH_UNITS,
            || true,
            |batch| {
                attempts += 1;
                if attempts < 2 {
                    batch.len() * 2 // Batch 0 succeeds
                } else {
                    0 // Batch 1 fails
                }
            },
        );
        assert_eq!(send_outcome, DirectTypingSendOutcome::SendFailedMidway);
        assert_eq!(attempts, 2);

        let target = ForegroundTarget {
            hwnd: 100,
            is_elevated: false,
            ..Default::default()
        };
        let mut fallback_called = false;
        let outcome = execute_direct_typing_flow(
            &long_text,
            &target,
            100,
            |_| send_outcome,
            |_| {
                fallback_called = true;
                unreachable!("must not copy full text to clipboard after partial send failure");
            },
        );
        assert!(!fallback_called);
        assert_eq!(outcome.method, "direct_typing_interrupted");
        assert!(!outcome.clipboard_only);
        assert!(outcome.failed);
        assert_eq!(
            outcome.notice.as_deref(),
            Some(DIRECT_TYPING_PARTIAL_FAIL_NOTICE)
        );
    }

    #[test]
    fn first_batch_partial_send_returns_midway_and_blocks_clipboard_fallback() {
        let text = "안녕하세요"; // 5 units -> 10 expected INPUT events
        let partial_outcome = send_direct_typing_batches_checked(
            text,
            DIRECT_TYPING_BATCH_UNITS,
            || true,
            |_batch| 4, // 0 < 4 < 10: partial first batch already typed
        );
        assert_eq!(partial_outcome, DirectTypingSendOutcome::SendFailedMidway);

        let zero_outcome = send_direct_typing_batches_checked(
            text,
            DIRECT_TYPING_BATCH_UNITS,
            || true,
            |_batch| 0, // 0 events sent -> safe to fall back
        );
        assert_eq!(zero_outcome, DirectTypingSendOutcome::SendFailedBeforeStart);

        let target = ForegroundTarget {
            hwnd: 100,
            is_elevated: false,
            ..Default::default()
        };
        let mut fallback_called = false;
        let outcome = execute_direct_typing_flow(
            text,
            &target,
            100,
            |_| partial_outcome,
            |_| {
                fallback_called = true;
                unreachable!("must not copy full text to clipboard after partial first-batch send");
            },
        );
        assert!(!fallback_called);
        assert_eq!(outcome.method, "direct_typing_interrupted");
        assert!(!outcome.clipboard_only);
        assert!(outcome.failed);
    }

    #[test]
    fn unicode_fallback_blocks_multiline_text_to_prevent_premature_submit() {
        assert!(can_use_unicode_fallback("한 줄 텍스트"));
        assert!(!can_use_unicode_fallback("첫 줄\n둘째 줄"));
        assert!(!can_use_unicode_fallback("첫 줄\r\n둘째 줄"));
        assert!(!can_use_unicode_fallback("첫 줄\r둘째 줄"));
    }

    #[test]
    fn direct_typing_aborts_midway_on_hwnd_change_without_copying_to_clipboard() {
        let long_text = "가".repeat(300); // 3 batches of 128, 128, 44
        let mut focus_checks = 0usize;
        let mut batches_sent = 0usize;

        let send_outcome = send_direct_typing_batches_checked(
            &long_text,
            DIRECT_TYPING_BATCH_UNITS,
            || {
                focus_checks += 1;
                // Focused for batch 0, focus switched before batch 1
                focus_checks <= 1
            },
            |batch| {
                batches_sent += 1;
                batch.len() * 2
            },
        );
        assert_eq!(send_outcome, DirectTypingSendOutcome::FocusLostMidway);
        assert_eq!(batches_sent, 1);

        // execute_direct_typing_flow must NOT invoke clipboard fallback on FocusLostMidway
        let target = ForegroundTarget {
            hwnd: 100,
            is_elevated: false,
            ..Default::default()
        };
        let mut fallback_called = false;
        let outcome = execute_direct_typing_flow(
            &long_text,
            &target,
            100,
            |_| send_outcome,
            |_| {
                fallback_called = true;
                unreachable!("must not copy full text to clipboard after partial typing");
            },
        );
        assert!(!fallback_called);
        assert_eq!(outcome.method, "direct_typing_interrupted");
        assert!(!outcome.clipboard_only);
        assert!(outcome.failed);
        assert_eq!(
            outcome.notice.as_deref(),
            Some(DIRECT_TYPING_INTERRUPTED_NOTICE)
        );
    }

    #[test]
    fn multiline_text_auto_switches_direct_typing_to_safe_clipboard_paste() {
        assert_eq!(
            resolve_effective_input_method(InputMethod::DirectTyping, "한 줄 텍스트"),
            InputMethod::DirectTyping
        );
        assert_eq!(
            resolve_effective_input_method(InputMethod::DirectTyping, "첫 줄\n둘째 줄"),
            InputMethod::ClipboardPaste
        );
        assert_eq!(
            resolve_effective_input_method(InputMethod::DirectTyping, "첫 줄\r\n둘째 줄"),
            InputMethod::ClipboardPaste
        );
        assert_eq!(
            resolve_effective_input_method(InputMethod::DirectTyping, "첫 줄\r둘째 줄"),
            InputMethod::ClipboardPaste
        );
        assert_eq!(
            resolve_effective_input_method(InputMethod::ClipboardPaste, "한 줄 텍스트"),
            InputMethod::ClipboardPaste
        );
    }
}
