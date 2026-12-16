import type { UsageDashboardStats } from "../types";

interface UsageDashboardProps {
  stats: UsageDashboardStats;
  onResetStats: () => void;
}

function formatDuration(secs: number): string {
  const total = Math.max(0, Math.round(secs));
  const m = Math.floor(total / 60);
  const s = total % 60;
  if (m >= 60) {
    const h = Math.floor(m / 60);
    return `${h}시간 ${m % 60}분`;
  }
  return m > 0 ? `${m}분 ${s}초` : `${s}초`;
}

export function UsageDashboard({ stats, onResetStats }: UsageDashboardProps) {
  const { budget } = stats;
  const clampedPct = Math.min(100, Math.max(0, budget.percentUsed));
  const warnPos = Math.min(99, Math.max(10, budget.warnPercent));

  const monthTotalIn = stats.monthSttInputTokens + stats.monthPolishInputTokens;
  const monthTotalOut =
    stats.monthSttOutputTokens + stats.monthPolishOutputTokens;
  const totalAllIn = stats.totalSttInputTokens + stats.totalPolishInputTokens;
  const totalAllOut = stats.totalSttOutputTokens + stats.totalPolishOutputTokens;

  return (
    <section className="card dashboard-card">
      <div className="card-header">
        <div>
          <h2>사용량 대시보드 ({budget.monthKey})</h2>
          <span className="muted-meta">
            PC + Android 합산 · 호출 {stats.totalCalls.toLocaleString()}회 · 누적 녹음{" "}
            {formatDuration(stats.totalAudioDurationSec)} · 평균 지연{" "}
            {stats.avgLatencyMs.toLocaleString()}ms
          </span>
        </div>
        <button
          type="button"
          className="btn-ghost btn-sm"
          onClick={onResetStats}
          title="집계된 사용량 통계를 초기화합니다"
        >
          통계 초기화
        </button>
      </div>

      {budget.level === "exceeded" && budget.message && (
        <div className="toast error">{budget.message}</div>
      )}
      {budget.level === "warning" && budget.message && (
        <div className="warning-banner">{budget.message}</div>
      )}

      {/* Monthly Budget Progress Bar */}
      <div className="budget-bar-block">
        <div className="budget-bar-header">
          <span className="budget-title">
            월 예산 한도 (${budget.monthlySpentUsd.toFixed(4)} / $
            {budget.monthlyLimitUsd.toFixed(2)})
          </span>
          <span className="muted-meta">
            약 ₩{Math.round(budget.monthlySpentKrw).toLocaleString()} ·{" "}
            {budget.percentUsed.toFixed(1)}% (경고선 {budget.warnPercent}% = $
            {budget.warnThresholdUsd.toFixed(2)})
          </span>
        </div>
        <div className="budget-track">
          <div
            className={`budget-fill ${budget.level}`}
            style={{ width: `${clampedPct}%` }}
          />
          <div
            className="budget-warn-marker"
            style={{ left: `${warnPos}%` }}
            title={`경고 기준선: ${budget.warnPercent}% ($${budget.warnThresholdUsd.toFixed(2)})`}
          />
        </div>
      </div>

      {/* Summary Tiles */}
      <div className="metrics-grid">
        <div className="metric-tile">
          <span className="metric-label">오늘 받아쓴 단어</span>
          <span className="metric-value">
            {stats.todayWords.toLocaleString()}단어
          </span>
          <span className="metric-sub">
            {stats.todayChars.toLocaleString()}자
          </span>
        </div>
        <div className="metric-tile">
          <span className="metric-label">이번 달 단어 / 글자</span>
          <span className="metric-value">
            {stats.monthWords.toLocaleString()}단어
          </span>
          <span className="metric-sub">
            {stats.monthChars.toLocaleString()}자
          </span>
        </div>
        <div className="metric-tile">
          <span className="metric-label">전체 누적 단어</span>
          <span className="metric-value">
            {stats.totalWords.toLocaleString()}단어
          </span>
          <span className="metric-sub">
            {stats.totalChars.toLocaleString()}자
          </span>
        </div>
        <div className="metric-tile">
          <span className="metric-label">누적 예상 금액</span>
          <span className="metric-value">${stats.totalCostUsd.toFixed(4)}</span>
          <span className="metric-sub">
            약 ₩{Math.round(stats.totalCostKrw).toLocaleString()}
          </span>
        </div>
      </div>

      {/* Token Breakdown */}
      <div className="token-summary-row">
        <div className="token-box">
          <span className="metric-label">이번 달 토큰 (입력 / 출력)</span>
          <span className="token-val">
            합계 {monthTotalIn.toLocaleString()} / {monthTotalOut.toLocaleString()}
          </span>
          <span className="metric-sub">
            STT {stats.monthSttInputTokens.toLocaleString()}/
            {stats.monthSttOutputTokens.toLocaleString()} · 교정{" "}
            {stats.monthPolishInputTokens.toLocaleString()}/
            {stats.monthPolishOutputTokens.toLocaleString()}
          </span>
        </div>
        <div className="token-box">
          <span className="metric-label">전체 누적 토큰 (입력 / 출력)</span>
          <span className="token-val">
            합계 {totalAllIn.toLocaleString()} / {totalAllOut.toLocaleString()}
          </span>
          <span className="metric-sub">
            STT {stats.totalSttInputTokens.toLocaleString()}/
            {stats.totalSttOutputTokens.toLocaleString()} · 교정{" "}
            {stats.totalPolishInputTokens.toLocaleString()}/
            {stats.totalPolishOutputTokens.toLocaleString()}
          </span>
        </div>
      </div>
    </section>
  );
}
