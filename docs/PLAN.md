# `voiscribe` 최종 확정 상세 계획서 (Windows · Android)

> **상태**: `/grill-me` 설계 인터뷰 완료 — **실행 대기 중** (주인님 착수 지시 전까지 레포 생성·코드 작성 없음)  
> **프로젝트 / 레포명**: `voiscribe` (비공개 `github.com/cth2216/voiscribe`, 로컬 `C:\Projects\voiscribe`)  
> **대상 플랫폼**: Windows 11 (x64) · Android (Samsung Galaxy S24 / Android 14+)  
> **기준 시점**: 2026-12-17

---

## 1. 확정된 핵심 설계 결정 요약

| 영역 | 확정 결정 |
|---|---|
| **프로젝트·레포** | 비공개 모노레포 `cth2216/voiscribe` (GitHub Actions 자동 실행 없음, 로컬 검증 전용) |
| **변환 파이프라인** | **항상 2단계** (`gemini-transcribe-1` 원문 전사 → 선택한 Flash 모델 교정). 단, `원문 그대로` 모드는 2단계 생략, 교정 실패 시 원문 즉시 입력 + 오류 알림 |
| **모델 선택** | STT: `gemini-transcribe-1` 고정 / 교정: **사용자 선택 가능** (`gemini-3.8-flash` `thinkingLevel: "LOW"` 기본 ↔ `gemini-3.5-flash-lite` 전환), Provider 인터페이스 분리 |
| **예산 가드레일** | Google AI Studio **Tier 1 (월 $10)** 기준. 최대 녹음 기본 **3분**(30초~10분), **Tailscale 동기화 기반 PC+Android 합산 월 $8 경고 + 월 $10 도달 시 API 호출 자동 차단(하드 캡)** |
| **Windows 단축키·트리거** | **단축키 사용자 변경 가능** (권장 기본값 `Ctrl + Shift + Space`, `Esc` 취소). **1단계 토글 안정화 → 2단계 Push-to-Talk(`WH_KEYBOARD_LL`) 추가** |
| **Windows 앱별 모드** | 앱별 자동 전환 규칙표 제공하되 **기본 OFF** (설정에 ON 토글, 기본 프리셋·사용자 편집·터미널별 붙여넣기 키 매핑 지원) |
| **Windows 클립보드** | 붙여넣기 200ms 후 **기존 클립보드 다중 포맷 복원**(텍스트·이미지·파일, 10MB 이하, 시퀀스 검증) + **`Win+V` 클립보드 기록 제외** |
| **Android 입력·아이콘** | **입력창 포커스 시 접근성 감지로 플로팅 아이콘 자동 표시** *(미감지 앱 대비 "항상 표시" 전환 + 퀵패널 수동 호출 안전장치 포함)*. 기본 **`ACTION_PASTE` → `ACTION_SET_TEXT` → 클립보드 안내** 3단 입력 + 설정에 **"클립보드 복사 전용 모드"** 토글 |
| **개인 사전·기록·통계** | **Tailscale 직결 자동 동기화** + 공통 JSON(`dictionary.v1.json`) 백업 내보내기/가져오기 + 로컬 입력 기록 **기본 ON** (최근 200건, 텍스트만, 원클릭 복사·저장 끄기·전체 삭제) + 앱 내 **PC+Android 합산 받아쓴 단어 수·토큰(입력/출력)·예상 금액** 대시보드 및 항목별 표시 |
| **기기 간 동기화** | **Tailscale 직결 동기화 (서버비 $0, 오프라인 우선)** — Windows(`vivo`) 로컬 동기화 호스트 ↔ Android(`s24-1`). 개인 사전·사용량(단어/토큰/금액·$10 합산 한도)·기록(선택 토글) 양방향 병합. **API 키·음성은 동기화 제외** |
| **개발 진행 방식** | 착수 지시 후 **1단계 → 4단계 연속 진행** (각 단계 코딩 → Codex 검토 승인 → 커밋·푸시 → 중간 보고, Windows 빌드·Android 정식 서명 APK Tailscale `s24-1` 전송) |

### 제외 범위 (v1 고정)
- iOS 앱, 외부 클라우드/자체 호스팅 서버, 계정·결제·구독, 실시간 스트리밍 미리보기, Typeless 상표·로고·UI 복제.

---

## 2. 모노레포 구조 및 기술 스택

비보북에서 검증된 `ai-usage-app` 모노레포 구조를 그대로 적용합니다.

```text
C:\Projects\voiscribe\
├── shared/
│   ├── schema/
│   │   ├── dictionary.v1.schema.json    # PC·Android 공통 개인 사전 JSON 스키마
│   │   └── pricing.v1.json              # 모델별 단가 테이블 (2026-12 할인가 / 2027-01 정가)
│   └── prompts/
│       └── polish_modes.v1.json         # 4개 교정 모드 시스템 프롬프트 단일 진실원
├── desktop/                             # Windows 앱 (Tauri v2 + Rust + React + TypeScript)
│   ├── src/                             # 설정, 개인 사전, 기록, 사용량/예산, 오버레이 UI
│   └── src-tauri/src/
│       ├── audio/                       # cpal 16kHz 모노 녹음, 안전 VAD 트리밍, RAM 인코딩
│       ├── budget/                      # 월간 추정 비용 집계 및 $8 경고 / $10 하드 캡 가드
│       ├── hotkey/                      # Phase 1 전역 토글 + Phase 2 WH_KEYBOARD_LL PTT
│       ├── injector/                    # 활성 창 감지, 다중 포맷 클립보드 복원, SendInput 폴백
│       ├── overlay/                     # WS_EX_NOACTIVATE 포커스 비침해 상태 오버레이
│       ├── providers/                   # SttProvider / PolisherProvider + Gemini 구현
│       ├── storage/                     # Windows Credential Manager, SQLite/JSON 기록·사전
│       └── sync/                        # Tailscale 전용 로컬 동기화 서버 + QR/수동 코드 페어링
├── android/                             # Android 앱 (Kotlin + Jetpack Compose)
│   └── app/src/main/java/com/cth2216/voiscribe/
│       ├── audio/                       # M4A(AAC 16kHz 32kbps) 녹음, 무음 판별, 즉시 삭제
│       ├── budget/                      # 월간 추정 비용 집계 및 하드 캡 가드
│       ├── injector/                    # TextInjector(Accessibility 3단 + 클립보드 전용)
│       ├── overlay/                     # 포커스 연동 자동 표시 플로팅 + 퀵패널 타일 + Mic FGS
│       ├── providers/                   # SttProvider / PolisherProvider + Gemini 구현
│       ├── security/                    # Android Keystore AES-256-GCM + 비밀번호/보안앱 차단
│       ├── storage/                     # Room/JSON 기록·사전(내보내기/가져오기), DataStore
│       ├── sync/                        # Tailscale 동기화 클라이언트(UUID 증분 병합·오프라인 큐)
│       └── ui/                          # 4단계 권한 온보딩(제한된 설정 포함), 설정·사전·기록·페어링
└── README.md                            # 비개발자용 설치·API 키·권한·사용법 가이드
```

---

## 3. Gemini API · 교정 · 예산 가드레일 설계

### 3.1 Provider 인터페이스 분리
향후 OpenAI·Groq 등으로 교체 가능하도록 Windows(Rust)와 Android(Kotlin) 모두 아래 인터페이스로 분리하며 1차에서는 Gemini만 연결합니다.
- `SttProvider::transcribe(audio, mime, custom_vocab) -> SttResult { raw_text, usage, latency_ms }`
- `PolisherProvider::polish(raw_text, mode, app_context, custom_vocab, model_id) -> PolishResult { polished_text, usage, latency_ms }`

### 3.2 1단계: 음성 인식 (`gemini-transcribe-1`)
- **엔드포인트**: `POST https://generativelanguage.googleapis.com/v1beta/interactions`
- **인증**: `x-goog-api-key` 헤더 전용 (URL 쿼리스트링 사용 금지)
- **전송**:
  - 10MB 이하: `inline_data`(Base64) 단일 호출로 업로드 왕복 제거.
  - 10MB 초과: Files API 업로드 → 전사 → `finally`에서 원격 파일 즉시 삭제.
- **개인 사전 음성 바이어싱**:
  - `generation_config.transcription_config.custom_vocabulary`에 개인 사전 `term` 최대 1,000개 전달.
  - `diarization_mode`, `timestamp_granularities`는 `custom_vocabulary`와 충돌(400 오류)하므로 미사용.

### 3.3 2단계: 문장 교정 (`gemini-3.8-flash` / `gemini-3.5-flash-lite`)
- **엔드포인트**: `POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`
- **선택 가능 모델**:
  - **`gemini-3.8-flash` (기본 추천)**: 반드시 `thinkingConfig: { thinkingLevel: "LOW" }` 고정 (`MEDIUM` 기본값 사용 시 불필요한 추론 토큰으로 지연·비용 급증, `thinking_budget`/`MINIMAL`은 API 오류).
  - **`gemini-3.5-flash-lite` (초저지연·저비용 옵션)**: 설정 화면에서 원클릭 전환.
- **4개 교정 모드**:
  1. **원문 그대로 (`raw`)**: 2단계 생략, 전사 원문 즉시 입력.
  2. **가볍게 다듬기 (`light`, 기본값)**: 추임새·반복 제거, 중간 정정 최종 의도만 반영("목요일 아니 금요일" → "금요일"), 목록화, 영어 개발 용어 원어 유지.
  3. **코딩 지시문 (`coding`)**: Orca·Claude Code·Codex·Antigravity 지시에 맞춘 간결한 항목형/명령형 정리, 식별자·경로·영어 기술 용어 강제 보존.
  4. **이메일·문서체 (`formal`)**: 정중한 문어체·문단·목록 구조화.
- **비확장 안전장치**: `<transcript>...</transcript>` XML 경계 + "발화하지 않은 내용 추가·질문에 대한 답변 금지, 오직 교정 결과 텍스트만 출력" 시스템 프롬프트 적용.
- **교정 실패 폴백**: 네트워크 오류·타임아웃(15초)·5xx·빈 응답 시 **전사 원문(`raw_text`)을 자동 입력**하고 "교정 실패 — 원문으로 입력됨" 알림 표시.

### 3.4 오디오 녹음 & 안전 무음 트리밍(VAD)
- **녹음 포맷**:
  - Windows: `cpal` 16kHz 모노 16-bit PCM → RAM 내에서 무음 트리밍 + WAV(또는 OGG/Opus) 인코딩 → 전송 완료/오류 시 RAM 버퍼 `zeroize` 및 드롭(디스크 임시파일 최소화).
  - Android: 16kHz 모노 AAC 32kbps(`.m4a`, 1분 ≈ 240KB) → 전송/오류/앱 재시작 시 캐시 파일 즉시 삭제.
- **안전 무음 트리밍**:
  - 앞뒤 무음 제거 시 **200ms 패딩** 보존.
  - 문장 내 **1.2초 이상 긴 침묵**만 0.4초로 압축(짧은 숨 고르기는 유지해 한국어 끊김 방지).
  - 유효 발화 0.4초 미만 또는 무음 판정 시 **API 호출 스킵**("음성이 감지되지 않았습니다") → 환각 문구·비용 원천 차단.
- **최대 녹음 시간**: 기본 **3분(180초)**, 설정에서 30초~10분 조절. 종료 10초 전 카운트다운 표시 후 자동 종료·변환.

### 3.5 월 $10 하드 캡 예산 가드레일 (Tier 1)
- 매 호출 후 응답의 `usageMetadata`와 `pricing.v1.json`(2026-12 할인가 / 2027-01 정가 자동 적용)으로 월별 누적 추정 비용(`YYYY-MM`)을 기록합니다.
- **동작 규칙**:
  - **80% 도달(예: $8)**: 오버레이/설정 배너에 1회 경고 알림.
  - **100% 도달(하드 캡)**: **API 호출 전 즉시 차단**하고 "이번 달 설정한 예산 한도에 도달했습니다(설정에서 한도 변경 가능)" 안내 표시.
- **PC + Android 합산 집계 (Tailscale 동기화 연동)**:
  - 각 호출을 고유 `eventId`(UUID) + `deviceId` 이벤트로 기록하고 Tailscale로 중복 없이 양방향 병합하므로, **Windows와 Android 합산 사용량 기준으로 월 $8 경고 / $10 하드 캡**이 정확하게 작동합니다.
  - 비보북이 꺼져 오프라인 상태일 때는 각 기기가 마지막 동기화 시점의 합산치 + 로컬 신규 사용량으로 차단 여부를 즉시 판정하고, 다시 연결되면 자동 정산합니다. (Google Cloud Console 결제 예산 알림 병행 권장 문구 유지.)

---

## 4. Windows 앱 상세 설계 (`desktop/`)

### 4.1 전역 단축키 & 녹음 트리거
- **단축키 변경 UI (Phase 1 필수)**: 설정 화면에서 원하는 키 조합을 직접 눌러 저장(한국어 106키 충돌 경고: `Ctrl+Space`, `Right Alt(한/영)` 선택 시 충돌 가능성 안내). 권장 초기값: `Ctrl + Shift + Space`.
- **Phase 1 (토글)**: 단축키 1회 → 녹음 시작 / 재입력 → 종료·변환 / `Esc` → 취소(API 미호출).
- **Phase 2 (Push-to-Talk 추가)**: Rust 전용 스레드 `SetWindowsHookExW(WH_KEYBOARD_LL)`로 키 누름/뗌 감지. 설정에서 **토글 / 길게 누르기 / 둘 다(짧게 누르면 토글, 0.4초 이상 누르고 떼면 PTT)** 선택 가능.

### 4.2 포커스 비침해 상태 오버레이
- `WS_EX_NOACTIVATE | WS_EX_TOOLWINDOW | WS_EX_TOPMOST`, `focusable: false` 적용 → 표시·갱신·클릭 시에도 현재 입력창 커서 유지.
- 상태: `녹음 중`(음량 미터·경과 시간·취소) / `변환 중`(전사 → 교정 단계 표시) / `입력 완료`(0.8초 후 숨김) / `오류`(원인 1줄, 3.5초 후 숨김).

### 4.3 활성 창 감지 · 앱별 규칙(기본 OFF) · 자동 입력
- **활성 창 캡처**: 녹음 시작 시점의 `GetForegroundWindow()` 프로세스명·창 제목 기록.
- **앱별 자동 모드 전환 (Phase 2, 기본 OFF)**:
  - OFF 시: 항상 사용자가 선택한 현재 모드 적용.
  - ON 시: 규칙표 매칭(기본 프리셋: `orca.exe`·`Antigravity.exe`·`WindowsTerminal.exe`·`Code.exe` → `코딩 지시문`, 브라우저 제목 `Gmail`/`Outlook` → `이메일·문서체`, 나머지 → `가볍게 다듬기`; 사용자 추가·수정 가능).
- **터미널 붙여넣기 키 호환**:
  - 기본 `Ctrl+V`, 앱별 규칙에서 터미널(`WindowsTerminal.exe`, `mintty.exe`, `wezterm-gui.exe` 등)은 `Ctrl+V` / `Ctrl+Shift+V` / `Shift+Insert` 지정 가능 → Orca·Antigravity·Claude Code·Codex CLI 모두 안정 지원.
- **다중 포맷 클립보드 복원 & `Win+V` 오염 차단**:
  1. 붙여넣기 직전 기존 클립보드 스냅샷 저장(`CF_UNICODETEXT`, `HTML Format`, `CF_DIB`, `CF_HDROP`, 총 10MB 이하).
  2. 변환 문장 기록 시 **`CanIncludeInClipboardHistory = 0`** 및 **`ExcludeClipboardContentFromMonitorProcessing`** 함께 등록.
  3. 대상 창 포커스 확인 후 붙여넣기 `SendInput` 전송 → **200ms 대기** → `GetClipboardSequenceNumber()` 변화 없을 때만 기존 클립보드 복원.
  4. 실패 시 `SendInput(KEYEVENTF_UNICODE)` 폴백; UAC 관리자 창 등 UIPI 차단 감지 시 클립보드에 문장을 남기고 "클립보드에 복사됨 (Ctrl+V)" 안내.
- **API 키 저장**: Windows 자격 증명 관리자(`CredWriteW` / `keyring`, 서비스명 `com.cth2216.voiscribe`).

---

## 5. Android 앱 상세 설계 (`android/`)

### 5.1 4단계 첫 실행 권한 온보딩 (Galaxy S24 최적화)
APK 직접 설치(Taildrop) 환경을 고려해 첫 실행 화면에서 순서대로 완료 체크:
1. **마이크 권한** (`RECORD_AUDIO`) + 알림 권한 (`POST_NOTIFICATIONS`, 녹음 FGS 알림용)
2. **다른 앱 위에 표시** (`SYSTEM_ALERT_WINDOW`)
3. **제한된 설정 허용** (Android 13+ 사이드로드 필수 단계: 앱 정보 화면 바로가기 버튼 + `우측 상단 ⋮ → 제한된 설정 허용` 그림/단계 안내)
4. **접근성 서비스 활성화** (자동 입력 + 입력창 자동 감지용) + One UI 배터리 최적화 예외 권장 안내

### 5.2 입력창 포커스 연동 플로팅 아이콘
- **기본 동작(확정)**: `VoiscribeAccessibilityService`가 `TYPE_VIEW_FOCUSED` / `TYPE_WINDOW_STATE_CHANGED` / `TYPE_WINDOW_CONTENT_CHANGED`에서 `findFocus(FOCUS_INPUT)`의 `isEditable == true` 여부를 감지해 **일반 입력창에 커서가 있을 때만 플로팅 아이콘 자동 표시** (입력창을 벗어나면 0.5초 디바운스 후 자동 숨김; 단 녹음·변환 중에는 절대 숨기지 않음).
- **비밀번호·보안 앱 자동 숨김 & 차단**: `node.isPassword` / 비밀번호 `inputType` / 보안·은행 앱 블랙리스트 패키지에서는 **아이콘 표시 자체를 생략**하고 자동 입력도 완전 차단.
- **포커스 미침해 & 드래그**: `WindowManager.LayoutParams`에 `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL` 필수 설정. 드래그로 위치 이동 및 마지막 위치 기억, 탭 1회로 녹음 시작 / 재탭으로 종료(길게 눌러 취소).
- **미감지 앱 대비 안전장치**: 일부 웹뷰·커스텀 입력창이 `isEditable`을 보고하지 않거나 "클립보드 복사 전용 모드"를 켠 경우를 위해 ① 설정의 **"아이콘 표시 방식: 입력창 자동 감지(기본) / 항상 표시"** 전환과 ② **상단바 빠른 설정(Quick Settings) 타일**로 즉시 아이콘을 띄울 수 있는 탈출구를 함께 제공합니다.
- **녹음 안정성**: 녹음 시작 시 `FOREGROUND_SERVICE_TYPE_MICROPHONE` 포그라운드 서비스 가동, 종료 즉시 해제.

### 5.3 자동 입력 3단 전략 & 클립보드 전용 모드
`interface TextInjector`로 분리해 유지보수성과 향후 IME 확장성을 확보합니다.
- **기본(접근성 자동 입력)**:
  1. **1순위 `ACTION_PASTE`**: 대상 입력 노드 확인 → 클립보드 설정 → `performAction(ACTION_PASTE)` 실행(커서 위치 삽입 + 기존 글 보존 + 카톡/브라우저/Orca 호환성 최고).
  2. **2순위 `ACTION_SET_TEXT`**: 붙여넣기 실패 시 `textSelectionStart..End` 범위와 기존 텍스트를 합쳐 `ACTION_SET_TEXT` 실행.
  3. **3순위 안전 폴백**: 둘 다 실패하거나 접근성 꺼짐 시 클립보드 복사 유지 + 토스트("클립보드에 복사됨 — 붙여넣으세요").
- **클립보드 복사 전용 모드 (설정 토글)**: 켜면 접근성 입력을 시도하지 않고 변환 즉시 클립보드 복사 + 토스트만 표시.
- **API 키 저장**: Android Keystore `AES-256-GCM` 암호화 키 + `DataStore`.

---

## 6. Tailscale 직결 동기화 설계 (Windows ↔ Android)

외부 서버·계정·추가 비용 없이 `ai-usage-app`에서 검증된 Tailscale 사설망 직결 방식을 적용합니다.

### 6.1 연결 구조 & 오프라인 내성
- **토폴로지**: Windows(`vivo`) 앱이 경량 로컬 HTTP/HTTPS 동기화 호스트로 동작하고(`ai-usage-app`과 겹치지 않는 전용 포트 사용, 외부 인터넷 노출 금지), Android(`s24-1`)가 Tailscale 내부 주소로 접속해 양방향 동기화합니다.
- **오프라인 우선(Offline-first)**: 비보북이 꺼져 있거나 Tailscale 연결이 끊겨도 두 기기 모두 독립적으로 Gemini API 호출·로컬 저장이 정상 작동하며, 재연결 시 누락된 변경분만 자동 증분 병합합니다.
- **동기화 시점**: ① 변환 완료 직후 백그라운드 1회(입력 지연 0ms) ② 개인 사전 편집 직후 ③ 앱 실행 시 1회 ④ 수동 "지금 동기화" 버튼.

### 6.2 동기화 대상 & 충돌 해소
| 항목 | 동기화 방식 | 비고 |
|---|---|---|
| **개인 사전** | 항목별 `id` + `updatedAt` + `deletedAt`(tombstone) LWW 양방향 병합 | 한쪽에서 추가·수정·삭제하면 다른 쪽에 자동 반영 |
| **사용량 통계** (단어 수·글자 수·토큰·금액·녹음 시간) | 호출별 `eventId`(UUID) + `deviceId` Append-only 중복 제거 합산 | PC + Android 합산 대시보드 및 월 $10 하드 캡 정확 집계 |
| **입력 기록 텍스트** | `eventId` 기준 최근 200건 병합 (**설정에서 기록 동기화 ON/OFF 가능**, 기본 ON) | 기록 동기화 OFF여도 사전·사용량 통계는 동기화 유지 |
| **Gemini API 키 · 음성 파일** | **동기화 절대 제외** | API 키는 각 기기 보안 저장소에 직접 입력, 음성은 즉시 삭제 |

### 6.3 보안 & 원격 데스크톱 호환 페어링
- **네트워크 제한**: Tailscale IP 대역(`100.64.0.0/10`, `fd7a:115c:a1e0::/48`) 및 loopback 외 모든 요청 차단.
- **인증**: 페어링 시 생성한 256-bit Bearer 토큰(상수 시간 비교, Windows Credential Manager / Android Keystore 저장 — Gemini API 키와 완전 분리).
- **원격 데스크톱 호환 페어링**: `ai-usage-app` 교훈을 반영해 **QR 코드(기본 캡처 보호 ON + 원격 허용 토글)**와 **수동 연결 코드 복사(Win+V 제외·60초 자동 삭제)**를 모두 제공합니다.

---

## 7. 공통 데이터 스키마 · 보안 체크리스트

### 7.1 공통 개인 사전 (`dictionary.v1.json`)
```json
{
  "schemaVersion": 1,
  "updatedAt": "2026-12-17T01:20:00+09:00",
  "entries": [
    {
      "id": "uuid-v4",
      "term": "voiscribe",
      "aliases": ["보이스크라이브", "보이스 스크라이브"],
      "category": "app",
      "note": "앱 이름, 소문자 영어 유지"
    }
  ]
}
```
- Windows·Android 모두 **내보내기(JSON 저장) / 가져오기(중복 ID·term 병합 또는 덮어쓰기 선택)** 지원 → Tailscale로 파일 전송 한 번에 PC↔S24 사전 공유 가능.

### 7.2 로컬 입력 기록 · 사용량 대시보드 · 보안
- **앱 내 사용량 대시보드 (Windows·Android 공통 상단 요약)**:
  - **받아쓴 단어 수**: 오늘 / 이번 달 / 전체 누적 단어 수(공백 기준 어절·단어) 및 글자 수 표시.
  - **토큰 사용량**: 이번 달 / 전체 입력·출력 토큰 수 (STT `gemini-transcribe-1` / 교정 LLM 분리 및 합계).
  - **예상 금액**: 이번 달 / 전체 누적 예상 금액(USD + 원화 참고 환산) 및 **월 $10 하드 캡 진행률 바**($8 경고선 표시).
  - **녹음·속도 요약**: 누적 녹음 시간, 호출 횟수, 평균 변환 소요 시간(ms).
  - *참고*: 기록 저장을 OFF로 꺼도 텍스트 없이 익명 집계 숫자(단어 수·토큰·금액·시간)만 유지해 대시보드와 $10 하드 캡이 정상 작동하며, 원할 때 "통계 초기화" 버튼으로 비울 수 있습니다.
- **로컬 입력 기록**: 기본 ON, 최근 **200건** 로컬 저장(텍스트·메타데이터만, 음성 파일 절대 미저장). 각 항목에 **받아쓴 문장(교정문/원문 보기 + 원클릭 복사), 단어 수, 사용 토큰(입력/출력), 예상 금액, 소요 시간**을 함께 표시하고 저장 끄기·개별/전체 삭제를 지원합니다.
- **보안 체크리스트**:
  - 설정 화면에 Gemini API 전송 사실 및 무료/유료 티어 데이터 처리 차이 명시.
  - 로그·오류 메시지·크래시 리포트에 API 키·음성·전사/교정 본문 절대 미기록(마스킹 필터 + 테스트 검증).
  - `.gitignore`에 `.env`, 오디오 파일, 사전·기록 데이터, 키스토어 파일 전부 차단.

---

## 8. 연속 실행 로드맵 (Phase 1 → Phase 4)

> 주인님 착수 지시 시 아래 4단계를 연속으로 실행합니다. 각 단계는 **구현(Claude/Kiro Opus 5.5) → 읽기 전용 검토(Codex GPT 6.3 Astra Approve) → 로컬 테스트/빌드 → 비공개 `cth2216/voiscribe` 커밋·푸시 → 중간 보고** 순으로 진행합니다.

### Phase 1: Windows MVP
- 비공개 레포 `cth2216/voiscribe` 생성, 모노레포 골격·`shared/` 스키마·`.gitignore` 커밋·푸시.
- Tauri v2 + Rust 기본 앱, Credential Manager API 키 저장, 모델 선택(`gemini-3.8-flash(LOW)` / `gemini-3.5-flash-lite`), 전역 단축키 토글 + 단축키 변경 UI + `Esc` 취소.
- `cpal` 16kHz 모노 녹음 + 안전 VAD 트리밍 + 무음 스킵 + RAM 인코딩.
- `gemini-transcribe-1` (`/v1beta/interactions` inline) + 교정 LLM 2단계 파이프라인 + 교정 실패 시 원문 폴백.
- `WS_EX_NOACTIVATE` 오버레이 + 클립보드 붙여넣기(`Win+V` 제외, 200ms 대기, 시퀀스 복원) + `SendInput` 폴백.
- **검증**: `cargo test`, `clippy -D warnings`, `npm run build`, Orca·메모장·Chrome·터미널 자동 입력 검증.

### Phase 2: Windows 완성도 고도화 + Tailscale 동기화 호스트
- Push-to-Talk(`WH_KEYBOARD_LL`) 및 토글/PTT 모드 선택.
- 활성 창 감지 기반 **앱별 모드 자동 전환(기본 OFF)** + 터미널 붙여넣기 키 매핑.
- 다중 포맷 클립보드 복원(10MB 상한) + UAC 관리자 창 감지 안내.
- 4개 교정 모드 UI, 개인 사전 CRUD + `custom_vocabulary` 연동 + `dictionary.v1.json` 백업 내보내기/가져오기.
- 로컬 기록(기본 ON, 200건, 항목별 단어 수·토큰·금액 표시, 복사·끄기·전체삭제) 및 **사용량 대시보드(오늘/이번 달/전체 받아쓴 단어 수·글자 수, STT/교정 입력·출력 토큰, 예상 금액 USD/KRW, 녹음 시간·평균 지연)** + **월 $8 경고 / $10 하드 캡** 가드.
- **Tailscale 로컬 동기화 호스트** (`/api/v1/sync`, Tailscale 대역 제한, Bearer 토큰, QR+수동 연결 코드 페어링, 사전 LWW + `usage_events` UUID 병합).
- **검증**: 단위/모의 테스트(동기화 병합·중복 제거·권한 차단 포함), NSIS 설치파일·실행파일 로컬 빌드 및 비보북 실행 확인.

### Phase 3: Android MVP (Galaxy S24) + Tailscale 자동 동기화
- Kotlin + Jetpack Compose 프로젝트, Keystore `AES-256-GCM` + `DataStore` 키 저장.
- 4단계 권한 온보딩(제한된 설정 허용 가이드 포함).
- 입력창 포커스 자동 감지 플로팅 아이콘(`FLAG_NOT_FOCUSABLE`, 드래그, "항상 표시" 전환 + 퀵패널 타일 안전장치) + `microphone` 포그라운드 서비스 + M4A(16kHz 32kbps) 녹음·즉시 삭제.
- Gemini 2단계 파이프라인(Windows와 동일 프롬프트·모델 선택·교정 폴백) + **PC+Android 합산 월 $10 하드 캡**.
- `TextInjector` 3단 입력(`ACTION_PASTE` → `ACTION_SET_TEXT` → 클립보드 안내) + 클립보드 전용 모드 토글 + 비밀번호/보안 앱 자동 숨김·차단.
- **Tailscale 페어링(QR 스캔 + 수동 연결 코드) 및 오프라인 우선 자동 동기화**(개인 사전·사용량 대시보드·선택적 기록).
- 개인 사전(`dictionary.v1.json`)·기록(200건, 항목별 단어 수·토큰·금액)·**합산 사용량 대시보드(받아쓴 단어 수·토큰·예상 금액·$10 한도 게이지)** 화면.
- **검증**: `gradlew testDebugUnitTest`, `assembleRelease` 서명 APK 빌드 후 **Tailscale(`s24-1`) 전송**.

### Phase 4: 공통 개선 · 동기화 실검증 · 문서화
- Windows(`vivo`) ↔ Android(`s24-1`) Tailscale 양방향 동기화(사전 수정/삭제 충돌 해소, 오프라인 후 재연결 중복 없는 합산, 기록 동기화 토글) 실기기 검증.
- 혼합 문장(한국어+영어 개발용어+이름+숫자/날짜), 중간 정정, 비확장(질문형 발화), 장문(60초+), 오프라인·잘못된 키·429·무음·권한거부·비밀번호창 시나리오 통합 테스트 및 지연 시간 측정.
- 비개발자용 `README.md` 작성(설치, Google AI Studio API 키 발급, Tier 1/무료 티어 차이, S24 제한된 설정 해제, Tailscale 페어링, 사용법) → Codex 최종 검토 → 커밋·푸시·최종 보고.
