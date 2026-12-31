# Voiscribe

<img src="desktop/src-tauri/icons/128x128.png" width="72" height="72" alt="Voiscribe" />

[한국어](README.md) | [English](README.en.md)

말하면 지금 쓰고 있는 입력창에 글자가 들어오는 음성 입력 앱입니다. 첫 실행에서 **TinyASR 한국어 모델**(약 40 MB)을 한 번만 내려받으면 **API 키나 계정 없이 무료로 오프라인 음성 전사**를 할 수 있습니다.

## 지원 플랫폼

- **현재 지원** Windows · Android
- **향후 업데이트 예정** macOS · iOS

## 설치하기

[GitHub에서 최신 릴리즈 다운로드](https://github.com/cth2216/voiscribe/releases/latest)

1. **Windows** — `Voiscribe_2.0.0_x64-setup.exe`를 내려받아 실행하세요. SmartScreen 경고가 뜨면 위 릴리즈에서 받은 파일인지 확인한 뒤 **추가 정보 → 실행**을 선택하세요.
2. **Android** — `Voiscribe-2.0.0-release.apk`를 내려받아 여세요. 설치 허용 안내가 뜨면 APK를 연 앱에 설치를 허용하세요. Voiscribe를 실행하고 안내에 따라 마이크, 다른 앱 위에 표시, 접근성 권한을 켜세요. 접근성이 제한되면 **앱 정보 → ⋮ → 제한된 설정 허용**을 선택한 뒤 다시 시도하세요.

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

## 오픈소스 출처와 라이선스

- **TinyASR** — Apache-2.0. [엔진](https://github.com/dkaraush/tinyasr) · [모델](https://huggingface.co/TelegramMessenger/TinyASR)
- **YODAS v3** — CC BY 3.0, ESPnet. [TinyASR 학습 데이터](https://huggingface.co/datasets/espnet/yodas3)
- **Silero VAD** — MIT, © 2020–현재 Silero Team. [소스](https://github.com/snakers4/silero-vad)
- **whisper.cpp** — MIT, © 2023–2026 The ggml authors. [소스](https://github.com/ggml-org/whisper.cpp)
- **OpenAI Whisper** — MIT, © 2022 OpenAI. [소스](https://github.com/openai/whisper)

앱의 **설정 → 정보**에서도 오픈소스 고지를 볼 수 있습니다.
