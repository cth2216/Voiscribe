import { useRef, useState, type ChangeEvent } from "react";
import type {
  DictionaryEntry,
  DictionaryImportMode,
  DictionaryUpsertInput,
} from "../types";

interface DictionaryPanelProps {
  entries: DictionaryEntry[];
  onUpsert: (input: DictionaryUpsertInput) => Promise<void>;
  onDelete: (id: string) => Promise<void>;
  onExportJson: () => Promise<void>;
  onImportJson: (jsonText: string, mode: DictionaryImportMode) => Promise<void>;
}

const CATEGORIES = [
  { id: "dev", label: "개발 (dev)" },
  { id: "app", label: "앱 (app)" },
  { id: "person", label: "인명 (person)" },
  { id: "school", label: "학교 (school)" },
  { id: "research", label: "연구 (research)" },
  { id: "other", label: "기타 (other)" },
];

export function DictionaryPanel({
  entries,
  onUpsert,
  onDelete,
  onExportJson,
  onImportJson,
}: DictionaryPanelProps) {
  const [editingId, setEditingId] = useState<string | null>(null);
  const [term, setTerm] = useState("");
  const [aliasesRaw, setAliasesRaw] = useState("");
  const [category, setCategory] = useState("dev");
  const [note, setNote] = useState("");
  const [search, setSearch] = useState("");
  const [importMode, setImportMode] = useState<DictionaryImportMode>("merge");
  const [submitting, setSubmitting] = useState(false);
  const [importError, setImportError] = useState<string | null>(null);
  const fileInputRef = useRef<HTMLInputElement | null>(null);

  const MAX_DICTIONARY_FILE_BYTES = 2 * 1024 * 1024; // 2 MiB

  const resetForm = () => {
    setEditingId(null);
    setTerm("");
    setAliasesRaw("");
    setCategory("dev");
    setNote("");
  };

  const handleSubmit = async () => {
    if (!term.trim()) return;
    setSubmitting(true);
    try {
      const aliases = aliasesRaw
        .split(",")
        .map((s) => s.trim())
        .filter(Boolean);
      await onUpsert({
        id: editingId,
        term: term.trim(),
        aliases,
        category: category || null,
        note: note.trim() || null,
      });
      resetForm();
    } finally {
      setSubmitting(false);
    }
  };

  const handleStartEdit = (entry: DictionaryEntry) => {
    setEditingId(entry.id);
    setTerm(entry.term);
    setAliasesRaw(entry.aliases.join(", "));
    setCategory(entry.category ?? "other");
    setNote(entry.note ?? "");
  };

  const handleFileChange = async (e: ChangeEvent<HTMLInputElement>) => {
    const file = e.target.files?.[0];
    if (!file) return;
    setImportError(null);
    try {
      if (file.size > MAX_DICTIONARY_FILE_BYTES) {
        setImportError("사전 JSON 파일 크기는 최대 2MiB까지 허용됩니다.");
        return;
      }
      const text = await file.text();
      await onImportJson(text, importMode);
    } finally {
      if (fileInputRef.current) {
        fileInputRef.current.value = "";
      }
    }
  };

  const filtered = entries.filter((entry) => {
    const q = search.trim().toLowerCase();
    if (!q) return true;
    return (
      entry.term.toLowerCase().includes(q) ||
      entry.aliases.some((a) => a.toLowerCase().includes(q)) ||
      (entry.note ?? "").toLowerCase().includes(q)
    );
  });

  return (
    <section className="card">
      <div className="card-header">
        <div>
          <h2>개인 사전 ({entries.length}개 등록)</h2>
          <span className="muted-meta">
            등록된 용어는 Gemini STT 음성 바이어싱(최대 1,000개)과 2단계 교정
            프롬프트에 자동 반영됩니다.
          </span>
        </div>
        <div className="inline-actions">
          <button
            type="button"
            className="btn-ghost btn-sm"
            onClick={() => void onExportJson()}
          >
            JSON 내보내기
          </button>
          <select
            className="select-input"
            value={importMode}
            onChange={(e) =>
              setImportMode(e.target.value as DictionaryImportMode)
            }
            aria-label="가져오기 방식"
          >
            <option value="merge">가져오기: 병합</option>
            <option value="overwrite">가져오기: 덮어쓰기</option>
          </select>
          <button
            type="button"
            className="btn-primary btn-sm"
            onClick={() => fileInputRef.current?.click()}
          >
            JSON 가져오기
          </button>
          <input
            ref={fileInputRef}
            type="file"
            accept=".json,application/json"
            style={{ display: "none" }}
            onChange={(e) => void handleFileChange(e)}
          />
        </div>
      </div>

      {/* Add / Edit Form */}
      {importError && <div className="toast error">{importError}</div>}
      <div className="form-panel">
        <div className="form-grid">
          <input
            type="text"
            className="text-input"
            placeholder="표준 용어 (예: voiscribe, Antigravity)"
            value={term}
            onChange={(e) => setTerm(e.target.value)}
          />
          <select
            className="select-input"
            value={category}
            onChange={(e) => setCategory(e.target.value)}
          >
            {CATEGORIES.map((c) => (
              <option key={c.id} value={c.id}>
                {c.label}
              </option>
            ))}
          </select>
        </div>
        <input
          type="text"
          className="text-input"
          placeholder="발음·별칭 (쉼표로 구분, 예: 보이스크라이브, 보이스 스크라이브)"
          value={aliasesRaw}
          onChange={(e) => setAliasesRaw(e.target.value)}
        />
        <div className="key-input-row">
          <input
            type="text"
            className="text-input"
            placeholder="표기 메모 (선택, 예: 소문자 영어 유지)"
            value={note}
            onChange={(e) => setNote(e.target.value)}
          />
          <button
            type="button"
            className="btn-primary"
            disabled={submitting || !term.trim()}
            onClick={() => void handleSubmit()}
          >
            {editingId ? "수정 저장" : "용어 추가"}
          </button>
          {editingId && (
            <button type="button" className="btn-ghost" onClick={resetForm}>
              취소
            </button>
          )}
        </div>
      </div>

      <input
        type="text"
        className="text-input"
        placeholder="사전 검색..."
        value={search}
        onChange={(e) => setSearch(e.target.value)}
      />

      {filtered.length === 0 ? (
        <p className="empty-state">등록된 개인 사전 항목이 없습니다.</p>
      ) : (
        <div className="list-stack">
          {filtered.map((entry) => (
            <div key={entry.id} className="dict-item">
              <div className="dict-main">
                <div className="dict-title-row">
                  <strong>{entry.term}</strong>
                  {entry.category && (
                    <span className="chip">{entry.category}</span>
                  )}
                </div>
                {entry.aliases.length > 0 && (
                  <div className="muted-meta">
                    별칭: {entry.aliases.join(", ")}
                  </div>
                )}
                {entry.note && (
                  <div className="muted-meta">메모: {entry.note}</div>
                )}
              </div>
              <div className="inline-actions">
                <button
                  type="button"
                  className="btn-ghost btn-xs"
                  onClick={() => handleStartEdit(entry)}
                >
                  편집
                </button>
                <button
                  type="button"
                  className="btn-danger btn-xs"
                  onClick={() => void onDelete(entry.id)}
                >
                  삭제
                </button>
              </div>
            </div>
          ))}
        </div>
      )}
    </section>
  );
}
