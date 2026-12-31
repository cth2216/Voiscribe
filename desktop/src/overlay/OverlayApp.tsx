import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import { getCurrentWindow } from "@tauri-apps/api/window";

import voscribeIcon from "../assets/voscribe-icon.svg";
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

function isLocalTranscribing(state: OverlayStatePayload): boolean {
  return (
    state.phase === "transcribing" &&
    (state.message.includes("로컬") || state.message.includes("Esc"))
  );
}

function getCompactMessage(state: OverlayStatePayload): string {
  switch (state.phase) {
    case "recording":
      return "녹음 중";
    case "transcribing":
      return isLocalTranscribing(state) ? "로컬 인식 중" : "변환 중";
    case "polishing":
      return "교정 중";
    case "done":
      return "완료";
    case "error":
      if (
        state.message.includes("음성이 감지되지") ||
        state.message.includes("음성 없음")
      ) {
        return "음성 없음";
      }
      return "오류";
    default:
      return "";
  }
}

export function OverlayApp() {
  const [state, setState] = useState<OverlayStatePayload>(INITIAL_STATE);

  useEffect(() => {
    let active = true;
    const unlisten = listen<OverlayStatePayload>(
      "voiscribe://overlay-state",
      (event) => {
        if (active) {
          setState(event.payload);
        }
      },
    );
    void invoke<OverlayStatePayload>("get_overlay_state")
      .then((payload) => {
        if (active) {
          setState(payload);
        }
      })
      .catch(() => {});
    return () => {
      active = false;
      void unlisten.then((fn) => fn());
    };
  }, []);

  if (state.phase === "hidden") {
    return <div className="capsule phase-hidden" aria-hidden="true" />;
  }

  const isDoneNotice =
    state.phase === "done" && state.message !== "입력 완료";
  const isTransientError =
    state.phase === "error" &&
    (state.message.includes("음성이 감지되지 않았습니다") ||
      state.message.includes("경고") ||
      state.message.includes("기본 마이크"));
  const showCloseBtn = state.phase === "error" && !isTransientError;
  const localCancelable = isLocalTranscribing(state);

  const handleClose = () => {
    setState(INITIAL_STATE);
    void getCurrentWindow().hide();
  };

  const handleCancelLocal = () => {
    void invoke("cancel_recording").catch(() => {});
  };

  return (
    <div
      className={`capsule phase-${state.phase}${isDoneNotice ? " done-notice" : ""}`}
      role="status"
      aria-live="polite"
    >
      <img src={voscribeIcon} alt="" className="capsule-icon" />
      <span className="capsule-message">{getCompactMessage(state)}</span>
      <div className="capsule-right-slot">
        {state.phase === "recording" ? (
          <span
            className={`capsule-time ${state.countdownActive ? "countdown" : ""}`}
          >
            {state.countdownActive
              ? `-${state.remainingSecs}s`
              : formatTime(state.elapsedSecs)}
          </span>
        ) : localCancelable ? (
          <button
            type="button"
            className="capsule-esc-btn"
            onClick={handleCancelLocal}
            title="Esc 키를 누르거나 클릭하여 로컬 인식 취소"
            aria-label="로컬 인식 취소 (Esc)"
          >
            Esc
          </button>
        ) : showCloseBtn ? (
          <button
            type="button"
            className="capsule-close"
            onClick={handleClose}
            aria-label="닫기"
          >
            ×
          </button>
        ) : (
          <span className={`status-dot dot-${state.phase}`} />
        )}
      </div>
    </div>
  );
}
