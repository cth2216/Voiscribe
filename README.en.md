# Voiscribe

<img src="desktop/src-tauri/icons/128x128.png" width="72" height="72" alt="Voiscribe" />

[한국어](README.md) | [English](README.en.md)

Speak and Voiscribe types into the active text field. Download the **TinyASR Korean model (about 40 MB)** once when you first open the app, then **transcribe speech offline for free without an API key or account**.

## Supported platforms

- **Available now** — Windows and Android
- **Planned for future updates** — macOS and iOS

## Install

[Download the latest release on GitHub](https://github.com/cth2216/voiscribe/releases/latest)

1. **Windows** — Download `Voiscribe_2.1.1_x64-setup.exe` and follow the guide below to verify the file before running it.
2. **Android** — Download `Voiscribe-2.1.1-release.apk` and follow the guide below to verify the file before installing it. Open Voiscribe and follow the prompts to allow microphone access, display over other apps, and accessibility access.

## Security Warning & Safe Download Guide

> **Download only from Releases in the official GitHub repository.** Before opening the file, compare its **SHA-256 checksum** with the one in the release notes. If the checksums differ, stop the installation. [Official repository](https://github.com/cth2216/voiscribe) · [Latest release](https://github.com/cth2216/voiscribe/releases/latest)

Voiscribe is maintained and distributed for free by one developer. The Windows installer uses no paid code-signing certificate, and the Android app is distributed directly through GitHub outside Google Play, so you may see security warnings during installation. The full source code is available in this repository.

- **Windows** — After verifying the checksum, select **More info → Run anyway** if SmartScreen shows **Windows protected your PC**. [Microsoft SmartScreen guide](https://learn.microsoft.com/windows/apps/package-and-deploy/smartscreen-reputation)
- **Installing the Android APK** — In **Install unknown apps**, temporarily turn on **Allow from this source** for the browser or file manager you opened the APK with. For your security, turn that permission off again as soon as installation finishes. [Android installation guide](https://support.google.com/pixelphone/answer/7391672)
- **Google Play Protect** — If the checksum matches and the unverified developer warning offers the option, select **More details → Install anyway**. If Play Protect identifies the app as harmful, stop the installation. [Google Play Protect guide](https://support.google.com/android/answer/2812853)
  - Because this APK is distributed outside the Play Store and uses Accessibility, Microphone, and Overlay permissions, enhanced protection settings on some devices or accounts may block installation without an `Install anyway` option. If your device blocks installation without showing `Install anyway`, temporarily turn off `Scan apps with Play Protect` (`Play Store → Profile → Play Protect → Settings`), install the APK, and turn Play Protect back on immediately afterward.
- **Accessibility on Android 13 and later** — First, try turning on Voiscribe in Accessibility settings. If Android blocks it with a **Restricted setting** popup, open **Settings → Apps → Voiscribe → ⋮ in the upper-right corner → Allow restricted settings** (confirm with your fingerprint or PIN), then return to Accessibility settings and turn on Voiscribe. The upper-right `⋮` menu only appears after you try enabling accessibility once and see the restricted-setting popup. [Restricted settings guide](https://support.google.com/android/answer/12623953)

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

## Questions, bugs, and feature requests

Please share bug reports, questions, and feature suggestions in [GitHub Issues](https://github.com/cth2216/voiscribe/issues).

## Open-source credits and licenses

- **TinyASR** — Apache-2.0. [Engine](https://github.com/dkaraush/tinyasr) · [Model](https://huggingface.co/TelegramMessenger/TinyASR)
- **YODAS v3** — CC BY 3.0, ESPnet. [TinyASR training data](https://huggingface.co/datasets/espnet/yodas3)
- **Silero VAD** — MIT, © 2020–present Silero Team. [Source](https://github.com/snakers4/silero-vad)
- **whisper.cpp** — MIT, © 2023–2026 The ggml authors. [Source](https://github.com/ggml-org/whisper.cpp)
- **OpenAI Whisper** — MIT, © 2022 OpenAI. [Source](https://github.com/openai/whisper)

You can also find open-source notices under **Settings → About**.
