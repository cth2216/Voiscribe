import { useState, type KeyboardEvent } from "react";

interface HotkeyRecorderProps {
  value: string;
  warning: string | null;
  onChange: (nextHotkey: string) => void;
}

const ALLOWED_STANDALONE_KEYS = new Set([
  "Pause",
  "ScrollLock",
  "PrintScreen",
  "Insert",
  "RightAlt",
]);

function isFunctionKey(key: string): boolean {
  return /^F([1-9]|1[0-2])$/.test(key);
}

type FormatResult =
  | { kind: "ignore" }
  | { kind: "error"; message: string }
  | { kind: "combo"; value: string };

function formatKeyFromEvent(e: KeyboardEvent<HTMLButtonElement>): FormatResult {
  if (e.code === "AltRight" || e.key === "HangulMode") {
    return { kind: "combo", value: "RightAlt" };
  }

  if (
    e.key === "Control" ||
    e.key === "Shift" ||
    e.key === "Alt" ||
    e.key === "Meta"
  ) {
    return { kind: "ignore" };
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
    return { kind: "ignore" };
  }

  if (
    parts.length === 0 &&
    !isFunctionKey(mainKey) &&
    !ALLOWED_STANDALONE_KEYS.has(mainKey)
  ) {
    return {
      kind: "error",
      message:
        "일반 키는 단독으로 등록할 수 없습니다. Ctrl/Shift/Alt 조합 또는 F1~F12·RightAlt·특수키를 눌러주세요.",
    };
  }

  parts.push(mainKey);
  return { kind: "combo", value: parts.join("+") };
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
  const [validationError, setValidationError] = useState<string | null>(null);

  const handleKeyDown = (e: KeyboardEvent<HTMLButtonElement>) => {
    if (!capturing) return;
    e.preventDefault();
    e.stopPropagation();

    if (e.key === "Escape") {
      setCapturing(false);
      setValidationError(null);
      return;
    }

    const res = formatKeyFromEvent(e);
    if (res.kind === "ignore") return;
    if (res.kind === "error") {
      setValidationError(res.message);
      return;
    }
    setValidationError(null);
    setCapturing(false);
    onChange(res.value);
  };

  const activeWarning = warning ?? localConflictWarning(value);

  return (
    <div className="hotkey-box">
      <div className="hotkey-row">
        <button
          type="button"
          className={`hotkey-capture-btn ${capturing ? "capturing" : ""}`}
          onClick={() => {
            setValidationError(null);
            setCapturing((prev) => !prev);
          }}
          onKeyDown={handleKeyDown}
          onBlur={() => setCapturing(false)}
        >
          {capturing
            ? "원하는 키 조합(또는 F1~F12 / RightAlt)을 눌러주세요... (Esc 취소)"
            : value}
        </button>
        <button
          type="button"
          className="btn-ghost"
          onClick={() => {
            setValidationError(null);
            onChange("Ctrl+Shift+Space");
          }}
        >
          기본값 복원
        </button>
      </div>
      <p className="hint-text">
        조합 키, 단독 <kbd>F1~F12</kbd>, 한국어 106키 <kbd>RightAlt</kbd>를 지원합니다. 녹음 중{" "}
        <kbd>Esc</kbd>를 누르면 API 호출 없이 취소됩니다.
      </p>
      {validationError && <div className="toast error">{validationError}</div>}
      {activeWarning && <div className="warning-banner">{activeWarning}</div>}
    </div>
  );
}
