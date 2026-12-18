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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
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
import com.cth2216.voiscribe.R
import com.cth2216.voiscribe.overlay.OverlayCoordinator
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel

enum class SettingsCategory(val title: String, val subtitle: String) {
    GENERAL("일반", "언어, 테마, 알림 설정"),
    MIC_RECORDING("마이크와 녹음", "시스템 기본 마이크, 권한, VAD, 최대 녹음 시간"),
    FLOATING_BUTTON("플로팅 버튼", "플로팅 마이크 버튼 사용 및 표시 방식"),
    PERMISSIONS("권한", "접근성, 오버레이, 마이크 권한 상태 및 안내"),
    TRANSCRIPTION("음성 전사", "전사 제공자 및 모델"),
    POLISHING("문장 교정", "교정 사용 여부, 제공자 및 모델"),
    API_CONNECTION("API 연결", "API 키 관리, 연결 상태, 월 예산 한도"),
    DICTIONARY("개인 사전", "단어 추가·수정·삭제 및 가져오기/내보내기"),
    HISTORY("입력 기록", "기록 목록, 삭제 및 저장 여부"),
    SYNC("동기화", "Tailscale 동기화 및 기기 페어링"),
    ABOUT("정보", "앱 버전, Voiscribe 브랜드 및 라이선스"),
}

@Composable
fun MainStatusScreen(
    state: MainUiSnapshot,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val overlayVisible by OverlayCoordinator.overlayVisible.collectAsState()
    val micGranted = ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED
    val overlayGranted = Settings.canDrawOverlays(context)
    val accessibilityGranted = isAccessibilityServiceEnabled(context)

    val statusText = when {
        !state.hasApiKey -> "API 키 미입력"
        !micGranted || !overlayGranted || !accessibilityGranted -> "권한 확인 필요"
        overlayVisible -> "플로팅 버튼 활성"
        else -> "준비됨"
    }

    val polishSummary = if (state.settings.polishMode == PolishMode.RAW) {
        "사용 안 함 (원문)"
    } else {
        "Gemini · ${state.settings.selectedModel.name}"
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
            Button(onClick = onOpenSettings) {
                Text("설정")
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("현재 상태", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(statusText, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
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
                StatusRow("음성 전사", "Google · Gemini STT")
                StatusRow("문장 교정", polishSummary)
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
    onBackToMain: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onExportDictionary: () -> Unit,
    onImportDictionary: (DictionaryImportMode) -> Unit,
    onReplayOnboarding: () -> Unit,
) {
    var selectedCategory by remember { mutableStateOf<SettingsCategory?>(null) }
    val context = LocalContext.current

    BackHandler(enabled = selectedCategory != null) {
        selectedCategory = null
    }

    Scaffold(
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
                                Text("온보딩 안내 다시 보기")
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
                                    Text(mode.name)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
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
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            }) {
                                Text("접근성 서비스 설정 열기")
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
                    SettingsCategory.TRANSCRIPTION -> {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            StatusRow("전사 제공자", "Google · Gemini STT")
                            Text("API 연결 메뉴에서 Gemini API 키를 관리할 수 있습니다.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    SettingsCategory.POLISHING -> {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("교정 모드", style = MaterialTheme.typography.titleSmall)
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
                                    Text(mode.name)
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("교정 모델", style = MaterialTheme.typography.titleSmall)
                            PolisherModel.entries.forEach { model ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { vm.updateModel(model) },
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    RadioButton(
                                        selected = state.settings.selectedModel == model,
                                        onClick = { vm.updateModel(model) },
                                    )
                                    Text(model.name)
                                }
                            }
                        }
                    }
                    SettingsCategory.API_CONNECTION -> {
                        var apiKeyInput by remember { mutableStateOf("") }
                        var budgetInput by remember(state.settings.monthlyBudgetLimitUsd) {
                            mutableStateOf(state.settings.monthlyBudgetLimitUsd.toString())
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            StatusRow("API 키 상태", if (state.hasApiKey) "키 저장됨 (${state.maskedApiKey})" else "미설정")
                            OutlinedTextField(
                                value = apiKeyInput,
                                onValueChange = { apiKeyInput = it },
                                label = { Text("Gemini API 키") },
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(onClick = {
                                if (apiKeyInput.isNotBlank()) {
                                    vm.saveApiKey(apiKeyInput)
                                    apiKeyInput = ""
                                }
                            }) {
                                Text("저장")
                            }
                            HorizontalDivider()
                            OutlinedTextField(
                                value = budgetInput,
                                onValueChange = { budgetInput = it },
                                label = { Text("월 예산 한도 (0.5~500.0 USD)") },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Button(onClick = {
                                val clamped = (budgetInput.toDoubleOrNull() ?: state.settings.monthlyBudgetLimitUsd).coerceIn(0.5, 500.0)
                                budgetInput = clamped.toString()
                                vm.updateMonthlyBudgetLimitUsd(clamped)
                            }) {
                                Text("예산 한도 저장")
                            }
                            if (state.storageCorruptMessage != null) {
                                OutlinedButton(onClick = { vm.recoverCorruptUsageFiles() }) {
                                    Text("손상된 사용량 저장소 복구")
                                }
                            }
                        }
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
                            onScanQr = onOpenQrScanner,
                            onPairManual = vm::pairWithCode,
                            onSyncNow = vm::syncNow,
                            onUnpair = vm::unpair,
                            onToggleSyncHistory = vm::updateSyncHistory,
                        )
                    }
                    SettingsCategory.ABOUT -> {
                        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Image(
                                    painter = painterResource(id = R.drawable.voscribe_logo),
                                    contentDescription = "Voiscribe",
                                    modifier = Modifier.size(40.dp),
                                )
                                Column {
                                    Text("Voiscribe", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    Text("Android 음성 입력 도구", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun isAccessibilityServiceEnabled(context: android.content.Context): Boolean {
    val enabled = Settings.Secure.getString(
        context.contentResolver,
        Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
    ) ?: return false
    return enabled.contains(context.packageName)
}
