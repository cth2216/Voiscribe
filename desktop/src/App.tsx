import { useCallback, useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

import { AppRulesPanel } from "./components/AppRulesPanel";
import { DictionaryPanel } from "./components/DictionaryPanel";
import { HistoryPanel } from "./components/HistoryPanel";
import { HotkeyRecorder } from "./components/HotkeyRecorder";
import { SyncPanel } from "./components/SyncPanel";
import { UsageDashboard } from "./components/UsageDashboard";
import type {
  AppConfig,
  AppSnapshot,
  ConfigUpdateResponse,
  DictionaryEntry,
  DictionaryImportMode,
  DictionaryMergeReport,
  DictionaryUpsertInput,
  HistoryItem,
  InputMethod,
  LastDictationSummary,
  PolishMode,
  PolisherModel,
  SyncStatusInfo,
  TerminalPasteMode,
  TriggerMode,
  UsageDashboardStats,
} from "./types";

type ActiveTab = "settings" | "history" | "dictionary" | "sync";

const POLISH_MODES: Array<{
  id: PolishMode;
  label: string;
  desc: string;
}> = [
  {
    id: "light",
    label: "가볍게 다듬기",
    desc: "추임새·반복·중간 정정만 깔끔하게 정리 (기본)",
  },
  {
    id: "coding",
    label: "코딩 지시문",
    desc: "AI 코딩 도구용 간결한 항목형 정리, 영어 용어 유지",
  },
  {
    id: "formal",
    label: "이메일·문서체",
    desc: "정중한 문어체와 문단·목록 구조로 정리",
  },
  {
    id: "raw",
    label: "원문 그대로",
    desc: "2단계 교정 생략, 음성 인식 원문 즉시 입력",
  },
];

const TRIGGER_MODES: Array<{
  id: TriggerMode;
  label: string;
  desc: string;
}> = [
  {
    id: "toggle",
    label: "토글 (기본)",
    desc: "한 번 누르면 시작, 다시 누르면 종료",
  },
  {
    id: "push_to_talk",
    label: "길게 누르기 (PTT)",
    desc: "누르고 있는 동안 녹음, 떼면 즉시 변환",
  },
  {
    id: "both",
    label: "둘 다 (0.4초 기준)",
    desc: "짧게 누르면 토글, 0.4초 이상 누르고 떼면 PTT",
  },
];

const INPUT_METHODS: Array<{
  id: InputMethod;
  label: string;
  desc: string;
}> = [
  {
    id: "direct_typing",
    label: "직접 타이핑 (클립보드 미사용, 기본)",
    desc: "클립보드와 Win+V 기록을 전혀 건드리지 않고 커서 위치에 바로 입력",
  },
  {
    id: "clipboard_paste",
    label: "클립보드 붙여넣기 (기존 내용 복원)",
    desc: "긴 문장이나 특수 앱에서 유리, 붙여넣기 후 기존 클립보드 복원",
  },
];

const TERMINAL_PASTE_OPTIONS: Array<{
  id: TerminalPasteMode;
  label: string;
}> = [
  { id: "ctrl_shift_v", label: "Ctrl + Shift + V (권장)" },
  { id: "ctrl_v", label: "Ctrl + V" },
  { id: "shift_insert", label: "Shift + Insert" },
];

export function App() {
  const [activeTab, setActiveTab] = useState<ActiveTab>("settings");
  const [snapshot, setSnapshot] = useState<AppSnapshot | null>(null);
  const [historyItems, setHistoryItems] = useState<HistoryItem[]>([]);
  const [dictionaryEntries, setDictionaryEntries] = useState<DictionaryEntry[]>(
    [],
  );
  const [syncStatus, setSyncStatus] = useState<SyncStatusInfo | null>(null);
  const [micDevices, setMicDevices] = useState<string[]>([]);

  const [apiKeyInput, setApiKeyInput] = useState("");
  const [budgetDraft, setBudgetDraft] = useState("10");
  const [warnPercentDraft, setWarnPercentDraft] = useState("80");
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const configQueueRef = useRef<Promise<void>>(Promise.resolve());
  const latestConfigRef = useRef<AppConfig | null>(null);

  const flashNotice = useCallback((msg: string) => {
    setErrorMessage(null);
    setStatusMessage(msg);
    window.setTimeout(() => {
      setStatusMessage((cur) => (cur === msg ? null : cur));
    }, 3500);
  }, []);

  const refreshAllData = useCallback(async () => {
    try {
      const [snap, hist, dict, sync, devices] = await Promise.all([
        invoke<AppSnapshot>("get_app_snapshot"),
        invoke<HistoryItem[]>("list_history"),
        invoke<DictionaryEntry[]>("list_dictionary"),
        invoke<SyncStatusInfo>("get_sync_status"),
        invoke<string[]>("list_mic_devices"),
      ]);
      setSnapshot(snap);
      latestConfigRef.current = snap.config;
      setBudgetDraft(String(snap.config.monthlyBudgetUsd));
      setWarnPercentDraft(String(snap.config.budgetWarnPercent));
      setHistoryItems(hist);
      setDictionaryEntries(dict);
      setSyncStatus(sync);
      setMicDevices(devices);
    } catch (err) {
      setErrorMessage(String(err));
    }
  }, []);

  useEffect(() => {
    void refreshAllData();

    const unlistenResult = listen<LastDictationSummary>(
      "voiscribe://dictation-result",
      (event) => {
        setSnapshot((prev) =>
          prev ? { ...prev, lastResult: event.payload } : prev,
        );
      },
    );

    const unlistenState = listen<boolean>(
      "voiscribe://recording-state",
      (event) => {
        setSnapshot((prev) =>
          prev ? { ...prev, isRecording: event.payload } : prev,
        );
      },
    );

    const unlistenData = listen<boolean>("voiscribe://data-updated", () => {
      void refreshAllData();
    });

    return () => {
      void unlistenResult.then((fn) => fn());
      void unlistenState.then((fn) => fn());
      void unlistenData.then((fn) => fn());
    };
  }, [refreshAllData]);

  const handleSaveApiKey = async () => {
    if (!apiKeyInput.trim()) {
      setErrorMessage("Gemini API 키를 입력해 주세요.");
      return;
    }
    setBusy(true);
    try {
      const masked = await invoke<string>("save_api_key", {
        apiKey: apiKeyInput.trim(),
      });
      setApiKeyInput("");
      setSnapshot((prev) =>
        prev
          ? { ...prev, apiKeyConfigured: true, apiKeyMasked: masked }
          : prev,
      );
      flashNotice("API 키가 Windows 자격 증명 관리자에 안전하게 저장되었습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    } finally {
      setBusy(false);
    }
  };

  const handleDeleteApiKey = async () => {
    setBusy(true);
    try {
      await invoke("delete_api_key");
      setSnapshot((prev) =>
        prev ? { ...prev, apiKeyConfigured: false, apiKeyMasked: null } : prev,
      );
      flashNotice("저장된 API 키를 삭제했습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    } finally {
      setBusy(false);
    }
  };

  const persistConfig = (patch: Partial<AppConfig>) => {
    const task = configQueueRef.current.then(async () => {
      setErrorMessage(null);
      try {
        const merged = latestConfigRef.current
          ? { ...latestConfigRef.current, ...patch }
          : (patch as AppConfig);
        const res = await invoke<ConfigUpdateResponse>("update_config", {
          config: merged,
        });
        latestConfigRef.current = res.config;
        const dashboard = await invoke<UsageDashboardStats>("get_usage_dashboard");
        setSnapshot((prev) =>
          prev
            ? {
                ...prev,
                config: res.config,
                hotkeyWarning: res.hotkeyWarning,
                dashboard,
              }
            : prev,
        );
        setBudgetDraft(String(res.config.monthlyBudgetUsd));
        setWarnPercentDraft(String(res.config.budgetWarnPercent));
        flashNotice("설정이 저장되었습니다.");
      } catch (err) {
        setErrorMessage(String(err));
      }
    });
    configQueueRef.current = task.catch(() => {});
    return task;
  };

  const commitBudgetSettings = () => {
    if (!snapshot) return;
    const budgetTrimmed = budgetDraft.trim();
    const warnTrimmed = warnPercentDraft.trim();
    const parsedBudget = Number(budgetTrimmed);
    const parsedWarn = Number(warnTrimmed);
    if (
      budgetTrimmed === "" ||
      warnTrimmed === "" ||
      !Number.isFinite(parsedBudget) ||
      !Number.isFinite(parsedWarn)
    ) {
      setBudgetDraft(String(snapshot.config.monthlyBudgetUsd));
      setWarnPercentDraft(String(snapshot.config.budgetWarnPercent));
      return;
    }
    const nextBudget = Math.min(500, Math.max(1, parsedBudget));
    const nextWarn = Math.min(99, Math.max(10, Math.round(parsedWarn)));
    setBudgetDraft(String(nextBudget));
    setWarnPercentDraft(String(nextWarn));
    void persistConfig({
      monthlyBudgetUsd: nextBudget,
      budgetWarnPercent: nextWarn,
    });
  };

  const handleRefreshMic = async () => {
    try {
      const [micStatus, devices] = await Promise.all([
        invoke<AppSnapshot["micStatus"]>("check_mic_status"),
        invoke<string[]>("list_mic_devices"),
      ]);
      setSnapshot((prev) => (prev ? { ...prev, micStatus } : prev));
      setMicDevices(devices);
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleToggleRecording = async () => {
    try {
      await invoke("toggle_recording");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleResetStats = async () => {
    try {
      const dashboard = await invoke<UsageDashboardStats>("reset_usage_stats");
      setSnapshot((prev) => (prev ? { ...prev, dashboard } : prev));
      flashNotice("사용량 통계를 초기화했습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleRecoverUsageStorage = async () => {
    try {
      const msg = await invoke<string>("recover_usage_storage");
      await refreshAllData();
      flashNotice(msg);
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleCopyText = async (text: string) => {
    try {
      await invoke("copy_text_to_clipboard", { text });
      flashNotice("클립보드에 복사되었습니다 (Win+V 제외).");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleDeleteHistoryItem = async (eventId: string) => {
    try {
      await invoke("delete_history_item", { eventId });
      setHistoryItems((prev) => prev.filter((i) => i.eventId !== eventId));
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleClearHistory = async () => {
    try {
      await invoke("clear_history");
      setHistoryItems([]);
      flashNotice("로컬 입력 기록을 모두 삭제했습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleUpsertDictionary = async (input: DictionaryUpsertInput) => {
    try {
      await invoke("upsert_dictionary_entry", { input });
      const next = await invoke<DictionaryEntry[]>("list_dictionary");
      setDictionaryEntries(next);
      flashNotice("개인 사전이 저장되었습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleDeleteDictionary = async (id: string) => {
    try {
      await invoke("delete_dictionary_entry", { id });
      setDictionaryEntries((prev) => prev.filter((e) => e.id !== id));
      flashNotice("사전 항목을 삭제했습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleExportDictionary = async () => {
    try {
      const json = await invoke<string>("export_dictionary_json");
      const blob = new Blob([json], { type: "application/json" });
      const url = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = url;
      a.download = "dictionary.v1.json";
      a.click();
      URL.revokeObjectURL(url);
      flashNotice("dictionary.v1.json 파일을 내보냈습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleImportDictionary = async (
    jsonText: string,
    mode: DictionaryImportMode,
  ) => {
    try {
      const rep = await invoke<DictionaryMergeReport>("import_dictionary_json", {
        jsonText,
        mode,
      });
      const next = await invoke<DictionaryEntry[]>("list_dictionary");
      setDictionaryEntries(next);
      flashNotice(
        `사전 가져오기 완료 (추가 ${rep.inserted} · 갱신 ${rep.updated} · 활성 ${rep.totalActive}개)`,
      );
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleRefreshSync = async () => {
    try {
      const sync = await invoke<SyncStatusInfo>("get_sync_status");
      setSyncStatus(sync);
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleRegenerateSyncToken = async () => {
    try {
      const masked = await invoke<string>("regenerate_sync_token_cmd");
      setSyncStatus((prev) =>
        prev ? { ...prev, tokenMasked: masked } : prev,
      );
      flashNotice("동기화 Bearer 토큰이 재발급되었습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleCopyPairingCode = async () => {
    try {
      const msg = await invoke<string>("copy_pairing_code");
      flashNotice(msg);
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  if (!snapshot) {
    return (
      <main className="app-shell">
        <div className="loading-card">설정을 불러오는 중...</div>
      </main>
    );
  }

  const { config, micStatus, lastResult, dashboard } = snapshot;

  return (
    <main className="app-shell">
      <header className="top-header">
        <div>
          <h1 className="brand-title">Voiscribe</h1>
          <p className="brand-subtitle">
            Windows Gemini 2단계 음성 입력 · 개인 사전 · Tailscale 동기화
          </p>
        </div>
        <div className="header-actions">
          <button
            type="button"
            className={`mic-pill ${micStatus.connected ? "online" : "offline"}`}
            onClick={handleRefreshMic}
            title="클릭하여 마이크 연결 상태 새로고침"
          >
            <span className="dot" />
            {micStatus.connected
              ? micStatus.deviceName ?? "마이크 연결됨"
              : "마이크 미연결"}
          </button>
          <button
            type="button"
            className={`btn-primary ${snapshot.isRecording ? "recording" : ""}`}
            onClick={handleToggleRecording}
          >
            {snapshot.isRecording ? "녹음 중지" : "녹음 시작"}
          </button>
        </div>
      </header>

      {statusMessage && <div className="toast success">{statusMessage}</div>}
      {errorMessage && <div className="toast error">{errorMessage}</div>}
      {snapshot.configError && (
        <div className="toast error">{snapshot.configError}</div>
      )}
      {snapshot.dashboardError && (
        <div className="toast error">
          <div className="inline-actions" style={{ justifyContent: "space-between" }}>
            <span>{snapshot.dashboardError}</span>
            <button
              type="button"
              className="btn-primary btn-xs"
              onClick={() => void handleRecoverUsageStorage()}
            >
              손상 파일 백업 후 복구
            </button>
          </div>
        </div>
      )}

      {/* Top Usage Dashboard & Monthly $10 Hard Cap */}
      <UsageDashboard
        stats={dashboard}
        onResetStats={() => void handleResetStats()}
      />

      {/* Tab Navigation */}
      <nav className="tab-bar" aria-label="메인 탐색">
        {(
          [
            { id: "settings", label: "설정" },
            { id: "history", label: `기록 (${historyItems.length})` },
            { id: "dictionary", label: `개인 사전 (${dictionaryEntries.length})` },
            {
              id: "sync",
              label: `동기화 ${syncStatus?.tailscale.connected ? "●" : "○"}`,
            },
          ] as const
        ).map((tab) => (
          <button
            key={tab.id}
            type="button"
            className={`tab-btn ${activeTab === tab.id ? "active" : ""}`}
            onClick={() => setActiveTab(tab.id)}
          >
            {tab.label}
          </button>
        ))}
      </nav>

      {activeTab === "settings" && (
        <>
          {/* Section 1: API Key */}
          <section className="card">
            <div className="card-header">
              <h2>Gemini API 키</h2>
              <span
                className={`badge ${snapshot.apiKeyConfigured ? "badge-ok" : "badge-warn"}`}
              >
                {snapshot.apiKeyConfigured ? "저장됨" : "미설정"}
              </span>
            </div>

            {snapshot.apiKeyConfigured ? (
              <div className="key-saved-row">
                <code className="masked-key">{snapshot.apiKeyMasked}</code>
                <button
                  type="button"
                  className="btn-danger"
                  disabled={busy}
                  onClick={handleDeleteApiKey}
                >
                  키 삭제
                </button>
              </div>
            ) : (
              <div className="key-input-block">
                <div className="key-input-row">
                  <input
                    type="password"
                    value={apiKeyInput}
                    onChange={(e) => setApiKeyInput(e.target.value)}
                    placeholder="AIza... Gemini API 키를 붙여넣으세요"
                    className="text-input"
                  />
                  <button
                    type="button"
                    className="btn-primary"
                    disabled={busy}
                    onClick={handleSaveApiKey}
                  >
                    저장
                  </button>
                </div>
                <p className="hint-text">
                  API 키는 일반 설정 파일이 아닌 Windows 자격 증명 관리자에
                  암호화되어 저장됩니다.
                </p>
              </div>
            )}

            <div className="privacy-box">
              <strong>데이터 전송 및 요금 티어 안내</strong>
              <ul>
                <li>
                  녹음된 음성은 전사·교정을 위해 Google Gemini API로 전송되며,
                  로컬 디스크에 오디오 파일을 남기지 않습니다.
                </li>
                <li>
                  <strong>유료 티어(Tier 1 이상)</strong>: Google은 API 요청
                  데이터를 모델 학습에 사용하지 않습니다.
                </li>
              </ul>
            </div>
          </section>

          {/* Section 2: Model & Polish Mode */}
          <section className="card">
            <div className="card-header">
              <h2>교정 모델 &amp; 교정 모드</h2>
              <span className="muted-meta">
                음성 인식: gemini-transcribe-1 고정
              </span>
            </div>

            <div className="field-group">
              <label className="field-label">2단계 교정 모델</label>
              <div className="segmented-grid two-col">
                {(
                  [
                    {
                      id: "gemini-3.8-flash" as PolisherModel,
                      title: "gemini-3.8-flash (LOW)",
                      desc: "기본 추천 · 높은 한국어·개발용어 교정 품질",
                    },
                    {
                      id: "gemini-3.5-flash-lite" as PolisherModel,
                      title: "gemini-3.5-flash-lite",
                      desc: "초저지연 · 가장 낮은 토큰 비용",
                    },
                  ] as const
                ).map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    className={`option-card ${config.polisherModel === opt.id ? "selected" : ""}`}
                    onClick={() =>
                      void persistConfig({ polisherModel: opt.id })
                    }
                  >
                    <span className="option-title">{opt.title}</span>
                    <span className="option-desc">{opt.desc}</span>
                  </button>
                ))}
              </div>
            </div>

            <div className="field-group">
              <label className="field-label">기본 교정 모드</label>
              <div className="segmented-grid two-col">
                {POLISH_MODES.map((m) => (
                  <button
                    key={m.id}
                    type="button"
                    className={`option-card ${config.polishMode === m.id ? "selected" : ""}`}
                    onClick={() =>
                      void persistConfig({ polishMode: m.id })
                    }
                  >
                    <span className="option-title">{m.label}</span>
                    <span className="option-desc">{m.desc}</span>
                  </button>
                ))}
              </div>
            </div>
          </section>

          {/* Section 3: Hotkey, Trigger Mode (PTT), Max Duration, Budget & Terminal Paste */}
          <section className="card">
            <div className="card-header">
              <h2>단축키 · Push-to-Talk · 녹음/예산 한도</h2>
            </div>

            <div className="field-group">
              <label className="field-label">녹음 트리거 모드</label>
              <div className="segmented-grid three-col">
                {TRIGGER_MODES.map((tm) => (
                  <button
                    key={tm.id}
                    type="button"
                    className={`option-card ${config.triggerMode === tm.id ? "selected" : ""}`}
                    onClick={() =>
                      void persistConfig({ triggerMode: tm.id })
                    }
                  >
                    <span className="option-title">{tm.label}</span>
                    <span className="option-desc">{tm.desc}</span>
                  </button>
                ))}
              </div>
            </div>

            <div className="field-group">
              <label className="field-label">전역 녹음 단축키</label>
              <HotkeyRecorder
                value={config.hotkey}
                warning={snapshot.hotkeyWarning}
                onChange={(hotkey) => void persistConfig({ hotkey })}
              />
            </div>

            <div className="field-group">
              <div className="slider-label-row">
                <label className="field-label" htmlFor="max-duration">
                  최대 녹음 시간
                </label>
                <span className="duration-value">
                  {config.maxRecordingSecs}초 (
                  {Math.floor(config.maxRecordingSecs / 60)}분{" "}
                  {config.maxRecordingSecs % 60}초)
                </span>
              </div>
              <input
                id="max-duration"
                type="range"
                min={30}
                max={600}
                step={15}
                value={config.maxRecordingSecs}
                onChange={(e) =>
                  void persistConfig({
                    maxRecordingSecs: Number(e.target.value),
                  })
                }
                className="range-slider"
              />
            </div>

            <div className="field-group">
              <div className="duration-header">
                <label className="field-label" htmlFor="mic-device-select">
                  마이크 입력 장치
                </label>
                <button
                  type="button"
                  className="btn-ghost btn-sm"
                  onClick={() => void handleRefreshMic()}
                >
                  장치 새로고침
                </button>
              </div>
              <select
                id="mic-device-select"
                className="text-input"
                value={config.selectedMicDevice ?? ""}
                onChange={(e) =>
                  void persistConfig({
                    selectedMicDevice: e.target.value || null,
                  })
                }
              >
                <option value="">시스템 기본 마이크 (자동)</option>
                {micDevices.map((dev) => (
                  <option key={dev} value={dev}>
                    {dev}
                  </option>
                ))}
              </select>
              {config.selectedMicDevice &&
                micDevices.length > 0 &&
                !micDevices.includes(config.selectedMicDevice) && (
                  <p className="hint-text">
                    선택한 마이크({config.selectedMicDevice})가 현재 연결되어 있지 않아 시스템 기본 마이크로 자동 전환됩니다.
                  </p>
                )}
            </div>

            <div className="field-group">
              <label className="toggle-label">
                <input
                  type="checkbox"
                  checked={config.vadAutoStopEnabled}
                  onChange={(e) =>
                    void persistConfig({
                      vadAutoStopEnabled: e.target.checked,
                    })
                  }
                />
                <span>토글 녹음 중 무음 감지 시 자동 종료 (VAD)</span>
              </label>
              {config.vadAutoStopEnabled && (
                <div style={{ marginTop: "8px" }}>
                  <div className="duration-header">
                    <span className="muted-meta">발화 후 무음 대기 시간</span>
                    <span className="duration-value">
                      {config.vadSilenceSecs.toFixed(1)}초
                    </span>
                  </div>
                  <input
                    type="range"
                    min={0.8}
                    max={5.0}
                    step={0.2}
                    value={config.vadSilenceSecs}
                    onChange={(e) =>
                      void persistConfig({
                        vadSilenceSecs: Number(e.target.value),
                      })
                    }
                    className="range-slider"
                  />
                </div>
              )}
            </div>

            <div className="field-group">
              <label className="field-label">월 예산 하드 캡 &amp; 경고 기준</label>
              <div className="form-grid">
                <label className="inline-field">
                  <span className="muted-meta">월 한도 (USD, 기본 $10)</span>
                  <input
                    type="number"
                    min={1}
                    max={500}
                    step={1}
                    className="text-input"
                    value={budgetDraft}
                    onChange={(e) => setBudgetDraft(e.target.value)}
                    onBlur={commitBudgetSettings}
                  />
                </label>
                <label className="inline-field">
                  <span className="muted-meta">경고 기준 (%, 기본 80%)</span>
                  <input
                    type="number"
                    min={10}
                    max={99}
                    step={5}
                    className="text-input"
                    value={warnPercentDraft}
                    onChange={(e) => setWarnPercentDraft(e.target.value)}
                    onBlur={commitBudgetSettings}
                  />
                </label>
                <button
                  type="button"
                  className="btn-ghost btn-sm"
                  onClick={commitBudgetSettings}
                >
                  예산 저장
                </button>
              </div>
            </div>

            <div className="field-group">
              <label className="field-label">텍스트 입력 방식</label>
              <div className="segmented-grid two-col">
                {INPUT_METHODS.map((im) => (
                  <button
                    key={im.id}
                    type="button"
                    className={`option-card ${config.inputMethod === im.id ? "selected" : ""}`}
                    onClick={() =>
                      void persistConfig({ inputMethod: im.id })
                    }
                  >
                    <span className="option-title">{im.label}</span>
                    <span className="option-desc">{im.desc}</span>
                  </button>
                ))}
              </div>
            </div>

            <div className="field-group">
              <label className="field-label">기본 터미널 붙여넣기 방식</label>
              <div className="segmented-grid three-col">
                {TERMINAL_PASTE_OPTIONS.map((opt) => (
                  <button
                    key={opt.id}
                    type="button"
                    className={`option-chip ${config.terminalPasteMode === opt.id ? "selected" : ""}`}
                    onClick={() =>
                      void persistConfig({ terminalPasteMode: opt.id })
                    }
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
            </div>
          </section>

          {/* Section 4: App Rules (Default OFF) */}
          <AppRulesPanel
            enabled={config.appRulesEnabled}
            rules={config.appRules}
            onToggleEnabled={(appRulesEnabled) =>
              void persistConfig({ appRulesEnabled })
            }
            onChangeRules={(appRules) =>
              void persistConfig({ appRules })
            }
          />

          {/* Section 5: Latest Result */}
          {lastResult && (
            <section className="card">
              <div className="card-header">
                <h2>최근 변환 결과</h2>
                <span className="muted-meta">
                  {new Date(lastResult.timestampIso).toLocaleTimeString("ko-KR")}
                </span>
              </div>
              {lastResult.output.warning && (
                <div className="warning-banner">{lastResult.output.warning}</div>
              )}
              {lastResult.injection.notice && (
                <div className="info-banner">{lastResult.injection.notice}</div>
              )}
              <div className="result-text-box">
                {lastResult.output.finalText}
              </div>
            </section>
          )}
        </>
      )}

      {activeTab === "history" && (
        <HistoryPanel
          items={historyItems}
          saveHistory={config.saveHistory}
          onToggleSaveHistory={(saveHistory) =>
            void persistConfig({ saveHistory })
          }
          onCopyText={(text) => void handleCopyText(text)}
          onDeleteItem={(id) => void handleDeleteHistoryItem(id)}
          onClearAll={() => void handleClearHistory()}
        />
      )}

      {activeTab === "dictionary" && (
        <DictionaryPanel
          entries={dictionaryEntries}
          onUpsert={handleUpsertDictionary}
          onDelete={handleDeleteDictionary}
          onExportJson={handleExportDictionary}
          onImportJson={handleImportDictionary}
        />
      )}

      {activeTab === "sync" && (
        <SyncPanel
          config={config}
          syncStatus={syncStatus}
          onRefreshStatus={handleRefreshSync}
          onUpdateConfig={persistConfig}
          onRegenerateToken={handleRegenerateSyncToken}
          onCopyPairingCode={handleCopyPairingCode}
        />
      )}
    </main>
  );
}
