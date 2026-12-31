# Voiscribe

<img src="desktop/src-tauri/icons/128x128.png" width="72" height="72" alt="Voiscribe" />

[한국어](README.md) | [English](README.en.md)

말하면 지금 쓰고 있는 입력창에 글자가 들어오는 음성 입력 앱입니다. 첫 실행에서 **TinyASR 한국어 모델**(약 40 MB)을 한 번만 내려받으면 **API 키나 계정 없이 무료로 오프라인 음성 전사**를 할 수 있습니다.

## 지원 플랫폼

- **현재 지원** Windows · Android
- **향후 업데이트 예정** macOS · iOS

## 설치하기

[GitHub에서 최신 릴리즈 다운로드](https://github.com/cth2216/voiscribe/releases/latest)

1. **Windows** — `Voiscribe_2.1.1_x64-setup.exe`를 내려받고 아래 보안 안내에 따라 파일을 확인한 뒤 실행하세요.
2. **Android** — `Voiscribe-2.1.1-release.apk`를 내려받고 아래 안내에 따라 파일을 확인한 뒤 설치하세요. Voiscribe를 열고 안내에 따라 마이크, 다른 앱 위에 표시, 접근성 권한을 켜세요.

## 설치 시 보안 경고 및 안전한 다운로드 안내

> **공식 GitHub 저장소의 Releases에서만 다운로드하세요.** 파일을 열기 전에 릴리즈 노트의 **SHA-256 체크섬**과 대조하세요. 값이 다르면 설치하지 마세요. [공식 저장소](https://github.com/cth2216/voiscribe) · [최신 릴리즈](https://github.com/cth2216/voiscribe/releases/latest)

Voiscribe는 1인 개발자가 무료로 배포합니다. Windows 설치 파일에는 유료 코드 서명 인증서를 사용하지 않으며, Android 앱은 Google Play 스토어에 등록하지 않고 GitHub에서 직접 배포하므로 설치 중 경고가 나올 수 있습니다. 전체 소스 코드는 이 저장소에 공개되어 있습니다.

- **Windows** — 체크섬을 확인한 뒤 SmartScreen의 **Windows의 PC 보호** 창이 뜨면 **추가 정보 → 실행**을 선택하세요. [Microsoft SmartScreen 안내](https://learn.microsoft.com/windows/apps/package-and-deploy/smartscreen-reputation)
- **Android APK 설치** — **출처를 알 수 없는 앱 설치** 설정에서 APK를 연 브라우저나 파일 관리자에만 **이 출처 허용**을 잠시 켜세요. 설치가 끝나면 보안을 위해 해당 허용을 반드시 다시 꺼두시길 권장합니다. [Android 앱 설치 안내](https://support.google.com/pixelphone/answer/7391672?hl=ko)
- **Google Play 프로텍트** — 체크섬이 일치하고 미확인 개발자 경고에 해당 옵션이 표시되면 **세부정보 더보기 → 무시하고 설치**를 선택할 수 있습니다. 유해 앱으로 표시되면 설치를 중단하세요. [Google Play 프로텍트 안내](https://support.google.com/android/answer/2812853?hl=ko)
  - 접근성·마이크·오버레이 권한을 사용하는 Play 스토어 미등록 APK는 기기·계정별 강화된 보호 설정에 따라 `무시하고 설치` 버튼 없이 차단될 수 있습니다. 만약 `무시하고 설치` 버튼 없이 아예 차단되는 기기라면, `Play 스토어 → 우측 상단 프로필 → Play 프로텍트 → 설정(톱니바퀴)`에서 `Play 프로텍트로 앱 검사`를 일시 끈 뒤 설치하고, 완료 직후 반드시 다시 켜주세요.
- **Android 13 이상 접근성 권한** — 먼저 접근성 설정에서 Voiscribe 켜기를 한 번 시도해 주세요. **보안을 위해 제한된 설정** 팝업이 뜨며 막히면, **설정 → 애플리케이션 → Voiscribe → 오른쪽 상단 ⋮ → 제한된 설정 허용**을 선택한 뒤(지문·PIN 확인) 다시 접근성 설정으로 돌아가 Voiscribe를 켜세요. 오른쪽 상단 `⋮` 메뉴는 접근성 켜기를 한 번 시도해 제한 팝업이 뜬 뒤에 나타납니다. [제한된 설정 안내](https://support.google.com/android/answer/12623953?hl=ko)

## 바로 사용하기

1. 첫 실행 화면에서 **TinyASR 다운로드**를 누르세요.
2. 글을 넣을 곳을 선택하세요. Windows는 기본 단축키 **`Ctrl+Shift+Space`**, Android는 화면에 떠 있는 **마이크 버튼**을 누르고 말하세요. 한 번 더 누르면 녹음이 끝나고 글자가 입력됩니다.
3. 원하면 설정에서 **Whisper Small**이나 **Whisper large-v3-turbo** 중 하나로 로컬 모델을 바꾸거나, 아래 API 기능을 켤 수 있습니다.

## 클라우드 전사와 AI 교정 (선택)

설정에서 사용할 서비스의 API 키를 추가하세요. 음성 전사와 문장 교정은 각각 선택할 수 있습니다.

- **클라우드 음성 전사** — Groq · OpenAI · Google Gemini
- **AI 문장 교정** — Google Gemini · OpenAI · Anthropic Claude. OpenAI 호환 서버나 Ollama도 여러 개 등록할 수 있습니다. **연결 테스트 · 모델 불러오기**로 모델을 선택하세요.

## PC와 스마트폰 동기화 (선택)

입력 기록과 개인 사전을 두 기기에서 함께 쓰고 싶을 때 <strong>설정 → 기기 동기화 (선택)</strong>를 켜세요. 두 기기에 Tailscale을 설치하고 같은 계정으로 로그인한 뒤 화면 안내에 따라 연결하면 됩니다. 동기화는 기본으로 꺼져 있으며, 한 기기만 쓴다면 Tailscale 설치나 설정이 필요 없습니다.

## 문의 · 버그 제보 (Issues)

버그 제보, 문의, 기능 제안은 [GitHub Issues](https://github.com/cth2216/voiscribe/issues)에 남겨주세요.

## 오픈소스 출처와 라이선스

- **TinyASR** — Apache-2.0. [엔진](https://github.com/dkaraush/tinyasr) · [모델](https://huggingface.co/TelegramMessenger/TinyASR)
- **YODAS v3** — CC BY 3.0, ESPnet. [TinyASR 학습 데이터](https://huggingface.co/datasets/espnet/yodas3)
- **Silero VAD** — MIT, © 2020–현재 Silero Team. [소스](https://github.com/snakers4/silero-vad)
- **whisper.cpp** — MIT, © 2023–2026 The ggml authors. [소스](https://github.com/ggml-org/whisper.cpp)
- **OpenAI Whisper** — MIT, © 2022 OpenAI. [소스](https://github.com/openai/whisper)

앱의 **설정 → 정보**에서도 오픈소스 고지를 볼 수 있습니다.
