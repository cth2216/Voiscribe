import { useState } from "react";
import type { AppRule, PolishMode, TerminalPasteMode } from "../types";

interface AppRulesPanelProps {
  enabled: boolean;
  rules: AppRule[];
  onToggleEnabled: (enabled: boolean) => void;
  onChangeRules: (nextRules: AppRule[]) => void;
}

export function AppRulesPanel({
  enabled,
  rules,
  onToggleEnabled,
  onChangeRules,
}: AppRulesPanelProps) {
  const [procName, setProcName] = useState("");
  const [titleContains, setTitleContains] = useState("");
  const [polishMode, setPolishMode] = useState<string>("coding");
  const [pasteMode, setPasteMode] = useState<string>("");

  const handleAddRule = () => {
    const trimmed = procName.trim();
    if (!trimmed) return;
    const nextRule: AppRule = {
      id: `custom-${Date.now()}`,
      processName: trimmed,
      titleContains: titleContains.trim() || null,
      polishMode: (polishMode || null) as PolishMode | null,
      pasteMode: (pasteMode || null) as TerminalPasteMode | null,
    };
    onChangeRules([...rules, nextRule]);
    setProcName("");
    setTitleContains("");
  };

  const handleDelete = (id: string) => {
    onChangeRules(rules.filter((r) => r.id !== id));
  };

  const handlePasteChange = (id: string, nextPaste: string) => {
    onChangeRules(
      rules.map((r) =>
        r.id === id
          ? {
              ...r,
              pasteMode: (nextPaste || null) as TerminalPasteMode | null,
            }
          : r,
      ),
    );
  };

  const handleModeChange = (id: string, nextMode: string) => {
    onChangeRules(
      rules.map((r) =>
        r.id === id
          ? {
              ...r,
              polishMode: (nextMode || null) as PolishMode | null,
            }
          : r,
      ),
    );
  };

  return (
    <section className="card">
      <div className="card-header">
        <div>
          <h2>앱별 자동 모드 전환 &amp; 터미널 붙여넣기 규칙</h2>
          <span className="muted-meta">
            기본 OFF — 꺼두면 앱별 교정 모드와 앱별 붙여넣기 오버라이드가 모두
            비활성화되며, 위 기본 설정만 적용됩니다.
          </span>
        </div>
        <label className="toggle-label">
          <input
            type="checkbox"
            checked={enabled}
            onChange={(e) => onToggleEnabled(e.target.checked)}
          />
          <span>{enabled ? "자동 전환 ON" : "자동 전환 OFF"}</span>
        </label>
      </div>

      <div className="form-panel">
        <div className="form-grid four-col-form">
          <input
            type="text"
            className="text-input"
            placeholder="프로세스명 (예: Code.exe)"
            value={procName}
            onChange={(e) => setProcName(e.target.value)}
          />
          <input
            type="text"
            className="text-input"
            placeholder="창 제목 포함 (선택, 예: Gmail)"
            value={titleContains}
            onChange={(e) => setTitleContains(e.target.value)}
          />
          <select
            className="select-input"
            value={polishMode}
            onChange={(e) => setPolishMode(e.target.value)}
          >
            <option value="">교정 모드: 변경 안 함</option>
            <option value="raw">원문 그대로</option>
            <option value="auto">자동 (스마트 교정)</option>
            <option value="light">가볍게 다듬기</option>
            <option value="coding">코딩 지시문</option>
            <option value="formal">이메일·문서체</option>
          </select>
          <select
            className="select-input"
            value={pasteMode}
            onChange={(e) => setPasteMode(e.target.value)}
          >
            <option value="">붙여넣기: 기본</option>
            <option value="ctrl_v">Ctrl+V</option>
            <option value="ctrl_shift_v">Ctrl+Shift+V</option>
            <option value="shift_insert">Shift+Insert</option>
          </select>
        </div>
        <div>
          <button
            type="button"
            className="btn-primary btn-sm"
            disabled={!procName.trim()}
            onClick={handleAddRule}
          >
            규칙 추가
          </button>
        </div>
      </div>

      <div className="rules-list">
        {rules.map((rule) => (
          <div key={rule.id} className="rule-row">
            <div className="rule-target">
              <strong>{rule.processName}</strong>
              {rule.titleContains && (
                <span className="chip">제목: {rule.titleContains}</span>
              )}
            </div>
            <div className="inline-actions">
              <select
                className="select-input select-sm"
                value={rule.polishMode ?? ""}
                onChange={(e) => handleModeChange(rule.id, e.target.value)}
              >
                <option value="">모드 유지</option>
                <option value="raw">raw</option>
                <option value="auto">auto</option>
                <option value="light">light</option>
                <option value="coding">coding</option>
                <option value="formal">formal</option>
              </select>
              <select
                className="select-input select-sm"
                value={rule.pasteMode ?? ""}
                onChange={(e) => handlePasteChange(rule.id, e.target.value)}
              >
                <option value="">기본 붙여넣기</option>
                <option value="ctrl_v">Ctrl+V</option>
                <option value="ctrl_shift_v">Ctrl+Shift+V</option>
                <option value="shift_insert">Shift+Insert</option>
              </select>
              <button
                type="button"
                className="btn-danger btn-xs"
                onClick={() => handleDelete(rule.id)}
              >
                삭제
              </button>
            </div>
          </div>
        ))}
      </div>
    </section>
  );
}
