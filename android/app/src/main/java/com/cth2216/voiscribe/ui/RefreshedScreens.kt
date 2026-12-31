package com.cth2216.voiscribe.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cth2216.voiscribe.BuildConfig
import com.cth2216.voiscribe.R
import com.cth2216.voiscribe.overlay.DictationPhase
import com.cth2216.voiscribe.overlay.OverlayCoordinator
import com.cth2216.voiscribe.overlay.VoiscribeAccessibilityService
import com.cth2216.voiscribe.providers.ProviderFactory
import com.cth2216.voiscribe.providers.local.ModelDownloadState
import com.cth2216.voiscribe.security.ApiKeySlot
import com.cth2216.voiscribe.storage.CustomEndpoint
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.OpenAiSttModel
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import com.cth2216.voiscribe.storage.PolisherProviderKind
import com.cth2216.voiscribe.storage.ReasoningLevel
import com.cth2216.voiscribe.storage.SttApiProvider
import com.cth2216.voiscribe.storage.SttBackend
import com.cth2216.voiscribe.update.AppUpdateChecker
import kotlinx.coroutines.launch

private const val DEFAULT_TINYASR_ID = "tinyasr-ko"

enum class SettingsCategory(val title: String, val subtitle: String) {
    GENERAL("일반", "테마 안내, 클립보드 전용 모드, 온보딩"),
    MIC_RECORDING("마이크와 녹음", "시스템 기본 마이크, 권한, VAD, 최대 녹음 시간"),
    FLOATING_BUTTON("플로팅 버튼", "플로팅 마이크 버튼 표시 방식 및 차단 앱"),
    PERMISSIONS("권한", "접근성, 오버레이, 마이크 권한 상태 및 안내"),
    TRANSCRIPTION("음성 전사", "로컬 무료 모델(기본) 또는 API 전사 선택"),
    POLISHING("문장 교정", "원문 유지(기본 OFF) 또는 LLM 교정 설정"),
    API_CONNECTION("API 연결", "공급자별 공용 API 키, 예산·호출 상한, 대시보드"),
    DICTIONARY("개인 사전", "단어 추가·수정·삭제 및 가져오기/내보내기"),
    HISTORY("입력 기록", "기록 목록, 삭제 및 저장 여부"),
    SYNC("기기 동기화 (선택)", "PC와 기록·사전을 함께 쓸 때만 켜는 선택 기능"),
    ABOUT("정보", "앱 버전 v${BuildConfig.VERSION_NAME}, 업데이트 확인 및 오픈소스 라이선스 고지"),
}

private data class SharedKeyCardSpec(
    val slot: ApiKeySlot,
    val title: String,
    val role: String,
    val placeholder: String,
)

private val SHARED_KEY_CARDS = listOf(
    SharedKeyCardSpec(ApiKeySlot.GEMINI, "Google Gemini", "전사·교정 공용", "AIza... Gemini API 키"),
    SharedKeyCardSpec(ApiKeySlot.OPENAI, "OpenAI", "전사·교정 공용", "sk-... OpenAI API 키"),
    SharedKeyCardSpec(ApiKeySlot.GROQ, "Groq", "음성 전사", "gsk_... Groq API 키"),
    SharedKeyCardSpec(ApiKeySlot.ANTHROPIC, "Anthropic", "문장 교정", "sk-ant-... Anthropic API 키"),
)

private data class LicenseNoticeItem(
    val name: String,
    val license: String,
    val notice: String,
    val url: String,
)

private val OPEN_SOURCE_NOTICES = listOf(
    LicenseNoticeItem(
        name = "TinyASR (엔진 · 모델)",
        license = "Apache-2.0",
        notice = "dkaraush/tinyasr · TelegramMessenger/TinyASR",
        url = "https://github.com/dkaraush/tinyasr",
    ),
    LicenseNoticeItem(
        name = "YODAS v3 (TinyASR 학습 데이터)",
        license = "CC BY 3.0",
        notice = "ESPnet, CC BY 3.0",
        url = "https://huggingface.co/datasets/espnet/yodas3",
    ),
    LicenseNoticeItem(
        name = "Silero VAD",
        license = "MIT",
        notice = "Copyright (c) 2020-present Silero Team",
        url = "https://github.com/snakers4/silero-vad",
    ),
    LicenseNoticeItem(
        name = "whisper.cpp",
        license = "MIT",
        notice = "Copyright (c) 2023-2026 The ggml authors",
        url = "https://github.com/ggml-org/whisper.cpp",
    ),
    LicenseNoticeItem(
        name = "OpenAI Whisper",
        license = "MIT",
        notice = "Copyright (c) 2022 OpenAI",
        url = "https://github.com/openai/whisper",
    ),
)

private fun localModelShortNote(modelId: String): String = when (modelId) {
    "tinyasr-ko" -> "추천 · 초경량·초고속 한국어 전용 (자동 문장부호)"
    "whisper-small-q5" -> "영한 혼용 균형형 · 저사양 기기에서는 느릴 수 있음"
    "whisper-large-v3-turbo-q5" -> "고정확도, 저사양 기기 CPU에서는 느릴 수 있음"
    else -> ""
}

private fun formatSttSummary(state: MainUiSnapshot): String = when (val backend = state.settings.sttBackend) {
    SttBackend.Local -> {
        val name = state.localModels.firstOrNull { it.id == state.settings.localModelId }?.displayName
            ?: state.settings.localModelId
        "로컬 · $name"
    }
    is SttBackend.Api -> when (backend.provider) {
        SttApiProvider.GEMINI -> "Google · Gemini STT"
        SttApiProvider.GROQ -> "Groq · whisper-large-v3-turbo"
        SttApiProvider.OPENAI -> "OpenAI · ${state.settings.openAiSttModel.modelId}"
    }
}

private fun formatPolishSummary(state: MainUiSnapshot): String {
    if (state.settings.polishMode == PolishMode.RAW) {
        return "원문 그대로 (교정 OFF)"
    }
    val model = state.settings.selectedModel
    return when (model.provider) {
        PolisherProviderKind.GEMINI -> "Gemini · ${model.modelId}"
        PolisherProviderKind.OPENAI -> "OpenAI · ${model.modelId}"
        PolisherProviderKind.ANTHROPIC -> "Claude · ${model.modelId}"
        PolisherProviderKind.CUSTOM ->
            state.settings.selectedCustomEndpoint?.let { "${it.name} · ${it.model.ifBlank { "모델 미설정" }}" }
                ?: "커스텀 · 미설정"
    }
}

private fun openAiSttModelLabel(model: OpenAiSttModel): String = when (model) {
    OpenAiSttModel.GPT_TRANSCRIBE -> "gpt-transcribe (기본)"
    OpenAiSttModel.GPT_4O_MINI_TRANSCRIBE -> "gpt-4o-mini-transcribe (기존 설정 유지 · 2027-02-26 종료 예정)"
    OpenAiSttModel.WHISPER_1 -> "whisper-1 (기존 설정 유지 · 2027-02-26 종료 예정)"
}

private fun polisherProviderLabel(provider: PolisherProviderKind): String = when (provider) {
    PolisherProviderKind.GEMINI -> "Google Gemini"
    PolisherProviderKind.OPENAI -> "OpenAI"
    PolisherProviderKind.ANTHROPIC -> "Anthropic Claude"
    PolisherProviderKind.CUSTOM -> "커스텀 (OpenAI 호환)"
}

private fun defaultModelForProvider(provider: PolisherProviderKind): PolisherModel = when (provider) {
    PolisherProviderKind.GEMINI -> PolisherModel.GEMINI_3_5_FLASH_LITE
    PolisherProviderKind.OPENAI -> PolisherModel.GPT_6_LUNA
    PolisherProviderKind.ANTHROPIC -> PolisherModel.CLAUDE_HAIKU
    PolisherProviderKind.CUSTOM -> PolisherModel.CUSTOM
}

private fun keySlotForPolisherProvider(provider: PolisherProviderKind): ApiKeySlot = when (provider) {
    PolisherProviderKind.GEMINI -> ApiKeySlot.GEMINI
    PolisherProviderKind.OPENAI -> ApiKeySlot.OPENAI
    PolisherProviderKind.ANTHROPIC -> ApiKeySlot.ANTHROPIC
    PolisherProviderKind.CUSTOM -> ApiKeySlot.CUSTOM_POLISHER
}

@Composable
fun MainStatusScreen(
    state: MainUiSnapshot,
    onDownloadModel: (modelId: String, allowMetered: Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onOpenSettings: (SettingsCategory?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val overlayVisible by OverlayCoordinator.overlayVisible.collectAsState()
    val phase by OverlayCoordinator.phase.collectAsState()

    val micGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
    val overlayGranted = Settings.canDrawOverlays(context)
    val accessibilityGranted = isAccessibilityServiceEnabled(context)

    val sttBackend = state.settings.sttBackend
    val localReady = state.settings.localModelId in state.installedModelIds
    val apiReady = when (sttBackend) {
        SttBackend.Local -> false
        is SttBackend.Api -> ProviderFactory.keySlot(sttBackend.provider) in state.maskedApiKeys
    }
    val sttReady = when (sttBackend) {
        SttBackend.Local -> localReady
        is SttBackend.Api -> apiReady
    }

    val statusText = when (val p = phase) {
        is DictationPhase.Recording -> "녹음 중"
        is DictationPhase.Processing -> p.stage
        is DictationPhase.Error -> "오류: ${p.message}"
        else -> when {
            !sttReady && sttBackend == SttBackend.Local -> "무료 오프라인 모델 설치 필요"
            !sttReady && sttBackend is SttBackend.Api -> "${sttBackend.provider.label} API 키 미입력"
            !micGranted || !overlayGranted || !accessibilityGranted -> "권한 확인 필요"
            overlayVisible -> "플로팅 버튼 활성"
            else -> "준비됨"
        }
    }

    val dl = state.modelDownload
    val meteredPrompt = dl as? ModelDownloadState.NeedsMeteredConfirmation
    if (meteredPrompt != null) {
        MeteredDownloadConfirmDialog(
            bytes = meteredPrompt.bytes,
            onConfirm = { onDownloadModel(meteredPrompt.modelId, true) },
            onDismiss = onCancelDownload,
        )
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.voscribe_logo),
                    contentDescription = "Voiscribe",
                    modifier = Modifier.size(36.dp),
                )
                Column {
                    Text(
                        text = "Voiscribe",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "음성 입력 상태",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Button(onClick = { onOpenSettings(null) }) {
                Text("설정")
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("현재 상태", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(statusText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                when (phase) {
                    is DictationPhase.Recording -> {
                        OutlinedButton(onClick = { OverlayCoordinator.cancelRecording(context) }) {
                            Text("녹음 취소 (플로팅 버튼 길게 누르기)")
                        }
                    }
                    is DictationPhase.Processing -> {
                        OutlinedButton(onClick = { OverlayCoordinator.cancelProcessing(context) }) {
                            Text("인식 취소 (플로팅 버튼 길게 누르기)")
                        }
                    }
                    else -> Unit
                }
                if (!sttReady && sttBackend is SttBackend.Api) {
                    OutlinedButton(onClick = { onOpenSettings(SettingsCategory.API_CONNECTION) }) {
                        Text("API 연결에서 키 입력하기")
                    }
                }
            }
        }

        // Quick 1-step free local model install card if user skipped Step 5 in onboarding
        if (sttBackend == SttBackend.Local && !localReady) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "무료 오프라인 모델 설치 (TinyASR 한국어 · 약 40 MB)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "API 키나 인터넷 연결 없이 기기 안에서 바로 한국어 음성 인식을 사용할 수 있습니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    when {
                        dl is ModelDownloadState.Downloading && dl.modelId == DEFAULT_TINYASR_ID -> {
                            val progress = if (dl.totalBytes > 0L) {
                                (dl.doneBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else {
                                0f
                            }
                            Text(
                                text = "다운로드 중... ${formatBytesMb(dl.doneBytes)} / ${formatBytesMb(dl.totalBytes)} (${(progress * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = onCancelDownload) {
                                Text("다운로드 취소")
                            }
                        }
                        dl is ModelDownloadState.Verifying && dl.modelId == DEFAULT_TINYASR_ID -> {
                            Text("무결성 검증 및 압축 해제 중...", style = MaterialTheme.typography.bodySmall)
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = onCancelDownload) {
                                Text("취소")
                            }
                        }
                        else -> {
                            if (dl is ModelDownloadState.Failed && dl.modelId == DEFAULT_TINYASR_ID) {
                                Text(dl.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            } else if (dl is ModelDownloadState.Cancelled && dl.modelId == DEFAULT_TINYASR_ID) {
                                Text("다운로드가 취소되었습니다. 다시 누르면 이어받습니다.", style = MaterialTheme.typography.bodySmall)
                            }
                            Button(
                                onClick = { onDownloadModel(DEFAULT_TINYASR_ID, false) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("무료 오프라인 음성 인식 시작 (약 40 MB)")
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { onOpenSettings(SettingsCategory.TRANSCRIPTION) }) {
                            Text("다른 로컬 모델 선택")
                        }
                        TextButton(onClick = { onOpenSettings(SettingsCategory.API_CONNECTION) }) {
                            Text("API 키로 시작하기")
                        }
                    }
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusRow("플로팅 버튼", if (overlayVisible) "사용 중" else "대기")
                HorizontalDivider()
                StatusRow("접근성 서비스 권한", if (accessibilityGranted) "허용됨" else "필요")
                StatusRow("오버레이 권한", if (overlayGranted) "허용됨" else "필요")
                StatusRow("마이크 권한", if (micGranted) "허용됨" else "필요")
                HorizontalDivider()
                StatusRow("음성 전사", formatSttSummary(state))
                StatusRow("문장 교정", formatPolishSummary(state))
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("최근 입력", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                val recent = state.historyItems.take(3)
                if (recent.isEmpty()) {
                    Text(
                        text = "아직 입력 기록이 없습니다. 플로팅 버튼으로 음성을 입력해 보세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    recent.forEach { item ->
                        Text(
                            text = item.polishedText.ifBlank { item.rawText },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsHubScreen(
    state: MainUiSnapshot,
    vm: MainViewModel,
    snackbarHostState: SnackbarHostState,
    initialCategory: SettingsCategory? = null,
    onBackToMain: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onExportDictionary: () -> Unit,
    onImportDictionary: (DictionaryImportMode) -> Unit,
    onReplayOnboarding: () -> Unit,
) {
    var selectedCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
    val context = LocalContext.current

    BackHandler(enabled = selectedCategory != null) {
        selectedCategory = null
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text(selectedCategory?.title ?: "Voiscribe 설정") },
                navigationIcon = {
                    IconButton(onClick = {
                        if (selectedCategory != null) {
                            selectedCategory = null
                        } else {
                            onBackToMain()
                        }
                    }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "뒤로")
                    }
                },
            )
        },
    ) { innerPadding ->
        val cat = selectedCategory
        if (cat == null) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                items(SettingsCategory.entries) { item ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectedCategory = item },
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(item.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                                Text(item.subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                when (cat) {
                    SettingsCategory.GENERAL -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text("테마는 시스템 설정(라이트/다크 모드)을 자동으로 따릅니다.", style = MaterialTheme.typography.bodyMedium)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("클립보드 전용 모드")
                                Switch(
                                    checked = state.settings.clipboardOnlyMode,
                                    onCheckedChange = { vm.updateClipboardOnlyMode(it) },
                                )
                            }
                            OutlinedButton(onClick = onReplayOnboarding) {
                                Text("온보딩 안내 다시 보기 (5단계)")
                            }
                        }
                    }
                    SettingsCategory.MIC_RECORDING -> {
                        val micGranted = ContextCompat.checkSelfPermission(
                            context,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                        var maxRecInput by remember(state.settings.maxRecordingSec) {
                            mutableStateOf(state.settings.maxRecordingSec.toString())
                        }
                        var vadSilenceInput by remember(state.settings.vadSilenceSecs) {
                            mutableStateOf(state.settings.vadSilenceSecs.toString())
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            StatusRow("현재 입력 장치", "시스템 기본 마이크 (Android OS 관리)")
                            StatusRow("마이크 권한", if (micGranted) "허용됨" else "거부됨")
                            OutlinedTextField(
                                value = maxRecInput,
                                onValueChange = { maxRecInput = it },
                                label = { Text("최대 녹음 시간 (30~600초)") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(onClick = {
                                val clamped = (maxRecInput.toIntOrNull() ?: state.settings.maxRecordingSec).coerceIn(30, 600)
                                maxRecInput = clamped.toString()
                                vm.updateMaxRecordingSec(clamped)
                            }) {
                                Text("최대 녹음 시간 저장")
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text("음성 미감지 시 자동 종료 (VAD)")
                                Switch(
                                    checked = state.settings.vadAutoStopEnabled,
                                    onCheckedChange = {
                                        vm.updateVadSettings(it, state.settings.vadSilenceSecs)
                                    },
                                )
                            }
                            if (state.settings.vadAutoStopEnabled) {
                                OutlinedTextField(
                                    value = vadSilenceInput,
                                    onValueChange = { vadSilenceInput = it },
                                    label = { Text("VAD 무음 대기 시간 (0.8~5.0초)") },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                                Button(onClick = {
                                    val clamped = (vadSilenceInput.toFloatOrNull() ?: state.settings.vadSilenceSecs).coerceIn(0.8f, 5.0f)
                                    vadSilenceInput = clamped.toString()
                                    vm.updateVadSettings(true, clamped)
                                }) {
                                    Text("VAD 대기 시간 저장")
                                }
                            }
                        }
                    }
                    SettingsCategory.FLOATING_BUTTON -> {
                        var blockedInput by remember(state.settings.blockedPackages) {
                            mutableStateOf(state.settings.blockedPackages.joinToString("\n"))
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("플로팅 버튼 표시 모드", style = MaterialTheme.typography.titleSmall)
                            OverlayDisplayMode.entries.forEach { mode ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { vm.updateOverlayDisplayMode(mode) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = state.settings.overlayDisplayMode == mode,
                                        onClick = { vm.updateOverlayDisplayMode(mode) },
                                    )
                                    Text(mode.label)
                                }
                            }
                            Text(
                                text = "녹음 중이거나 로컬 인식 중일 때 플로팅 버튼을 길게 누르면 즉시 취소할 수 있습니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            OutlinedTextField(
                                value = blockedInput,
                                onValueChange = { blockedInput = it },
                                label = { Text("차단 앱 패키지 (줄바꿈 구분)") },
                                modifier = Modifier.fillMaxWidth(),
                                minLines = 3,
                            )
                            Button(onClick = {
                                val pkgs = blockedInput.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                                vm.updateBlockedPackages(pkgs)
                            }) {
                                Text("차단 앱 저장")
                            }
                        }
                    }
                    SettingsCategory.PERMISSIONS -> {
                        PermissionsSettingsSection()
                    }
                    SettingsCategory.TRANSCRIPTION -> {
                        TranscriptionSettingsSection(
                            state = state,
                            vm = vm,
                            onGoToApiConnection = { selectedCategory = SettingsCategory.API_CONNECTION },
                        )
                    }
                    SettingsCategory.POLISHING -> {
                        PolishingSettingsSection(
                            state = state,
                            vm = vm,
                            onGoToApiConnection = { selectedCategory = SettingsCategory.API_CONNECTION },
                        )
                    }
                    SettingsCategory.API_CONNECTION -> {
                        ApiConnectionSettingsSection(
                            state = state,
                            vm = vm,
                        )
                    }
                    SettingsCategory.DICTIONARY -> {
                        DictionaryTab(
                            state = state,
                            onUpsert = vm::upsertDictionaryEntry,
                            onDelete = vm::deleteDictionaryEntry,
                            onExportJson = onExportDictionary,
                            onImportMergeJson = { onImportDictionary(DictionaryImportMode.MERGE) },
                            onImportOverwriteJson = { onImportDictionary(DictionaryImportMode.OVERWRITE) },
                        )
                    }
                    SettingsCategory.HISTORY -> {
                        HistoryTab(
                            state = state,
                            onToggleSaveHistory = vm::updateSaveHistory,
                            onDeleteItem = vm::deleteHistoryItem,
                            onClearAll = vm::clearAllHistory,
                            onResetStats = vm::resetUsageStats,
                        )
                    }
                    SettingsCategory.SYNC -> {
                        SyncTab(
                            state = state,
                            onToggleSyncEnabled = vm::updateSyncEnabled,
                            onScanQr = onOpenQrScanner,
                            onPairManual = vm::pairWithCode,
                            onSyncNow = vm::syncNow,
                            onUnpair = vm::unpair,
                            onToggleSyncHistory = vm::updateSyncHistory,
                        )
                    }
                    SettingsCategory.ABOUT -> {
                        AboutSettingsSection()
                    }
                }
            }
        }
    }
}

@Composable
private fun TranscriptionSettingsSection(
    state: MainUiSnapshot,
    vm: MainViewModel,
    onGoToApiConnection: () -> Unit,
) {
    val isLocal = state.settings.sttBackend == SttBackend.Local
    val dl = state.modelDownload
    val isBusyDownloading = dl is ModelDownloadState.Downloading || dl is ModelDownloadState.Verifying
    val meteredPrompt = dl as? ModelDownloadState.NeedsMeteredConfirmation

    if (meteredPrompt != null) {
        MeteredDownloadConfirmDialog(
            bytes = meteredPrompt.bytes,
            onConfirm = { vm.downloadModel(meteredPrompt.modelId, allowMetered = true) },
            onDismiss = { vm.cancelModelDownload() },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (isLocal) {
                Button(
                    onClick = { vm.updateSttBackend(SttBackend.Local) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("로컬 (무료·오프라인)")
                }
                OutlinedButton(
                    onClick = {
                        val defaultProvider = if (ApiKeySlot.GEMINI in state.maskedApiKeys) {
                            SttApiProvider.GEMINI
                        } else {
                            SttApiProvider.GROQ
                        }
                        vm.updateSttBackend(SttBackend.Api(defaultProvider))
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("API (선택)")
                }
            } else {
                OutlinedButton(
                    onClick = { vm.updateSttBackend(SttBackend.Local) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("로컬 (무료·오프라인)")
                }
                Button(
                    onClick = {},
                    modifier = Modifier.weight(1f),
                ) {
                    Text("API (선택)")
                }
            }
        }

        if (isLocal) {
            Text(
                text = "API 키와 인터넷 없이 기기 안에서 직접 전사합니다. 저장 공간을 아끼기 위해 로컬 모델은 1종만 유지되며, 다른 모델을 설치하면 기존 모델은 안전하게 교체됩니다. 로컬 인식 중 플로팅 버튼을 길게 누르면 취소할 수 있습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val anyInstalled = state.installedModelIds.isNotEmpty()
            state.localModels.forEach { model ->
                val isInstalled = model.id in state.installedModelIds
                val isActive = isInstalled && state.settings.localModelId == model.id
                val isDownloadingThis = dl is ModelDownloadState.Downloading && dl.modelId == model.id
                val isVerifyingThis = dl is ModelDownloadState.Verifying && dl.modelId == model.id
                val isFailedThis = dl is ModelDownloadState.Failed && dl.modelId == model.id
                val isCancelledThis = dl is ModelDownloadState.Cancelled && dl.modelId == model.id
                val note = localModelShortNote(model.id)

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = if (isActive) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                RadioButton(
                                    selected = isActive,
                                    onClick = {
                                        if (!isActive && !isBusyDownloading) {
                                            vm.downloadModel(model.id, allowMetered = false)
                                        }
                                    },
                                )
                                Column {
                                    Text(
                                        text = if (model.id == DEFAULT_TINYASR_ID) {
                                            "${model.displayName} (추천)"
                                        } else {
                                            model.displayName
                                        },
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "약 ${formatBytesMb(model.downloadBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Text(
                                text = if (isActive) "설치됨" else if (isInstalled) "보유 중" else "미설치",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (isActive) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }

                        if (note.isNotBlank()) {
                            Text(
                                text = note,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        when {
                            isDownloadingThis -> {
                                val progress = if (dl.totalBytes > 0L) {
                                    (dl.doneBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else {
                                    0f
                                }
                                Text(
                                    text = "${formatBytesMb(dl.doneBytes)} / ${formatBytesMb(dl.totalBytes)} (${(progress * 100).toInt()}%)",
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                                OutlinedButton(onClick = { vm.cancelModelDownload() }) {
                                    Text("취소")
                                }
                            }
                            isVerifyingThis -> {
                                Text("무결성 검증 및 압축 해제 중...", style = MaterialTheme.typography.bodySmall)
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                                OutlinedButton(onClick = { vm.cancelModelDownload() }) {
                                    Text("취소")
                                }
                            }
                            else -> {
                                if (isFailedThis) {
                                    Text(
                                        text = dl.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else if (isCancelledThis) {
                                    Text(
                                        text = "다운로드가 취소되었습니다. 다시 누르면 이어받습니다.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (isActive) {
                                        OutlinedButton(
                                            onClick = { vm.deleteModel(model.id) },
                                            enabled = !isBusyDownloading,
                                            colors = ButtonDefaults.outlinedButtonColors(
                                                contentColor = MaterialTheme.colorScheme.error,
                                            ),
                                        ) {
                                            Text("삭제")
                                        }
                                    } else {
                                        Button(
                                            onClick = { vm.downloadModel(model.id, allowMetered = false) },
                                            enabled = !isBusyDownloading,
                                        ) {
                                            Text(
                                                when {
                                                    isCancelledThis || isFailedThis -> "이어받기"
                                                    anyInstalled -> "교체 설치"
                                                    else -> "설치"
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            val activeProvider = (state.settings.sttBackend as? SttBackend.Api)?.provider ?: SttApiProvider.GROQ
            val activeSlot = ProviderFactory.keySlot(activeProvider)
            val keyConfigured = activeSlot in state.maskedApiKeys

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("API 전사 공급자", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        Text(
                            text = if (keyConfigured) "키 등록됨" else "API 키 미등록",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (keyConfigured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }

                    val openAiSttDesc = if (
                        activeProvider == SttApiProvider.OPENAI &&
                        state.settings.openAiSttModel != OpenAiSttModel.GPT_TRANSCRIBE
                    ) {
                        "${state.settings.openAiSttModel.modelId} (기존 설정 유지)"
                    } else {
                        OpenAiSttModel.GPT_TRANSCRIBE.modelId
                    }
                    listOf(
                        SttApiProvider.GROQ to "whisper-large-v3-turbo · $0.04/시간 (최소 10초 과금)",
                        SttApiProvider.OPENAI to openAiSttDesc,
                        SttApiProvider.GEMINI to "gemini-transcribe-1",
                    ).forEach { (provider, desc) ->
                        val providerHasKey = ProviderFactory.keySlot(provider) in state.maskedApiKeys
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.updateSttBackend(SttBackend.Api(provider)) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = activeProvider == provider,
                                onClick = { vm.updateSttBackend(SttBackend.Api(provider)) },
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(provider.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(desc, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Text(
                                text = if (providerHasKey) "등록됨" else "미설정",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (providerHasKey) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    if (
                        activeProvider == SttApiProvider.OPENAI &&
                        state.settings.openAiSttModel != OpenAiSttModel.GPT_TRANSCRIBE
                    ) {
                        HorizontalDivider()
                        Text("OpenAI 전사 모델", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        listOf(state.settings.openAiSttModel, OpenAiSttModel.GPT_TRANSCRIBE).forEach { model ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { vm.updateOpenAiSttModel(model) },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = state.settings.openAiSttModel == model,
                                    onClick = { vm.updateOpenAiSttModel(model) },
                                )
                                Text(openAiSttModelLabel(model), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }

                    TextButton(onClick = onGoToApiConnection) {
                        Text("API 연결에서 공용 키 등록 및 상태 확인 →")
                    }
                }
            }
        }
    }
}

@Composable
private fun PolishingSettingsSection(
    state: MainUiSnapshot,
    vm: MainViewModel,
    onGoToApiConnection: () -> Unit,
) {
    val activeProvider = state.settings.selectedModel.provider
    val providerKeyConfigured = keySlotForPolisherProvider(activeProvider) in state.maskedApiKeys

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("교정 모드", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                PolishMode.entries.forEach { mode ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { vm.updatePolishMode(mode) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = state.settings.polishMode == mode,
                            onClick = { vm.updatePolishMode(mode) },
                        )
                        Column {
                            Text(
                                text = if (mode == PolishMode.RAW) "원문 그대로 (교정 OFF · 기본)" else mode.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = mode.description,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (state.settings.polishMode != PolishMode.RAW) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("교정 공급자", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                        if (activeProvider != PolisherProviderKind.CUSTOM) {
                            Text(
                                text = if (providerKeyConfigured) "키 등록됨" else "API 키 미등록",
                                style = MaterialTheme.typography.labelMedium,
                                color = if (providerKeyConfigured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            )
                        }
                    }

                    PolisherProviderKind.entries.filter { it != PolisherProviderKind.CUSTOM }.forEach { provider ->
                        val providerModelId = if (activeProvider == provider) {
                            state.settings.selectedModel.modelId
                        } else {
                            defaultModelForProvider(provider).modelId
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (activeProvider != provider) {
                                        vm.updateModel(defaultModelForProvider(provider))
                                    }
                                },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = activeProvider == provider,
                                onClick = {
                                    if (activeProvider != provider) {
                                        vm.updateModel(defaultModelForProvider(provider))
                                    }
                                },
                            )
                            Column {
                                Text(polisherProviderLabel(provider), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                                Text(
                                    text = providerModelId,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }

                    val activeEndpoint = state.settings.selectedCustomEndpoint
                        .takeIf { activeProvider == PolisherProviderKind.CUSTOM }
                    state.settings.customEndpoints.forEach { endpoint ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { vm.selectCustomEndpoint(endpoint.id) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(
                                selected = activeEndpoint?.id == endpoint.id,
                                onClick = { vm.selectCustomEndpoint(endpoint.id) },
                            )
                            Column {
                                Text(endpoint.name, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    text = "${endpoint.model.ifBlank { "모델 미설정" }} · ${endpoint.baseUrl}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                    if (state.settings.customEndpoints.isEmpty()) {
                        Text(
                            text = "Ollama 등 다른 서버를 쓰려면 API 연결 탭에서 커스텀 엔드포인트를 추가해 주세요.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }

                    HorizontalDivider()

                    if (activeProvider == PolisherProviderKind.CUSTOM) {
                        if (activeEndpoint == null) {
                            Text(
                                text = "사용할 커스텀 엔드포인트가 선택되지 않아 전사 원문을 그대로 입력합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        TextButton(onClick = onGoToApiConnection) {
                            Text("API 연결에서 커스텀 엔드포인트 관리 →")
                        }
                    } else {
                        val defaultModel = defaultModelForProvider(activeProvider)
                        val currentModel = state.settings.selectedModel
                        if (currentModel == defaultModel) {
                            Text(
                                text = "기본 모델: ${defaultModel.modelId}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            Text("교정 모델", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            listOf(currentModel, defaultModel).forEach { model ->
                                val isLegacy = model != defaultModel
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { vm.updateModel(model) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = currentModel == model,
                                        onClick = { vm.updateModel(model) },
                                    )
                                    Column {
                                        Text(
                                            text = if (isLegacy) "${model.modelId} (기존 설정 유지)" else "${model.modelId} (기본)",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                        )
                                        Text(model.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                        Text(
                            text = "교정 API 키가 없거나 오류가 발생해도 녹음은 중단되지 않으며 전사 원문을 자동으로 입력합니다.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        TextButton(onClick = onGoToApiConnection) {
                            Text("API 연결에서 공용 키 관리 →")
                        }
                    }
                }
            }

            Card(modifier = Modifier.fillMaxWidth()) {
                var reasoningMenuOpen by remember { mutableStateOf(false) }
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("추론 수준", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(
                        text = "기본은 모델 자체 설정을 사용합니다. 공급자를 바꿔도 유지됩니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Box {
                        OutlinedButton(
                            onClick = { reasoningMenuOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("${state.settings.polishReasoningLevel.label} ▾")
                        }
                        DropdownMenu(
                            expanded = reasoningMenuOpen,
                            onDismissRequest = { reasoningMenuOpen = false },
                        ) {
                            ReasoningLevel.entries.forEach { level ->
                                DropdownMenuItem(
                                    text = { Text(level.label) },
                                    leadingIcon = {
                                        RadioButton(
                                            selected = state.settings.polishReasoningLevel == level,
                                            onClick = null,
                                        )
                                    },
                                    onClick = {
                                        reasoningMenuOpen = false
                                        vm.updatePolishReasoningLevel(level)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Saved custom endpoints with their edit form; a new endpoint is edited with an empty ID. */
@Composable
private fun CustomEndpointsSection(state: MainUiSnapshot, vm: MainViewModel) {
    var editing by remember { mutableStateOf<CustomEndpoint?>(null) }
    var deleting by remember { mutableStateOf<CustomEndpoint?>(null) }
    val connection by vm.customConnection.collectAsState()
    val openForm = { endpoint: CustomEndpoint ->
        vm.resetCustomConnection()
        editing = endpoint
    }

    Text("커스텀 엔드포인트 (OpenAI 호환)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    Text(
        text = "문장 교정에 쓸 Ollama, OpenRouter 등의 서버를 이름을 붙여 여러 개 등록할 수 있습니다.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    state.settings.customEndpoints.forEach { endpoint ->
        val hasKey = endpoint.id in state.maskedEndpointKeys
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = endpoint.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = if (hasKey) "키 저장됨" else "키 없음",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (hasKey) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(endpoint.baseUrl, style = MaterialTheme.typography.bodySmall)
                Text("모델: ${endpoint.model.ifBlank { "미설정" }}", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { openForm(endpoint) }, enabled = !connection.busy) { Text("수정") }
                    OutlinedButton(
                        onClick = { deleting = endpoint },
                        enabled = !connection.busy,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    ) {
                        Text("삭제")
                    }
                }
                if (editing?.id == endpoint.id) {
                    HorizontalDivider()
                    CustomEndpointForm(endpoint, state.maskedEndpointKeys[endpoint.id], vm) { editing = null }
                }
            }
        }
    }
    if (editing?.id == "") {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                CustomEndpointForm(CustomEndpoint("", "", "", ""), null, vm) { editing = null }
            }
        }
    } else {
        OutlinedButton(
            onClick = { openForm(CustomEndpoint("", "", "", "")) },
            enabled = !connection.busy,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("+ 커스텀 엔드포인트 추가")
        }
    }

    deleting?.let { endpoint ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            text = { Text("'${endpoint.name}' 엔드포인트와 저장된 API 키를 삭제하시겠습니까?") },
            confirmButton = {
                TextButton(onClick = {
                    if (editing?.id == endpoint.id) editing = null
                    deleting = null
                    vm.deleteCustomEndpoint(endpoint)
                }) {
                    Text("삭제", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("취소") } },
        )
    }
}

@Composable
private fun CustomEndpointForm(initial: CustomEndpoint, maskedKey: String?, vm: MainViewModel, onClose: () -> Unit) {
    val connection by vm.customConnection.collectAsState()
    var name by remember { mutableStateOf(initial.name) }
    var baseUrl by remember { mutableStateOf(initial.baseUrl) }
    var keyInput by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(initial.model) }
    var menuOpen by remember { mutableStateOf(false) }
    var manualEntry by remember { mutableStateOf(false) }
    val current = connection.takeIf { it.baseUrl == baseUrl.trim() }
    val models = current?.models.orEmpty()

    OutlinedTextField(
        value = name,
        onValueChange = { name = it.take(60) },
        label = { Text("이름 (예: 내 Ollama)") },
        enabled = !connection.busy,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
    OutlinedTextField(
        value = baseUrl,
        onValueChange = {
            vm.resetCustomConnection()
            keyInput = ""
            baseUrl = it
        },
        label = { Text("Base URL (예: http://100.x.x.x:11434/v1)") },
        supportingText = {
            Text("외부 서버는 https://만 허용되며, 로컬(localhost/127.0.0.1) 및 Tailscale 서버는 HTTP를 허용합니다. 경로를 생략하면 /v1을 사용합니다.")
        },
        enabled = !connection.busy,
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
    OutlinedTextField(
        value = keyInput,
        onValueChange = {
            vm.resetCustomConnection()
            keyInput = it
        },
        label = { Text("API 키 (선택 · Ollama 등 로컬 서버는 비워도 됨)") },
        supportingText = { Text(if (maskedKey != null) "저장됨 ($maskedKey)" else "미설정 (키 없이 요청)") },
        enabled = !connection.busy,
        visualTransformation = PasswordVisualTransformation(),
        modifier = Modifier.fillMaxWidth(),
        singleLine = true,
    )
    if (maskedKey != null) {
        OutlinedButton(
            onClick = {
                keyInput = ""
                vm.deleteCustomEndpointKey(initial.id, baseUrl)
            },
            enabled = !connection.busy,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Text("키 삭제")
        }
    }
    OutlinedButton(
        onClick = { vm.testCustomEndpoint(initial.id, baseUrl, keyInput) },
        enabled = !connection.busy && baseUrl.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (connection.busy) "처리 중…" else "연결 테스트 · 모델 불러오기")
    }

    Text("교정 모델", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
    if (models.isEmpty()) {
        Text(
            text = if (model.isBlank()) "연결 테스트를 하면 여기에서 모델을 고를 수 있습니다." else "선택됨: $model",
            style = MaterialTheme.typography.bodyMedium,
        )
    } else {
        Box {
            OutlinedButton(onClick = { menuOpen = true }, modifier = Modifier.fillMaxWidth()) {
                Text("${model.ifBlank { "모델 선택" }} ▾", maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                models.forEach { id ->
                    DropdownMenuItem(
                        text = { Text(id) },
                        leadingIcon = { RadioButton(selected = id == model, onClick = null) },
                        onClick = {
                            menuOpen = false
                            model = id
                        },
                    )
                }
            }
        }
    }
    TextButton(onClick = { manualEntry = !manualEntry }) {
        Text(if (manualEntry) "직접 입력 닫기" else "목록에 없나요? 모델명 직접 입력")
    }
    if (manualEntry) {
        OutlinedTextField(
            value = model,
            onValueChange = { model = it },
            label = { Text("모델명 (예: qwen3:8b)") },
            enabled = !connection.busy,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
    }
    current?.message?.let { message ->
        Text(
            text = message,
            style = MaterialTheme.typography.bodySmall,
            color = if (current.isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { vm.saveCustomEndpoint(CustomEndpoint(initial.id, name, baseUrl, model), keyInput, onClose) },
            enabled = !connection.busy && name.isNotBlank() && baseUrl.isNotBlank() && model.isNotBlank(),
        ) {
            Text("저장")
        }
        OutlinedButton(onClick = onClose, enabled = !connection.busy) { Text("취소") }
    }
}

@Composable
private fun ApiConnectionSettingsSection(
    state: MainUiSnapshot,
    vm: MainViewModel,
) {
    var budgetInput by remember(state.settings.monthlyBudgetLimitUsd) {
        mutableStateOf(state.settings.monthlyBudgetLimitUsd.toString())
    }
    var perMinInput by remember(state.settings.maxCallsPerMinute) {
        mutableStateOf(state.settings.maxCallsPerMinute.toString())
    }
    var perDayInput by remember(state.settings.maxCallsPerDay) {
        mutableStateOf(state.settings.maxCallsPerDay.toString())
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "무료 로컬 음성 인식만 사용한다면 API 키를 입력할 필요가 없습니다. 선택적으로 API 전사나 문장 교정을 켤 때만 필요한 공급자 키를 등록하세요.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        SHARED_KEY_CARDS.forEach { spec ->
            val masked = state.maskedApiKeys[spec.slot]
            val configured = masked != null
            var inputVal by remember(spec.slot) { mutableStateOf("") }

            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(spec.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text(spec.role, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            text = if (configured) "키 저장됨" else "미설정",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (configured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                    if (masked != null) {
                        Text(
                            text = "현재 키: $masked",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = inputVal,
                        onValueChange = { inputVal = it },
                        label = { Text(spec.placeholder) },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                vm.saveProviderApiKey(spec.slot, inputVal)
                                inputVal = ""
                            },
                            enabled = inputVal.isNotBlank(),
                        ) {
                            Text("저장")
                        }
                        if (configured) {
                            OutlinedButton(
                                onClick = { vm.saveProviderApiKey(spec.slot, "") },
                                colors = ButtonDefaults.outlinedButtonColors(
                                    contentColor = MaterialTheme.colorScheme.error,
                                ),
                            ) {
                                Text("삭제")
                            }
                        }
                    }
                }
            }
        }

        CustomEndpointsSection(state, vm)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("월 예산 한도 및 호출 상한", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "로컬 무료 전사(원문 그대로)는 예산·호출 상한과 무관하게 오프라인으로 계속 동작합니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = budgetInput,
                    onValueChange = { budgetInput = it },
                    label = { Text("월 예산 한도 (0.5~500.0 USD)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(onClick = {
                    val clamped = (budgetInput.toDoubleOrNull() ?: state.settings.monthlyBudgetLimitUsd).coerceIn(0.5, 500.0)
                    budgetInput = clamped.toString()
                    vm.updateMonthlyBudgetLimitUsd(clamped)
                }) {
                    Text("예산 한도 저장")
                }

                HorizontalDivider()

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = perMinInput,
                        onValueChange = { perMinInput = it },
                        label = { Text("분당 상한 (1~120)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    OutlinedTextField(
                        value = perDayInput,
                        onValueChange = { perDayInput = it },
                        label = { Text("일일 상한 (1~5000)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                }
                Button(onClick = {
                    val minVal = (perMinInput.toIntOrNull() ?: state.settings.maxCallsPerMinute).coerceIn(1, 120)
                    val dayVal = (perDayInput.toIntOrNull() ?: state.settings.maxCallsPerDay).coerceIn(1, 5000)
                    perMinInput = minVal.toString()
                    perDayInput = dayVal.toString()
                    vm.updateCallLimits(minVal, dayVal)
                }) {
                    Text("호출 상한 저장")
                }
            }
        }

        UsageDashboardCards(
            state = state,
            onRecoverCorrupt = vm::recoverCorruptUsageFiles,
            onResetStats = vm::resetUsageStats,
        )
    }
}

@Composable
private fun UpdateCheckCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Result<AppUpdateChecker.UpdateInfo>?>(null) }
    var browserError by remember { mutableStateOf(false) }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("앱 업데이트", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(
                text = "버튼을 누를 때만 GitHub에서 최신 버전을 확인합니다. 자동으로 확인하지 않습니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                enabled = !checking,
                onClick = {
                    checking = true
                    result = null
                    browserError = false
                    scope.launch {
                        result = AppUpdateChecker.check()
                        checking = false
                    }
                },
            ) {
                Text(if (checking) "확인 중..." else "업데이트 확인")
            }
            result?.onSuccess { info ->
                Text(
                    text = if (info.updateAvailable) {
                        "새 버전 v${info.latestVersion} 사용 가능"
                    } else {
                        "최신 버전입니다 (v${info.currentVersion})"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (info.updateAvailable) {
                    Button(
                        onClick = {
                            val open = Intent(Intent.ACTION_VIEW, Uri.parse(info.releaseUrl))
                            browserError = runCatching { context.startActivity(open) }.isFailure
                        },
                    ) {
                        Text("GitHub 릴리즈에서 다운로드")
                    }
                }
            }
            val error = result?.exceptionOrNull()?.message
                ?: "브라우저를 열 수 없습니다. 브라우저 앱이 설치되어 있는지 확인해 주세요.".takeIf { browserError }
            if (error != null) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun AboutSettingsSection() {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Image(
                    painter = painterResource(id = R.drawable.voscribe_logo),
                    contentDescription = "Voiscribe",
                    modifier = Modifier.size(40.dp),
                )
                Column {
                    Text("Voiscribe", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        text = "버전 v${BuildConfig.VERSION_NAME} · 무료·오프라인 우선 Android 음성 입력 도구",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        UpdateCheckCard()

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("오픈소스 라이선스 및 출처 고지", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "Voiscribe 로컬 음성 인식 기능은 아래 오픈소스 엔진·모델·데이터를 사용합니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OPEN_SOURCE_NOTICES.forEachIndexed { idx, item ->
                    if (idx > 0) HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = item.name,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = item.license,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Text(item.notice, style = MaterialTheme.typography.bodySmall)
                        Text(
                            text = item.url,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PermissionsSettingsSection() {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var refreshTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val accessibilityEnabled = remember(refreshTick) {
        VoiscribeAccessibilityService.isConnected() || isAccessibilityServiceEnabled(context)
    }
    val overlayGranted = remember(refreshTick) { Settings.canDrawOverlays(context) }
    val micGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                StatusRow("접근성 서비스 권한", if (accessibilityEnabled) "허용됨" else "필요")
                StatusRow("다른 앱 위에 표시(오버레이)", if (overlayGranted) "허용됨" else "필요")
                StatusRow("마이크 권한", if (micGranted) "허용됨" else "필요")
            }
        }

        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }) {
            Text("접근성 서비스 설정 열기")
        }

        if (restrictedSettingsStepState(accessibilityEnabled) == RestrictedSettingsStepState.NEEDED_IF_BLOCKED) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "'제한된 설정' 팝업으로 막힌 경우 (Android 13+)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "먼저 접근성 켜기를 한 번 시도해 '보안을 위해 제한된 설정' 팝업이 떴다면, " +
                            "앱 정보 열기 → 우측 상단 ⋮ (더보기) → '제한된 설정 허용' (지문/PIN 확인) 후 다시 접근성을 켜세요.\n" +
                            "※ ⋮ 메뉴가 안 보이면 먼저 접근성 켜기를 한 번 시도해 주세요.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedButton(onClick = { openAppDetails(context) }) {
                        Text("앱 정보 열기")
                    }
                }
            }
        }

        OutlinedButton(onClick = {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }) {
            Text("다른 앱 위에 표시(오버레이) 권한 열기")
        }
    }
}

internal fun isAccessibilityServiceListed(enabledServices: String?, packageName: String): Boolean {
    if (enabledServices.isNullOrBlank() || packageName.isBlank()) return false
    val prefix = "$packageName/"
    return enabledServices.split(':').any { it.trim().startsWith(prefix) }
}

internal fun isAccessibilityServiceEnabled(context: android.content.Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    )
    return isAccessibilityServiceListed(enabled, context.packageName)
}
