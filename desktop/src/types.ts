export type PolisherModel = "gemini-3.8-flash" | "gemini-3.5-flash-lite";
export type PolishMode = "raw" | "light" | "coding" | "formal";
export type InputMethod = "direct_typing" | "clipboard_paste";
export type TerminalPasteMode = "ctrl_v" | "ctrl_shift_v" | "shift_insert";
export type TriggerMode = "toggle" | "push_to_talk" | "both";
export type DictionaryImportMode = "merge" | "overwrite";
export type BudgetLevel = "ok" | "warning" | "exceeded";

export interface AppRule {
  id: string;
  processName: string;
  titleContains?: string | null;
  polishMode?: PolishMode | null;
  pasteMode?: TerminalPasteMode | null;
}

export interface AppConfig {
  polisherModel: PolisherModel;
  polishMode: PolishMode;
  hotkey: string;
  triggerMode: TriggerMode;
  maxRecordingSecs: number;
  inputMethod: InputMethod;
  terminalPasteMode: TerminalPasteMode;
  appRulesEnabled: boolean;
  appRules: AppRule[];
  saveHistory: boolean;
  monthlyBudgetUsd: number;
  budgetWarnPercent: number;
  syncPort: number;
  syncHistory: boolean;
  allowRemoteQr: boolean;
  deviceId: string;
  vadAutoStopEnabled: boolean;
  vadSilenceSecs: number;
  selectedMicDevice: string | null;
}

export interface MicStatus {
  connected: boolean;
  deviceName: string | null;
}

export interface TokenUsage {
  inputTokens: number;
  outputTokens: number;
  totalTokens: number;
}

export interface CostBreakdown {
  sttUsd: number;
  polishUsd: number;
  totalUsd: number;
  totalKrw: number;
}

export interface DictationOutput {
  finalText: string;
  rawText: string;
  mode: PolishMode;
  polisherModel: PolisherModel;
  polisherFallback: boolean;
  warning: string | null;
  wordCount: number;
  charCount: number;
  sttUsage: TokenUsage;
  polishUsage: TokenUsage;
  totalTokens: number;
  cost: CostBreakdown;
  sttLatencyMs: number;
  polishLatencyMs: number;
  totalLatencyMs: number;
}

export interface InjectionOutcome {
  method: string;
  clipboardOnly: boolean;
  failed: boolean;
  notice: string | null;
  clipboardRestored: boolean;
}

export interface LastDictationSummary {
  output: DictationOutput;
  injection: InjectionOutcome;
  timestampIso: string;
}

export interface BudgetStatus {
  monthKey: string;
  monthlySpentUsd: number;
  monthlySpentKrw: number;
  monthlyLimitUsd: number;
  warnPercent: number;
  warnThresholdUsd: number;
  percentUsed: number;
  level: BudgetLevel;
  message: string | null;
}

export interface UsageDashboardStats {
  todayWords: number;
  todayChars: number;
  monthWords: number;
  monthChars: number;
  totalWords: number;
  totalChars: number;
  monthSttInputTokens: number;
  monthSttOutputTokens: number;
  monthPolishInputTokens: number;
  monthPolishOutputTokens: number;
  totalSttInputTokens: number;
  totalSttOutputTokens: number;
  totalPolishInputTokens: number;
  totalPolishOutputTokens: number;
  monthCostUsd: number;
  monthCostKrw: number;
  totalCostUsd: number;
  totalCostKrw: number;
  totalAudioDurationSec: number;
  totalCalls: number;
  avgLatencyMs: number;
  budget: BudgetStatus;
}

export interface AppSnapshot {
  config: AppConfig;
  configError: string | null;
  dashboardError: string | null;
  apiKeyConfigured: boolean;
  apiKeyMasked: string | null;
  micStatus: MicStatus;
  isRecording: boolean;
  hotkeyWarning: string | null;
  lastResult: LastDictationSummary | null;
  dashboard: UsageDashboardStats;
}

export interface ConfigUpdateResponse {
  config: AppConfig;
  hotkeyWarning: string | null;
}

export interface DictionaryEntry {
  id: string;
  term: string;
  aliases: string[];
  category?: string | null;
  note?: string | null;
  updatedAt: string;
  deletedAt?: string | null;
}

export interface DictionaryUpsertInput {
  id: string | null;
  term: string;
  aliases: string[];
  category: string | null;
  note: string | null;
}

export interface DictionaryMergeReport {
  inserted: number;
  updated: number;
  skipped: number;
  totalActive: number;
}

export interface HistoryItem {
  eventId: string;
  deviceId: string;
  createdAt: string;
  platform: string;
  targetApp?: string | null;
  mode: string;
  model: string;
  rawText: string;
  polishedText: string;
  wordCount: number;
  charCount: number;
  sttInputTokens: number;
  sttOutputTokens: number;
  polishInputTokens: number;
  polishOutputTokens: number;
  estimatedCostUsd: number;
  estimatedCostKrw: number;
  totalLatencyMs: number;
  status: string;
}

export interface TailscaleStatus {
  connected: boolean;
  tailscaleIp: string | null;
  hostName: string | null;
  dnsName: string | null;
  detail: string;
}

export interface SyncStatusInfo {
  serverRunning: boolean;
  port: number;
  lastError: string | null;
  tokenMasked: string | null;
  tailscale: TailscaleStatus;
  deviceId: string;
  lastSyncedAt: string | null;
}

export type OverlayPhase =
  | "hidden"
  | "recording"
  | "transcribing"
  | "polishing"
  | "done"
  | "error";

export interface OverlayStatePayload {
  phase: OverlayPhase;
  message: string;
  rms: number;
  elapsedSecs: number;
  remainingSecs: number;
  countdownActive: boolean;
}
