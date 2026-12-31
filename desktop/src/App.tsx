import { useCallback, useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { emit, listen } from "@tauri-apps/api/event";
import voscribeIcon from "./assets/voscribe-icon.svg";
import {
  DEFAULT_LOCAL_MODEL_ID,
  formatBytesMb,
  formatPolishSummary,
  formatSttSummary,
} from "./modelLabels";
import type {
  AppSnapshot,
  HistoryItem,
  LocalModelsStatus,
  MicStatus,
  ModelProgress,
  OverlayStatePayload,
} from "./types";

const TAB_STORAGE_KEY = "voscribe.settings.tab";

export default function App() {
  const [snapshot, setSnapshot] = useState<AppSnapshot | null>(null);
  const [modelsStatus, setModelsStatus] = useState<LocalModelsStatus | null>(
    null,
  );
  const [micStatus, setMicStatus] = useState<MicStatus>({
    connected: true,
    deviceName: null,
  });
  const [recentHistory, setRecentHistory] = useState<HistoryItem[]>([]);
  const [phase, setPhase] = useState<string>("ready");
  const [overlayMessage, setOverlayMessage] = useState<string>("");
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const [installing, setInstalling] = useState(false);
  const [modelProgress, setModelProgress] = useState<ModelProgress | null>(
    null,
  );
  const [installNotice, setInstallNotice] = useState<string | null>(null);

  const loadStatus = useCallback(async () => {
    try {
      const [snap, models, hist] = await Promise.all([
        invoke<AppSnapshot>("get_app_snapshot"),
        invoke<LocalModelsStatus>("list_local_models"),
        invoke<HistoryItem[]>("list_history", { limit: 3 }),
      ]);
      setSnapshot(snap);
      setModelsStatus(models);
      setInstalling(Boolean(models.installingModelId));
      setRecentHistory(hist.slice(0, 3));
      const mic = await invoke<MicStatus>("check_mic_status", {
        preferredDevice: snap.config.selectedMicDevice ?? null,
      });
      setMicStatus(mic);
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
      if (e.payload) {
        setErrorMsg(null);
        setOverlayMessage("녹음 중 · Esc 취소");
      }
    });
    const unlistenOverlay = listen<OverlayStatePayload>(
      "voiscribe://overlay-state",
      (e) => {
        if (e.payload.phase === "hidden" || e.payload.phase === "done") {
          setPhase("ready");
          setOverlayMessage("");
          setErrorMsg(null);
          void loadStatus();
        } else {
          setPhase(e.payload.phase);
          setOverlayMessage(e.payload.message);
          if (e.payload.phase === "error") {
            setErrorMsg(e.payload.message);
          } else {
            setErrorMsg(null);
          }
        }
      },
    );
    const unlistenModelProgress = listen<ModelProgress>(
      "voiscribe://model-progress",
      (e) => {
        setModelProgress(e.payload);
        if (
          e.payload.phase === "downloading" ||
          e.payload.phase === "verifying"
        ) {
          setInstalling(true);
          setInstallNotice(null);
        } else {
          setInstalling(false);
          if (e.payload.phase === "cancelled") {
            setInstallNotice(
              e.payload.message ??
                "다운로드가 취소되었습니다. 다시 누르면 이어받습니다.",
            );
          } else if (e.payload.phase === "failed") {
            setInstallNotice(
              e.payload.message ??
                "다운로드에 실패했습니다. 다시 누르면 이어받습니다.",
            );
          } else if (e.payload.phase === "completed") {
            setInstallNotice(null);
          }
          void loadStatus();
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
      void unlistenModelProgress.then((fn) => fn());
      void unlistenData.then((fn) => fn());
    };
  }, [loadStatus]);

  const handleOpenSettings = (tab?: string) => {
    if (tab) {
      localStorage.setItem(TAB_STORAGE_KEY, tab);
    }
    void invoke("open_settings_window").then(() => {
      if (tab) {
        void emit("voiscribe://open-settings-tab", tab);
      }
    });
  };

  const handleInstallDefaultModel = async () => {
    setInstalling(true);
    setInstallNotice(null);
    setModelProgress({
      modelId: DEFAULT_LOCAL_MODEL_ID,
      phase: "downloading",
      downloadedBytes: tinyModel?.partialBytes ?? 0,
      totalBytes: tinyModel?.downloadBytes ?? 39_708_507,
      message: null,
    });
    try {
      await invoke("install_local_model", { modelId: DEFAULT_LOCAL_MODEL_ID });
      setModelProgress(null);
      setInstallNotice(null);
      await loadStatus();
    } catch (err) {
      setInstallNotice(err instanceof Error ? err.message : String(err));
      await loadStatus();
    } finally {
      setInstalling(false);
    }
  };

  const handleCancelInstall = async () => {
    try {
      await invoke<boolean>("cancel_local_model_install");
    } catch (err) {
      setInstallNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleCancelActive = async () => {
    try {
      await invoke("cancel_recording");
    } catch {
      // ignore if nothing active
    }
  };

  const cfg = snapshot?.config;
  const setupIssue = snapshot?.setupIssue ?? null;
  const fallbackWarning = snapshot?.lastResult?.output.polisherFallback
    ? snapshot.lastResult.output.warning
    : null;
  const tinyModel = modelsStatus?.models.find(
    (m) => m.id === DEFAULT_LOCAL_MODEL_ID,
  );
  const anyLocalInstalled =
    modelsStatus?.models.some((m) => m.installed) ?? false;
  const anyApiKeyConfigured =
    snapshot?.apiKeys?.some((k) => k.configured) ??
    snapshot?.apiKeyConfigured ??
    false;

  const isFirstRun = Boolean(
    cfg &&
      modelsStatus &&
      cfg.sttBackend === "local" &&
      !anyLocalInstalled &&
      !anyApiKeyConfigured,
  );

  const isLocalTranscribing =
    phase === "transcribing" && cfg?.sttBackend === "local";
  const canCancelActive = phase === "recording" || isLocalTranscribing;

  const statusLabel =
    phase === "recording"
      ? "녹음 중"
      : phase === "transcribing"
        ? isLocalTranscribing
          ? "로컬 인식 중"
          : "변환 중"
        : phase === "polishing"
          ? "교정 중"
          : phase === "error"
            ? "오류"
            : setupIssue
              ? "설정 필요"
              : fallbackWarning
                ? "원문으로 입력됨"
                : "준비됨";

  const statusTone =
    phase === "recording"
      ? "recording"
      : phase === "transcribing" || phase === "polishing"
        ? "processing"
        : phase === "error"
          ? "error"
          : setupIssue || fallbackWarning
            ? "notice"
            : "ready";

  const statusDetail = errorMsg
    ? errorMsg
    : phase === "recording"
      ? overlayMessage || "녹음 중 · Esc 키로 취소할 수 있습니다."
      : phase === "transcribing"
        ? overlayMessage ||
          (isLocalTranscribing
            ? "로컬 인식 중 · Esc 취소"
            : "음성을 텍스트로 변환하고 있습니다.")
        : phase === "polishing"
          ? "문장을 교정하고 있습니다."
          : setupIssue
            ? setupIssue
            : fallbackWarning
              ? fallbackWarning
              : `${cfg?.hotkey ?? "Ctrl+Shift+Space"} 단축키로 음성 입력을 시작합니다.`;

  const sttSummary = cfg
    ? formatSttSummary(cfg, modelsStatus?.models)
    : "불러오는 중...";
  const polishSummary = cfg ? formatPolishSummary(cfg) : "불러오는 중...";

  const hasPartialDownload = (tinyModel?.partialBytes ?? 0) > 0;
  const progressPct =
    modelProgress && modelProgress.totalBytes > 0
      ? Math.min(
          100,
          Math.round(
            (modelProgress.downloadedBytes / modelProgress.totalBytes) * 100,
          ),
        )
      : 0;

  return (
    <main className="main-shell">
      <header className="main-header">
        <div className="brand-row">
          <img src={voscribeIcon} alt="Voiscribe" className="brand-icon" />
          <div className="brand-text">
            <h1 className="brand-name">Voiscribe</h1>
            <span className="brand-sub">
              {isFirstRun ? "무료·오프라인 음성 입력" : "음성 입력 상태"}
            </span>
          </div>
        </div>
        <button
          type="button"
          className="btn-primary"
          onClick={() => handleOpenSettings()}
        >
          설정
        </button>
      </header>

      {isFirstRun ? (
        <>
          <section className="onboarding-card" aria-label="무료 빠른 시작">
            <div className="onboarding-head">
              <span className="badge ok">무료 · 오프라인</span>
              <h2 className="onboarding-title">
                1단계 설치 후 바로 말해 보세요
              </h2>
              <p className="onboarding-desc">
                음성 인식이 내 PC 안에서만 동작하며 요금이 발생하지 않습니다.
                설치가 끝나면 <code className="mono">{cfg?.hotkey ?? "Ctrl+Shift+Space"}</code>로 바로 입력할 수 있습니다.
              </p>
            </div>

            {installing ? (
              <div className="onboarding-progress" aria-live="polite">
                <div className="progress-meta">
                  <strong>
                    {modelProgress?.phase === "verifying"
                      ? "무결성 검증 및 압축 해제 중..."
                      : "TinyASR 한국어 모델 다운로드 중..."}
                  </strong>
                  <span className="mono">
                    {modelProgress?.phase === "verifying"
                      ? "잠시만 기다려 주세요"
                      : `${formatBytesMb(modelProgress?.downloadedBytes ?? 0)} / ${formatBytesMb(modelProgress?.totalBytes ?? (tinyModel?.downloadBytes ?? 39_708_507))} (${progressPct}%)`}
                  </span>
                </div>
                <div className="progress-track">
                  <div
                    className={`progress-fill ${modelProgress?.phase === "verifying" ? "indeterminate" : ""}`}
                    style={{
                      width:
                        modelProgress?.phase === "verifying"
                          ? "100%"
                          : `${progressPct}%`,
                    }}
                  />
                </div>
                <div className="onboarding-actions">
                  <button
                    type="button"
                    className="btn-secondary"
                    onClick={() => void handleCancelInstall()}
                  >
                    다운로드 취소
                  </button>
                </div>
              </div>
            ) : (
              <div className="onboarding-cta">
                <button
                  type="button"
                  className="btn-primary btn-block"
                  onClick={() => void handleInstallDefaultModel()}
                >
                  {hasPartialDownload
                    ? "다운로드 이어받기 (TinyASR 한국어 · 약 40 MB)"
                    : "무료 오프라인 음성 인식 시작 (TinyASR 한국어 · 약 40 MB 다운로드)"}
                </button>
                {hasPartialDownload && !installNotice && (
                  <span className="hint">
                    이전에 받은 {formatBytesMb(tinyModel?.partialBytes ?? 0)}부터 이어받습니다.
                  </span>
                )}
                {installNotice && (
                  <div className="onboarding-notice">{installNotice}</div>
                )}
              </div>
            )}

            <div className="onboarding-links">
              <button
                type="button"
                className="btn-link"
                onClick={() => handleOpenSettings("stt")}
              >
                다른 로컬 모델 선택 (Whisper Small / Turbo)
              </button>
              <span className="link-sep" aria-hidden="true">
                ·
              </span>
              <button
                type="button"
                className="btn-link"
                onClick={() => handleOpenSettings("api")}
              >
                API 키로 시작하기
              </button>
            </div>
          </section>

          <section className="summary-grid" aria-label="기본 장치 상태">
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
          </section>
        </>
      ) : (
        <>
          <section
            className={`status-banner tone-${statusTone}`}
            aria-live="polite"
          >
            <span className={`status-indicator tone-${statusTone}`} />
            <div className="status-copy">
              <strong className="status-title">{statusLabel}</strong>
              <span className="status-detail" title={statusDetail}>
                {statusDetail}
              </span>
            </div>
            {canCancelActive ? (
              <button
                type="button"
                className="btn-secondary btn-sm status-action"
                onClick={() => void handleCancelActive()}
              >
                취소 (Esc)
              </button>
            ) : setupIssue ? (
              <button
                type="button"
                className="btn-secondary btn-sm status-action"
                onClick={() =>
                  handleOpenSettings(
                    cfg?.sttBackend === "local" ? "stt" : "api",
                  )
                }
              >
                설정 열기
              </button>
            ) : fallbackWarning ? (
              <button
                type="button"
                className="btn-secondary btn-sm status-action"
                onClick={() => handleOpenSettings("polish")}
              >
                교정 설정
              </button>
            ) : null}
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
              <strong className="summary-value" title={sttSummary}>
                {sttSummary}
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
        </>
      )}
    </main>
  );
}
