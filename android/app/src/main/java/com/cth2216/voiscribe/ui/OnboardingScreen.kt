package com.cth2216.voiscribe.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cth2216.voiscribe.overlay.VoiscribeAccessibilityService
import com.cth2216.voiscribe.providers.local.ModelDownloadState
import java.util.Locale

private const val DEFAULT_LOCAL_MODEL_ID = "tinyasr-ko"

internal enum class RestrictedSettingsStepState {
    /** Accessibility is already enabled; step 4 is automatically completed/skipped. */
    SKIPPED_ALREADY_ENABLED,
    /** Android 12 or lower does not gate accessibility behind restricted settings. */
    NOT_APPLICABLE_PRE_ANDROID_13,
    /** Android 13+ and accessibility is not yet enabled; show instructions when blocked. */
    NEEDED_IF_BLOCKED,
}

internal fun restrictedSettingsStepState(
    accessibilityEnabled: Boolean,
    sdkInt: Int = Build.VERSION.SDK_INT,
): RestrictedSettingsStepState = when {
    accessibilityEnabled -> RestrictedSettingsStepState.SKIPPED_ALREADY_ENABLED
    sdkInt < Build.VERSION_CODES.TIRAMISU -> RestrictedSettingsStepState.NOT_APPLICABLE_PRE_ANDROID_13
    else -> RestrictedSettingsStepState.NEEDED_IF_BLOCKED
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    state: MainUiSnapshot,
    onDownloadModel: (modelId: String, allowMetered: Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onFinish: () -> Unit,
) {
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

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        refreshTick++
    }

    // Re-evaluate live permissions whenever refreshTick changes
    val micGranted = remember(refreshTick) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }
    val notifGranted = remember(refreshTick) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }
    val overlayGranted = remember(refreshTick) { Settings.canDrawOverlays(context) }
    val accessibilityEnabled = remember(refreshTick) {
        VoiscribeAccessibilityService.isConnected() || isAccessibilityServiceEnabled(context)
    }
    val restrictedStepState = restrictedSettingsStepState(accessibilityEnabled)

    val modelInstalled = DEFAULT_LOCAL_MODEL_ID in state.installedModelIds || state.installedModelIds.isNotEmpty()
    val dl = state.modelDownload
    val meteredPrompt = dl as? ModelDownloadState.NeedsMeteredConfirmation

    if (meteredPrompt != null) {
        MeteredDownloadConfirmDialog(
            bytes = meteredPrompt.bytes,
            onConfirm = { onDownloadModel(meteredPrompt.modelId, true) },
            onDismiss = onCancelDownload,
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Voiscribe 초기 설정 (5단계)") },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = "필수 권한 설정과 무료 오프라인 모델 설치를 완료하면 API 키·계정·Tailscale 없이 바로 받아쓰기를 시작할 수 있습니다.",
                style = MaterialTheme.typography.bodyMedium,
            )

            // Step 1: Mic + Notification
            OnboardingStepCard(
                step = 1,
                title = "마이크 및 알림 권한",
                done = micGranted && notifGranted,
                description = "음성 녹음(RECORD_AUDIO)과 녹음 중 마이크 포그라운드 서비스 알림(POST_NOTIFICATIONS)에 필요합니다.",
            ) {
                Button(
                    onClick = {
                        val perms = buildList {
                            add(Manifest.permission.RECORD_AUDIO)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        permLauncher.launch(perms.toTypedArray())
                    },
                ) {
                    Text(if (micGranted && notifGranted) "허용 완료" else "마이크·알림 권한 허용")
                }
            }

            // Step 2: Overlay
            OnboardingStepCard(
                step = 2,
                title = "다른 앱 위에 표시 (플로팅 아이콘)",
                done = overlayGranted,
                description = "입력창 포커스 시 커서를 빼앗지 않는 플로팅 마이크 아이콘을 표시합니다.",
            ) {
                Button(
                    onClick = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                        context.startActivity(intent)
                    },
                ) {
                    Text(if (overlayGranted) "허용 완료" else "다른 앱 위에 표시 설정")
                }
            }

            // Step 3: Accessibility + One UI Battery Optimization (try this FIRST on Android 13+)
            OnboardingStepCard(
                step = 3,
                title = "접근성 서비스 켜기",
                done = accessibilityEnabled,
                description = "먼저 접근성 설정을 열어 설치된 앱 → 'Voiscribe 입력창 자동 감지 및 입력'을 켜주세요.\n" +
                    "바로 켜지면 아래 4단계 없이 완료됩니다. '보안을 위해 제한된 설정' 팝업으로 막히면 4단계를 진행해 주세요.\n" +
                    "비밀번호 입력창과 은행·보안 앱에서는 자동으로 숨겨지고 차단됩니다. One UI에서는 배터리 사용량을 '제한 없음'으로 설정하는 것을 권장합니다.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        },
                    ) {
                        Text(if (accessibilityEnabled) "접근성 켜짐" else "접근성 설정 열기")
                    }
                    OutlinedButton(
                        onClick = {
                            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                            runCatching { context.startActivity(intent) }
                                .onFailure { openAppDetails(context) }
                        },
                    ) {
                        Text("배터리 최적화 예외")
                    }
                }
            }

            // Step 4: Restricted Settings (Android 13+, only shown as actionable when accessibility is blocked)
            when (restrictedStepState) {
                RestrictedSettingsStepState.SKIPPED_ALREADY_ENABLED -> {
                    OnboardingStepCard(
                        step = 4,
                        title = "'제한된 설정' 팝업으로 막힌 경우 (Android 13+)",
                        done = true,
                        statusLabel = "완료 · 생략",
                        description = "접근성 서비스가 이미 켜져 있어 이 단계는 자동으로 생략됩니다.",
                    )
                }
                RestrictedSettingsStepState.NOT_APPLICABLE_PRE_ANDROID_13 -> {
                    OnboardingStepCard(
                        step = 4,
                        title = "'제한된 설정' 팝업으로 막힌 경우 (Android 13+)",
                        done = true,
                        statusLabel = "생략",
                        description = "Android 12 이하 기기에서는 필요하지 않습니다. 3단계에서 바로 접근성 서비스를 켜세요.",
                    )
                }
                RestrictedSettingsStepState.NEEDED_IF_BLOCKED -> {
                    OnboardingStepCard(
                        step = 4,
                        title = "'제한된 설정' 팝업으로 막힌 경우 (Android 13+)",
                        done = false,
                        statusLabel = "막힌 경우",
                        statusColor = MaterialTheme.colorScheme.secondary,
                        description = "3단계 접근성 시도가 '보안을 위해 제한된 설정' 팝업으로 막혔을 때만 진행하세요.\n" +
                            "1) 아래 버튼으로 앱 정보 열기\n" +
                            "2) 이제 나타난 우측 상단 ⋮ (더보기) → '제한된 설정 허용' 선택 (지문/PIN 확인)\n" +
                            "3) 다시 3단계에서 접근성 서비스 켜기\n" +
                            "※ ⋮ 메뉴가 안 보이면 먼저 3단계 접근성 켜기를 한 번 시도해 주세요.",
                    ) {
                        OutlinedButton(
                            onClick = { openAppDetails(context) },
                        ) {
                            Text("앱 정보 열기")
                        }
                    }
                }
            }

            // Step 5: Free Offline Local Model Install (TinyASR Korean)
            OnboardingStepCard(
                step = 5,
                title = "무료 오프라인 모델 설치 (TinyASR 한국어 · 약 40 MB)",
                done = modelInstalled,
                description = "API 키 없이 기기 안에서 바로 한국어 음성을 인식합니다. " +
                    "네트워크 요금이 발생하지 않으며, 다른 로컬 모델이나 API는 나중에 설정에서 언제든 바꿀 수 있습니다.",
            ) {
                when {
                    modelInstalled -> {
                        Text(
                            text = "설치 완료 · API 키 없이 바로 오프라인 음성 입력을 사용할 수 있습니다.",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    dl is ModelDownloadState.Downloading && dl.modelId == DEFAULT_LOCAL_MODEL_ID -> {
                        val progress = if (dl.totalBytes > 0L) {
                            (dl.doneBytes.toFloat() / dl.totalBytes.toFloat()).coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "다운로드 중... ${formatBytesMb(dl.doneBytes)} / ${formatBytesMb(dl.totalBytes)} (${(progress * 100).toInt()}%)",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedButton(onClick = onCancelDownload) {
                                Text("다운로드 취소")
                            }
                        }
                    }
                    dl is ModelDownloadState.Verifying && dl.modelId == DEFAULT_LOCAL_MODEL_ID -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "무결성 검증 및 압축 해제 중...",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                            )
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            OutlinedButton(onClick = onCancelDownload) {
                                Text("취소")
                            }
                        }
                    }
                    else -> {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (dl is ModelDownloadState.Failed && dl.modelId == DEFAULT_LOCAL_MODEL_ID) {
                                Text(
                                    text = dl.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            } else if (dl is ModelDownloadState.Cancelled && dl.modelId == DEFAULT_LOCAL_MODEL_ID) {
                                Text(
                                    text = "다운로드가 취소되었습니다. 다시 누르면 이어받습니다.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(
                                onClick = { onDownloadModel(DEFAULT_LOCAL_MODEL_ID, false) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                val resumeLabel = dl is ModelDownloadState.Cancelled || dl is ModelDownloadState.Failed
                                Text(
                                    if (resumeLabel) {
                                        "다운로드 이어받기 (TinyASR 한국어 · 약 40 MB)"
                                    } else {
                                        "무료 오프라인 모델 설치 (TinyASR 한국어 · 약 40 MB)"
                                    },
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            if (modelInstalled) {
                Button(
                    onClick = onFinish,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("시작하기")
                }
            } else {
                OutlinedButton(
                    onClick = onFinish,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("나중에 설정에서 설치 / API 사용")
                }
            }
        }
    }
}

@Composable
internal fun MeteredDownloadConfirmDialog(
    bytes: Long,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("모바일 데이터로 다운로드할까요?") },
        text = {
            Text(
                "현재 Wi-Fi가 아닌 모바일 데이터(종량제 네트워크)에 연결되어 있습니다.\n" +
                    "약 ${formatBytesMb(bytes)}의 로컬 음성 인식 모델을 다운로드합니다.",
            )
        },
        confirmButton = {
            Button(onClick = onConfirm) {
                Text("모바일 데이터로 다운로드")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("취소")
            }
        },
    )
}

internal fun formatBytesMb(bytes: Long): String {
    val mb = bytes / 1_000_000.0
    return if (mb >= 100.0) {
        String.format(Locale.US, "%.0f MB", mb)
    } else {
        String.format(Locale.US, "%.1f MB", mb)
    }
}

internal fun openAppDetails(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.parse("package:${context.packageName}"),
    )
    context.startActivity(intent)
}

@Composable
private fun OnboardingStepCard(
    step: Int,
    title: String,
    done: Boolean,
    description: String,
    statusLabel: String = if (done) "완료" else "필요",
    statusColor: Color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
    action: (@Composable () -> Unit)? = null,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (done) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "$step. $title",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = statusColor,
                )
            }
            Text(text = description, style = MaterialTheme.typography.bodySmall)
            action?.invoke()
        }
    }
}
