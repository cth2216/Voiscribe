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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cth2216.voiscribe.overlay.VoiscribeAccessibilityService

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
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
    val accessibilityEnabled = remember(refreshTick) { VoiscribeAccessibilityService.isConnected() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("voiscribe 초기 권한 설정 (4단계)") },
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
                text = "Galaxy S24 (Android 14+)에서 입력창 자동 감지 플로팅 마이크와 자동 입력을 사용하려면 아래 4단계를 순서대로 완료해 주세요.",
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

            // Step 3: Restricted Settings (Android 13+ sideload required step)
            OnboardingStepCard(
                step = 3,
                title = "제한된 설정 허용 (APK 직접 설치 필수)",
                done = accessibilityEnabled,
                description = "Android 13 이상에서 APK로 직접 설치한 앱은 접근성을 켜기 전에 '제한된 설정 허용'이 필요합니다.\n" +
                    "1) 아래 버튼으로 앱 정보 화면 열기\n" +
                    "2) 우측 상단 ⋮ (더보기) 메뉴 탭\n" +
                    "3) '제한된 설정 허용' 선택 후 지문/PIN 확인",
            ) {
                Button(
                    onClick = { openAppDetails(context) },
                ) {
                    Text("앱 정보 열기 (우측 상단 ⋮ → 제한된 설정 허용)")
                }
            }

            // Step 4: Accessibility + One UI Battery Optimization
            OnboardingStepCard(
                step = 4,
                title = "접근성 서비스 활성화 & One UI 배터리 예외",
                done = accessibilityEnabled,
                description = "설치된 앱 → 'voiscribe 입력창 자동 감지 및 입력'을 켜세요.\n" +
                    "비밀번호 입력창과 은행·보안 앱에서는 자동으로 숨겨지고 차단됩니다.\n" +
                    "One UI에서 백그라운드 종료를 방지하려면 배터리 사용량을 '제한 없음'으로 설정하는 것을 권장합니다.",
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

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = onFinish,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("시작하기 (나중에 설정에서도 변경 가능)")
            }
        }
    }
}

private fun openAppDetails(context: Context) {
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
    action: @Composable () -> Unit,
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
                )
                Text(
                    text = if (done) "완료" else "필요",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
            }
            Text(text = description, style = MaterialTheme.typography.bodySmall)
            action()
        }
    }
}
