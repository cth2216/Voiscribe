package com.cth2216.voiscribe.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Book
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.ui.theme.VoiscribeTheme

private enum class MainTab(val label: String, val icon: ImageVector) {
    HOME("홈", Icons.Filled.Home),
    HISTORY("기록", Icons.Filled.History),
    DICTIONARY("사전", Icons.Filled.Book),
    SYNC("동기화", Icons.Filled.Sync),
    SETTINGS("설정", Icons.Filled.Settings),
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            VoiscribeTheme {
                VoiscribeRootScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VoiscribeRootScreen(
    vm: MainViewModel = viewModel(),
) {
    val context = LocalContext.current
    val state by vm.uiState.collectAsState()
    var forceOnboarding by remember { mutableStateOf(false) }
    var selectedTabIndex by remember { mutableIntStateOf(0) }
    var pendingImportMode by remember { mutableStateOf(DictionaryImportMode.MERGE) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(state.bannerMessage) {
        val msg = state.bannerMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        vm.clearBanner()
    }

    val qrLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val uri = result.data?.getStringExtra(QrScannerActivity.EXTRA_PAIRING_URI)
        if (!uri.isNullOrBlank()) {
            vm.pairWithCode(uri)
        }
    }

    val exportDictLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri != null) {
            runCatching {
                val jsonText = vm.exportDictionaryJson()
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(jsonText.toByteArray(Charsets.UTF_8))
                }
            }
        }
    }

    val importDictLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            runCatching {
                val text = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()
                if (text.isNotBlank()) {
                    vm.importDictionaryJson(text, pendingImportMode)
                }
            }
        }
    }

    if (!state.settings.onboardingCompleted || forceOnboarding) {
        OnboardingScreen(
            onFinish = {
                forceOnboarding = false
                vm.completeOnboarding()
            },
        )
        return
    }

    val tabs = MainTab.entries
    val activeTab = tabs[selectedTabIndex]

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("voiscribe · ${activeTab.label}") })
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { idx, tab ->
                    NavigationBarItem(
                        selected = idx == selectedTabIndex,
                        onClick = { selectedTabIndex = idx },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) },
                    )
                }
            }
        },
    ) { innerPadding ->
        Box(modifier = Modifier.padding(innerPadding)) {
            when (activeTab) {
                MainTab.HOME -> DashboardTab(
                    state = state,
                    onRecoverCorrupt = vm::recoverCorruptUsageFiles,
                    onSyncNow = vm::syncNow,
                )
                MainTab.HISTORY -> HistoryTab(
                    state = state,
                    onToggleSaveHistory = vm::updateSaveHistory,
                    onDeleteItem = vm::deleteHistoryItem,
                    onClearAll = vm::clearAllHistory,
                    onResetStats = vm::resetUsageStats,
                )
                MainTab.DICTIONARY -> DictionaryTab(
                    state = state,
                    onUpsert = vm::upsertDictionaryEntry,
                    onDelete = vm::deleteDictionaryEntry,
                    onExportJson = { exportDictLauncher.launch("dictionary.v1.json") },
                    onImportMergeJson = {
                        pendingImportMode = DictionaryImportMode.MERGE
                        importDictLauncher.launch(arrayOf("application/json", "text/plain"))
                    },
                    onImportOverwriteJson = {
                        pendingImportMode = DictionaryImportMode.OVERWRITE
                        importDictLauncher.launch(arrayOf("application/json", "text/plain"))
                    },
                )
                MainTab.SYNC -> SyncTab(
                    state = state,
                    onScanQr = { qrLauncher.launch(Intent(context, QrScannerActivity::class.java)) },
                    onPairManual = vm::pairWithCode,
                    onSyncNow = vm::syncNow,
                    onUnpair = vm::unpair,
                    onToggleSyncHistory = vm::updateSyncHistory,
                )
                MainTab.SETTINGS -> SettingsTab(
                    state = state,
                    onSaveApiKey = vm::saveApiKey,
                    onSelectModel = vm::updateModel,
                    onSelectPolishMode = vm::updatePolishMode,
                    onSelectOverlayMode = vm::updateOverlayDisplayMode,
                    onToggleClipboardOnly = vm::updateClipboardOnlyMode,
                    onChangeMaxRecSec = vm::updateMaxRecordingSec,
                    onChangeMonthlyLimit = vm::updateMonthlyBudgetLimitUsd,
                    onUpdateBlockedPackages = vm::updateBlockedPackages,
                    onReopenOnboarding = { forceOnboarding = true },
                )
            }
        }
    }
}
