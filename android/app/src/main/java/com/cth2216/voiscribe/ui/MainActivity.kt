package com.cth2216.voiscribe.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cth2216.voiscribe.storage.DictionaryImportMode
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.StorageValidationException
import com.cth2216.voiscribe.ui.theme.VoiscribeTheme
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            VoiscribeTheme {
                VoiscribeRootScreen()
            }
        }
    }
}

internal fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (true) {
        val read = input.read(buf)
        if (read == -1) break
        if (out.size() + read > maxBytes) {
            throw StorageValidationException("사전 JSON 파일 크기가 2MiB 상한을 초과했습니다.")
        }
        out.write(buf, 0, read)
    }
    return out.toString(Charsets.UTF_8.name())
}

@Composable
private fun VoiscribeRootScreen(
    vm: MainViewModel = viewModel(),
) {
    val context = LocalContext.current
    val ioScope = rememberCoroutineScope()
    val state by vm.uiState.collectAsState()
    var forceOnboarding by remember { mutableStateOf(false) }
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
            ioScope.launch(Dispatchers.IO) {
                runCatching {
                    val jsonText = vm.exportDictionaryJson()
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: error("선택한 파일에 쓸 수 없습니다.")
                    out.use { it.write(jsonText.toByteArray(Charsets.UTF_8)) }
                    vm.showBanner("사전 JSON을 내보냈습니다.")
                }.onFailure { err ->
                    vm.showBanner(err.message ?: "사전 내보내기에 실패했습니다.")
                }
            }
        }
    }

    val importDictLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) {
            val mode = pendingImportMode
            ioScope.launch(Dispatchers.IO) {
                runCatching {
                    val input = context.contentResolver.openInputStream(uri)
                        ?: error("선택한 파일을 열 수 없습니다.")
                    val text = input.use { readBoundedUtf8(it, DictionaryStore.MAX_DICTIONARY_JSON_BYTES) }
                    if (text.isBlank()) {
                        error("선택한 사전 JSON 파일이 비어 있습니다.")
                    }
                    vm.importDictionaryJson(text, mode)
                }.onFailure { err ->
                    vm.showBanner(err.message ?: "사전 파일 읽기에 실패했습니다.")
                }
            }
        }
    }

    if (!state.settings.onboardingCompleted || forceOnboarding) {
        OnboardingScreen(
            state = state,
            onDownloadModel = vm::downloadModel,
            onCancelDownload = vm::cancelModelDownload,
            onFinish = {
                forceOnboarding = false
                vm.completeOnboarding()
            },
        )
        return
    }

    var showSettings by remember { mutableStateOf(false) }
    var initialSettingsCategory by remember { mutableStateOf<SettingsCategory?>(null) }

    if (showSettings) {
        SettingsHubScreen(
            state = state,
            vm = vm,
            snackbarHostState = snackbarHostState,
            initialCategory = initialSettingsCategory,
            onBackToMain = {
                showSettings = false
                initialSettingsCategory = null
            },
            onOpenQrScanner = {
                qrLauncher.launch(Intent(context, QrScannerActivity::class.java))
            },
            onExportDictionary = { exportDictLauncher.launch("dictionary.v1.json") },
            onImportDictionary = { mode ->
                pendingImportMode = mode
                importDictLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            },
            onReplayOnboarding = {
                showSettings = false
                initialSettingsCategory = null
                forceOnboarding = true
            },
        )
        return
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { innerPadding ->
        MainStatusScreen(
            state = state,
            onDownloadModel = vm::downloadModel,
            onCancelDownload = vm::cancelModelDownload,
            onOpenSettings = { category ->
                initialSettingsCategory = category
                showSettings = true
            },
            modifier = Modifier.padding(innerPadding),
        )
    }
}
