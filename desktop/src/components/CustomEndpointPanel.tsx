import { useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import type { ApiKeyStatus } from "../types";

interface CustomEndpointPanelProps {
  baseUrl: string;
  model: string;
  keyStatus: ApiKeyStatus;
  keyInput: string;
  onBaseUrlChange: (baseUrl: string) => void;
  onKeyInputChange: (key: string) => void;
  /** Saves the address and the typed key, if any. Rejects when the address breaks the URL policy. */
  onSaveConnection: (baseUrl: string) => Promise<void>;
  onSaveModel: (model: string) => Promise<void>;
  onDeleteKey: () => Promise<void>;
}

export function CustomEndpointPanel({
  baseUrl,
  model,
  keyStatus,
  keyInput,
  onBaseUrlChange,
  onKeyInputChange,
  onSaveConnection,
  onSaveModel,
  onDeleteKey,
}: CustomEndpointPanelProps) {
  const [busy, setBusy] = useState(false);
  const [models, setModels] = useState<string[]>([]);
  const [status, setStatus] = useState<{ text: string; error: boolean } | null>(
    null,
  );
  const [manualEntry, setManualEntry] = useState(false);
  const [manualModel, setManualModel] = useState(model);

  const run = async (action: () => Promise<string>) => {
    setBusy(true);
    setStatus(null);
    try {
      setStatus({ text: await action(), error: false });
    } catch (err) {
      setStatus({
        text: err instanceof Error ? err.message : String(err),
        error: true,
      });
    } finally {
      setBusy(false);
    }
  };

  const normalizedUrl = baseUrl.trim().replace(/\/+$/, "");

  const saveModel = (next: string, manual = false) =>
    run(async () => {
      if (manual || keyInput.trim()) await onSaveConnection(normalizedUrl);
      await onSaveModel(next);
      setManualModel(next);
      return `교정 모델을 저장했습니다: ${next}`;
    });

  const testConnection = () =>
    run(async () => {
      setModels([]);
      await onSaveConnection(normalizedUrl);
      const found = await invoke<string[]>("list_custom_models", {
        baseUrl: normalizedUrl,
      });
      setModels(found);
      if (found.length === 0) {
        return "연결됐지만 사용할 수 있는 모델이 없습니다. 서버에 모델을 설치하거나 모델명을 직접 입력해 주세요.";
      }
      if (!model.trim()) {
        await onSaveModel(found[0]);
        setManualModel(found[0]);
        return `연결 성공 · 모델 ${found.length}개. 첫 번째 모델(${found[0]})을 선택했습니다.`;
      }
      return found.includes(model)
        ? `연결 성공 · 모델 ${found.length}개를 불러왔습니다.`
        : `연결 성공 · 모델 ${found.length}개. 저장된 모델이 목록에 없으니 다시 선택해 주세요.`;
    });

  return (
    <div className="stack">
      <div className="field-row">
        <label htmlFor="custom-base-url">Base URL</label>
        <input
          id="custom-base-url"
          type="text"
          placeholder="http://localhost:11434/v1"
          value={baseUrl}
          disabled={busy}
          onChange={(e) => {
            setModels([]);
            setStatus(null);
            onBaseUrlChange(e.target.value);
          }}
        />
        <span className="hint">
          외부 서버는 <code>https://</code>만 허용되며, 로컬(
          <code>localhost</code>, <code>127.0.0.1</code>) 및 Tailscale 서버는
          HTTP를 허용합니다. 경로를 생략하면 /v1을 사용합니다.
        </span>
      </div>
      <div className="field-row">
        <label htmlFor="custom-api-key">
          API 키 (선택 · Ollama 등 로컬 서버는 비워도 됨)
        </label>
        <div className="inline-row">
          <input
            id="custom-api-key"
            type="password"
            placeholder={
              keyStatus.configured
                ? (keyStatus.masked ?? "•••••••• (저장됨)")
                : "비워 두면 키 없이 요청합니다"
            }
            value={keyInput}
            disabled={busy}
            onChange={(e) => onKeyInputChange(e.target.value)}
          />
          {keyStatus.configured && (
            <button
              type="button"
              className="btn-danger"
              disabled={busy}
              onClick={() => void onDeleteKey()}
            >
              키 삭제
            </button>
          )}
        </div>
      </div>
      <div className="inline-row">
        <button
          type="button"
          className="btn-primary"
          disabled={busy || !normalizedUrl}
          onClick={() => void testConnection()}
        >
          {busy ? "처리 중…" : "연결 테스트 · 모델 불러오기"}
        </button>
        <button
          type="button"
          className="btn-secondary"
          disabled={busy || (!normalizedUrl && !!keyInput.trim())}
          onClick={() =>
            void run(async () => {
              await onSaveConnection(normalizedUrl);
              return "커스텀 서버 설정을 저장했습니다.";
            })
          }
        >
          저장만 하기
        </button>
      </div>
      {status && (
        <span className={status.error ? "error-text" : "hint"} role="status">
          {status.text}
        </span>
      )}

      <div className="field-row">
        <label htmlFor="custom-model">교정 모델 (선택하면 바로 저장)</label>
        <select
          id="custom-model"
          value={model}
          disabled={busy || models.length === 0}
          onChange={(e) => void saveModel(e.target.value)}
        >
          {!models.includes(model) && (
            <option value={model} disabled>
              {model || "연결 테스트 후 모델을 선택하세요"}
            </option>
          )}
          {models.map((id) => (
            <option key={id} value={id}>
              {id}
            </option>
          ))}
        </select>
        <button
          type="button"
          className="btn-link"
          onClick={() => setManualEntry(!manualEntry)}
        >
          {manualEntry
            ? "직접 입력 닫기"
            : "목록에 없나요? 모델명 직접 입력"}
        </button>
        {manualEntry && (
          <div className="inline-row">
            <input
              type="text"
              aria-label="모델명 직접 입력"
              placeholder="qwen3:8b"
              value={manualModel}
              disabled={busy}
              onChange={(e) => setManualModel(e.target.value)}
            />
            <button
              type="button"
              className="btn-secondary"
              disabled={busy || !normalizedUrl || !manualModel.trim()}
              onClick={() => void saveModel(manualModel.trim(), true)}
            >
              서버 설정과 모델명 저장
            </button>
          </div>
        )}
      </div>
    </div>
  );
}
