use std::sync::{Arc, Mutex};

use tauri::{AppHandle, Runtime};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};

use crate::storage::TriggerMode;

pub const CANCEL_SHORTCUT: &str = "Escape";
pub const PTT_HOLD_THRESHOLD_MS: u64 = 400;

pub const VK_HANGUL_CODE: u32 = 0x15;
pub const VK_RMENU_CODE: u32 = 0xA5;

fn is_modifier_token(token: &str) -> bool {
    matches!(token, "Control" | "Shift" | "Alt" | "Super")
}

fn is_allowed_standalone_key(key: &str) -> bool {
    if let Some(rest) = key.strip_prefix('F') {
        if let Ok(n) = rest.parse::<u8>() {
            if (1..=12).contains(&n) {
                return true;
            }
        }
    }
    matches!(
        key,
        "Pause" | "ScrollLock" | "PrintScreen" | "Insert" | "RightAlt"
    )
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ParsedHotkey {
    pub normalized: String,
    pub ctrl: bool,
    pub shift: bool,
    pub alt: bool,
    pub super_key: bool,
    pub main_vk: MainKeyVk,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum MainKeyVk {
    Single(u32),
    RightAltOrHangul,
}

impl ParsedHotkey {
    pub fn requires_low_level_hook(&self, trigger_mode: TriggerMode) -> bool {
        self.main_vk == MainKeyVk::RightAltOrHangul || trigger_mode != TriggerMode::Toggle
    }

    pub fn matches_main_vk(&self, vk: u32) -> bool {
        match self.main_vk {
            MainKeyVk::Single(expected) => vk == expected,
            MainKeyVk::RightAltOrHangul => vk == VK_RMENU_CODE || vk == VK_HANGUL_CODE,
        }
    }

    pub fn modifiers_satisfied(&self, ctrl: bool, shift: bool, alt: bool, super_key: bool) -> bool {
        if self.main_vk == MainKeyVk::RightAltOrHangul {
            // Standalone RightAlt/Hangul should not require Alt modifier flag
            return !ctrl && !shift && !super_key;
        }
        self.ctrl == ctrl
            && self.shift == shift
            && self.alt == alt
            && self.super_key == super_key
    }
}

fn key_name_to_vk(key: &str) -> Option<MainKeyVk> {
    if key == "RightAlt" {
        return Some(MainKeyVk::RightAltOrHangul);
    }
    if key.len() == 1 {
        let ch = key.as_bytes()[0];
        if ch.is_ascii_uppercase() || ch.is_ascii_digit() {
            return Some(MainKeyVk::Single(ch as u32));
        }
    }
    if let Some(rest) = key.strip_prefix('F') {
        if let Ok(n) = rest.parse::<u32>() {
            if (1..=12).contains(&n) {
                // VK_F1 = 0x70 .. VK_F12 = 0x7B
                return Some(MainKeyVk::Single(0x70 + (n - 1)));
            }
        }
    }
    let vk = match key {
        "Space" => 0x20,
        "Escape" => 0x1B,
        "Tab" => 0x09,
        "Enter" | "Return" => 0x0D,
        "Backspace" => 0x08,
        "Delete" => 0x2E,
        "Insert" => 0x2D,
        "Home" => 0x24,
        "End" => 0x23,
        "PageUp" => 0x21,
        "PageDown" => 0x22,
        "Pause" => 0x13,
        "ScrollLock" => 0x91,
        "PrintScreen" => 0x2C,
        "ArrowUp" | "Up" => 0x26,
        "ArrowDown" | "Down" => 0x28,
        "ArrowLeft" | "Left" => 0x25,
        "ArrowRight" | "Right" => 0x27,
        _ => return None,
    };
    Some(MainKeyVk::Single(vk))
}

pub fn normalize_hotkey_string(raw: &str) -> Result<String, String> {
    Ok(parse_hotkey(raw)?.normalized)
}

pub fn parse_hotkey(raw: &str) -> Result<ParsedHotkey, String> {
    let raw_compact = raw.to_ascii_lowercase().replace(' ', "");
    if raw_compact == "rightalt" || raw_compact == "altright" || raw_compact == "한/영" {
        return Ok(ParsedHotkey {
            normalized: "RightAlt".to_string(),
            ctrl: false,
            shift: false,
            alt: false,
            super_key: false,
            main_vk: MainKeyVk::RightAltOrHangul,
        });
    }

    let parts: Vec<String> = raw
        .split('+')
        .map(|p| p.trim())
        .filter(|p| !p.is_empty())
        .map(|p| match p.to_ascii_lowercase().as_str() {
            "ctrl" | "control" | "commandorcontrol" => "Control".to_string(),
            "shift" => "Shift".to_string(),
            "alt" => "Alt".to_string(),
            "meta" | "win" | "super" => "Super".to_string(),
            "space" | " " => "Space".to_string(),
            "esc" | "escape" => "Escape".to_string(),
            "rightalt" | "altright" | "한/영" => "RightAlt".to_string(),
            other => {
                if other.len() == 1 {
                    other.to_ascii_uppercase()
                } else {
                    let mut chars = p.chars();
                    match chars.next() {
                        Some(first) => first.to_uppercase().collect::<String>() + chars.as_str(),
                        None => String::new(),
                    }
                }
            }
        })
        .collect();

    if parts.is_empty() {
        return Err("단축키가 비어 있습니다.".to_string());
    }

    let has_modifier = parts.iter().any(|p| is_modifier_token(p));
    let non_modifiers: Vec<&String> = parts.iter().filter(|p| !is_modifier_token(p)).collect();

    if non_modifiers.is_empty() {
        return Err("단축키에 일반 키(예: Space, V, F9)를 함께 지정해 주세요.".to_string());
    }

    if non_modifiers.len() != 1 {
        return Err(format!("단축키에 일반 키가 너무 많습니다: {raw}"));
    }

    let main_key = non_modifiers[0];
    if !has_modifier && !is_allowed_standalone_key(main_key) {
        return Err(
            "일반 문자 키는 단독으로 등록할 수 없습니다. Ctrl/Shift/Alt 조합 또는 F1~F12·RightAlt·특수키를 사용해 주세요."
                .to_string(),
        );
    }

    let main_vk = key_name_to_vk(main_key)
        .ok_or_else(|| format!("지원하지 않는 단축키 키 이름입니다: {main_key}"))?;

    let ctrl = parts.iter().any(|p| p == "Control");
    let shift = parts.iter().any(|p| p == "Shift");
    let alt = parts.iter().any(|p| p == "Alt");
    let super_key = parts.iter().any(|p| p == "Super");

    let normalized = parts.join("+");
    if main_vk != MainKeyVk::RightAltOrHangul {
        normalized
            .parse::<Shortcut>()
            .map_err(|_| format!("지원하지 않는 단축키 형식입니다: {raw}"))?;
    }

    Ok(ParsedHotkey {
        normalized,
        ctrl,
        shift,
        alt,
        super_key,
        main_vk,
    })
}

pub fn check_korean_hotkey_warning(hotkey: &str) -> Option<String> {
    let lower = hotkey.to_ascii_lowercase().replace(' ', "");
    if lower == "ctrl+space" || lower == "control+space" {
        return Some(
            "Ctrl+Space는 한국어 IME나 IDE 자동완성과 충돌할 수 있습니다. Ctrl+Shift+Space를 권장합니다."
                .to_string(),
        );
    }
    if lower.contains("rightalt") || lower.contains("altright") || lower.contains("한/영") {
        return Some(
            "Right Alt(한/영) 키는 한국어 106키 키보드에서 한/영 전환과 충돌할 수 있습니다."
                .to_string(),
        );
    }
    None
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum TriggerAction {
    None,
    StartRecording,
    StopRecording,
    ArmToggleVad,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum MachineState {
    Idle,
    HoldingToStart { pressed_at_ms: u64 },
    ToggledRecording,
}

/// Deterministic state machine for Toggle, Push-to-Talk, and Both (short press = toggle, >=400ms = PTT).
#[derive(Debug, Clone)]
pub struct TriggerStateMachine {
    mode: TriggerMode,
    hold_threshold_ms: u64,
    state: MachineState,
    combo_down: bool,
}

impl TriggerStateMachine {
    pub fn new(mode: TriggerMode) -> Self {
        Self::with_threshold(mode, PTT_HOLD_THRESHOLD_MS)
    }

    pub fn with_threshold(mode: TriggerMode, hold_threshold_ms: u64) -> Self {
        Self {
            mode,
            hold_threshold_ms,
            state: MachineState::Idle,
            combo_down: false,
        }
    }

    pub fn set_mode(&mut self, mode: TriggerMode) {
        self.mode = mode;
        self.state = MachineState::Idle;
        self.combo_down = false;
    }

    pub fn reset_idle(&mut self) {
        self.state = MachineState::Idle;
    }

    pub fn on_key_event(&mut self, pressed: bool, timestamp_ms: u64) -> TriggerAction {
        if pressed {
            // Ignore OS key-repeat while combo is already held down
            if self.combo_down {
                return TriggerAction::None;
            }
            self.combo_down = true;
            match self.mode {
                TriggerMode::Toggle => match self.state {
                    MachineState::Idle => {
                        self.state = MachineState::ToggledRecording;
                        TriggerAction::StartRecording
                    }
                    MachineState::HoldingToStart { .. } | MachineState::ToggledRecording => {
                        self.state = MachineState::Idle;
                        TriggerAction::StopRecording
                    }
                },
                TriggerMode::PushToTalk => match self.state {
                    MachineState::Idle => {
                        self.state = MachineState::HoldingToStart {
                            pressed_at_ms: timestamp_ms,
                        };
                        TriggerAction::StartRecording
                    }
                    _ => TriggerAction::None,
                },
                TriggerMode::Both => match self.state {
                    MachineState::Idle => {
                        self.state = MachineState::HoldingToStart {
                            pressed_at_ms: timestamp_ms,
                        };
                        TriggerAction::StartRecording
                    }
                    MachineState::ToggledRecording => {
                        self.state = MachineState::Idle;
                        TriggerAction::StopRecording
                    }
                    MachineState::HoldingToStart { .. } => TriggerAction::None,
                },
            }
        } else {
            if !self.combo_down {
                return TriggerAction::None;
            }
            self.combo_down = false;
            match self.mode {
                TriggerMode::Toggle => TriggerAction::None,
                TriggerMode::PushToTalk => match self.state {
                    MachineState::HoldingToStart { .. } | MachineState::ToggledRecording => {
                        self.state = MachineState::Idle;
                        TriggerAction::StopRecording
                    }
                    MachineState::Idle => TriggerAction::None,
                },
                TriggerMode::Both => match self.state {
                    MachineState::HoldingToStart { pressed_at_ms } => {
                        let held_ms = timestamp_ms.saturating_sub(pressed_at_ms);
                        if held_ms >= self.hold_threshold_ms {
                            self.state = MachineState::Idle;
                            TriggerAction::StopRecording
                        } else {
                            self.state = MachineState::ToggledRecording;
                            TriggerAction::ArmToggleVad
                        }
                    }
                    MachineState::ToggledRecording | MachineState::Idle => TriggerAction::None,
                },
            }
        }
    }
}

#[derive(Debug, Clone, Copy)]
pub struct HookKeyEvent {
    pub pressed: bool,
    pub timestamp_ms: u64,
}

#[cfg(windows)]
mod low_level_hook {
    use std::ptr;
    use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
    use std::sync::mpsc::{self, SyncSender};
    use std::sync::{Arc, Mutex};
    use std::thread::{self, JoinHandle};
    use std::time::Instant;

    use windows_sys::Win32::Foundation::{LPARAM, LRESULT, WPARAM};
    use windows_sys::Win32::System::Threading::GetCurrentThreadId;
    use windows_sys::Win32::UI::Input::KeyboardAndMouse::{
        VK_CONTROL, VK_LCONTROL, VK_LMENU, VK_LSHIFT, VK_LWIN, VK_MENU, VK_RCONTROL, VK_RMENU,
        VK_RSHIFT, VK_RWIN, VK_SHIFT,
    };
    use windows_sys::Win32::UI::WindowsAndMessaging::{
        CallNextHookEx, GetMessageW, PostThreadMessageW, SetWindowsHookExW, UnhookWindowsHookEx,
        KBDLLHOOKSTRUCT, MSG, WH_KEYBOARD_LL, WM_KEYDOWN, WM_KEYUP, WM_QUIT, WM_SYSKEYDOWN,
        WM_SYSKEYUP,
    };

    use super::{HookKeyEvent, ParsedHotkey, TriggerAction, TriggerStateMachine};
    use crate::storage::TriggerMode;

    struct ActiveHookContext {
        target: ParsedHotkey,
        consume_matched_key: bool,
        tx: SyncSender<HookKeyEvent>,
        started_at: Instant,
        ctrl: bool,
        shift: bool,
        alt: bool,
        super_key: bool,
        combo_active: bool,
        consumed_main_key_down: bool,
    }

    static HOOK_CTX: Mutex<Option<ActiveHookContext>> = Mutex::new(None);

    /// Pure decision helper so PTT/Both key-consumption logic (including modifier-released-first
    /// orphan main key-up) is unit-testable without Win32 hooks.
    pub(super) fn decide_key_consumption(
        consume_enabled: bool,
        is_down: bool,
        main_hit: bool,
        combo_matched_on_down: bool,
        consumed_main_key_down: &mut bool,
    ) -> bool {
        if !consume_enabled || !main_hit {
            return false;
        }
        if is_down {
            if combo_matched_on_down {
                *consumed_main_key_down = true;
                return true;
            }
            false
        } else if *consumed_main_key_down {
            *consumed_main_key_down = false;
            true
        } else {
            false
        }
    }

    unsafe extern "system" fn keyboard_proc(
        n_code: i32,
        w_param: WPARAM,
        l_param: LPARAM,
    ) -> LRESULT {
        let mut consume = false;
        if n_code >= 0 && l_param != 0 {
            let kb = &*(l_param as *const KBDLLHOOKSTRUCT);
            let vk = kb.vkCode;
            let msg = w_param as u32;
            let is_down = msg == WM_KEYDOWN || msg == WM_SYSKEYDOWN;
            let is_up = msg == WM_KEYUP || msg == WM_SYSKEYUP;

            if is_down || is_up {
                // Non-blocking try_lock: never stall the Windows LL keyboard hook chain
                if let Ok(mut guard) = HOOK_CTX.try_lock() {
                    if let Some(ctx) = guard.as_mut() {
                        match vk as u16 {
                            VK_CONTROL | VK_LCONTROL | VK_RCONTROL => ctx.ctrl = is_down,
                            VK_SHIFT | VK_LSHIFT | VK_RSHIFT => ctx.shift = is_down,
                            VK_MENU | VK_LMENU => ctx.alt = is_down,
                            VK_RMENU => {
                                // Only treat RMENU as Alt modifier when target is NOT standalone RightAlt
                                if ctx.target.main_vk != super::MainKeyVk::RightAltOrHangul {
                                    ctx.alt = is_down;
                                }
                            }
                            VK_LWIN | VK_RWIN => ctx.super_key = is_down,
                            _ => {}
                        }

                        let main_hit = ctx.target.matches_main_vk(vk);
                        let now_ms = ctx.started_at.elapsed().as_millis() as u64;

                        if is_down && main_hit {
                            let matched = ctx.target.modifiers_satisfied(
                                ctx.ctrl,
                                ctx.shift,
                                ctx.alt,
                                ctx.super_key,
                            );
                            if matched && !ctx.combo_active {
                                ctx.combo_active = true;
                                let _ = ctx.tx.try_send(HookKeyEvent {
                                    pressed: true,
                                    timestamp_ms: now_ms,
                                });
                            }
                            // Consume initial press & OS repeats of matched PTT/Both main key
                            consume = decide_key_consumption(
                                ctx.consume_matched_key,
                                true,
                                true,
                                matched || ctx.consumed_main_key_down,
                                &mut ctx.consumed_main_key_down,
                            );
                        } else if is_up {
                            if ctx.combo_active {
                                let mod_released = !ctx.target.modifiers_satisfied(
                                    ctx.ctrl,
                                    ctx.shift,
                                    ctx.alt,
                                    ctx.super_key,
                                );
                                if main_hit || mod_released {
                                    ctx.combo_active = false;
                                    let _ = ctx.tx.try_send(HookKeyEvent {
                                        pressed: false,
                                        timestamp_ms: now_ms,
                                    });
                                }
                            }
                            // Consume main key-up whenever its key-down was consumed, even if modifiers
                            // were already released before the main key! Never consume modifier key-ups.
                            consume = decide_key_consumption(
                                ctx.consume_matched_key,
                                false,
                                main_hit,
                                false,
                                &mut ctx.consumed_main_key_down,
                            );
                        }
                    }
                }
            }
        }
        if consume {
            return 1;
        }
        CallNextHookEx(ptr::null_mut(), n_code, w_param, l_param)
    }

    pub struct LowLevelHookHandle {
        hook_thread_id: Arc<AtomicU32>,
        stop_flag: Arc<AtomicBool>,
        hook_thread: Option<JoinHandle<()>>,
        worker_thread: Option<JoinHandle<()>>,
        machine: Arc<Mutex<TriggerStateMachine>>,
    }

    impl LowLevelHookHandle {
        pub fn start<FStart, FStop, FArmVad>(
            parsed: ParsedHotkey,
            mode: TriggerMode,
            on_start: FStart,
            on_stop: FStop,
            on_arm_vad: FArmVad,
        ) -> Result<Self, String>
        where
            FStart: Fn() + Send + Sync + 'static,
            FStop: Fn() + Send + Sync + 'static,
            FArmVad: Fn() + Send + Sync + 'static,
        {
            let (tx, rx) = mpsc::sync_channel::<HookKeyEvent>(128);
            let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<u32, String>>(1);

            let consume_matched_key =
                mode != TriggerMode::Toggle || parsed.main_vk == super::MainKeyVk::RightAltOrHangul;
            if let Ok(mut guard) = HOOK_CTX.lock() {
                *guard = Some(ActiveHookContext {
                    target: parsed,
                    consume_matched_key,
                    tx,
                    started_at: Instant::now(),
                    ctrl: false,
                    shift: false,
                    alt: false,
                    super_key: false,
                    combo_active: false,
                    consumed_main_key_down: false,
                });
            }

            let hook_thread_id = Arc::new(AtomicU32::new(0));
            let tid_clone = Arc::clone(&hook_thread_id);
            let stop_flag = Arc::new(AtomicBool::new(false));
            let stop_clone = Arc::clone(&stop_flag);

            let hook_thread = thread::Builder::new()
                .name("voiscribe-kbd-hook".to_string())
                .spawn(move || unsafe {
                    let tid = GetCurrentThreadId();
                    tid_clone.store(tid, Ordering::SeqCst);

                    let hhook = SetWindowsHookExW(WH_KEYBOARD_LL, Some(keyboard_proc), ptr::null_mut(), 0);
                    if hhook.is_null() {
                        let _ = ready_tx.send(Err(
                            "저수준 키보드 훅(WH_KEYBOARD_LL) 등록에 실패했습니다.".to_string(),
                        ));
                        if let Ok(mut guard) = HOOK_CTX.lock() {
                            *guard = None;
                        }
                        return;
                    }

                    let _ = ready_tx.send(Ok(tid));

                    let mut msg: MSG = std::mem::zeroed();
                    while !stop_clone.load(Ordering::SeqCst) {
                        let res = GetMessageW(&mut msg, ptr::null_mut(), 0, 0);
                        if res <= 0 {
                            break;
                        }
                    }

                    UnhookWindowsHookEx(hhook);
                    if let Ok(mut guard) = HOOK_CTX.lock() {
                        *guard = None;
                    }
                })
                .map_err(|e| format!("키보드 훅 스레드 생성 실패: {e}"))?;

            match ready_rx.recv() {
                Ok(Ok(_tid)) => {}
                Ok(Err(e)) => {
                    let _ = hook_thread.join();
                    return Err(e);
                }
                Err(_) => {
                    let _ = hook_thread.join();
                    return Err("키보드 훅 초기화 응답을 받지 못했습니다.".to_string());
                }
            }

            let machine = Arc::new(Mutex::new(TriggerStateMachine::new(mode)));
            let machine_clone = Arc::clone(&machine);

            let worker_thread = thread::Builder::new()
                .name("voiscribe-kbd-dispatch".to_string())
                .spawn(move || {
                    while let Ok(evt) = rx.recv() {
                        let action = machine_clone
                            .lock()
                            .map(|mut m| m.on_key_event(evt.pressed, evt.timestamp_ms))
                            .unwrap_or(TriggerAction::None);
                        match action {
                            TriggerAction::StartRecording => on_start(),
                            TriggerAction::StopRecording => on_stop(),
                            TriggerAction::ArmToggleVad => on_arm_vad(),
                            TriggerAction::None => {}
                        }
                    }
                })
                .map_err(|e| format!("키보드 이벤트 디스패처 스레드 생성 실패: {e}"))?;

            Ok(Self {
                hook_thread_id,
                stop_flag,
                hook_thread: Some(hook_thread),
                worker_thread: Some(worker_thread),
                machine,
            })
        }

        pub fn reset_idle(&self) {
            if let Ok(mut guard) = self.machine.lock() {
                guard.reset_idle();
            }
        }

        pub fn stop(&mut self) {
            self.stop_flag.store(true, Ordering::SeqCst);
            let tid = self.hook_thread_id.load(Ordering::SeqCst);
            if tid != 0 {
                unsafe {
                    PostThreadMessageW(tid, WM_QUIT, 0, 0);
                }
            }
            if let Some(handle) = self.hook_thread.take() {
                let _ = handle.join();
            }
            if let Some(handle) = self.worker_thread.take() {
                let _ = handle.join();
            }
        }
    }

    impl Drop for LowLevelHookHandle {
        fn drop(&mut self) {
            self.stop();
        }
    }
}

#[cfg(not(windows))]
mod low_level_hook {
    use super::ParsedHotkey;
    use crate::storage::TriggerMode;

    pub struct LowLevelHookHandle;

    impl LowLevelHookHandle {
        pub fn start<FStart, FStop, FArmVad>(
            _parsed: ParsedHotkey,
            _mode: TriggerMode,
            _on_start: FStart,
            _on_stop: FStop,
            _on_arm_vad: FArmVad,
        ) -> Result<Self, String>
        where
            FStart: Fn() + Send + Sync + 'static,
            FStop: Fn() + Send + Sync + 'static,
            FArmVad: Fn() + Send + Sync + 'static,
        {
            Err("저수준 키보드 훅(WH_KEYBOARD_LL)은 Windows에서만 지원됩니다.".to_string())
        }

        pub fn reset_idle(&self) {}
        pub fn stop(&mut self) {}
    }
}

#[derive(Default)]
pub struct HotkeyManager {
    current_toggle: Mutex<Option<String>>,
    low_level_hook: Mutex<Option<low_level_hook::LowLevelHookHandle>>,
    esc_registered: Mutex<bool>,
}

impl HotkeyManager {
    pub fn new() -> Self {
        Self::default()
    }

    /// Registers the active hotkey according to `trigger_mode`:
    /// - `Toggle` (without standalone RightAlt): uses `tauri-plugin-global-shortcut` and stops any LL hook.
    /// - `PushToTalk` / `Both` / standalone `RightAlt`: uses dedicated `WH_KEYBOARD_LL` hook thread and unregisters Tauri shortcut.
    #[allow(clippy::too_many_arguments)]
    pub fn register_hotkey<R: Runtime, FStart, FStop, FToggle, FArmVad>(
        &self,
        app: &AppHandle<R>,
        hotkey: &str,
        trigger_mode: TriggerMode,
        on_start: FStart,
        on_stop: FStop,
        on_toggle: FToggle,
        on_arm_vad: FArmVad,
    ) -> Result<String, String>
    where
        FStart: Fn() + Send + Sync + 'static,
        FStop: Fn() + Send + Sync + 'static,
        FToggle: Fn() + Send + Sync + 'static,
        FArmVad: Fn() + Send + Sync + 'static,
    {
        let parsed = parse_hotkey(hotkey)?;

        if parsed.requires_low_level_hook(trigger_mode) {
            // Unregister any previous Tauri global shortcut
            self.unregister_toggle_shortcut(app);
            // Stop previous LL hook before installing new one
            self.stop_low_level_hook();

            let handle = low_level_hook::LowLevelHookHandle::start(
                parsed.clone(),
                trigger_mode,
                on_start,
                on_stop,
                on_arm_vad,
            )?;
            if let Ok(mut guard) = self.low_level_hook.lock() {
                *guard = Some(handle);
            }
            Ok(parsed.normalized)
        } else {
            // Toggle-only mode: cleanly stop LL hook thread & use Tauri global shortcut
            self.stop_low_level_hook();
            self.register_toggle(app, &parsed.normalized, on_toggle)
        }
    }

    pub fn notify_recording_stopped(&self) {
        if let Ok(guard) = self.low_level_hook.lock() {
            if let Some(handle) = guard.as_ref() {
                handle.reset_idle();
            }
        }
    }

    pub fn shutdown<R: Runtime>(&self, app: &AppHandle<R>) {
        self.unregister_cancel_esc(app);
        self.unregister_toggle_shortcut(app);
        self.stop_low_level_hook();
    }

    fn stop_low_level_hook(&self) {
        // Take the handle and DROP `self.low_level_hook` lock BEFORE calling `stop()`/`join()`
        // so worker callbacks invoking `notify_recording_stopped()` can never deadlock on shutdown.
        let handle = self
            .low_level_hook
            .lock()
            .ok()
            .and_then(|mut guard| guard.take());
        if let Some(mut handle) = handle {
            handle.stop();
        }
    }

    fn unregister_toggle_shortcut<R: Runtime>(&self, app: &AppHandle<R>) {
        if let Ok(mut guard) = self.current_toggle.lock() {
            if let Some(prev) = guard.take() {
                if let Ok(prev_sc) = prev.parse::<Shortcut>() {
                    let _ = app.global_shortcut().unregister(prev_sc);
                }
            }
        }
    }

    /// Registers a new global toggle hotkey. If registration of the new hotkey fails,
    /// attempts to roll back to the previous hotkey and reports any rollback failure explicitly.
    pub fn register_toggle<R: Runtime, F>(
        &self,
        app: &AppHandle<R>,
        hotkey: &str,
        on_trigger: F,
    ) -> Result<String, String>
    where
        F: Fn() + Send + Sync + 'static,
    {
        let normalized = normalize_hotkey_string(hotkey)?;
        let shortcut: Shortcut = normalized
            .parse()
            .map_err(|_| format!("단축키를 해석할 수 없습니다: {hotkey}"))?;

        let trigger = Arc::new(on_trigger);

        let old = self
            .current_toggle
            .lock()
            .map_err(|_| "단축키 상태 잠금 오류".to_string())?
            .clone();

        if let Some(ref prev) = old {
            if let Ok(prev_sc) = prev.parse::<Shortcut>() {
                let _ = app.global_shortcut().unregister(prev_sc);
            }
        }

        let trigger_new = Arc::clone(&trigger);
        if let Err(err) = app
            .global_shortcut()
            .on_shortcut(shortcut, move |_app, _shortcut, event| {
                if event.state == ShortcutState::Pressed {
                    trigger_new();
                }
            })
        {
            if let Some(ref prev) = old {
                if let Ok(prev_sc) = prev.parse::<Shortcut>() {
                    let trigger_prev = Arc::clone(&trigger);
                    if let Err(rb_err) = app.global_shortcut().on_shortcut(
                        prev_sc,
                        move |_app, _shortcut, event| {
                            if event.state == ShortcutState::Pressed {
                                trigger_prev();
                            }
                        },
                    ) {
                        if let Ok(mut guard) = self.current_toggle.lock() {
                            *guard = None;
                        }
                        return Err(format!(
                            "전역 단축키({normalized}) 등록 실패({err}) 및 이전 단축키({prev}) 복구 실패({rb_err})"
                        ));
                    }
                }
            }
            return Err(format!("전역 단축키({normalized}) 등록 실패: {err}"));
        }

        if let Ok(mut guard) = self.current_toggle.lock() {
            *guard = Some(normalized.clone());
        }
        Ok(normalized)
    }

    pub fn register_cancel_esc<R: Runtime, F>(
        &self,
        app: &AppHandle<R>,
        on_cancel: F,
    ) -> Result<(), String>
    where
        F: Fn() + Send + Sync + 'static,
    {
        let mut registered = self
            .esc_registered
            .lock()
            .map_err(|_| "Esc 단축키 상태 잠금 오류".to_string())?;
        if *registered {
            return Ok(());
        }
        let esc = CANCEL_SHORTCUT
            .parse::<Shortcut>()
            .map_err(|_| "Esc 단축키 해석 실패".to_string())?;
        app.global_shortcut()
            .on_shortcut(esc, move |_app, _shortcut, event| {
                if event.state == ShortcutState::Pressed {
                    on_cancel();
                }
            })
            .map_err(|e| format!("Esc 취소 단축키 등록 실패: {e}"))?;
        *registered = true;
        Ok(())
    }

    pub fn unregister_cancel_esc<R: Runtime>(&self, app: &AppHandle<R>) {
        let Ok(mut registered) = self.esc_registered.lock() else {
            return;
        };
        if !*registered {
            return;
        }
        if let Ok(esc) = CANCEL_SHORTCUT.parse::<Shortcut>() {
            let _ = app.global_shortcut().unregister(esc);
        }
        *registered = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalizes_common_hotkeys_f1_to_f12_and_right_alt() {
        assert_eq!(
            normalize_hotkey_string("Ctrl+Shift+Space").unwrap(),
            "Control+Shift+Space"
        );
        assert_eq!(
            normalize_hotkey_string("alt + shift + v").unwrap(),
            "Alt+Shift+V"
        );
        assert_eq!(normalize_hotkey_string("F1").unwrap(), "F1");
        assert_eq!(normalize_hotkey_string("F12").unwrap(), "F12");
        assert!(normalize_hotkey_string("F13").is_err());

        // Phase 2 supports standalone RightAlt (mapped to VK_RMENU & VK_HANGUL)
        let ralt = parse_hotkey("RightAlt").unwrap();
        assert_eq!(ralt.normalized, "RightAlt");
        assert!(ralt.matches_main_vk(VK_RMENU_CODE));
        assert!(ralt.matches_main_vk(VK_HANGUL_CODE));
        assert!(ralt.requires_low_level_hook(TriggerMode::Toggle));

        assert_eq!(normalize_hotkey_string("AltRight").unwrap(), "RightAlt");
        assert_eq!(normalize_hotkey_string("한/영").unwrap(), "RightAlt");
    }

    #[test]
    fn rejects_unmodified_regular_keys() {
        assert!(normalize_hotkey_string("A").is_err());
        assert!(normalize_hotkey_string("Space").is_err());
        assert!(normalize_hotkey_string("Ctrl").is_err());
    }

    #[test]
    fn warns_on_korean_106_key_conflicts() {
        assert!(check_korean_hotkey_warning("Ctrl+Space").is_some());
        assert!(check_korean_hotkey_warning("RightAlt").is_some());
        assert!(check_korean_hotkey_warning("Ctrl+Shift+Space").is_none());
    }

    #[test]
    fn trigger_state_machine_toggle_mode() {
        let mut sm = TriggerStateMachine::new(TriggerMode::Toggle);
        assert_eq!(sm.on_key_event(true, 100), TriggerAction::StartRecording);
        // Key repeat ignored
        assert_eq!(sm.on_key_event(true, 150), TriggerAction::None);
        assert_eq!(sm.on_key_event(false, 200), TriggerAction::None);
        // Second press stops
        assert_eq!(sm.on_key_event(true, 500), TriggerAction::StopRecording);
        assert_eq!(sm.on_key_event(false, 550), TriggerAction::None);
    }

    #[test]
    fn trigger_state_machine_push_to_talk_mode() {
        let mut sm = TriggerStateMachine::new(TriggerMode::PushToTalk);
        assert_eq!(sm.on_key_event(true, 100), TriggerAction::StartRecording);
        assert_eq!(sm.on_key_event(true, 250), TriggerAction::None);
        assert_eq!(sm.on_key_event(false, 600), TriggerAction::StopRecording);
        // Extra release ignored
        assert_eq!(sm.on_key_event(false, 650), TriggerAction::None);
    }

    #[test]
    fn trigger_state_machine_both_mode_short_vs_long_hold() {
        let mut sm = TriggerStateMachine::new(TriggerMode::Both);

        // Short press (< 400ms) -> Toggle behavior
        assert_eq!(sm.on_key_event(true, 1000), TriggerAction::StartRecording);
        assert_eq!(sm.on_key_event(false, 1399), TriggerAction::ArmToggleVad); // stays recording & arms VAD
        assert_eq!(sm.on_key_event(true, 2000), TriggerAction::StopRecording);
        assert_eq!(sm.on_key_event(false, 2050), TriggerAction::None);

        // Long hold (>= 400ms) -> PTT behavior
        assert_eq!(sm.on_key_event(true, 3000), TriggerAction::StartRecording);
        assert_eq!(sm.on_key_event(false, 3400), TriggerAction::StopRecording);

        // Reset idle after external cancel (Esc)
        assert_eq!(sm.on_key_event(true, 4000), TriggerAction::StartRecording);
        assert_eq!(sm.on_key_event(false, 4100), TriggerAction::ArmToggleVad);
        sm.reset_idle();
        assert_eq!(sm.on_key_event(true, 5000), TriggerAction::StartRecording);
    }

    #[cfg(windows)]
    #[test]
    fn ptt_key_consumption_consumes_orphan_main_keyup_after_modifier_release() {
        let mut consumed_down = false;
        // Main key down matched -> consumed
        assert!(low_level_hook::decide_key_consumption(
            true,
            true,
            true,
            true,
            &mut consumed_down
        ));
        assert!(consumed_down);

        // Modifier key up -> NOT consumed, and does NOT clear consumed_down
        assert!(!low_level_hook::decide_key_consumption(
            true,
            false,
            false,
            false,
            &mut consumed_down
        ));
        assert!(consumed_down);

        // Main key up arrives AFTER modifier was already released -> MUST STILL BE CONSUMED
        assert!(low_level_hook::decide_key_consumption(
            true,
            false,
            true,
            false,
            &mut consumed_down
        ));
        assert!(!consumed_down);

        // Subsequent unmatched main key up -> NOT consumed
        assert!(!low_level_hook::decide_key_consumption(
            true,
            false,
            true,
            false,
            &mut consumed_down
        ));
    }
}
