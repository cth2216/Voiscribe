package com.cth2216.voiscribe.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.cth2216.voiscribe.SyncUiState
import com.cth2216.voiscribe.budget.BudgetLevel
import com.cth2216.voiscribe.overlay.OverlayCoordinator
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.OverlayDisplayMode
import com.cth2216.voiscribe.storage.PolishMode
import com.cth2216.voiscribe.storage.PolisherModel
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun UsageDashboardCards(
    state: MainUiSnapshot,
    onRecoverCorrupt: () -> Unit,
    onResetStats: (() -> Unit)? = null,
) {
    val stats = state.dashboard

    if (state.storageCorruptMessage != null) {
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "예산/사용량 파일 손상 감지 (안전 차단)",
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Text(
                    text = state.storageCorruptMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
                Button(onClick = onRecoverCorrupt) {
                    Text("손상 파일 백업 및 복구")
                }
            }
        }
    }

    if (stats != null) {
        val budget = stats.budget
        val progress = (budget.percentUsed / 100.0).toFloat().coerceIn(0f, 1f)
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(
                containerColor = when (budget.level) {
                    BudgetLevel.EXCEEDED -> MaterialTheme.colorScheme.errorContainer
                    BudgetLevel.WARNING -> MaterialTheme.colorScheme.tertiaryContainer
                    BudgetLevel.OK -> MaterialTheme.colorScheme.surfaceVariant
                },
            ),
        ) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "월 예산 한도 (${budget.monthKey})",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (onResetStats != null) {
                        TextButton(onClick = onResetStats) {
                            Text("통계 초기화")
                        }
                    }
                }
                Text(
                    text = String.format(
                        Locale.US,
                        "$%.4f / $%.2f (약 %,d원 · %.1f%%)",
                        budget.monthlySpentUsd,
                        budget.monthlyLimitUsd,
                        budget.monthlySpentKrw.roundToInt(),
                        budget.percentUsed,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                )
                LinearProgressIndicator(
                    progress = { progress },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "경고선: %d%% ($%.2f) · 도달 시 유료 API 자동 차단 ($%.2f)",
                        budget.warnPercent,
                        budget.warnThresholdUsd,
                        budget.monthlyLimitUsd,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
                budget.message?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("받아쓴 단어 · 글자 수", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                StatRow("오늘", "${stats.todayWords}단어 / ${stats.todayChars}자")
                StatRow("이번 달", "${stats.monthWords}단어 / ${stats.monthChars}자")
                StatRow("전체 누적", "${stats.totalWords}단어 / ${stats.totalChars}자")
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("토큰 · 예상 금액 · 지연", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                StatRow("이번 달 STT 토큰", "입력 ${stats.monthSttInputTokens} / 출력 ${stats.monthSttOutputTokens}")
                StatRow("이번 달 교정 토큰", "입력 ${stats.monthPolishInputTokens} / 출력 ${stats.monthPolishOutputTokens}")
                StatRow("전체 STT 토큰", "입력 ${stats.totalSttInputTokens} / 출력 ${stats.totalSttOutputTokens}")
                StatRow("전체 교정 토큰", "입력 ${stats.totalPolishInputTokens} / 출력 ${stats.totalPolishOutputTokens}")
                HorizontalDivider()
                StatRow(
                    "누적 예상 금액",
                    String.format(Locale.US, "$%.4f (약 %,d원)", stats.totalCostUsd, stats.totalCostKrw.roundToInt()),
                )
                StatRow("총 녹음 시간", String.format(Locale.US, "%.1f초 (%d회 호출)", stats.totalAudioDurationSec, stats.totalCalls))
                StatRow("평균 변환 지연", "${stats.avgLatencyMs} ms")
            }
        }
    }
}

@Composable
fun DashboardTab(
    state: MainUiSnapshot,
    onRecoverCorrupt: () -> Unit,
    onSyncNow: () -> Unit,
) {
    val context = LocalContext.current
    val overlayVisible by OverlayCoordinator.overlayVisible.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("플로팅 마이크 빠른 제어", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = "현재 모드: ${state.settings.polishMode.label}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { OverlayCoordinator.toggleManualOverlay(context) },
                    ) {
                        Text(if (overlayVisible) "플로팅 아이콘 숨기기" else "플로팅 아이콘 표시")
                    }
                    if (state.settings.syncEnabled && state.settings.isPaired) {
                        OutlinedButton(onClick = onSyncNow) {
                            Text("지금 동기화")
                        }
                    }
                }
            }
        }

        UsageDashboardCards(
            state = state,
            onRecoverCorrupt = onRecoverCorrupt,
        )
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(value, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun HistoryTab(
    state: MainUiSnapshot,
    onToggleSaveHistory: (Boolean) -> Unit,
    onDeleteItem: (String) -> Unit,
    onClearAll: () -> Unit,
    onResetStats: () -> Unit,
) {
    val context = LocalContext.current
    var showRawMap by remember { mutableStateOf(mapOf<String, Boolean>()) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("입력 기록 저장 (최근 200건)", style = MaterialTheme.typography.titleSmall)
            Switch(
                checked = state.settings.saveHistory,
                onCheckedChange = onToggleSaveHistory,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onClearAll) { Text("기록 전체 삭제") }
            OutlinedButton(onClick = onResetStats) { Text("통계 초기화 (원장 보존)") }
        }

        if (state.historyItems.isEmpty()) {
            Text(
                text = "저장된 받아쓰기 기록이 없습니다.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 24.dp),
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(state.historyItems, key = { it.eventId }) { item ->
                    val showRaw = showRawMap[item.eventId] == true
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = if (showRaw) item.rawText else item.polishedText,
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Text(
                                text = String.format(
                                    Locale.US,
                                    "%s · %d단어 · 토큰 %d/%d · $%.4f (약 %d원) · %dms",
                                    item.mode,
                                    item.wordCount,
                                    item.sttInputTokens + item.polishInputTokens,
                                    item.sttOutputTokens + item.polishOutputTokens,
                                    item.estimatedCostUsd,
                                    item.estimatedCostKrw.roundToInt(),
                                    item.totalLatencyMs,
                                ),
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        copyToClipboard(context, if (showRaw) item.rawText else item.polishedText)
                                    },
                                ) { Text("복사") }
                                TextButton(
                                    onClick = {
                                        showRawMap = showRawMap.toMutableMap().apply { put(item.eventId, !showRaw) }
                                    },
                                ) { Text(if (showRaw) "교정문 보기" else "원문 보기") }
                                TextButton(onClick = { onDeleteItem(item.eventId) }) { Text("삭제") }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun DictionaryTab(
    state: MainUiSnapshot,
    onUpsert: (id: String?, term: String, aliasesCsv: String, category: String?, note: String?) -> Unit,
    onDelete: (String) -> Unit,
    onExportJson: () -> Unit,
    onImportMergeJson: () -> Unit,
    onImportOverwriteJson: () -> Unit,
) {
    var editingEntry by remember { mutableStateOf<DictionaryEntry?>(null) }
    var showDialog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    editingEntry = null
                    showDialog = true
                },
            ) { Text("용어 추가") }
            OutlinedButton(onClick = onExportJson) { Text("JSON 내보내기") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onImportMergeJson) { Text("JSON 병합 가져오기") }
            OutlinedButton(onClick = onImportOverwriteJson) { Text("JSON 덮어쓰기") }
        }

        if (state.dictionaryEntries.isEmpty()) {
            Text(
                text = "등록된 개인 사전 용어가 없습니다. 자주 쓰는 영어 개발 용어·고유명사를 추가하세요.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 16.dp),
            )
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.dictionaryEntries, key = { it.id }) { entry ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(entry.term, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            if (entry.aliases.isNotEmpty()) {
                                Text("별칭: ${entry.aliases.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (!entry.note.isNullOrBlank()) {
                                Text("메모: ${entry.note}", style = MaterialTheme.typography.bodySmall)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = {
                                        editingEntry = entry
                                        showDialog = true
                                    },
                                ) { Text("편집") }
                                TextButton(onClick = { onDelete(entry.id) }) { Text("삭제") }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDialog) {
        DictionaryEditDialog(
            initial = editingEntry,
            onDismiss = { showDialog = false },
            onSave = { term, aliases, cat, note ->
                onUpsert(editingEntry?.id, term, aliases, cat, note)
                showDialog = false
            },
        )
    }
}

@Composable
private fun DictionaryEditDialog(
    initial: DictionaryEntry?,
    onDismiss: () -> Unit,
    onSave: (term: String, aliasesCsv: String, category: String?, note: String?) -> Unit,
) {
    var term by remember { mutableStateOf(initial?.term.orEmpty()) }
    var aliases by remember { mutableStateOf(initial?.aliases?.joinToString(", ").orEmpty()) }
    var category by remember { mutableStateOf(initial?.category ?: DictionaryStore.VALID_CATEGORIES.first()) }
    var note by remember { mutableStateOf(initial?.note.orEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "사전 용어 추가" else "사전 용어 편집") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = term, onValueChange = { term = it }, label = { Text("표준 용어") })
                OutlinedTextField(value = aliases, onValueChange = { aliases = it }, label = { Text("별칭 (쉼표 구분)") })
                OutlinedTextField(value = category, onValueChange = { category = it }, label = { Text("분류 (app/dev/person 등)") })
                OutlinedTextField(value = note, onValueChange = { note = it }, label = { Text("교정 메모") })
            }
        },
        confirmButton = {
            Button(onClick = { onSave(term, aliases, category, note) }) { Text("저장") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("취소") }
        },
    )
}

@Composable
fun SyncTab(
    state: MainUiSnapshot,
    onToggleSyncEnabled: (Boolean) -> Unit,
    onScanQr: () -> Unit,
    onPairManual: (String) -> Unit,
    onSyncNow: () -> Unit,
    onUnpair: () -> Unit,
    onToggleSyncHistory: (Boolean) -> Unit,
) {
    var manualCode by remember { mutableStateOf("") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "기기 동기화 (선택)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Switch(
                        checked = state.settings.syncEnabled,
                        onCheckedChange = onToggleSyncEnabled,
                    )
                }
                Text(
                    text = "PC와 스마트폰에서 입력 기록·개인 사전을 함께 쓰고 싶을 때만 켜는 선택 기능입니다. " +
                        "한 기기만 사용한다면 꺼둔 채로 완전히 무료·오프라인 사용이 가능합니다.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (!state.settings.syncEnabled) {
            return@Column
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Tailscale 직결 동기화 상태", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (state.settings.isPaired) {
                    Text("페어링됨: ${state.settings.syncPeerDeviceId} (${state.settings.syncHost}:${state.settings.syncPort})")
                    if (state.settings.lastSyncedAt.isNotBlank()) {
                        Text("마지막 동기화: ${state.settings.lastSyncedAt}", style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = onSyncNow,
                            enabled = state.syncState !is SyncUiState.Syncing,
                        ) {
                            Text(if (state.syncState is SyncUiState.Syncing) "동기화 중..." else "지금 동기화")
                        }
                        OutlinedButton(onClick = onUnpair) { Text("페어링 해제") }
                    }
                } else {
                    Text("아직 Windows 호스트와 페어링되지 않았습니다. PC와 스마트폰에 Tailscale을 로그인한 뒤 아래에서 페어링하세요.")
                }
                when (val s = state.syncState) {
                    is SyncUiState.Success -> Text(
                        "최근 동기화 성공: ${s.summary.pagesFetched}페이지 · 사전 +${s.summary.dictionaryInserted}/${s.summary.dictionaryUpdated}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    is SyncUiState.Error -> Text(
                        s.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    else -> Unit
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Windows 호스트 페어링", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "Windows Voiscribe의 '기기 동기화 (선택)' 화면에서 QR 코드를 스캔하거나 연결 코드(voiscribe://pair?...)를 붙여넣으세요. " +
                        "모든 API 키와 녹음 음성은 절대 전송되지 않습니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                Button(onClick = onScanQr, modifier = Modifier.fillMaxWidth()) {
                    Text("QR 코드 스캔")
                }
                OutlinedTextField(
                    value = manualCode,
                    onValueChange = { manualCode = it },
                    label = { Text("수동 연결 코드 (voiscribe://pair?...)") },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Button(
                    onClick = {
                        onPairManual(manualCode)
                        manualCode = ""
                    },
                    enabled = manualCode.isNotBlank(),
                ) {
                    Text("연결 코드로 페어링")
                }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("입력 기록 텍스트 동기화", style = MaterialTheme.typography.titleSmall)
                Text(
                    "꺼도 개인 사전과 PC+Android 합산 사용량·예산은 계속 동기화됩니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Switch(
                checked = state.settings.syncHistory,
                onCheckedChange = onToggleSyncHistory,
            )
        }
    }
}

@Composable
fun SettingsTab(
    state: MainUiSnapshot,
    onSaveApiKey: (String) -> Unit,
    onSelectModel: (PolisherModel) -> Unit,
    onSelectPolishMode: (PolishMode) -> Unit,
    onSelectOverlayMode: (OverlayDisplayMode) -> Unit,
    onToggleClipboardOnly: (Boolean) -> Unit,
    onChangeMaxRecSec: (Int) -> Unit,
    onChangeVadSettings: (Boolean, Float) -> Unit,
    onChangeMonthlyLimit: (Double) -> Unit,
    onUpdateBlockedPackages: (Set<String>) -> Unit,
    onReopenOnboarding: () -> Unit,
) {
    var apiKeyInput by remember { mutableStateOf("") }
    var budgetLimitInput by remember(state.settings.monthlyBudgetLimitUsd) {
        mutableStateOf(String.format(Locale.US, "%.2f", state.settings.monthlyBudgetLimitUsd))
    }
    var blockedPackagesText by remember(state.settings.blockedPackages) {
        mutableStateOf(state.settings.blockedPackages.sorted().joinToString("\n"))
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Gemini API 키 (Android Keystore 암호화)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("현재 저장된 키: ${state.maskedApiKey}", style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    value = apiKeyInput,
                    onValueChange = { apiKeyInput = it },
                    label = { Text("새 Gemini API 키 입력") },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            onSaveApiKey(apiKeyInput)
                            apiKeyInput = ""
                        },
                        enabled = apiKeyInput.isNotBlank(),
                    ) { Text("키 저장") }
                    if (state.hasApiKey) {
                        OutlinedButton(onClick = { onSaveApiKey("") }) { Text("키 삭제") }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("교정 모델 선택", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                PolisherModel.entries.forEach { model ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = state.settings.selectedModel == model,
                            onClick = { onSelectModel(model) },
                        )
                        Column {
                            Text(model.label, style = MaterialTheme.typography.bodyMedium)
                            Text(model.description, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("교정 모드", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                PolishMode.entries.forEach { mode ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        RadioButton(
                            selected = state.settings.polishMode == mode,
                            onClick = { onSelectPolishMode(mode) },
                        )
                        Column {
                            Text(mode.label, style = MaterialTheme.typography.bodyMedium)
                            Text(mode.description, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("플로팅 아이콘 및 입력 방식", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                OverlayDisplayMode.entries.forEach { mode ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = state.settings.overlayDisplayMode == mode,
                            onClick = { onSelectOverlayMode(mode) },
                        )
                        Text(mode.label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("클립보드 복사 전용 모드", style = MaterialTheme.typography.bodyMedium)
                        Text("접근성 자동 입력 대신 항상 클립보드 복사만 수행합니다.", style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(
                        checked = state.settings.clipboardOnlyMode,
                        onCheckedChange = onToggleClipboardOnly,
                    )
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("녹음 시간 및 월 예산 한도", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("최대 녹음 시간: ${state.settings.maxRecordingSec}초 (30초~600초, 종료 10초 전 카운트다운)")
                Slider(
                    value = state.settings.maxRecordingSec.toFloat(),
                    onValueChange = { onChangeMaxRecSec(it.roundToInt()) },
                    valueRange = 30f..600f,
                    steps = 18,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("무음 감지 자동 종료 (VAD)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = state.settings.vadAutoStopEnabled,
                        onCheckedChange = { onChangeVadSettings(it, state.settings.vadSilenceSecs) },
                    )
                }
                if (state.settings.vadAutoStopEnabled) {
                    Text(
                        "발화 후 무음 대기 시간: ${String.format(Locale.US, "%.1f", state.settings.vadSilenceSecs)}초",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Slider(
                        value = state.settings.vadSilenceSecs,
                        onValueChange = { onChangeVadSettings(true, (it * 5f).roundToInt() / 5f) },
                        valueRange = 0.8f..5.0f,
                        steps = 20,
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedTextField(
                        value = budgetLimitInput,
                        onValueChange = { budgetLimitInput = it },
                        label = { Text("월 예산 한도 (USD)") },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                    )
                    Button(
                        onClick = {
                            budgetLimitInput.toDoubleOrNull()?.let { onChangeMonthlyLimit(it) }
                        },
                    ) { Text("적용") }
                }
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("보안·금융 앱 차단 목록 (줄바꿈 구분)", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    "아래 패키지 및 비밀번호 입력창에서는 플로팅 아이콘 표시와 자동 입력을 완전히 차단합니다.",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = blockedPackagesText,
                    onValueChange = { blockedPackagesText = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(140.dp),
                )
                Button(
                    onClick = {
                        val set = blockedPackagesText.lines().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                        onUpdateBlockedPackages(set)
                    },
                ) { Text("차단 목록 저장") }
            }
        }

        OutlinedButton(
            onClick = onReopenOnboarding,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("초기 설정 온보딩 가이드 다시 열기")
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText("voiscribe", text))
    Toast.makeText(context, "클립보드에 복사되었습니다.", Toast.LENGTH_SHORT).show()
}
