import { useEffect, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";

import { HotkeyRecorder } from "./components/HotkeyRecorder";
import type {
  AppConfig,
  AppSnapshot,
  ConfigUpdateResponse,
  LastDictationSummary,
  PolishMode,
  PolisherModel,
  TerminalPasteMode,
} from "./types";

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

const TERMINAL_PASTE_OPTIONS: Array<{
  id: TerminalPasteMode;
  label: string;
}> = [
  { id: "ctrl_shift_v", label: "Ctrl + Shift + V (권장)" },
  { id: "ctrl_v", label: "Ctrl + V" },
  { id: "shift_insert", label: "Shift + Insert" },
];

export function App() {
  const [snapshot, setSnapshot] = useState<AppSnapshot | null>(null);
  const [apiKeyInput, setApiKeyInput] = useState("");
  const [statusMessage, setStatusMessage] = useState<string | null>(null);
  const [errorMessage, setErrorMessage] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const refreshSnapshot = async () => {
    try {
      const data = await invoke<AppSnapshot>("get_app_snapshot");
      setSnapshot(data);
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  useEffect(() => {
    void refreshSnapshot();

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

    return () => {
      void unlistenResult.then((fn) => fn());
      void unlistenState.then((fn) => fn());
    };
  }, []);

  const flashNotice = (msg: string) => {
    setErrorMessage(null);
    setStatusMessage(msg);
    window.setTimeout(() => {
      setStatusMessage((cur) => (cur === msg ? null : cur));
    }, 3000);
  };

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

  const persistConfig = async (next: AppConfig) => {
    setErrorMessage(null);
    try {
      const res = await invoke<ConfigUpdateResponse>("update_config", {
        config: next,
      });
      setSnapshot((prev) =>
        prev
          ? {
              ...prev,
              config: res.config,
              hotkeyWarning: res.hotkeyWarning,
            }
          : prev,
      );
      flashNotice("설정이 저장되었습니다.");
    } catch (err) {
      setErrorMessage(String(err));
    }
  };

  const handleRefreshMic = async () => {
    try {
      const micStatus = await invoke<AppSnapshot["micStatus"]>(
        "check_mic_status",
      );
      setSnapshot((prev) => (prev ? { ...prev, micStatus } : prev));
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

  if (!snapshot) {
    return (
      <main className="app-shell">
        <div className="loading-card">설정을 불러오는 중...</div>
      </main>
    );
  }

  const { config, micStatus, lastResult } = snapshot;

  return (
    <main className="app-shell">
      <header className="top-header">
        <div>
          <h1 className="brand-title">voiscribe</h1>
          <p className="brand-subtitle">
            Windows Gemini 2단계 음성 입력 (전사 → 문장 교정)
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
              API 키가 없다면 Google AI Studio(aistudio.google.com)에서 발급한 뒤
              여기에 입력해 주세요. 키는 일반 설정 파일이 아닌 Windows 자격 증명
              관리자에 암호화되어 저장됩니다.
            </p>
          </div>
        )}

        <div className="privacy-box">
          <strong>데이터 전송 및 요금 티어 안내</strong>
          <ul>
            <li>
              녹음된 음성은 전사·교정을 위해 Google Gemini API로 전송되며, 로컬
              디스크에 오디오 파일을 남기지 않습니다.
            </li>
            <li>
              <strong>유료 티어(Tier 1 이상)</strong>: Google은 API 요청 데이터를
              모델 학습에 사용하지 않습니다.
            </li>
            <li>
              <strong>무료 티어</strong>: Google 약관상 제품 개선에 데이터가 활용될
              수 있으므로, 민감한 업무 내용은 유료 티어 사용을 권장합니다.
            </li>
          </ul>
        </div>
      </section>

      {/* Section 2: Model & Polish Mode */}
      <section className="card">
        <div className="card-header">
          <h2>교정 모델 &amp; 교정 모드</h2>
          <span className="muted-meta">음성 인식: gemini-transcribe-1 고정</span>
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
                  void persistConfig({ ...config, polisherModel: opt.id })
                }
              >
                <span className="option-title">{opt.title}</span>
                <span className="option-desc">{opt.desc}</span>
              </button>
            ))}
          </div>
        </div>

        <div className="field-group">
          <label className="field-label">교정 모드</label>
          <div className="segmented-grid two-col">
            {POLISH_MODES.map((m) => (
              <button
                key={m.id}
                type="button"
                className={`option-card ${config.polishMode === m.id ? "selected" : ""}`}
                onClick={() =>
                  void persistConfig({ ...config, polishMode: m.id })
                }
              >
                <span className="option-title">{m.label}</span>
                <span className="option-desc">{m.desc}</span>
              </button>
            ))}
          </div>
        </div>
      </section>

      {/* Section 3: Hotkey, Max Duration & Terminal Paste */}
      <section className="card">
        <div className="card-header">
          <h2>단축키 · 녹음 제한 · 붙여넣기</h2>
        </div>

        <div className="field-group">
          <label className="field-label">전역 녹음 토글 단축키</label>
          <HotkeyRecorder
            value={config.hotkey}
            warning={snapshot.hotkeyWarning}
            onChange={(hotkey) => void persistConfig({ ...config, hotkey })}
          />
        </div>

        <div className="field-group">
          <div className="slider-label-row">
            <label className="field-label" htmlFor="max-duration">
              최대 녹음 시간
            </label>
            <span className="duration-value">
              {config.maxRecordingSecs}초 ({Math.floor(config.maxRecordingSecs / 60)}분{" "}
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
                ...config,
                maxRecordingSecs: Number(e.target.value),
              })
            }
            className="range-slider"
          />
          <p className="hint-text">
            종료 10초 전 오버레이에 카운트다운을 표시한 뒤 자동으로 녹음을 마치고
            변환합니다.
          </p>
        </div>

        <div className="field-group">
          <label className="field-label">터미널 앱 붙여넣기 방식</label>
          <div className="segmented-grid three-col">
            {TERMINAL_PASTE_OPTIONS.map((opt) => (
              <button
                key={opt.id}
                type="button"
                className={`option-chip ${config.terminalPasteMode === opt.id ? "selected" : ""}`}
                onClick={() =>
                  void persistConfig({ ...config, terminalPasteMode: opt.id })
                }
              >
                {opt.label}
              </button>
            ))}
          </div>
        </div>
      </section>

      {/* Section 4: Latest Result Card */}
      <section className="card">
        <div className="card-header">
          <h2>최근 변환 결과</h2>
          {lastResult && (
            <span className="muted-meta">
              {new Date(lastResult.timestampIso).toLocaleTimeString("ko-KR")}
            </span>
          )}
        </div>

        {!lastResult ? (
          <p className="empty-state">
            아직 변환 기록이 없습니다. 단축키(<strong>{config.hotkey}</strong>)를
            눌러 음성 입력을 시작해 보세요.
          </p>
        ) : (
          <div className="result-block">
            <div className="metrics-grid">
              <div className="metric-tile">
                <span className="metric-label">소요 시간</span>
                <span className="metric-value">
                  {(lastResult.output.totalLatencyMs / 1000).toFixed(2)}초
                </span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">단어 / 글자</span>
                <span className="metric-value">
                  {lastResult.output.wordCount}단어 · {lastResult.output.charCount}자
                </span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">사용 토큰</span>
                <span className="metric-value">
                  {lastResult.output.totalTokens.toLocaleString()} tok
                </span>
              </div>
              <div className="metric-tile">
                <span className="metric-label">예상 비용</span>
                <span className="metric-value">
                  ${lastResult.output.cost.totalUsd.toFixed(5)} (₩
                  {lastResult.output.cost.totalKrw.toFixed(2)})
                </span>
              </div>
            </div>

            {lastResult.output.warning && (
              <div className="warning-banner">{lastResult.output.warning}</div>
            )}
            {lastResult.injection.notice && (
              <div className="info-banner">{lastResult.injection.notice}</div>
            )}

            <div className="result-text-box">{lastResult.output.finalText}</div>
          </div>
        )}
      </section>
    </main>
  );
}
