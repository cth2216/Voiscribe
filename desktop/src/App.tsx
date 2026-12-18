import { useCallback, useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import voscribeIcon from "./assets/voscribe-icon.svg";
import type {
  AppSnapshot,
  HistoryItem,
  MicStatus,
  OverlayStatePayload,
} from "./types";

export default function App() {
  const [snapshot, setSnapshot] = useState<AppSnapshot | null>(null);
  const [micStatus, setMicStatus] = useState<MicStatus>({
    connected: true,
    deviceName: null,
  });
  const [recentHistory, setRecentHistory] = useState<HistoryItem[]>([]);
  const [phase, setPhase] = useState<string>("ready");
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const loadStatus = useCallback(async () => {
    try {
      const snap = await invoke<AppSnapshot>("get_app_snapshot");
      setSnapshot(snap);
      const mic = await invoke<MicStatus>("check_mic_status", {
        preferredDevice: snap.config.selectedMicDevice ?? null,
      });
      setMicStatus(mic);
      const hist = await invoke<HistoryItem[]>("list_history", { limit: 3 });
      setRecentHistory(hist.slice(0, 3));
    } catch (err) {
      setErrorMsg(err instanceof Error ? err.message : String(err));
    }
  }, []);

  useEffect(() => {
    const savedTheme = localStorage.getItem("voscribe.theme") ?? "system";
    document.documentElement.dataset.theme = savedTheme;
    const unlistenTheme = listen<string>("voiscribe://theme-changed", (e) => {
      document.documentElement.dataset.theme = e.payload;
    });
    const onStorage = (e: StorageEvent) => {
      if (e.key === "voscribe.theme" && e.newValue) {
        document.documentElement.dataset.theme = e.newValue;
      }
    };
    window.addEventListener("storage", onStorage);

    void loadStatus();
    const unlistenRec = listen<boolean>("voiscribe://recording-state", (e) => {
      setPhase(e.payload ? "recording" : "ready");
      if (e.payload) setErrorMsg(null);
    });
    const unlistenOverlay = listen<OverlayStatePayload>(
      "voiscribe://overlay-state",
      (e) => {
        if (e.payload.phase === "hidden" || e.payload.phase === "done") {
          setPhase("ready");
          setErrorMsg(null);
          void loadStatus();
        } else {
          setPhase(e.payload.phase);
          if (e.payload.phase === "error") {
            setErrorMsg(e.payload.message);
          } else {
            setErrorMsg(null);
          }
        }
      },
    );
    const unlistenData = listen("voiscribe://data-updated", () => {
      void loadStatus();
    });
    const onFocus = () => void loadStatus();
    window.addEventListener("focus", onFocus);

    return () => {
      window.removeEventListener("focus", onFocus);
      window.removeEventListener("storage", onStorage);
      void unlistenTheme.then((fn) => fn());
      void unlistenRec.then((fn) => fn());
      void unlistenOverlay.then((fn) => fn());
      void unlistenData.then((fn) => fn());
    };
  }, [loadStatus]);

  const handleOpenSettings = () => {
    void invoke("open_settings_window");
  };

  const cfg = snapshot?.config;
  const apiKeyOk = snapshot?.apiKeyConfigured ?? false;
  const statusLabel =
    phase === "recording"
      ? "녹음 중"
      : phase === "transcribing"
        ? "변환 중"
        : phase === "polishing"
          ? "교정 중"
          : phase === "error"
            ? "오류"
            : !apiKeyOk && cfg
              ? "API 키 미입력"
              : "준비됨";

  const statusTone =
    phase === "recording"
      ? "recording"
      : phase === "transcribing" || phase === "polishing"
        ? "processing"
        : phase === "error"
          ? "error"
          : !apiKeyOk && cfg
            ? "notice"
            : "ready";

  const polishSummary =
    cfg?.polishMode === "raw"
      ? "사용 안 함 (원문)"
      : cfg
        ? `Gemini · ${cfg.polisherModel}`
        : "불러오는 중...";

  return (
    <main className="main-shell">
      <header className="main-header">
        <div className="brand-row">
          <img src={voscribeIcon} alt="Voiscribe" className="brand-icon" />
          <div className="brand-text">
            <h1 className="brand-name">Voiscribe</h1>
            <span className="brand-sub">음성 입력 상태</span>
          </div>
        </div>
        <button
          type="button"
          className="btn-primary"
          onClick={handleOpenSettings}
        >
          설정
        </button>
      </header>

      <section className={`status-banner tone-${statusTone}`} aria-live="polite">
        <span className={`status-indicator tone-${statusTone}`} />
        <div className="status-copy">
          <strong className="status-title">{statusLabel}</strong>
          <span className="status-detail">
            {errorMsg
              ? errorMsg
              : !apiKeyOk && cfg
                ? "설정 → API 연결에서 키를 입력해 주세요."
                : `${cfg?.hotkey ?? "Ctrl+Shift+Space"} 단축키로 음성 입력을 시작합니다.`}
          </span>
        </div>
      </section>

      <section className="summary-grid" aria-label="현재 구성 요약">
        <div className="summary-card">
          <span className="summary-label">현재 마이크</span>
          <strong
            className="summary-value"
            title={micStatus.deviceName ?? "시스템 기본 마이크"}
          >
            {micStatus.connected
              ? micStatus.deviceName || "시스템 기본 마이크"
              : "연결된 마이크 없음"}
          </strong>
        </div>

        <div className="summary-card">
          <span className="summary-label">전역 단축키</span>
          <strong className="summary-value mono">
            {cfg?.hotkey ?? "Ctrl+Shift+Space"}
          </strong>
        </div>

        <div className="summary-card">
          <span className="summary-label">음성 전사</span>
          <strong className="summary-value" title="Google · Gemini STT">
            Google · Gemini STT
          </strong>
        </div>

        <div className="summary-card">
          <span className="summary-label">문장 교정</span>
          <strong className="summary-value" title={polishSummary}>
            {polishSummary}
          </strong>
        </div>
      </section>

      <section className="recent-section" aria-label="최근 입력 결과">
        <div className="recent-header">
          <h2 className="recent-title">최근 입력</h2>
          <span className="recent-count">{recentHistory.length}건</span>
        </div>
        {recentHistory.length === 0 ? (
          <div className="recent-empty">
            아직 입력 기록이 없습니다. 단축키를 눌러 첫 음성을 입력해 보세요.
          </div>
        ) : (
          <ul className="recent-list">
            {recentHistory.map((item) => (
              <li key={item.eventId} className="recent-item">
                <span className="recent-text">
                  {item.polishedText || item.rawText}
                </span>
              </li>
            ))}
          </ul>
        )}
      </section>
    </main>
  );
}
