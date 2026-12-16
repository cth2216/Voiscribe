import { useState } from "react";
import type { HistoryItem } from "../types";

interface HistoryPanelProps {
  items: HistoryItem[];
  saveHistory: boolean;
  onToggleSaveHistory: (enabled: boolean) => void;
  onCopyText: (text: string) => void;
  onDeleteItem: (eventId: string) => void;
  onClearAll: () => void;
}

export function HistoryPanel({
  items,
  saveHistory,
  onToggleSaveHistory,
  onCopyText,
  onDeleteItem,
  onClearAll,
}: HistoryPanelProps) {
  const [showRawById, setShowRawById] = useState<Record<string, boolean>>({});
  const [query, setQuery] = useState("");

  const filtered = items.filter((item) => {
    const q = query.trim().toLowerCase();
    if (!q) return true;
    return (
      item.polishedText.toLowerCase().includes(q) ||
      item.rawText.toLowerCase().includes(q) ||
      (item.targetApp ?? "").toLowerCase().includes(q)
    );
  });

  return (
    <section className="card">
      <div className="card-header">
        <div>
          <h2>로컬 입력 기록 (최근 {items.length} / 200건)</h2>
          <span className="muted-meta">
            텍스트와 메타데이터만 저장하며 음성 파일은 절대 저장하지 않습니다.
          </span>
        </div>
        <div className="inline-actions">
          <label className="toggle-label">
            <input
              type="checkbox"
              checked={saveHistory}
              onChange={(e) => onToggleSaveHistory(e.target.checked)}
            />
            <span>기록 저장</span>
          </label>
          {items.length > 0 && (
            <button
              type="button"
              className="btn-danger btn-sm"
              onClick={onClearAll}
            >
              전체 삭제
            </button>
          )}
        </div>
      </div>

      {!saveHistory && (
        <div className="info-banner">
          기록 저장이 꺼져 있어 새 문장은 저장되지 않습니다. 대시보드와 월 예산
          한도($10 하드 캡)를 위한 익명 사용량 통계(단어 수·토큰·금액)는 계속
          집계됩니다.
        </div>
      )}

      <input
        type="text"
        className="text-input"
        placeholder="기록 검색 (문장 또는 앱 이름)..."
        value={query}
        onChange={(e) => setQuery(e.target.value)}
      />

      {filtered.length === 0 ? (
        <p className="empty-state">
          {items.length === 0
            ? "저장된 입력 기록이 없습니다."
            : "검색 결과가 없습니다."}
        </p>
      ) : (
        <div className="list-stack">
          {filtered.map((item) => {
            const showingRaw = Boolean(showRawById[item.eventId]);
            const displayText = showingRaw ? item.rawText : item.polishedText;
            const inTok = item.sttInputTokens + item.polishInputTokens;
            const outTok = item.sttOutputTokens + item.polishOutputTokens;

            return (
              <article key={item.eventId} className="history-item">
                <div className="history-meta-row">
                  <div className="history-tags">
                    <span className="chip">{item.platform}</span>
                    <span className="chip">{item.mode}</span>
                    {item.targetApp && (
                      <span className="chip">{item.targetApp}</span>
                    )}
                    <span className="muted-meta">
                      {new Date(item.createdAt).toLocaleString("ko-KR")}
                    </span>
                  </div>
                  <div className="inline-actions">
                    <button
                      type="button"
                      className="btn-ghost btn-xs"
                      onClick={() =>
                        setShowRawById((prev) => ({
                          ...prev,
                          [item.eventId]: !prev[item.eventId],
                        }))
                      }
                    >
                      {showingRaw ? "교정문 보기" : "원문 보기"}
                    </button>
                    <button
                      type="button"
                      className="btn-primary btn-xs"
                      onClick={() => onCopyText(displayText)}
                    >
                      복사
                    </button>
                    <button
                      type="button"
                      className="btn-danger btn-xs"
                      onClick={() => onDeleteItem(item.eventId)}
                    >
                      삭제
                    </button>
                  </div>
                </div>

                <div className="history-text">{displayText}</div>

                <div className="history-stats-row">
                  <span>
                    {item.wordCount}단어 · {item.charCount}자
                  </span>
                  <span>
                    토큰 {inTok.toLocaleString()} in / {outTok.toLocaleString()} out
                  </span>
                  <span>
                    ${item.estimatedCostUsd.toFixed(5)} (₩
                    {item.estimatedCostKrw.toFixed(2)})
                  </span>
                  <span>{(item.totalLatencyMs / 1000).toFixed(2)}초</span>
                </div>
              </article>
            );
          })}
        </div>
      )}
    </section>
  );
}
