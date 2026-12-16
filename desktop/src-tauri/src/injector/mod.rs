use serde::Serialize;

use crate::storage::TerminalPasteMode;

pub const CLIPBOARD_RESTORE_DELAY_MS: u64 = 200;
pub const CLIPBOARD_HISTORY_FORMAT_NAME: &str = "CanIncludeInClipboardHistory";
pub const CLIPBOARD_CLOUD_EXCLUDE_FORMAT_NAME: &str =
    "ExcludeClipboardContentFromMonitorProcessing";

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
    has_snapshot: bool,
) -> bool {
    has_snapshot && expected_sequence == current_sequence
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
        CloseHandle, GetLastError, ERROR_ACCESS_DENIED, HWND, LPARAM, LRESULT, WPARAM,
    };
    use windows_sys::Win32::System::DataExchange::{
        CloseClipboard, EmptyClipboard, GetClipboardData, GetClipboardSequenceNumber,
        OpenClipboard, RegisterClipboardFormatW, SetClipboardData,
    };
    use windows_sys::Win32::System::Memory::{
        GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE,
    };
    use windows_sys::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_QUERY_LIMITED_INFORMATION,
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
        ClipboardGuardFlags, ForegroundTarget, InjectionOutcome, PasteShortcut,
        CLIPBOARD_RESTORE_DELAY_MS,
    };
    use crate::storage::TerminalPasteMode;

    const CF_UNICODETEXT: u32 = 13;

    fn to_wide_null(s: &str) -> Vec<u16> {
        OsStr::new(s).encode_wide().chain(Some(0)).collect()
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
                is_elevated: false,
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

    fn open_clipboard_with_retry(owner: HWND) -> bool {
        for _ in 0..8 {
            if unsafe { OpenClipboard(owner) } != 0 {
                return true;
            }
            thread::sleep(Duration::from_millis(12));
        }
        false
    }

    fn read_clipboard_unicode_text() -> Option<String> {
        unsafe {
            let handle = GetClipboardData(CF_UNICODETEXT);
            if handle.is_null() {
                return None;
            }
            let ptr = GlobalLock(handle) as *const u16;
            if ptr.is_null() {
                return None;
            }
            let mut len = 0usize;
            while *ptr.add(len) != 0 {
                len += 1;
            }
            let slice = std::slice::from_raw_parts(ptr, len);
            let text = String::from_utf16_lossy(slice);
            GlobalUnlock(handle);
            Some(text)
        }
    }

    fn set_clipboard_bytes(format: u32, bytes: &[u8]) -> bool {
        unsafe {
            let hmem = GlobalAlloc(GMEM_MOVEABLE, bytes.len());
            if hmem.is_null() {
                return false;
            }
            let dst = GlobalLock(hmem) as *mut u8;
            if dst.is_null() {
                return false;
            }
            ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len());
            GlobalUnlock(hmem);
            !SetClipboardData(format, hmem).is_null()
        }
    }

    fn write_protected_clipboard_text(owner: HWND, text: &str) -> Result<u32, ()> {
        let flags = ClipboardGuardFlags::default();
        if !open_clipboard_with_retry(owner) {
            return Err(());
        }
        unsafe {
            EmptyClipboard();
            let wide = to_wide_null(text);
            let byte_slice = std::slice::from_raw_parts(wide.as_ptr() as *const u8, wide.len() * 2);
            let ok = set_clipboard_bytes(CF_UNICODETEXT, byte_slice);

            let hist_name = to_wide_null(flags.exclude_history_format);
            let hist_fmt = RegisterClipboardFormatW(hist_name.as_ptr());
            if hist_fmt != 0 {
                set_clipboard_bytes(hist_fmt, &flags.exclude_history_value.to_le_bytes());
            }

            let cloud_name = to_wide_null(flags.exclude_cloud_monitor_format);
            let cloud_fmt = RegisterClipboardFormatW(cloud_name.as_ptr());
            if cloud_fmt != 0 {
                set_clipboard_bytes(cloud_fmt, &flags.exclude_cloud_monitor_value.to_le_bytes());
            }

            CloseClipboard();
            if ok {
                Ok(GetClipboardSequenceNumber())
            } else {
                Err(())
            }
        }
    }

    fn restore_clipboard_text(owner: HWND, previous: &str) -> bool {
        if !open_clipboard_with_retry(owner) {
            return false;
        }
        unsafe {
            EmptyClipboard();
            let wide = to_wide_null(previous);
            let byte_slice = std::slice::from_raw_parts(wide.as_ptr() as *const u8, wide.len() * 2);
            let ok = set_clipboard_bytes(CF_UNICODETEXT, byte_slice);
            CloseClipboard();
            ok
        }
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

        // Snapshot existing CF_UNICODETEXT before writing
        let previous_text = if open_clipboard_with_retry(owner_hwnd) {
            let snap = read_clipboard_unicode_text();
            unsafe { CloseClipboard() };
            snap
        } else {
            None
        };

        let write_seq = write_protected_clipboard_text(owner_hwnd, text);

        // If target is UAC elevated or focus was lost, keep text on clipboard and notify user
        let current_fg = unsafe { GetForegroundWindow() as isize };
        if target.is_elevated || (target.hwnd != 0 && current_fg != target.hwnd) {
            return InjectionOutcome {
                method: "clipboard_only".to_string(),
                clipboard_only: true,
                notice: Some("클립보드에 복사됨 (Ctrl+V)".to_string()),
                clipboard_restored: false,
            };
        }

        if let Ok(expected_seq) = write_seq {
            let shortcut = resolve_paste_shortcut(target.is_terminal, terminal_mode);
            if send_paste_shortcut(shortcut) {
                thread::sleep(Duration::from_millis(CLIPBOARD_RESTORE_DELAY_MS));
                let current_seq = unsafe { GetClipboardSequenceNumber() };
                let restored = if should_restore_clipboard(
                    expected_seq,
                    current_seq,
                    previous_text.is_some(),
                ) {
                    previous_text
                        .as_deref()
                        .map(|prev| restore_clipboard_text(owner_hwnd, prev))
                        .unwrap_or(false)
                } else {
                    false
                };

                return InjectionOutcome {
                    method: format!("paste_{shortcut:?}"),
                    clipboard_only: false,
                    notice: None,
                    clipboard_restored: restored,
                };
            }
        }

        // Fallback: SendInput(KEYEVENTF_UNICODE)
        if send_unicode_fallback(text) {
            return InjectionOutcome {
                method: "send_input_unicode".to_string(),
                clipboard_only: false,
                notice: None,
                clipboard_restored: false,
            };
        }

        InjectionOutcome {
            method: "clipboard_only".to_string(),
            clipboard_only: true,
            notice: Some("클립보드에 복사됨 (Ctrl+V)".to_string()),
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
            notice: Some("클립보드에 복사됨 (Ctrl+V)".to_string()),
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
