use serde::Serialize;

use crate::storage::TerminalPasteMode;

pub const CLIPBOARD_RESTORE_DELAY_MS: u64 = 200;
pub const MAX_CLIPBOARD_SNAPSHOT_BYTES: usize = 10 * 1024 * 1024; // 10 MiB
pub const CLIPBOARD_HISTORY_FORMAT_NAME: &str = "CanIncludeInClipboardHistory";
pub const CLIPBOARD_CLOUD_EXCLUDE_FORMAT_NAME: &str =
    "ExcludeClipboardContentFromMonitorProcessing";
pub const CLIPBOARD_HTML_FORMAT_NAME: &str = "HTML Format";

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
pub struct ClipboardFormatEntry {
    pub format_id: u32,
    pub bytes: Vec<u8>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct ClipboardSnapshot {
    pub entries: Vec<ClipboardFormatEntry>,
    pub total_bytes: usize,
    pub exceeded_limit: bool,
}

impl ClipboardSnapshot {
    pub fn try_push(&mut self, format_id: u32, bytes: Vec<u8>, max_bytes: usize) -> bool {
        if self.total_bytes.saturating_add(bytes.len()) > max_bytes {
            self.exceeded_limit = true;
            return false;
        }
        self.total_bytes += bytes.len();
        self.entries.push(ClipboardFormatEntry { format_id, bytes });
        true
    }

    pub fn is_restorable(&self) -> bool {
        !self.entries.is_empty() && !self.exceeded_limit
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
    has_restorable_snapshot: bool,
) -> bool {
    has_restorable_snapshot && expected_sequence == current_sequence
}

pub fn should_skip_auto_paste(target: &ForegroundTarget, current_foreground_hwnd: isize) -> bool {
    target.hwnd == 0 || target.is_elevated || current_foreground_hwnd != target.hwnd
}

#[cfg(windows)]
mod win_impl {
    use std::ffi::OsStr;
    use std::mem::size_of;
    use std::os::windows::ffi::OsStrExt;
    use std::ptr;
    use std::thread;
    use std::time::Duration;

    use windows_sys::Win32::Foundation::{
        CloseHandle, GetLastError, GlobalFree, ERROR_ACCESS_DENIED, HANDLE, HWND, LPARAM, LRESULT,
        WPARAM,
    };
    use windows_sys::Win32::Security::{
        GetTokenInformation, TokenElevation, TOKEN_ELEVATION, TOKEN_QUERY,
    };
    use windows_sys::Win32::System::DataExchange::{
        CloseClipboard, EmptyClipboard, GetClipboardData, GetClipboardSequenceNumber,
        OpenClipboard, RegisterClipboardFormatW, SetClipboardData,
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
        VK_CONTROL, VK_INSERT, VK_SHIFT, VK_V,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CreateWindowExW, DefWindowProcW, DestroyWindow, GetForegroundWindow,
        GetWindowThreadProcessId, RegisterClassW, HWND_MESSAGE, WNDCLASSW,
    };

    use super::{
        is_terminal_process, resolve_paste_shortcut, should_restore_clipboard,
        should_skip_auto_paste, ClipboardGuardFlags, ClipboardSnapshot, ForegroundTarget,
        InjectionOutcome, PasteShortcut, CLIPBOARD_HTML_FORMAT_NAME, CLIPBOARD_RESTORE_DELAY_MS,
        MAX_CLIPBOARD_SNAPSHOT_BYTES,
    };
    use crate::storage::TerminalPasteMode;

    const CF_DIB: u32 = 8;
    const CF_UNICODETEXT: u32 = 13;
    const CF_HDROP: u32 = 15;

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(Some(0)).collect()
    }

    fn query_process_elevation(process_handle: HANDLE) -> bool {
        unsafe {
            let mut token: HANDLE = ptr::null_mut();
            if OpenProcessToken(process_handle, TOKEN_QUERY, &mut token) == 0 {
                // ACCESS_DENIED on OpenProcessToken indicates a higher-privilege (elevated/UIPI) process
                return GetLastError() == ERROR_ACCESS_DENIED;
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
            ok != 0 && elevation.TokenIsElevated != 0
        }
    }

    pub fn capture_foreground_target() -> ForegroundTarget {
        unsafe {
            let hwnd = GetForegroundWindow();
            if hwnd.is_null() {
                return ForegroundTarget::default();
            }
            let mut pid: u32 = 0;
            GetWindowThreadProcessId(hwnd, &mut pid);
            if pid == 0 {
                return ForegroundTarget {
                    hwnd: hwnd as isize,
                    ..Default::default()
                };
            }

            let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
            if handle.is_null() {
                let err = GetLastError();
                return ForegroundTarget {
                    hwnd: hwnd as isize,
                    process_name: None,
                    is_terminal: false,
                    is_elevated: err == ERROR_ACCESS_DENIED,
                };
            }

            let is_elevated = query_process_elevation(handle);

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
                is_terminal,
                is_elevated,
            }
        }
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

    /// Reads raw bytes for a clipboard format strictly bounded by `GlobalSize`.
    fn read_clipboard_format_bounded(format: u32, max_bytes: usize) -> Option<Vec<u8>> {
        unsafe {
            let handle = GetClipboardData(format);
            if handle.is_null() {
                return None;
            }
            let size = GlobalSize(handle);
            if size == 0 || size > max_bytes {
                return None;
            }
            let ptr = GlobalLock(handle) as *const u8;
            if ptr.is_null() {
                return None;
            }
            let bytes = std::slice::from_raw_parts(ptr, size).to_vec();
            GlobalUnlock(handle);
            Some(bytes)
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
                // Ownership was NOT transferred to Windows -> must free to avoid leak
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

    /// Captures a bounded multi-format snapshot (text, HTML, image, files, and existing privacy flags)
    /// while the caller already holds `ClipboardLock`.
    fn snapshot_clipboard_locked(
        hist_fmt: u32,
        cloud_fmt: u32,
        html_fmt: u32,
    ) -> ClipboardSnapshot {
        let mut snap = ClipboardSnapshot::default();
        let formats = [
            CF_UNICODETEXT,
            html_fmt,
            CF_DIB,
            CF_HDROP,
            hist_fmt,
            cloud_fmt,
        ];

        for fmt in formats {
            if fmt == 0 {
                continue;
            }
            let remaining = MAX_CLIPBOARD_SNAPSHOT_BYTES.saturating_sub(snap.total_bytes);
            if remaining == 0 {
                snap.exceeded_limit = true;
                break;
            }
            if let Some(bytes) = read_clipboard_format_bounded(fmt, remaining) {
                snap.try_push(fmt, bytes, MAX_CLIPBOARD_SNAPSHOT_BYTES);
            }
        }
        snap
    }

    /// Atomically snapshots the current clipboard and writes the protected dictation text
    /// inside a single `OpenClipboard` lock.
    fn atomic_snapshot_and_write(
        owner: HWND,
        text: &str,
    ) -> Result<(ClipboardSnapshot, u32), String> {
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

        unsafe {
            if EmptyClipboard() == 0 {
                return Err("클립보드 초기화 실패".into());
            }
        }

        let wide = to_wide_null(text);
        let byte_slice =
            unsafe { std::slice::from_raw_parts(wide.as_ptr() as *const u8, wide.len() * 2) };
        set_clipboard_bytes(CF_UNICODETEXT, byte_slice)?;
        set_clipboard_bytes(hist_fmt, &flags.exclude_history_value.to_le_bytes())?;
        set_clipboard_bytes(cloud_fmt, &flags.exclude_cloud_monitor_value.to_le_bytes())?;

        let seq = unsafe { GetClipboardSequenceNumber() };
        Ok((snapshot, seq))
    }

    /// Atomically verifies clipboard sequence number and restores the snapshot inside a single lock.
    fn atomic_verify_and_restore(
        owner: HWND,
        expected_seq: u32,
        snapshot: &ClipboardSnapshot,
    ) -> bool {
        if !snapshot.is_restorable() {
            return false;
        }
        let Some(_lock) = ClipboardLock::acquire(owner) else {
            return false;
        };

        let current_seq = unsafe { GetClipboardSequenceNumber() };
        if !should_restore_clipboard(expected_seq, current_seq, snapshot.is_restorable()) {
            return false;
        }

        unsafe {
            if EmptyClipboard() == 0 {
                return false;
            }
        }
        let mut all_ok = true;
        for entry in &snapshot.entries {
            if set_clipboard_bytes(entry.format_id, &entry.bytes).is_err() {
                all_ok = false;
            }
        }
        all_ok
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

    fn send_unicode_fallback(text: &str) -> bool {
        let mut inputs = Vec::new();
        for unit in text.encode_utf16() {
            inputs.push(INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0,
                        wScan: unit,
                        dwFlags: KEYEVENTF_UNICODE,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            });
            inputs.push(INPUT {
                r#type: INPUT_KEYBOARD,
                Anonymous: INPUT_0 {
                    ki: KEYBDINPUT {
                        wVk: 0,
                        wScan: unit,
                        dwFlags: KEYEVENTF_UNICODE | KEYEVENTF_KEYUP,
                        time: 0,
                        dwExtraInfo: 0,
                    },
                },
            });
        }
        if inputs.is_empty() {
            return true;
        }
        let sent = unsafe {
            SendInput(
                inputs.len() as u32,
                inputs.as_ptr(),
                size_of::<INPUT>() as i32,
            )
        };
        sent as usize == inputs.len()
    }

    pub fn inject_text(
        text: &str,
        target: &ForegroundTarget,
        terminal_mode: TerminalPasteMode,
    ) -> InjectionOutcome {
        let owner_window = MessageOwnerWindow::create();
        let owner_hwnd = owner_window
            .as_ref()
            .map(|w| w.hwnd)
            .unwrap_or(ptr::null_mut());

        let write_result = atomic_snapshot_and_write(owner_hwnd, text);
        let current_fg = unsafe { GetForegroundWindow() as isize };

        // If target HWND is unknown, UAC elevated (UIPI), or focus was lost:
        // NEVER invoke SendInput and DO NOT restore clipboard (keep dictated text ready for manual paste).
        if should_skip_auto_paste(target, current_fg) {
            return match write_result {
                Ok(_) => InjectionOutcome {
                    method: "clipboard_only".to_string(),
                    clipboard_only: true,
                    failed: false,
                    notice: Some("클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)".to_string()),
                    clipboard_restored: false,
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

        if let Ok((snapshot, expected_seq)) = write_result {
            let shortcut = resolve_paste_shortcut(target.is_terminal, terminal_mode);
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

            // Paste SendInput failed -> try unicode typing fallback, otherwise keep clipboard text
            if send_unicode_fallback(text) {
                let restored = atomic_verify_and_restore(owner_hwnd, expected_seq, &snapshot);
                return InjectionOutcome {
                    method: "send_input_unicode".to_string(),
                    clipboard_only: false,
                    failed: false,
                    notice: None,
                    clipboard_restored: restored,
                };
            }

            return InjectionOutcome {
                method: "clipboard_only".to_string(),
                clipboard_only: true,
                failed: false,
                notice: Some("클립보드에 복사됨 (Ctrl+V로 붙여넣으세요)".to_string()),
                clipboard_restored: false,
            };
        }

        // Clipboard write failed -> try SendInput(KEYEVENTF_UNICODE) directly
        if send_unicode_fallback(text) {
            return InjectionOutcome {
                method: "send_input_unicode".to_string(),
                clipboard_only: false,
                failed: false,
                notice: None,
                clipboard_restored: false,
            };
        }

        InjectionOutcome {
            method: "injection_failed".to_string(),
            clipboard_only: false,
            failed: true,
            notice: Some("텍스트 자동 입력 및 클립보드 복사에 실패했습니다.".to_string()),
            clipboard_restored: false,
        }
    }
}

#[cfg(not(windows))]
mod win_impl {
    use super::{ForegroundTarget, InjectionOutcome};
    use crate::storage::TerminalPasteMode;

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
}

pub use win_impl::{capture_foreground_target, inject_text};

#[cfg(test)]
mod tests {
    use super::*;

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
        // Non-null-terminated UTF-16LE bytes for "AB"
        let raw = [0x41u8, 0x00, 0x42, 0x00];
        assert_eq!(decode_bounded_utf16_bytes(&raw), "AB");

        // Stops at first null
        let with_null = [0x41u8, 0x00, 0x00, 0x00, 0x42, 0x00];
        assert_eq!(decode_bounded_utf16_bytes(&with_null), "A");
    }

    #[test]
    fn snapshot_enforces_size_limit_for_multi_format_clipboard() {
        let mut snap = ClipboardSnapshot::default();
        assert!(snap.try_push(13, vec![1u8; 6], 10));
        assert!(snap.is_restorable());
        assert!(!snap.try_push(8, vec![2u8; 6], 10));
        assert!(!snap.is_restorable());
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
        assert!(should_skip_auto_paste(&normal, 200)); // focus lost
        assert!(!should_skip_auto_paste(&normal, 100)); // safe to auto-paste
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
    }
}
