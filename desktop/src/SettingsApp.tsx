import { useCallback, useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { emit } from "@tauri-apps/api/event";
import {
  getCurrentWindow,
  PhysicalPosition,
  PhysicalSize,
} from "@tauri-apps/api/window";
import voscribeIcon from "./assets/voscribe-icon.svg";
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
  MicStatus,
  PolishMode,
  PolisherModel,
  SyncStatusInfo,
  TerminalPasteMode,
  TriggerMode,
} from "./types";

type SettingsTab =
  | "general"
  | "mic"
  | "hotkey"
  | "stt"
  | "polish"
  | "api"
  | "dictionary"
  | "history"
  | "sync"
  | "about";

const TABS: { id: SettingsTab; label: string }[] = [
  { id: "general", label: "일반" },
  { id: "mic", label: "마이크와 녹음" },
  { id: "hotkey", label: "단축키" },
  { id: "stt", label: "음성 전사" },
  { id: "polish", label: "문장 교정" },
  { id: "api", label: "API 연결" },
  { id: "dictionary", label: "개인 사전" },
  { id: "history", label: "입력 기록" },
  { id: "sync", label: "동기화" },
  { id: "about", label: "정보" },
];

const TAB_STORAGE_KEY = "voscribe.settings.tab";
const THEME_STORAGE_KEY = "voscribe.theme";
const BOUNDS_STORAGE_KEY = "voscribe.settings.bounds";

export default function SettingsApp() {
  const [activeTab, setActiveTab] = useState<SettingsTab>(() => {
    const saved = localStorage.getItem(TAB_STORAGE_KEY) as SettingsTab | null;
    return saved && TABS.some((t) => t.id === saved) ? saved : "general";
  });
  const [theme, setTheme] = useState<string>(
    () => localStorage.getItem(THEME_STORAGE_KEY) ?? "system",
  );
  const [snapshot, setSnapshot] = useState<AppSnapshot | null>(null);
  const [draft, setDraft] = useState<AppConfig | null>(null);
  const [dirty, setDirty] = useState(false);
  const dirtyRef = useRef(false);
  dirtyRef.current = dirty;

  const [saving, setSaving] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const [micList, setMicList] = useState<string[]>([]);
  const [micStatus, setMicStatus] = useState<MicStatus>({
    connected: true,
    deviceName: null,
  });
  const [micLevel, setMicLevel] = useState(0);
  const [micTestActive, setMicTestActive] = useState(false);
  const [micTestError, setMicTestError] = useState<string | null>(null);
  const audioCtxRef = useRef<AudioContext | null>(null);
  const streamRef = useRef<MediaStream | null>(null);
  const rafRef = useRef<number | null>(null);

  const [apiKeyInput, setApiKeyInput] = useState("");
  const [dictEntries, setDictEntries] = useState<DictionaryEntry[]>([]);
  const [historyItems, setHistoryItems] = useState<HistoryItem[]>([]);
  const [syncStatus, setSyncStatus] = useState<SyncStatusInfo | null>(null);

  const loadSnapshot = useCallback(async (forceDraft = false) => {
    const snap = await invoke<AppSnapshot>("get_app_snapshot");
    setSnapshot(snap);
    if (forceDraft || !dirtyRef.current) {
      setDraft(snap.config);
      setDirty(false);
    }
    const [devs, status, dict, hist, sync] = await Promise.all([
      invoke<string[]>("list_mic_devices"),
      invoke<MicStatus>("check_mic_status", {
        preferredDevice: snap.config.selectedMicDevice ?? null,
      }),
      invoke<DictionaryEntry[]>("list_dictionary"),
      invoke<HistoryItem[]>("list_history", { limit: 100 }),
      invoke<SyncStatusInfo>("get_sync_status"),
    ]);
    setMicList(devs);
    setMicStatus(status);
    setDictEntries(dict);
    setHistoryItems(hist);
    setSyncStatus(sync);
  }, []);

  useEffect(() => {
    void loadSnapshot(true);
  }, [loadSnapshot]);

  useEffect(() => {
    localStorage.setItem(TAB_STORAGE_KEY, activeTab);
  }, [activeTab]);

  useEffect(() => {
    localStorage.setItem(THEME_STORAGE_KEY, theme);
    document.documentElement.dataset.theme = theme;
    void emit("voiscribe://theme-changed", theme);
  }, [theme]);

  useEffect(() => {
    const win = getCurrentWindow();
    const savedBounds = localStorage.getItem(BOUNDS_STORAGE_KEY);
    if (savedBounds) {
      try {
        const b = JSON.parse(savedBounds) as {
          x: number;
          y: number;
          w: number;
          h: number;
        };
        if (b.w >= 680 && b.h >= 500) {
          void win.setSize(new PhysicalSize(b.w, b.h));
          void win.setPosition(new PhysicalPosition(b.x, b.y));
        }
      } catch {
        // ignore invalid bounds
      }
    }

    const saveBounds = async () => {
      try {
        const pos = await win.outerPosition();
        const size = await win.innerSize();
        localStorage.setItem(
          BOUNDS_STORAGE_KEY,
          JSON.stringify({ x: pos.x, y: pos.y, w: size.width, h: size.height }),
        );
      } catch {
        // ignore
      }
    };

    const unlistenResize = win.onResized(() => void saveBounds());
    const unlistenMove = win.onMoved(() => void saveBounds());
    const unlistenClose = win.onCloseRequested((e) => {
      if (dirtyRef.current) {
        const ok = window.confirm(
          "저장되지 않은 변경사항이 있습니다. 저장하지 않고 닫으시겠습니까?",
        );
        if (!ok) {
          e.preventDefault();
        }
      }
    });

    return () => {
      void unlistenResize.then((f) => f());
      void unlistenMove.then((f) => f());
      void unlistenClose.then((f) => f());
    };
  }, []);

  const stopMicTest = useCallback(() => {
    if (rafRef.current !== null) {
      cancelAnimationFrame(rafRef.current);
      rafRef.current = null;
    }
    if (streamRef.current) {
      streamRef.current.getTracks().forEach((t) => t.stop());
      streamRef.current = null;
    }
    if (audioCtxRef.current) {
      void audioCtxRef.current.close();
      audioCtxRef.current = null;
    }
    setMicTestActive(false);
    setMicLevel(0);
  }, []);

  useEffect(() => {
    return () => stopMicTest();
  }, [stopMicTest]);

  const handleRefreshMics = useCallback(async () => {
    const devs = await invoke<string[]>("list_mic_devices");
    setMicList(devs);
    const status = await invoke<MicStatus>("check_mic_status", {
      preferredDevice: draft?.selectedMicDevice ?? null,
    });
    setMicStatus(status);
  }, [draft?.selectedMicDevice]);

  useEffect(() => {
    const onFocus = () => void handleRefreshMics();
    window.addEventListener("focus", onFocus);
    const media = navigator.mediaDevices;
    const onDeviceChange = () => void handleRefreshMics();
    media?.addEventListener?.("devicechange", onDeviceChange);
    return () => {
      window.removeEventListener("focus", onFocus);
      media?.removeEventListener?.("devicechange", onDeviceChange);
    };
  }, [handleRefreshMics]);

  const startMicTest = async () => {
    setMicTestError(null);
    try {
      let audioConstraint: MediaTrackConstraints | boolean = true;
      const selectedName = draft?.selectedMicDevice;
      if (selectedName && navigator.mediaDevices.enumerateDevices) {
        const devices = await navigator.mediaDevices.enumerateDevices();
        const match = devices.find(
          (d) =>
            d.kind === "audioinput" &&
            (d.label === selectedName ||
              d.label.includes(selectedName) ||
              selectedName.includes(d.label)),
        );
        if (match?.deviceId) {
          audioConstraint = { deviceId: { exact: match.deviceId } };
        } else {
          setMicTestError(
            `선택한 마이크(${selectedName})를 브라우저 오디오 장치에서 찾지 못해 시스템 기본 마이크로 측정합니다.`,
          );
        }
      }
      const stream = await navigator.mediaDevices.getUserMedia({
        audio: audioConstraint,
      });
      streamRef.current = stream;
      const ctx = new AudioContext();
      audioCtxRef.current = ctx;
      const source = ctx.createMediaStreamSource(stream);
      const analyser = ctx.createAnalyser();
      analyser.fftSize = 256;
      source.connect(analyser);
      const data = new Uint8Array(analyser.frequencyBinCount);
      setMicTestActive(true);

      const tick = () => {
        analyser.getByteTimeDomainData(data);
        let sum = 0;
        for (let i = 0; i < data.length; i++) {
          const v = (data[i] - 128) / 128;
          sum += v * v;
        }
        const rms = Math.sqrt(sum / data.length);
        setMicLevel(Math.min(100, Math.round(rms * 320)));
        rafRef.current = requestAnimationFrame(tick);
      };
      tick();
    } catch {
      setMicTestError(
        "마이크 권한이 없거나 장치를 사용할 수 없습니다. Windows 설정 → 개인 정보 및 보안 → 마이크에서 권한을 허용해 주세요.",
      );
    }
  };

  const updateDraft = (patch: Partial<AppConfig>) => {
    if (!draft) return;
    setDraft({ ...draft, ...patch });
    setDirty(true);
    setNotice(null);
  };

  const persistConfig = async (nextConfig: AppConfig) => {
    setSaving(true);
    try {
      const res = await invoke<ConfigUpdateResponse>("update_config", {
        config: nextConfig,
      });
      setSnapshot((prev) => (prev ? { ...prev, config: res.config } : prev));
      setDraft(res.config);
      setDirty(false);
      const status = await invoke<MicStatus>("check_mic_status", {
        preferredDevice: res.config.selectedMicDevice ?? null,
      });
      setMicStatus(status);
      setNotice(res.hotkeyWarning ?? "설정이 저장되었습니다.");
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  const persistInstantPatch = async (patch: Partial<AppConfig>) => {
    if (!snapshot) return;
    try {
      const nextSaved = { ...snapshot.config, ...patch };
      const res = await invoke<ConfigUpdateResponse>("update_config", {
        config: nextSaved,
      });
      setSnapshot((prev) => (prev ? { ...prev, config: res.config } : prev));
      setDraft((prev) => (prev ? { ...prev, ...patch } : prev));
      setNotice(res.hotkeyWarning ?? "설정이 즉시 적용되었습니다.");
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleSaveApiKey = async () => {
    const key = apiKeyInput.trim();
    if (!key) return;
    try {
      await invoke("save_api_key", { apiKey: key });
      setApiKeyInput("");
      await loadSnapshot(false);
      setNotice("API 키가 저장되었습니다.");
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleDeleteApiKey = async () => {
    try {
      await invoke("delete_api_key");
      await loadSnapshot(false);
      setNotice("API 키가 삭제되었습니다.");
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  return (
    <div className="settings-shell">
      <aside className="settings-sidebar" aria-label="설정 메뉴">
        <div className="sidebar-brand">
          <img src={voscribeIcon} alt="Voiscribe" className="brand-icon-sm" />
          <span className="sidebar-title">Voiscribe 설정</span>
        </div>
        <nav className="sidebar-nav">
          {TABS.map((tab) => (
            <button
              key={tab.id}
              type="button"
              className={`nav-item ${activeTab === tab.id ? "active" : ""}`}
              onClick={() => setActiveTab(tab.id)}
            >
              {tab.label}
            </button>
          ))}
        </nav>
      </aside>

      <section className="settings-content">
        <div className="settings-scroll">
          {!draft || !snapshot ? (
            <p className="muted">설정을 불러오는 중...</p>
          ) : (
            <>
              {activeTab === "general" && (
                <div className="panel-group">
                  <h2>일반</h2>
                  <div className="field-row">
                    <label htmlFor="theme-select">테마 (즉시 적용)</label>
                    <select
                      id="theme-select"
                      value={theme}
                      onChange={(e) => setTheme(e.target.value)}
                    >
                      <option value="system">시스템 설정 따르기</option>
                      <option value="light">라이트 모드 (Warm Paper)</option>
                      <option value="dark">다크 모드 (Ink)</option>
                    </select>
                  </div>
                  <div className="field-row">
                    <label htmlFor="input-method">텍스트 입력 방식</label>
                    <select
                      id="input-method"
                      value={draft.inputMethod}
                      onChange={(e) =>
                        updateDraft({
                          inputMethod: e.target.value as AppConfig["inputMethod"],
                        })
                      }
                    >
                      <option value="direct_typing">직접 타이핑</option>
                      <option value="clipboard_paste">클립보드 붙여넣기</option>
                    </select>
                  </div>
                  <div className="field-row">
                    <label htmlFor="terminal-paste">터미널 붙여넣기 키</label>
                    <select
                      id="terminal-paste"
                      value={draft.terminalPasteMode}
                      onChange={(e) =>
                        updateDraft({
                          terminalPasteMode: e.target.value as TerminalPasteMode,
                        })
                      }
                    >
                      <option value="ctrl_v">Ctrl+V</option>
                      <option value="ctrl_shift_v">Ctrl+Shift+V</option>
                      <option value="shift_insert">Shift+Insert</option>
                    </select>
                  </div>
                  <div className="field-row checkbox-row">
                    <label>
                      <input
                        type="checkbox"
                        checked={draft.appRulesEnabled}
                        onChange={(e) =>
                          updateDraft({ appRulesEnabled: e.target.checked })
                        }
                      />
                      앱별 자동 모드 규칙 사용
                    </label>
                  </div>
                </div>
              )}

              {activeTab === "mic" && (
                <div className="panel-group">
                  <h2>마이크와 녹음</h2>
                  <div className="field-row">
                    <label htmlFor="mic-select">입력 마이크</label>
                    <div className="inline-row">
                      <select
                        id="mic-select"
                        value={draft.selectedMicDevice ?? ""}
                        onChange={(e) =>
                          updateDraft({
                            selectedMicDevice: e.target.value || null,
                          })
                        }
                      >
                        <option value="">시스템 기본 마이크</option>
                        {micList.map((dev) => (
                          <option key={dev} value={dev}>
                            {dev}
                          </option>
                        ))}
                      </select>
                      <button
                        type="button"
                        className="btn-secondary"
                        onClick={() => void handleRefreshMics()}
                      >
                        새로고침
                      </button>
                    </div>
                    <span className="hint">
                      현재 활성 장치:{" "}
                      {micStatus.connected
                        ? micStatus.deviceName ?? "시스템 기본 마이크"
                        : "연결된 마이크 없음 (기본 마이크로 안전 전환)"}
                    </span>
                    {snapshot.config.selectedMicDevice &&
                      micStatus.deviceName &&
                      micStatus.deviceName !==
                        snapshot.config.selectedMicDevice && (
                        <span className="error-text">
                          선택한 마이크({snapshot.config.selectedMicDevice})가
                          분리되어 시스템 기본 마이크({micStatus.deviceName})로
                          폴백되었습니다.
                        </span>
                      )}
                  </div>

                  <div className="field-row">
                    <label>입력 음량 테스트</label>
                    <div className="inline-row">
                      <div className="meter-track" aria-label="입력 음량 미터">
                        <div
                          className="meter-fill"
                          style={{ width: `${micLevel}%` }}
                        />
                      </div>
                      <button
                        type="button"
                        className="btn-secondary"
                        onClick={
                          micTestActive ? stopMicTest : () => void startMicTest()
                        }
                      >
                        {micTestActive ? "테스트 중지" : "음량 테스트"}
                      </button>
                    </div>
                    {micTestError && (
                      <span className="error-text">{micTestError}</span>
                    )}
                  </div>

                  <div className="field-row">
                    <label htmlFor="max-rec-secs">최대 녹음 시간 (초)</label>
                    <input
                      id="max-rec-secs"
                      type="number"
                      min={10}
                      max={600}
                      value={draft.maxRecordingSecs}
                      onChange={(e) =>
                        updateDraft({
                          maxRecordingSecs: Math.max(
                            10,
                            Number(e.target.value) || 60,
                          ),
                        })
                      }
                    />
                  </div>

                  <div className="field-row checkbox-row">
                    <label>
                      <input
                        type="checkbox"
                        checked={draft.vadAutoStopEnabled}
                        onChange={(e) =>
                          updateDraft({ vadAutoStopEnabled: e.target.checked })
                        }
                      />
                      음성 미감지 시 자동 종료 (VAD)
                    </label>
                  </div>

                  {draft.vadAutoStopEnabled && (
                    <div className="field-row">
                      <label htmlFor="vad-silence">
                        VAD 무음 대기 시간 (초)
                      </label>
                      <input
                        id="vad-silence"
                        type="number"
                        min={1}
                        max={30}
                        step={0.5}
                        value={draft.vadSilenceSecs}
                        onChange={(e) =>
                          updateDraft({
                            vadSilenceSecs: Math.max(
                              1,
                              Number(e.target.value) || 3,
                            ),
                          })
                        }
                      />
                    </div>
                  )}
                </div>
              )}

              {activeTab === "hotkey" && (
                <div className="panel-group">
                  <h2>단축키</h2>
                  <div className="field-row">
                    <label>녹음 단축키</label>
                    <HotkeyRecorder
                      value={draft.hotkey}
                      warning={snapshot.hotkeyWarning}
                      onChange={(hotkey) => updateDraft({ hotkey })}
                    />
                  </div>
                  <div className="field-row">
                    <label htmlFor="trigger-mode">동작 방식</label>
                    <select
                      id="trigger-mode"
                      value={draft.triggerMode}
                      onChange={(e) =>
                        updateDraft({
                          triggerMode: e.target.value as TriggerMode,
                        })
                      }
                    >
                      <option value="toggle">토글 (눌러서 시작/종료)</option>
                      <option value="push_to_talk">누르고 말하기 (Hold)</option>
                      <option value="both">둘 다 지원</option>
                    </select>
                  </div>
                </div>
              )}

              {activeTab === "stt" && (
                <div className="panel-group">
                  <h2>음성 전사</h2>
                  <div className="field-row">
                    <label>전사 제공자</label>
                    <input type="text" value="Google · Gemini STT" readOnly />
                  </div>
                  <button
                    type="button"
                    className="btn-link"
                    onClick={() => setActiveTab("api")}
                  >
                    API 연결 상태 확인 및 키 설정 →
                  </button>
                </div>
              )}

              {activeTab === "polish" && (
                <div className="panel-group">
                  <h2>문장 교정</h2>
                  <div className="field-row">
                    <label htmlFor="polish-mode">교정 모드</label>
                    <select
                      id="polish-mode"
                      value={draft.polishMode}
                      onChange={(e) =>
                        updateDraft({
                          polishMode: e.target.value as PolishMode,
                        })
                      }
                    >
                      <option value="raw">사용 안 함 (원문)</option>
                      <option value="light">가벼운 교정</option>
                      <option value="coding">코딩/기술 용어</option>
                      <option value="formal">격식체</option>
                    </select>
                  </div>
                  <div className="field-row">
                    <label htmlFor="polish-model">교정 모델</label>
                    <select
                      id="polish-model"
                      value={draft.polisherModel}
                      onChange={(e) =>
                        updateDraft({
                          polisherModel: e.target.value as PolisherModel,
                        })
                      }
                    >
                      <option value="gemini-3.8-flash">gemini-3.8-flash</option>
                      <option value="gemini-3.5-flash-lite">
                        gemini-3.5-flash-lite
                      </option>
                    </select>
                  </div>
                  <AppRulesPanel
                    enabled={draft.appRulesEnabled}
                    rules={draft.appRules}
                    onToggleEnabled={(enabled) =>
                      updateDraft({ appRulesEnabled: enabled })
                    }
                    onChangeRules={(rules) => updateDraft({ appRules: rules })}
                  />
                </div>
              )}

              {activeTab === "api" && (
                <div className="panel-group">
                  <h2>API 연결</h2>
                  <div className="api-card">
                    <div className="api-card-head">
                      <strong>Google Gemini API</strong>
                      <span
                        className={`badge ${snapshot.apiKeyConfigured ? "ok" : "warn"}`}
                      >
                        {snapshot.apiKeyConfigured ? "키 저장됨" : "미설정"}
                      </span>
                    </div>
                    <div className="inline-row">
                      <input
                        type="password"
                        placeholder={
                          snapshot.apiKeyConfigured
                            ? snapshot.apiKeyMasked ?? "•••••••••••• (저장됨)"
                            : "Gemini API 키 입력"
                        }
                        value={apiKeyInput}
                        onChange={(e) => setApiKeyInput(e.target.value)}
                      />
                      <button
                        type="button"
                        className="btn-secondary"
                        onClick={() => void handleSaveApiKey()}
                      >
                        저장
                      </button>
                      {snapshot.apiKeyConfigured && (
                        <button
                          type="button"
                          className="btn-danger"
                          onClick={() => void handleDeleteApiKey()}
                        >
                          삭제
                        </button>
                      )}
                    </div>
                  </div>
                  <div className="field-row">
                    <label htmlFor="budget-limit">월 예산 한도 (USD)</label>
                    <input
                      id="budget-limit"
                      type="number"
                      min={1}
                      max={1000}
                      step={1}
                      value={draft.monthlyBudgetUsd}
                      onChange={(e) =>
                        updateDraft({
                          monthlyBudgetUsd: Math.max(
                            1,
                            Number(e.target.value) || 10,
                          ),
                        })
                      }
                    />
                  </div>
                  <div className="field-row">
                    <label htmlFor="budget-warn">예산 경고 비율 (%)</label>
                    <input
                      id="budget-warn"
                      type="number"
                      min={10}
                      max={100}
                      value={draft.budgetWarnPercent}
                      onChange={(e) =>
                        updateDraft({
                          budgetWarnPercent: Math.min(
                            100,
                            Math.max(10, Number(e.target.value) || 80),
                          ),
                        })
                      }
                    />
                  </div>
                  {snapshot.dashboardError && (
                    <div className="warning-banner">
                      <span>{snapshot.dashboardError}</span>
                      <button
                        type="button"
                        className="btn-secondary"
                        onClick={async () => {
                          try {
                            await invoke("recover_usage_storage");
                            await loadSnapshot(false);
                            setNotice("사용량 저장소를 복구했습니다.");
                          } catch (err) {
                            setNotice(
                              err instanceof Error ? err.message : String(err),
                            );
                          }
                        }}
                      >
                        저장소 복구
                      </button>
                    </div>
                  )}
                  <UsageDashboard
                    stats={snapshot.dashboard}
                    onResetStats={async () => {
                      await invoke("reset_usage_stats");
                      await loadSnapshot(false);
                    }}
                  />
                </div>
              )}

              {activeTab === "dictionary" && (
                <div className="panel-group">
                  <h2>개인 사전</h2>
                  <DictionaryPanel
                    entries={dictEntries}
                    onUpsert={async (input: DictionaryUpsertInput) => {
                      await invoke("upsert_dictionary_entry", { input });
                      await loadSnapshot(false);
                    }}
                    onDelete={async (id: string) => {
                      await invoke("delete_dictionary_entry", { id });
                      await loadSnapshot(false);
                    }}
                    onExportJson={async () => {
                      const json = await invoke<string>(
                        "export_dictionary_json",
                      );
                      const blob = new Blob([json], {
                        type: "application/json",
                      });
                      const url = URL.createObjectURL(blob);
                      const a = document.createElement("a");
                      a.href = url;
                      a.download = "voscribe-dictionary.json";
                      a.click();
                      URL.revokeObjectURL(url);
                      setNotice("개인 사전을 JSON 파일로 내보냈습니다.");
                    }}
                    onImportJson={async (
                      json: string,
                      mode: DictionaryImportMode,
                    ) => {
                      await invoke<DictionaryMergeReport>(
                        "import_dictionary_json",
                        { jsonText: json, mode },
                      );
                      await loadSnapshot(false);
                      setNotice("개인 사전을 가져왔습니다.");
                    }}
                  />
                </div>
              )}

              {activeTab === "history" && (
                <div className="panel-group">
                  <h2>입력 기록</h2>
                  <HistoryPanel
                    items={historyItems}
                    saveHistory={draft.saveHistory}
                    onToggleSaveHistory={async (enabled: boolean) => {
                      await persistInstantPatch({ saveHistory: enabled });
                    }}
                    onCopyText={async (text: string) => {
                      await invoke("copy_text_to_clipboard", { text });
                    }}
                    onDeleteItem={async (eventId: string) => {
                      await invoke("delete_history_item", { eventId });
                      await loadSnapshot(false);
                    }}
                    onClearAll={async () => {
                      await invoke("clear_history");
                      await loadSnapshot(false);
                    }}
                  />
                </div>
              )}

              {activeTab === "sync" && (
                <div className="panel-group">
                  <h2>동기화</h2>
                  <SyncPanel
                    config={draft}
                    syncStatus={syncStatus}
                    onRefreshStatus={async () => {
                      const s = await invoke<SyncStatusInfo>("get_sync_status");
                      setSyncStatus(s);
                    }}
                    onUpdateConfig={async (patch) => {
                      await persistInstantPatch(patch);
                    }}
                    onRegenerateToken={async () => {
                      await invoke("regenerate_sync_token_cmd");
                      const s = await invoke<SyncStatusInfo>("get_sync_status");
                      setSyncStatus(s);
                    }}
                    onCopyPairingCode={async () => {
                      await invoke("copy_pairing_code");
                    }}
                  />
                </div>
              )}

              {activeTab === "about" && (
                <div className="panel-group">
                  <h2>정보</h2>
                  <div className="about-card">
                    <img
                      src={voscribeIcon}
                      alt="Voiscribe"
                      className="brand-icon"
                    />
                    <div>
                      <strong>Voiscribe</strong>
                      <p className="muted">
                        버전 0.1.0 · Windows & Android 음성 입력 도구
                      </p>
                    </div>
                  </div>
                </div>
              )}
            </>
          )}
        </div>

        <footer className="settings-footer">
          <span className="footer-notice">
            {notice ?? (dirty ? "저장되지 않은 변경사항이 있습니다." : "")}
          </span>
          <button
            type="button"
            className="btn-primary"
            disabled={!dirty || saving || !draft}
            onClick={() => draft && void persistConfig(draft)}
          >
            {saving ? "저장 중..." : "변경사항 저장"}
          </button>
        </footer>
      </section>
    </div>
  );
}
