use std::sync::Mutex;

use tauri::{AppHandle, Runtime};
use tauri_plugin_global_shortcut::{GlobalShortcutExt, Shortcut, ShortcutState};

pub const CANCEL_SHORTCUT: &str = "Escape";

pub fn normalize_hotkey_string(raw: &str) -> Result<String, String> {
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

        let old = self
            .current_toggle
            .lock()
            .map_err(|_| "단축키 상태 잠금 오류".to_string())?
            .clone();

        if let Some(prev) = old {
            if let Ok(prev_sc) = prev.parse::<Shortcut>() {
                let _ = app.global_shortcut().unregister(prev_sc);
            }
        }

        app.global_shortcut()
            .on_shortcut(shortcut, move |_app, _shortcut, event| {
                if event.state == ShortcutState::Pressed {
                    on_trigger();
                }
            })
            .map_err(|e| format!("전역 단축키({normalized}) 등록 실패: {e}"))?;

        if let Ok(mut guard) = self.current_toggle.lock() {
            *guard = Some(normalized.clone());
        }
        Ok(normalized)
    }

    pub fn register_cancel_esc<R: Runtime, F>(&self, app: &AppHandle<R>, on_cancel: F)
    where
        F: Fn() + Send + Sync + 'static,
    {
        let Ok(mut registered) = self.esc_registered.lock() else {
            return;
        };
        if *registered {
            return;
        }
        let Ok(esc) = CANCEL_SHORTCUT.parse::<Shortcut>() else {
            return;
        };
        if app
            .global_shortcut()
            .on_shortcut(esc, move |_app, _shortcut, event| {
                if event.state == ShortcutState::Pressed {
                    on_cancel();
                }
            })
            .is_ok()
        {
            *registered = true;
        }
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
    fn normalizes_common_hotkeys() {
        assert_eq!(
            normalize_hotkey_string("Ctrl+Shift+Space").unwrap(),
            "Control+Shift+Space"
        );
        assert_eq!(
            normalize_hotkey_string("alt + shift + v").unwrap(),
            "Alt+Shift+V"
        );
    }

    #[test]
    fn warns_on_korean_106_key_conflicts() {
        assert!(check_korean_hotkey_warning("Ctrl+Space").is_some());
        assert!(check_korean_hotkey_warning("RightAlt").is_some());
        assert!(check_korean_hotkey_warning("Ctrl+Shift+Space").is_none());
    }
}
