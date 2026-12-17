import { useEffect, useState } from "react";
import { listen } from "@tauri-apps/api/event";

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
    return null;
  }

  const levelPct = Math.min(100, Math.max(8, Math.round(state.rms * 280)));

  const isDoneNotice =
    state.phase === "done" && state.message !== "입력 완료";

  return (
    <div
      className={`capsule phase-${state.phase}${isDoneNotice ? " done-notice" : ""}`}
    >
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
