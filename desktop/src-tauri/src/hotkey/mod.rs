use std::sync::{Arc, Mutex};

use tauri::{AppHandle, Runtime};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};

pub const CANCEL_SHORTCUT: &str = "Escape";

fn is_modifier_token(token: &str) -> bool {
    matches!(token, "Control" | "Shift" | "Alt" | "Super")
}

fn is_allowed_standalone_key(key: &str) -> bool {
    // Allow F1..F12 function keys (consistent with UI HotkeyRecorder)
    if let Some(rest) = key.strip_prefix('F') {
        if let Ok(n) = rest.parse::<u8>() {
            if (1..=12).contains(&n) {
                return true;
            }
        }
    }
    matches!(key, "Pause" | "ScrollLock" | "PrintScreen" | "Insert")
}

pub fn normalize_hotkey_string(raw: &str) -> Result<String, String> {
    let raw_compact = raw.to_ascii_lowercase().replace(' ', "");
    if raw_compact == "rightalt" || raw_compact == "altright" || raw_compact == "한/영" {
        return Err(
            "단독 Right Alt는 Phase 2 저수준 훅에서 지원됩니다. 조합 단축키 또는 F1~F12를 선택해 주세요."
                .to_string(),
        );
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

    if !has_modifier
        && (non_modifiers.len() != 1 || !is_allowed_standalone_key(non_modifiers[0]))
    {
        return Err(
            "일반 문자 키는 단독으로 등록할 수 없습니다. Ctrl/Shift/Alt 조합 또는 F1~F12·특수키를 사용해 주세요."
                .to_string(),
        );
    }

    let normalized = parts.join("+");
    normalized
        .parse::<Shortcut>()
        .map_err(|_| format!("지원하지 않는 단축키 형식입니다: {raw}"))?;
    Ok(normalized)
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

#[derive(Default)]
pub struct HotkeyManager {
    current_toggle: Mutex<Option<String>>,
    esc_registered: Mutex<bool>,
}

impl HotkeyManager {
    pub fn new() -> Self {
        Self::default()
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
    fn normalizes_common_hotkeys_and_f1_to_f12() {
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
        // F13+ rejected for consistency with F1~F12 limit
        assert!(normalize_hotkey_string("F13").is_err());
    }

    #[test]
    fn rejects_standalone_right_alt_in_phase1_and_unmodified_regular_keys() {
        let err = normalize_hotkey_string("RightAlt").unwrap_err();
        assert!(err.contains("Phase 2"));
        assert!(normalize_hotkey_string("AltRight").is_err());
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
}
