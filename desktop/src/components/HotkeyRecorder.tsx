import { useState, type KeyboardEvent } from "react";

interface HotkeyRecorderProps {
  value: string;
  warning: string | null;
  onChange: (nextHotkey: string) => void;
}

function formatKeyFromEvent(e: KeyboardEvent<HTMLButtonElement>): string | null {
  if (
    e.key === "Control" ||
    e.key === "Shift" ||
    e.key === "Alt" ||
    e.key === "Meta"
  ) {
    if (e.code === "AltRight") {
      return "RightAlt";
    }
    return null;
  }

  const parts: string[] = [];
  if (e.ctrlKey) parts.push("Ctrl");
  if (e.altKey) parts.push("Alt");
  if (e.shiftKey) parts.push("Shift");
  if (e.metaKey) parts.push("Super");

  let mainKey = e.key;
  if (e.code === "Space" || mainKey === " ") {
    mainKey = "Space";
  } else if (mainKey.length === 1) {
    mainKey = mainKey.toUpperCase();
  } else if (e.code.startsWith("Key")) {
    mainKey = e.code.slice(3).toUpperCase();
  } else if (e.code.startsWith("Digit")) {
    mainKey = e.code.slice(5);
  }

  if (mainKey === "Escape") {
    return null;
  }

  parts.push(mainKey);
  return parts.join("+");
}

function localConflictWarning(combo: string): string | null {
  const lower = combo.toLowerCase().replace(/\s+/g, "");
  if (lower === "ctrl+space" || lower === "control+space") {
    return "Ctrl+Space는 한국어 IME나 에디터 자동완성과 충돌할 수 있습니다. Ctrl+Shift+Space를 권장합니다.";
  }
  if (lower.includes("rightalt") || lower.includes("altright")) {
    return "Right Alt(한/영) 키는 한국어 106키 키보드의 한/영 전환과 충돌할 수 있습니다.";
  }
  return null;
}

export function HotkeyRecorder({
  value,
  warning,
  onChange,
}: HotkeyRecorderProps) {
  const [capturing, setCapturing] = useState(false);

  const handleKeyDown = (e: KeyboardEvent<HTMLButtonElement>) => {
    if (!capturing) return;
    e.preventDefault();
    e.stopPropagation();

    if (e.key === "Escape") {
      setCapturing(false);
      return;
    }

    const combo = formatKeyFromEvent(e);
    if (!combo) return;
    setCapturing(false);
    onChange(combo);
  };

  const activeWarning = warning ?? localConflictWarning(value);

  return (
    <div className="hotkey-box">
      <div className="hotkey-row">
        <button
          type="button"
          className={`hotkey-capture-btn ${capturing ? "capturing" : ""}`}
          onClick={() => setCapturing((prev) => !prev)}
          onKeyDown={handleKeyDown}
          onBlur={() => setCapturing(false)}
        >
          {capturing ? "원하는 키 조합을 눌러주세요... (Esc 취소)" : value}
        </button>
        <button
          type="button"
          className="btn-ghost"
          onClick={() => onChange("Ctrl+Shift+Space")}
        >
          기본값 복원
        </button>
      </div>
      <p className="hint-text">
        한 번 누르면 녹음 시작, 다시 누르면 종료·입력됩니다. 녹음 중{" "}
        <kbd>Esc</kbd>를 누르면 API 호출 없이 취소됩니다.
      </p>
      {activeWarning && <div className="warning-banner">{activeWarning}</div>}
    </div>
  );
}
