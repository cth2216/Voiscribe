# Voiscribe

<img src="desktop/src-tauri/icons/128x128.png" width="72" height="72" alt="Voiscribe" />

[한국어](README.md) | [English](README.en.md)

Speak and Voiscribe types into the active text field. Download the **TinyASR Korean model (about 40 MB)** once when you first open the app, then **transcribe speech offline for free without an API key or account**.

## Supported platforms

- **Available now** — Windows and Android
- **Planned for future updates** — macOS and iOS

## Install

[Download the latest release on GitHub](https://github.com/cth2216/voiscribe/releases/latest)

1. **Windows** — Download and run `Voiscribe_2.0.0_x64-setup.exe`. If SmartScreen shows a warning, check that you downloaded the file from the release page above, then select **More info → Run anyway**.
2. **Android** — Download and open `Voiscribe-2.0.0-release.apk`. If prompted, allow the app you opened the APK with to install it. Open Voiscribe and follow the prompts to allow microphone access, display over other apps, and accessibility access. If Android restricts accessibility access, choose **App info → ⋮ → Allow restricted settings** and try again.

## Get started

1. On the first screen, select **Download TinyASR**.
2. Select the text field where you want your words to appear. Press **`Ctrl+Shift+Space`** on Windows or tap the floating **microphone button** on Android, then speak. Press or tap it again to stop recording and insert the text.
3. In Settings, you can switch your local model to **Whisper Small** or **Whisper large-v3-turbo**, or enable the optional API features below.

## Cloud transcription and AI text polishing (optional)

Add an API key for the service you want to use in Settings. You can choose transcription and text polishing independently.

- **Cloud transcription** — Groq, OpenAI, and Google Gemini
- **AI text polishing** — Google Gemini, OpenAI, and Anthropic Claude. You can also add multiple OpenAI-compatible endpoints, including Ollama. Use **Test connection and load models** to choose a model.

## Sync your PC and phone (optional)

To share your dictation history and personal dictionary across devices, turn on **Settings → Device sync (optional)**. Install Tailscale on both devices, sign in to the same account, and follow the on-screen instructions to pair them. Sync is off by default. If you use Voiscribe on one device, you can skip Tailscale setup.

## Open-source credits and licenses

- **TinyASR** — Apache-2.0. [Engine](https://github.com/dkaraush/tinyasr) · [Model](https://huggingface.co/TelegramMessenger/TinyASR)
- **YODAS v3** — CC BY 3.0, ESPnet. [TinyASR training data](https://huggingface.co/datasets/espnet/yodas3)
- **Silero VAD** — MIT, © 2020–present Silero Team. [Source](https://github.com/snakers4/silero-vad)
- **whisper.cpp** — MIT, © 2023–2026 The ggml authors. [Source](https://github.com/ggml-org/whisper.cpp)
- **OpenAI Whisper** — MIT, © 2022 OpenAI. [Source](https://github.com/openai/whisper)

You can also find open-source notices under **Settings → About**.
