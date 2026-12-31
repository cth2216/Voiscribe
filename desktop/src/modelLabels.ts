import type {
  AppConfig,
  CredentialSlot,
  CustomEndpoint,
  LocalModelInfo,
  PolishMode,
  PolisherModel,
  SttApiModel,
} from "./types";

export type SttApiProviderId = "groq" | "openai" | "gemini";
export type PolisherProviderId = "gemini" | "openai" | "anthropic" | "custom";

export const DEFAULT_LOCAL_MODEL_ID = "tinyasr-ko";

export function formatBytesMb(bytes: number): string {
  const mb = bytes / 1_000_000;
  return mb >= 100 ? `${Math.round(mb)} MB` : `${mb.toFixed(1)} MB`;
}

export function localModelShortNote(modelId: string): string {
  switch (modelId) {
    case "tinyasr-ko":
      return "추천 · 초경량·초고속 한국어 전용 (자동 문장부호)";
    case "whisper-small-q5":
      return "영한 혼용 균형형 · CPU 환경에서는 TinyASR보다 느릴 수 있음";
    case "whisper-large-v3-turbo-q5":
      return "고정확도, 저사양 PC CPU에서는 느릴 수 있음";
    default:
      return "";
  }
}

export function localModelDisplayName(
  modelId: string,
  models?: LocalModelInfo[],
): string {
  const found = models?.find((m) => m.id === modelId);
  if (found) return found.displayName;
  switch (modelId) {
    case "tinyasr-ko":
      return "TinyASR 한국어";
    case "whisper-small-q5":
      return "Whisper Small (Q5)";
    case "whisper-large-v3-turbo-q5":
      return "Whisper Large v3 Turbo (Q5)";
    default:
      return modelId;
  }
}

export function sttApiProviderOf(model: SttApiModel): SttApiProviderId {
  if (model.startsWith("groq/")) return "groq";
  if (model.startsWith("openai/")) return "openai";
  return "gemini";
}

export function sttApiCredentialSlot(model: SttApiModel): CredentialSlot {
  const provider = sttApiProviderOf(model);
  return provider;
}

export function formatSttSummary(
  cfg: AppConfig,
  models?: LocalModelInfo[],
): string {
  if (cfg.sttBackend === "local") {
    return `로컬 · ${localModelDisplayName(cfg.localModelId, models)}`;
  }
  switch (cfg.sttApiModel) {
    case "groq/whisper-large-v3-turbo":
      return "Groq · whisper-large-v3-turbo";
    case "openai/gpt-transcribe":
      return "OpenAI · gpt-transcribe";
    case "openai/gpt-4o-mini-transcribe":
      return "OpenAI · gpt-4o-mini-transcribe";
    case "openai/whisper-1":
      return "OpenAI · whisper-1";
    case "gemini-transcribe-1":
    default:
      return "Google · Gemini STT";
  }
}

export function polisherProviderOf(model: PolisherModel): PolisherProviderId {
  if (model.startsWith("openai/")) return "openai";
  if (model.startsWith("anthropic/")) return "anthropic";
  if (model === "custom") return "custom";
  return "gemini";
}

export function defaultPolisherModelForProvider(
  provider: PolisherProviderId,
): PolisherModel {
  switch (provider) {
    case "gemini":
      return "gemini-3.5-flash-lite";
    case "openai":
      return "openai/gpt-6-luna";
    case "anthropic":
      return "anthropic/claude-haiku-5-5";
    case "custom":
      return "custom";
  }
}

export function stripProviderPrefix(model: string): string {
  const idx = model.indexOf("/");
  return idx >= 0 ? model.slice(idx + 1) : model;
}

export function polisherCredentialSlot(model: PolisherModel): CredentialSlot {
  const provider = polisherProviderOf(model);
  return provider === "custom" ? "custom_polisher" : provider;
}

export function selectedCustomEndpoint(
  cfg: AppConfig,
): CustomEndpoint | undefined {
  return cfg.customEndpoints.find((e) => e.id === cfg.selectedCustomEndpointId);
}

export function formatPolishSummary(cfg: AppConfig): string {
  if (cfg.polishMode === "raw") {
    return "원문 그대로 (교정 OFF)";
  }
  switch (cfg.polisherModel) {
    case "gemini-3.8-flash":
      return "Gemini · 3.8 Flash";
    case "gemini-3.5-flash-lite":
      return "Gemini · 3.5 Flash-Lite";
    case "openai/gpt-6-luna":
      return "OpenAI · gpt-6-luna";
    case "anthropic/claude-haiku-5-5":
      return "Claude · Haiku 5.5";
    case "anthropic/claude-sonnet-5-6":
      return "Claude · Sonnet 5.6";
    case "custom": {
      const endpoint = selectedCustomEndpoint(cfg);
      return endpoint
        ? `${endpoint.name} · ${endpoint.model || "모델 미설정"}`
        : "커스텀 · 미설정";
    }
  }
}

export function polishModeLabel(mode: PolishMode): string {
  switch (mode) {
    case "raw":
      return "원문 그대로 (교정 OFF)";
    case "auto":
      return "자동 (스마트 교정)";
    case "light":
      return "가볍게 다듬기";
    case "coding":
      return "코딩 지시문";
    case "formal":
      return "이메일·문서체";
  }
}

export interface LicenseNotice {
  name: string;
  license: string;
  notice: string;
  url: string;
}

export const STATIC_OPEN_SOURCE_NOTICES: LicenseNotice[] = [
  {
    name: "TinyASR (엔진 · 모델)",
    license: "Apache-2.0",
    notice: "dkaraush/tinyasr · TelegramMessenger/TinyASR",
    url: "https://github.com/dkaraush/tinyasr",
  },
  {
    name: "YODAS v3 (TinyASR 학습 데이터)",
    license: "CC BY 3.0",
    notice: "ESPnet, CC BY 3.0",
    url: "https://huggingface.co/datasets/espnet/yodas3",
  },
  {
    name: "Silero VAD",
    license: "MIT",
    notice: "Copyright (c) 2020-present Silero Team",
    url: "https://github.com/snakers4/silero-vad",
  },
  {
    name: "whisper.cpp",
    license: "MIT",
    notice: "Copyright (c) 2023-2026 The ggml authors",
    url: "https://github.com/ggml-org/whisper.cpp",
  },
  {
    name: "OpenAI Whisper",
    license: "MIT",
    notice: "Copyright (c) 2022 OpenAI",
    url: "https://github.com/openai/whisper",
  },
];
