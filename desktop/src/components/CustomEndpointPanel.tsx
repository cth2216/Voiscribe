import { useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import type { AppConfig, CustomEndpoint } from "../types";

interface CustomEndpointPanelProps {
  endpoints: CustomEndpoint[];
  maskedKeys: Record<string, string>;
  /** Called after every change with the saved config, or without one when only a key was deleted. */
  onConfigChanged: (config?: AppConfig) => Promise<void>;
}

const NEW_ENDPOINT: CustomEndpoint = {
  id: "",
  name: "",
  baseUrl: "",
  model: "",
};

function errorText(err: unknown): string {
  return err instanceof Error ? err.message : String(err);
}

export function CustomEndpointPanel({
  endpoints,
  maskedKeys,
  onConfigChanged,
}: CustomEndpointPanelProps) {
  const [editing, setEditing] = useState<CustomEndpoint | null>(null);
  const [notice, setNotice] = useState<string | null>(null);

  const deleteEndpoint = async (endpoint: CustomEndpoint) => {
    if (
      !window.confirm(
        `'${endpoint.name}' 엔드포인트와 저장된 API 키를 삭제하시겠습니까?`,
      )
    ) {
      return;
    }
    try {
      const config = await invoke<AppConfig>("delete_custom_endpoint", {
        id: endpoint.id,
      });
      if (editing?.id === endpoint.id) setEditing(null);
      setNotice(`'${endpoint.name}' 엔드포인트를 삭제했습니다.`);
      await onConfigChanged(config);
    } catch (err) {
      setNotice(errorText(err));
    }
  };

  const form = editing && (
    <EndpointForm
      key={editing.id}
      initial={editing}
      maskedKey={maskedKeys[editing.id]}
      onConfigChanged={onConfigChanged}
      onSaved={(name) => {
        setEditing(null);
        setNotice(`'${name}' 엔드포인트를 저장했습니다.`);
      }}
      onCancel={() => setEditing(null)}
    />
  );

  return (
    <div className="stack">
      <h3>커스텀 엔드포인트 (OpenAI 호환)</h3>
      <span className="hint">
        문장 교정에 쓸 Ollama, OpenRouter 등의 서버를 이름을 붙여 여러 개
        등록할 수 있습니다.
      </span>
      {endpoints.map((endpoint) => (
        <div key={endpoint.id} className="api-card">
          <div className="api-card-head">
            <strong>{endpoint.name}</strong>
            <span
              className={`badge ${maskedKeys[endpoint.id] ? "ok" : "warn"}`}
            >
              {maskedKeys[endpoint.id] ? "키 저장됨" : "키 없음"}
            </span>
          </div>
          <span className="hint">{endpoint.baseUrl}</span>
          <span className="hint">모델: {endpoint.model || "미설정"}</span>
          <div className="inline-row">
            <button
              type="button"
              className="btn-secondary"
              aria-label={`${endpoint.name} 수정`}
              onClick={() => {
                setNotice(null);
                setEditing(endpoint);
              }}
            >
              수정
            </button>
            <button
              type="button"
              className="btn-danger"
              aria-label={`${endpoint.name} 삭제`}
              onClick={() => void deleteEndpoint(endpoint)}
            >
              삭제
            </button>
          </div>
          {editing?.id === endpoint.id && form}
        </div>
      ))}
      {notice && (
        <span className="hint" role="status">
          {notice}
        </span>
      )}
      {editing && !editing.id ? (
        <div className="api-card">{form}</div>
      ) : (
        <button
          type="button"
          className="btn-secondary"
          onClick={() => {
            setNotice(null);
            setEditing(NEW_ENDPOINT);
          }}
        >
          + 커스텀 엔드포인트 추가
        </button>
      )}
    </div>
  );
}

interface EndpointFormProps {
  initial: CustomEndpoint;
  maskedKey: string | undefined;
  onConfigChanged: (config?: AppConfig) => Promise<void>;
  onSaved: (name: string) => void;
  onCancel: () => void;
}

function EndpointForm({
  initial,
  maskedKey,
  onConfigChanged,
  onSaved,
  onCancel,
}: EndpointFormProps) {
  const [name, setName] = useState(initial.name);
  const [baseUrl, setBaseUrl] = useState(initial.baseUrl);
  const [apiKey, setApiKey] = useState("");
  const [model, setModel] = useState(initial.model);
  const [models, setModels] = useState<string[]>([]);
  const [manualEntry, setManualEntry] = useState(false);
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<{ text: string; error: boolean } | null>(
    null,
  );

  const run = async (action: () => Promise<string | null>) => {
    setBusy(true);
    setStatus(null);
    try {
      const text = await action();
      setStatus(text ? { text, error: false } : null);
    } catch (err) {
      setStatus({ text: errorText(err), error: true });
    } finally {
      setBusy(false);
    }
  };

  const testConnection = () =>
    run(async () => {
      setModels([]);
      const found = await invoke<string[]>("list_custom_models", {
        id: initial.id || null,
        baseUrl,
        apiKey,
      });
      setModels(found);
      return found.length === 0
        ? "연결됐지만 사용할 수 있는 모델이 없습니다. 서버에 모델을 설치하거나 모델명을 직접 입력해 주세요."
        : `연결 성공 · 모델 ${found.length}개. 아래에서 모델을 선택한 뒤 저장해 주세요.`;
    });

  const save = () =>
    run(async () => {
      const config = await invoke<AppConfig>("save_custom_endpoint", {
        endpoint: { id: initial.id, name, baseUrl, model },
        apiKey,
      });
      await onConfigChanged(config);
      onSaved(name.trim());
      return null;
    });

  const deleteKey = () =>
    run(async () => {
      await invoke("delete_custom_endpoint_key", { id: initial.id });
      setApiKey("");
      setModels([]);
      await onConfigChanged();
      return "API 키를 삭제했습니다.";
    });

  return (
    <div className="stack">
      <div className="field-row">
        <label htmlFor="custom-name">이름</label>
        <input
          id="custom-name"
          type="text"
          placeholder="내 Ollama"
          maxLength={60}
          value={name}
          disabled={busy}
          onChange={(e) => setName(e.target.value)}
        />
      </div>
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
            setApiKey("");
            setBaseUrl(e.target.value);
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
            placeholder={maskedKey ?? "비워 두면 키 없이 요청합니다"}
            value={apiKey}
            disabled={busy}
            onChange={(e) => {
              setModels([]);
              setStatus(null);
              setApiKey(e.target.value);
            }}
          />
          {maskedKey && (
            <button
              type="button"
              className="btn-danger"
              disabled={busy}
              onClick={() => void deleteKey()}
            >
              키 삭제
            </button>
          )}
        </div>
      </div>
      <button
        type="button"
        className="btn-secondary"
        disabled={busy || !baseUrl.trim()}
        onClick={() => void testConnection()}
      >
        {busy ? "처리 중…" : "연결 테스트 · 모델 불러오기"}
      </button>

      <div className="field-row">
        <label htmlFor="custom-model">교정 모델</label>
        <select
          id="custom-model"
          value={model}
          disabled={busy || models.length === 0}
          onChange={(e) => setModel(e.target.value)}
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
          <input
            type="text"
            aria-label="모델명 직접 입력"
            placeholder="qwen3:8b"
            value={model}
            disabled={busy}
            onChange={(e) => setModel(e.target.value)}
          />
        )}
      </div>
      {status && (
        <span className={status.error ? "error-text" : "hint"} role="status">
          {status.text}
        </span>
      )}
      <div className="inline-row">
        <button
          type="button"
          className="btn-primary"
          disabled={busy || !name.trim() || !baseUrl.trim() || !model.trim()}
          onClick={() => void save()}
        >
          저장
        </button>
        <button
          type="button"
          className="btn-secondary"
          disabled={busy}
          onClick={onCancel}
        >
          취소
        </button>
      </div>
    </div>
  );
}
