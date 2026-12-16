export type PolisherModel = "gemini-3.8-flash" | "gemini-3.5-flash-lite";
export type PolishMode = "raw" | "light" | "coding" | "formal";
export type TerminalPasteMode = "ctrl_v" | "ctrl_shift_v" | "shift_insert";

export interface AppConfig {
  polisherModel: PolisherModel;
  polishMode: PolishMode;
  hotkey: string;
  maxRecordingSecs: number;
  terminalPasteMode: TerminalPasteMode;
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

export interface AppSnapshot {
  config: AppConfig;
  apiKeyConfigured: boolean;
  apiKeyMasked: string | null;
  micStatus: MicStatus;
  isRecording: boolean;
  hotkeyWarning: string | null;
  lastResult: LastDictationSummary | null;
}

export interface ConfigUpdateResponse {
  config: AppConfig;
  hotkeyWarning: string | null;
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
