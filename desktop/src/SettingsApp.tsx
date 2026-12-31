import { useCallback, useEffect, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { emit, listen } from "@tauri-apps/api/event";
import {
  getCurrentWindow,
  PhysicalPosition,
  PhysicalSize,
} from "@tauri-apps/api/window";
import { version as APP_VERSION } from "../package.json";
import voscribeIcon from "./assets/voscribe-icon.svg";
import { AppRulesPanel } from "./components/AppRulesPanel";
import { CustomEndpointPanel } from "./components/CustomEndpointPanel";
import { DictionaryPanel } from "./components/DictionaryPanel";
import { HistoryPanel } from "./components/HistoryPanel";
import { HotkeyRecorder } from "./components/HotkeyRecorder";
import { SyncPanel } from "./components/SyncPanel";
import { UpdateCheck } from "./components/UpdateCheck";
import { UsageDashboard } from "./components/UsageDashboard";
import {
  defaultPolisherModelForProvider,
  formatBytesMb,
  localModelShortNote,
  polisherCredentialSlot,
  polisherProviderOf,
  selectedCustomEndpoint,
  STATIC_OPEN_SOURCE_NOTICES,
  stripProviderPrefix,
  sttApiCredentialSlot,
  sttApiProviderOf,
  type PolisherProviderId,
  type SttApiProviderId,
} from "./modelLabels";
import type {
  ApiKeyStatus,
  AppConfig,
  AppSnapshot,
  ConfigUpdateResponse,
  CredentialSlot,
  DictionaryEntry,
  DictionaryImportMode,
  DictionaryMergeReport,
  DictionaryUpsertInput,
  HistoryItem,
  LocalModelsStatus,
  MicStatus,
  ModelProgress,
  PolishMode,
  PolisherModel,
  ReasoningLevel,
  SttApiModel,
  SttBackend,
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
  { id: "sync", label: "기기 동기화 (선택)" },
  { id: "about", label: "정보" },
];

const SHARED_PROVIDER_CARDS: {
  slot: CredentialSlot;
  title: string;
  role: string;
  placeholder: string;
}[] = [
  {
    slot: "gemini",
    title: "Google Gemini",
    role: "전사·교정 공용",
    placeholder: "AIza... Gemini API 키 입력",
  },
  {
    slot: "openai",
    title: "OpenAI",
    role: "전사·교정 공용",
    placeholder: "sk-... OpenAI API 키 입력",
  },
  {
    slot: "groq",
    title: "Groq",
    role: "음성 전사",
    placeholder: "gsk_... Groq API 키 입력",
  },
  {
    slot: "anthropic",
    title: "Anthropic",
    role: "문장 교정",
    placeholder: "sk-ant-... Anthropic API 키 입력",
  },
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
  const snapshotRef = useRef(snapshot);
  snapshotRef.current = snapshot;
  const draftRef = useRef(draft);
  draftRef.current = draft;

  const [saving, setSaving] = useState(false);
  const [notice, setNotice] = useState<string | null>(null);

  const [autostartEnabled, setAutostartEnabled] = useState(false);
  const [autostartBusy, setAutostartBusy] = useState(false);

  const [modelsStatus, setModelsStatus] = useState<LocalModelsStatus | null>(
    null,
  );
  const [installingModelId, setInstallingModelId] = useState<string | null>(
    null,
  );
  const [modelProgress, setModelProgress] = useState<ModelProgress | null>(
    null,
  );
  const [modelNotice, setModelNotice] = useState<string | null>(null);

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

  const [keyInputs, setKeyInputs] = useState<Record<CredentialSlot, string>>({
    gemini: "",
    openai: "",
    groq: "",
    anthropic: "",
    custom_polisher: "",
  });
  const [apiKeyStatuses, setApiKeyStatuses] = useState<ApiKeyStatus[]>([]);
  const [dictEntries, setDictEntries] = useState<DictionaryEntry[]>([]);
  const [historyItems, setHistoryItems] = useState<HistoryItem[]>([]);
  const [syncStatus, setSyncStatus] = useState<SyncStatusInfo | null>(null);

  const loadSnapshot = useCallback(async (forceDraft = false) => {
    const snap = await invoke<AppSnapshot>("get_app_snapshot");
    setSnapshot(snap);
    setApiKeyStatuses(snap.apiKeys ?? []);
    if (forceDraft || !dirtyRef.current) {
      setDraft(snap.config);
      setDirty(false);
    }
    const [devs, status, dict, hist, sync, models, autoStart] =
      await Promise.all([
        invoke<string[]>("list_mic_devices"),
        invoke<MicStatus>("check_mic_status", {
          preferredDevice: snap.config.selectedMicDevice ?? null,
        }),
        invoke<DictionaryEntry[]>("list_dictionary"),
        invoke<HistoryItem[]>("list_history", { limit: 100 }),
        invoke<SyncStatusInfo>("get_sync_status"),
        invoke<LocalModelsStatus>("list_local_models"),
        invoke<boolean>("get_autostart_enabled").catch(
          () => snap.config.autostartEnabled,
        ),
      ]);
    setMicList(devs);
    setMicStatus(status);
    setDictEntries(dict);
    setHistoryItems(hist);
    setSyncStatus(sync);
    setModelsStatus(models);
    setInstallingModelId(models.installingModelId);
    setAutostartEnabled(autoStart);
  }, []);

  useEffect(() => {
    void loadSnapshot(true);
  }, [loadSnapshot]);

  useEffect(() => {
    const unlistenTab = listen<string>("voiscribe://open-settings-tab", (e) => {
      const next = e.payload as SettingsTab;
      if (TABS.some((t) => t.id === next)) {
        setActiveTab(next);
      }
    });
    const unlistenProgress = listen<ModelProgress>(
      "voiscribe://model-progress",
      (e) => {
        setModelProgress(e.payload);
        if (
          e.payload.phase === "downloading" ||
          e.payload.phase === "verifying"
        ) {
          setInstallingModelId(e.payload.modelId);
          setModelNotice(null);
        } else {
          setInstallingModelId(null);
          if (e.payload.phase === "cancelled") {
            setModelNotice(
              e.payload.message ??
                "모델 다운로드가 취소되었습니다. 다시 누르면 이어받습니다.",
            );
          } else if (e.payload.phase === "failed") {
            setModelNotice(
              e.payload.message ??
                "모델 다운로드에 실패했습니다. 다시 누르면 이어받습니다.",
            );
          } else if (e.payload.phase === "completed") {
            setModelNotice("로컬 모델 설치가 완료되었습니다.");
          }
          void loadSnapshot(false);
        }
      },
    );
    const unlistenData = listen("voiscribe://data-updated", () => {
      void loadSnapshot(false);
    });
    return () => {
      void unlistenTab.then((f) => f());
      void unlistenProgress.then((f) => f());
      void unlistenData.then((f) => f());
    };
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
      await emit("voiscribe://data-updated", true);
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    } finally {
      setSaving(false);
    }
  };

  /** Saves only `patch`, leaving other unsaved edits in the draft. Throws when the save is rejected. */
  const savePatch = async (patch: Partial<AppConfig>) => {
    if (!snapshotRef.current) return;
    const res = await invoke<ConfigUpdateResponse>("update_config", {
      config: { ...snapshotRef.current.config, ...patch },
    });
    // The refs are set here too, so a second save before the next render builds on this one.
    snapshotRef.current = { ...snapshotRef.current, config: res.config };
    setSnapshot(snapshotRef.current);
    if (draftRef.current) {
      const nextDraft = { ...draftRef.current, ...patch };
      draftRef.current = nextDraft;
      setDraft(nextDraft);
      setDirty(JSON.stringify(nextDraft) !== JSON.stringify(res.config));
    }
    setNotice(res.hotkeyWarning ?? "설정이 즉시 적용되었습니다.");
    await emit("voiscribe://data-updated", true);
  };

  const persistInstantPatch = async (patch: Partial<AppConfig>) => {
    try {
      await savePatch(patch);
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleToggleAutostart = async (enabled: boolean) => {
    setAutostartBusy(true);
    try {
      const res = await invoke<ConfigUpdateResponse>("set_autostart_enabled", {
        enabled,
      });
      setAutostartEnabled(res.config.autostartEnabled);
      setSnapshot((prev) => (prev ? { ...prev, config: res.config } : prev));
      setDraft((prev) =>
        prev ? { ...prev, autostartEnabled: res.config.autostartEnabled } : prev,
      );
      setNotice(
        enabled
          ? "Windows 시작 시 자동 실행이 켜졌습니다."
          : "Windows 시작 시 자동 실행이 꺼졌습니다.",
      );
      await emit("voiscribe://data-updated", true);
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    } finally {
      setAutostartBusy(false);
    }
  };

  const handleInstallLocalModel = async (modelId: string) => {
    setInstallingModelId(modelId);
    setModelNotice(null);
    const target = modelsStatus?.models.find((m) => m.id === modelId);
    setModelProgress({
      modelId,
      phase: "downloading",
      downloadedBytes: target?.partialBytes ?? 0,
      totalBytes: target?.downloadBytes ?? 0,
      message: null,
    });
    try {
      let updatedCfg = await invoke<AppConfig>("install_local_model", {
        modelId,
      });
      if (updatedCfg.sttBackend !== "local") {
        const res = await invoke<ConfigUpdateResponse>("update_config", {
          config: { ...updatedCfg, sttBackend: "local" },
        });
        updatedCfg = res.config;
      }
      setSnapshot((prev) => (prev ? { ...prev, config: updatedCfg } : prev));
      setDraft((prev) =>
        prev
          ? {
              ...prev,
              sttBackend: "local",
              localModelId: updatedCfg.localModelId,
            }
          : prev,
      );
      setModelProgress(null);
      setModelNotice("로컬 모델 설치 및 활성화가 완료되었습니다.");
      await loadSnapshot(false);
      await emit("voiscribe://data-updated", true);
    } catch (err) {
      setModelNotice(err instanceof Error ? err.message : String(err));
      await loadSnapshot(false);
    } finally {
      setInstallingModelId(null);
    }
  };

  const handleCancelLocalInstall = async () => {
    try {
      await invoke<boolean>("cancel_local_model_install");
    } catch (err) {
      setModelNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleDeleteLocalModel = async (modelId: string) => {
    setModelNotice(null);
    try {
      await invoke("delete_local_model", { modelId });
      setModelNotice("로컬 모델을 삭제했습니다.");
      await loadSnapshot(false);
    } catch (err) {
      setModelNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const storeProviderKey = async (slot: CredentialSlot) => {
    const key = keyInputs[slot]?.trim() ?? "";
    if (!key) return;
    await invoke<string>("save_provider_api_key", { slot, apiKey: key });
    setKeyInputs((prev) => ({ ...prev, [slot]: "" }));
    const statuses = await invoke<ApiKeyStatus[]>("get_api_key_statuses");
    setApiKeyStatuses(statuses);
    await loadSnapshot(false);
    await emit("voiscribe://data-updated", true);
    setNotice("API 키가 안전하게 저장되었습니다.");
  };

  const handleSaveProviderKey = async (slot: CredentialSlot) => {
    try {
      await storeProviderKey(slot);
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const handleDeleteProviderKey = async (slot: CredentialSlot) => {
    try {
      await invoke("delete_provider_api_key", { slot });
      const statuses = await invoke<ApiKeyStatus[]>("get_api_key_statuses");
      setApiKeyStatuses(statuses);
      await loadSnapshot(false);
      await emit("voiscribe://data-updated", true);
      setNotice("API 키가 삭제되었습니다.");
    } catch (err) {
      setNotice(err instanceof Error ? err.message : String(err));
    }
  };

  const keyStatusFor = (slot: CredentialSlot): ApiKeyStatus =>
    apiKeyStatuses.find((k) => k.slot === slot) ?? {
      slot,
      configured: false,
      masked: null,
    };

  const handleSelectSttApiProvider = (provider: SttApiProviderId) => {
    const nextModel: SttApiModel =
      provider === "groq"
        ? "groq/whisper-large-v3-turbo"
        : provider === "openai"
          ? draft && sttApiProviderOf(draft.sttApiModel) === "openai"
            ? draft.sttApiModel
            : "openai/gpt-transcribe"
          : "gemini-transcribe-1";
    updateDraft({ sttBackend: "api", sttApiModel: nextModel });
  };

  /** `config` is what an endpoint command saved; omitted when only a stored key changed. */
  const handleEndpointsChanged = async (config?: AppConfig) => {
    if (config && snapshotRef.current && draftRef.current) {
      const { customEndpoints } = config;
      const draftSelected = draftRef.current.selectedCustomEndpointId;
      const nextDraft = {
        ...draftRef.current,
        customEndpoints,
        selectedCustomEndpointId: customEndpoints.some(
          (e) => e.id === draftSelected,
        )
          ? draftSelected
          : draftRef.current.polisherModel === "custom"
            ? null
            : config.selectedCustomEndpointId,
      };
      snapshotRef.current = { ...snapshotRef.current, config };
      setSnapshot(snapshotRef.current);
      draftRef.current = nextDraft;
      setDraft(nextDraft);
      dirtyRef.current = JSON.stringify(nextDraft) !== JSON.stringify(config);
      setDirty(dirtyRef.current);
    }
    await loadSnapshot(false);
    await emit("voiscribe://data-updated", true);
  };

  /** `value` is a provider ID, or `custom:<endpoint ID>` for one custom endpoint. */
  const handleSelectPolisherProvider = (value: string) => {
    if (!draft) return;
    if (value.startsWith("custom:")) {
      updateDraft({
        polisherModel: "custom",
        selectedCustomEndpointId: value.slice("custom:".length),
      });
      return;
    }
    const provider = value as PolisherProviderId;
    if (polisherProviderOf(draft.polisherModel) === provider) return;
    updateDraft({
      polisherModel: defaultPolisherModelForProvider(provider),
    });
  };

  const selectedSttProvider: SttApiProviderId = draft
    ? sttApiProviderOf(draft.sttApiModel)
    : "gemini";
  const selectedSttKeyStatus = draft
    ? keyStatusFor(sttApiCredentialSlot(draft.sttApiModel))
    : keyStatusFor("gemini");

  const selectedPolisherProvider: PolisherProviderId = draft
    ? polisherProviderOf(draft.polisherModel)
    : "gemini";
  const selectedPolisherKeyStatus = draft
    ? keyStatusFor(polisherCredentialSlot(draft.polisherModel))
    : keyStatusFor("gemini");
  const activeEndpoint = draft ? selectedCustomEndpoint(draft) : undefined;

  const isLegacyOpenAiStt = (m: SttApiModel): boolean =>
    m === "openai/gpt-4o-mini-transcribe" || m === "openai/whisper-1";
  const legacyOpenAiSttModel: SttApiModel | null = draft && snapshot
    ? isLegacyOpenAiStt(draft.sttApiModel)
      ? draft.sttApiModel
      : isLegacyOpenAiStt(snapshot.config.sttApiModel)
        ? snapshot.config.sttApiModel
        : null
    : null;

  const defaultOfficialPolisherModel: PolisherModel =
    defaultPolisherModelForProvider(selectedPolisherProvider);
  const legacyPolisherModel: PolisherModel | null =
    draft && snapshot && selectedPolisherProvider !== "custom"
      ? draft.polisherModel !== defaultOfficialPolisherModel
        ? draft.polisherModel
        : polisherProviderOf(snapshot.config.polisherModel) ===
              selectedPolisherProvider &&
            snapshot.config.polisherModel !== defaultOfficialPolisherModel
          ? snapshot.config.polisherModel
          : null
      : null;

  const anyLocalInstalled =
    modelsStatus?.models.some((m) => m.installed) ?? false;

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
                      <option value="light">라이트 모드 (Cool Paper)</option>
                      <option value="dark">다크 모드 (Ink)</option>
                    </select>
                  </div>
                  <div className="field-row checkbox-row">
                    <label>
                      <input
                        type="checkbox"
                        checked={autostartEnabled}
                        disabled={autostartBusy}
                        onChange={(e) =>
                          void handleToggleAutostart(e.target.checked)
                        }
                      />
                      Windows 시작 시 자동 실행 (즉시 적용)
                    </label>
                    <span className="hint">
                      PC 로그인 시 시스템 트레이에 자동 실행되어 언제든 단축키로
                      음성 입력을 시작할 수 있습니다.
                    </span>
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
                      min={30}
                      max={600}
                      value={draft.maxRecordingSecs}
                      onChange={(e) =>
                        updateDraft({
                          maxRecordingSecs: Math.max(
                            30,
                            Number(e.target.value) || 180,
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
                        min={0.8}
                        max={5}
                        step={0.2}
                        value={draft.vadSilenceSecs}
                        onChange={(e) =>
                          updateDraft({
                            vadSilenceSecs: Math.max(
                              0.8,
                              Number(e.target.value) || 1.8,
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
                  <span className="hint">
                    녹음 중이거나 로컬 인식 중일 때 <code>Esc</code> 키를 누르면
                    즉시 취소됩니다.
                  </span>
                </div>
              )}

              {activeTab === "stt" && (
                <div className="panel-group">
                  <h2>음성 전사</h2>

                  <div
                    className="segmented-control"
                    role="tablist"
                    aria-label="음성 전사 엔진 방식"
                  >
                    {(
                      [
                        { id: "local", label: "로컬 (무료·오프라인)" },
                        { id: "api", label: "API (선택)" },
                      ] as { id: SttBackend; label: string }[]
                    ).map((opt) => (
                      <button
                        key={opt.id}
                        type="button"
                        role="tab"
                        aria-selected={draft.sttBackend === opt.id}
                        className={`segmented-btn ${draft.sttBackend === opt.id ? "active" : ""}`}
                        onClick={() => updateDraft({ sttBackend: opt.id })}
                      >
                        {opt.label}
                      </button>
                    ))}
                  </div>

                  {draft.sttBackend === "local" ? (
                    <div className="stack">
                      <p className="hint">
                        API 키·인터넷 없이 PC에서 직접 전사합니다. 저장 공간을
                        아끼기 위해 로컬 모델은 1종만 유지되며, 다른 모델을
                        설치하면 기존 모델은 안전하게 교체됩니다. 로컬 인식 중{" "}
                        <code>Esc</code> 키로 취소할 수 있습니다.
                      </p>

                      {modelNotice && (
                        <div className="info-banner">{modelNotice}</div>
                      )}

                      <div className="model-list">
                        {(modelsStatus?.models ?? []).map((model) => {
                          const isActive =
                            model.installed &&
                            modelsStatus?.activeModelId === model.id;
                          const isInstallingThis =
                            installingModelId === model.id;
                          const pct =
                            isInstallingThis &&
                            modelProgress &&
                            modelProgress.totalBytes > 0
                              ? Math.min(
                                  100,
                                  Math.round(
                                    (modelProgress.downloadedBytes /
                                      modelProgress.totalBytes) *
                                      100,
                                  ),
                                )
                              : 0;
                          const note = localModelShortNote(model.id);

                          return (
                            <div
                              key={model.id}
                              className={`model-card ${isActive ? "selected" : ""}`}
                            >
                              <div className="model-card-head">
                                <label className="model-radio-label">
                                  <input
                                    type="radio"
                                    name="local-model-choice"
                                    checked={isActive}
                                    readOnly
                                  />
                                  <span className="model-title">
                                    {model.displayName}
                                  </span>
                                  {model.id === "tinyasr-ko" && (
                                    <span className="badge ok">추천</span>
                                  )}
                                </label>
                                <div className="model-badges">
                                  <span className="chip mono">
                                    약 {formatBytesMb(model.downloadBytes)}
                                  </span>
                                  {isActive ? (
                                    <span className="badge ok">설치됨</span>
                                  ) : model.installed ? (
                                    <span className="badge ok">보유 중</span>
                                  ) : model.partialBytes > 0 ? (
                                    <span className="badge-pill">
                                      이어받기 ({formatBytesMb(model.partialBytes)})
                                    </span>
                                  ) : (
                                    <span className="badge-pill">미설치</span>
                                  )}
                                </div>
                              </div>

                              {note && <p className="hint">{note}</p>}

                              {isInstallingThis ? (
                                <div className="model-progress-wrap">
                                  <div className="progress-meta">
                                    <span>
                                      {modelProgress?.phase === "verifying"
                                        ? "무결성 검증 및 압축 해제 중..."
                                        : `${formatBytesMb(modelProgress?.downloadedBytes ?? 0)} / ${formatBytesMb(modelProgress?.totalBytes || model.downloadBytes)} (${pct}%)`}
                                    </span>
                                    <button
                                      type="button"
                                      className="btn-secondary btn-xs"
                                      onClick={() =>
                                        void handleCancelLocalInstall()
                                      }
                                    >
                                      취소
                                    </button>
                                  </div>
                                  <div className="progress-track">
                                    <div
                                      className={`progress-fill ${modelProgress?.phase === "verifying" ? "indeterminate" : ""}`}
                                      style={{
                                        width:
                                          modelProgress?.phase === "verifying"
                                            ? "100%"
                                            : `${pct}%`,
                                      }}
                                    />
                                  </div>
                                </div>
                              ) : (
                                <div className="model-card-actions">
                                  {isActive ? (
                                    <button
                                      type="button"
                                      className="btn-danger btn-sm"
                                      disabled={Boolean(installingModelId)}
                                      onClick={() =>
                                        void handleDeleteLocalModel(model.id)
                                      }
                                    >
                                      삭제
                                    </button>
                                  ) : (
                                    <button
                                      type="button"
                                      className="btn-primary btn-sm"
                                      disabled={Boolean(installingModelId)}
                                      onClick={() =>
                                        void handleInstallLocalModel(model.id)
                                      }
                                    >
                                      {model.partialBytes > 0
                                        ? "이어받기"
                                        : anyLocalInstalled
                                          ? "교체 설치"
                                          : "설치"}
                                    </button>
                                  )}
                                </div>
                              )}
                            </div>
                          );
                        })}
                      </div>

                      {modelsStatus?.storageDir && (
                        <span className="hint mono">
                          저장 위치: {modelsStatus.storageDir}
                        </span>
                      )}
                    </div>
                  ) : (
                    <div className="stack">
                      <div className="card">
                        <div className="api-card-head">
                          <strong>API 전사 공급자</strong>
                          <span
                            className={`badge ${selectedSttKeyStatus.configured ? "ok" : "warn"}`}
                          >
                            {selectedSttKeyStatus.configured
                              ? "키 등록됨"
                              : "API 키 미등록"}
                          </span>
                        </div>

                        <div className="provider-radio-group">
                          {(
                            [
                              {
                                id: "groq",
                                label: "Groq",
                                desc: "whisper-large-v3-turbo · $0.04/시간 (최소 10초 과금)",
                              },
                              {
                                id: "openai",
                                label: "OpenAI",
                                desc:
                                  selectedSttProvider === "openai" &&
                                  isLegacyOpenAiStt(draft.sttApiModel)
                                    ? `${stripProviderPrefix(draft.sttApiModel)} (기존 설정 유지)`
                                    : "gpt-transcribe",
                              },
                              {
                                id: "gemini",
                                label: "Google Gemini",
                                desc: "gemini-transcribe-1",
                              },
                            ] as {
                              id: SttApiProviderId;
                              label: string;
                              desc: string;
                            }[]
                          ).map((p) => (
                            <label
                              key={p.id}
                              className={`radio-option-card ${selectedSttProvider === p.id ? "selected" : ""}`}
                            >
                              <input
                                type="radio"
                                name="stt-api-provider"
                                checked={selectedSttProvider === p.id}
                                onChange={() =>
                                  handleSelectSttApiProvider(p.id)
                                }
                              />
                              <div className="radio-option-copy">
                                <strong>{p.label}</strong>
                                <span className="hint">{p.desc}</span>
                              </div>
                            </label>
                          ))}
                        </div>

                        {selectedSttProvider === "openai" &&
                          legacyOpenAiSttModel !== null && (
                            <div className="field-row">
                              <label htmlFor="openai-stt-model">
                                OpenAI 전사 모델
                              </label>
                              <select
                                id="openai-stt-model"
                                value={draft.sttApiModel}
                                onChange={(e) =>
                                  updateDraft({
                                    sttApiModel: e.target.value as SttApiModel,
                                  })
                                }
                              >
                                <option value={legacyOpenAiSttModel}>
                                  {stripProviderPrefix(legacyOpenAiSttModel)}{" "}
                                  (기존 설정 유지 · 2027-02-26 종료 예정)
                                </option>
                                <option value="openai/gpt-transcribe">
                                  gpt-transcribe (기본)
                                </option>
                              </select>
                            </div>
                          )}

                        <button
                          type="button"
                          className="btn-link"
                          onClick={() => setActiveTab("api")}
                        >
                          API 연결에서 공용 키 등록 및 상태 확인 →
                        </button>
                      </div>
                    </div>
                  )}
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
                      <option value="raw">원문 그대로 (교정 OFF · 기본)</option>
                      <option value="auto">자동 (스마트 교정)</option>
                      <option value="light">가볍게 다듬기</option>
                      <option value="coding">코딩 지시문</option>
                      <option value="formal">이메일·문서체</option>
                    </select>
                    <span className="hint">
                      {draft.polishMode === "raw"
                        ? "기본값입니다. 2단계 교정을 건너뛰고 전사 원문을 즉시 입력합니다. (로컬 전사와 함께 사용 시 완전 무료·오프라인)"
                        : draft.polishMode === "auto"
                          ? "발화 문맥을 판단해 가볍게 다듬기·코딩 지시문·이메일·문서체 중 알맞은 방식을 자동 적용합니다. 교정 키가 없거나 오류가 나면 자동으로 원문을 입력합니다."
                          : "전사 후 선택한 LLM이 문장을 다듬습니다. 교정 키가 없거나 오류가 나면 자동으로 원문을 입력합니다."}
                    </span>
                  </div>

                  {draft.polishMode !== "raw" && (
                    <div className="card">
                      <div className="api-card-head">
                        <strong>교정 공급자 및 모델</strong>
                        {selectedPolisherProvider !== "custom" ? (
                          <span
                            className={`badge ${selectedPolisherKeyStatus.configured ? "ok" : "warn"}`}
                          >
                            {selectedPolisherKeyStatus.configured
                              ? "키 등록됨"
                              : "API 키 미등록"}
                          </span>
                        ) : (
                          <span
                            className={`badge ${activeEndpoint ? "ok" : "warn"}`}
                          >
                            {activeEndpoint ? "커스텀 호환" : "엔드포인트 미선택"}
                          </span>
                        )}
                      </div>

                      <div className="field-row">
                        <label htmlFor="polish-provider">교정 공급자</label>
                        <select
                          id="polish-provider"
                          value={
                            activeEndpoint &&
                            selectedPolisherProvider === "custom"
                              ? `custom:${activeEndpoint.id}`
                              : selectedPolisherProvider
                          }
                          onChange={(e) =>
                            handleSelectPolisherProvider(e.target.value)
                          }
                        >
                          <option value="gemini">Google Gemini</option>
                          <option value="openai">OpenAI</option>
                          <option value="anthropic">Anthropic Claude</option>
                          {selectedPolisherProvider === "custom" &&
                            !activeEndpoint && (
                              <option value="custom" disabled>
                                커스텀 엔드포인트를 선택하세요
                              </option>
                            )}
                          {draft.customEndpoints.map((endpoint) => (
                            <option
                              key={endpoint.id}
                              value={`custom:${endpoint.id}`}
                            >
                              {endpoint.name}
                            </option>
                          ))}
                        </select>
                        {draft.customEndpoints.length === 0 && (
                          <span className="hint">
                            Ollama 등 다른 서버를 쓰려면 API 연결 탭에서 커스텀
                            엔드포인트를 추가해 주세요.
                          </span>
                        )}
                      </div>

                      {selectedPolisherProvider !== "custom" &&
                        (legacyPolisherModel !== null ? (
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
                              <option value={legacyPolisherModel}>
                                {stripProviderPrefix(legacyPolisherModel)} (기존
                                설정 유지)
                              </option>
                              <option value={defaultOfficialPolisherModel}>
                                {stripProviderPrefix(
                                  defaultOfficialPolisherModel,
                                )}{" "}
                                (기본)
                              </option>
                            </select>
                          </div>
                        ) : (
                          <span className="hint">
                            기본 모델:{" "}
                            <code className="mono">
                              {stripProviderPrefix(defaultOfficialPolisherModel)}
                            </code>
                          </span>
                        ))}

                      {selectedPolisherProvider === "custom" &&
                        activeEndpoint && (
                          <span className="hint">
                            {activeEndpoint.baseUrl} ·{" "}
                            {activeEndpoint.model || "모델 미설정"}
                          </span>
                        )}

                      <div className="field-row">
                        <label htmlFor="polish-reasoning-level">
                          추론 수준
                        </label>
                        <select
                          id="polish-reasoning-level"
                          value={draft.polishReasoningLevel}
                          onChange={(e) =>
                            updateDraft({
                              polishReasoningLevel: e.target
                                .value as ReasoningLevel,
                            })
                          }
                        >
                          <option value="default">기본</option>
                          <option value="minimal">최소/없음</option>
                          <option value="low">낮음</option>
                          <option value="medium">보통</option>
                          <option value="high">높음</option>
                        </select>
                        <span className="hint">
                          기본은 모델 자체 설정을 사용합니다. 공급자를 바꿔도
                          유지됩니다.
                        </span>
                      </div>

                      <button
                        type="button"
                        className="btn-link"
                        onClick={() => setActiveTab("api")}
                      >
                        {selectedPolisherProvider === "custom"
                          ? "API 연결에서 커스텀 엔드포인트 관리 →"
                          : "API 연결에서 공용 키 등록 및 상태 확인 →"}
                      </button>
                    </div>
                  )}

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
                  <p className="hint">
                    무료 로컬 음성 인식만 사용한다면 API 키를 등록할 필요가
                    없습니다. API 전사나 문장 교정을 켤 때만 필요한 공급자 키를
                    입력하세요. 키는 Windows 자격 증명 관리자에 암호화 저장됩니다.
                  </p>

                  {SHARED_PROVIDER_CARDS.map((card) => {
                    const st = keyStatusFor(card.slot);
                    const inputVal = keyInputs[card.slot] ?? "";
                    return (
                      <div key={card.slot} className="api-card">
                        <div className="api-card-head">
                          <div>
                            <strong>{card.title}</strong>
                            <span className="api-card-role">
                              {" "}
                              — {card.role}
                            </span>
                          </div>
                          <span
                            className={`badge ${st.configured ? "ok" : "warn"}`}
                          >
                            {st.configured ? "키 저장됨" : "미설정"}
                          </span>
                        </div>
                        <div className="inline-row">
                          <input
                            type="password"
                            placeholder={
                              st.configured
                                ? st.masked ?? "•••••••••••• (저장됨)"
                                : card.placeholder
                            }
                            value={inputVal}
                            onChange={(e) =>
                              setKeyInputs((prev) => ({
                                ...prev,
                                [card.slot]: e.target.value,
                              }))
                            }
                          />
                          <button
                            type="button"
                            className="btn-secondary"
                            disabled={!inputVal.trim()}
                            onClick={() => void handleSaveProviderKey(card.slot)}
                          >
                            저장
                          </button>
                          {st.configured && (
                            <button
                              type="button"
                              className="btn-danger"
                              onClick={() =>
                                void handleDeleteProviderKey(card.slot)
                              }
                            >
                              삭제
                            </button>
                          )}
                        </div>
                      </div>
                    );
                  })}

                  <CustomEndpointPanel
                    endpoints={draft.customEndpoints}
                    maskedKeys={snapshot.customEndpointKeys}
                    onConfigChanged={handleEndpointsChanged}
                  />

                  <div className="card">
                    <h3>예산 및 호출 상한 안전장치</h3>
                    <span className="hint">
                      로컬 무료 전사(원문 그대로)는 예산·호출 상한과 무관하게
                      계속 동작합니다.
                    </span>
                    <div className="two-col-grid">
                      <div className="field-row">
                        <label htmlFor="budget-limit">월 예산 한도 (USD)</label>
                        <input
                          id="budget-limit"
                          type="number"
                          min={1}
                          max={500}
                          step={1}
                          value={draft.monthlyBudgetUsd}
                          onChange={(e) =>
                            updateDraft({
                              monthlyBudgetUsd: Math.min(
                                500,
                                Math.max(1, Number(e.target.value) || 10),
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
                          max={99}
                          value={draft.budgetWarnPercent}
                          onChange={(e) =>
                            updateDraft({
                              budgetWarnPercent: Math.min(
                                99,
                                Math.max(10, Number(e.target.value) || 80),
                              ),
                            })
                          }
                        />
                      </div>
                      <div className="field-row">
                        <label htmlFor="calls-per-min">
                          분당 호출 상한 (1~60)
                        </label>
                        <input
                          id="calls-per-min"
                          type="number"
                          min={1}
                          max={60}
                          value={draft.callsPerMinuteLimit}
                          onChange={(e) =>
                            updateDraft({
                              callsPerMinuteLimit: Math.min(
                                60,
                                Math.max(1, Number(e.target.value) || 10),
                              ),
                            })
                          }
                        />
                      </div>
                      <div className="field-row">
                        <label htmlFor="calls-per-day">
                          일일 호출 상한 (1~5000)
                        </label>
                        <input
                          id="calls-per-day"
                          type="number"
                          min={1}
                          max={5000}
                          value={draft.callsPerDayLimit}
                          onChange={(e) =>
                            updateDraft({
                              callsPerDayLimit: Math.min(
                                5000,
                                Math.max(1, Number(e.target.value) || 200),
                              ),
                            })
                          }
                        />
                      </div>
                    </div>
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
                  <h2>기기 동기화 (선택)</h2>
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
                      const msg = await invoke<string>("copy_pairing_code");
                      setNotice(msg);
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
                      <p className="muted about-version">
                        버전 v{APP_VERSION} · Windows &amp; Android 무료·오프라인 우선
                        음성 입력 도구
                      </p>
                    </div>
                  </div>

                  <UpdateCheck />

                  <section className="card">
                    <h3>오픈소스 라이선스 및 출처 고지</h3>
                    <p className="hint">
                      Voiscribe 로컬 음성 인식 기능은 아래 오픈소스 엔진·모델·데이터를
                      사용합니다.
                    </p>
                    <ul className="license-list">
                      {STATIC_OPEN_SOURCE_NOTICES.map((item) => (
                        <li key={item.name} className="license-item">
                          <div className="license-head">
                            <strong>{item.name}</strong>
                            <span className="chip">{item.license}</span>
                          </div>
                          <span className="hint">{item.notice}</span>
                          <span className="hint mono license-url">
                            {item.url}
                          </span>
                        </li>
                      ))}
                    </ul>
                  </section>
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
