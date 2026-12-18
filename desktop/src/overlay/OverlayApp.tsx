import { useEffect, useState } from "react";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";

import type { OverlayStatePayload } from "../types";

const INITIAL_STATE: OverlayStatePayload = {
  phase: "hidden",
  message: "",
  rms: 0,
  elapsedSecs: 0,
  remainingSecs: 0,
  countdownActive: false,
};

function formatTime(secs: number): string {
  const total = Math.max(0, Math.floor(secs));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${String(m).padStart(2, "0")}:${String(s).padStart(2, "0")}`;
}

export function OverlayApp() {
  const [state, setState] = useState<OverlayStatePayload>(INITIAL_STATE);

  useEffect(() => {
    const unlisten = listen<OverlayStatePayload>(
      "voiscribe://overlay-state",
      (event) => {
        setState(event.payload);
      },
    );
    return () => {
      void unlisten.then((fn) => fn());
    };
  }, []);

  if (state.phase === "hidden") {
    return <div className="capsule phase-hidden" aria-hidden="true" />;
  }

  const levelPct = Math.min(100, Math.max(8, Math.round(state.rms * 280)));
  const isDoneNotice =
    state.phase === "done" && state.message !== "입력 완료";
  const isTransientError =
    state.phase === "error" &&
    (state.message.includes("음성이 감지되지 않았습니다") ||
      state.message.includes("경고") ||
      state.message.includes("기본 마이크"));
  const showCloseBtn = state.phase === "error" && !isTransientError;

  const handleClose = () => {
    setState(INITIAL_STATE);
    void getCurrentWindow().hide();
  };

  return (
    <div
      className={`capsule phase-${state.phase}${isDoneNotice ? " done-notice" : ""}`}
      role="status"
      aria-live="polite"
    >
      <img src="/voscribe-icon.svg" alt="" className="capsule-icon" />
      <span className={`status-dot dot-${state.phase}`} />
      <div className="capsule-body">
        <div className="capsule-top">
          <span className="capsule-message">{state.message}</span>
          {state.phase === "recording" && (
            <span
              className={`capsule-time ${state.countdownActive ? "countdown" : ""}`}
            >
              {state.countdownActive
                ? `-${state.remainingSecs}s`
                : formatTime(state.elapsedSecs)}
            </span>
          )}
          {showCloseBtn && (
            <button
              type="button"
              className="capsule-close"
              onClick={handleClose}
              aria-label="닫기"
            >
              ×
            </button>
          )}
        </div>
        {state.phase === "recording" && (
          <div className="level-track">
            <div className="level-fill" style={{ width: `${levelPct}%` }} />
          </div>
        )}
      </div>
    </div>
  );
}
