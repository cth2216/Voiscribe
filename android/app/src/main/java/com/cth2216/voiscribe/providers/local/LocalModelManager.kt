package com.cth2216.voiscribe.providers.local

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
data class LocalModelFile(
    val role: String,
    val url: String,
    val fileName: String,
    val compression: String = "none",
    val sizeBytes: Long,
    val sha256: String,
    val installedSizeBytes: Long,
    val installedSha256: String,
)

@Serializable
data class ModelAttribution(val name: String, val license: String, val notice: String, val url: String)

@Serializable
data class LocalModel(
    val id: String,
    val displayName: String,
    val engine: String,
    val files: List<LocalModelFile>,
    val attributions: List<ModelAttribution> = emptyList(),
) {
    val downloadBytes: Long get() = files.sumOf { it.sizeBytes }
}

@Serializable
data class LocalModelManifest(val schemaVersion: Int, val defaultModelId: String, val models: List<LocalModel>) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun load(): LocalModelManifest {
            val stream = LocalModelManifest::class.java.classLoader
                ?.getResourceAsStream("schema/local_models.v1.json")
                ?: error("Embedded shared/schema/local_models.v1.json not found on classpath")
            return json.decodeFromString(stream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        }
    }
}

sealed class ModelDownloadState {
    data object Idle : ModelDownloadState()

    /** The network is metered; call again with `allowMetered = true` after the user agrees. */
    data class NeedsMeteredConfirmation(val modelId: String, val bytes: Long) : ModelDownloadState()
    data class Downloading(val modelId: String, val doneBytes: Long, val totalBytes: Long) : ModelDownloadState()
    data class Verifying(val modelId: String) : ModelDownloadState()
    data class Installed(val modelId: String) : ModelDownloadState()
    data class Cancelled(val modelId: String) : ModelDownloadState()
    data class Failed(val modelId: String, val message: String) : ModelDownloadState()
}

private fun sha256Hex(file: File, beforeEachRead: () -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            beforeEachRead()
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/** Re-checks installed files against the manifest. Hashes every byte, so call it only when loading a model. */
internal fun verifyInstalledFiles(model: LocalModel, dir: File) {
    val intact = model.files.all { spec ->
        val file = File(dir, spec.fileName)
        file.length() == spec.installedSizeBytes && sha256Hex(file) == spec.installedSha256
    }
    if (!intact) {
        throw IOException("모델 파일이 손상되었거나 변조되었습니다. 설정에서 모델을 삭제한 뒤 다시 설치해 주세요.")
    }
}

private class InstallException(message: String) : IOException(message)

/**
 * Keeps exactly one on-device model installed under [rootDir]. A download goes to a staging directory,
 * is verified against the pinned SHA-256, then swaps in; any failure leaves the previous model untouched.
 */
class LocalModelManager(
    private val rootDir: File,
    private val beforeSwap: suspend () -> Unit = {},
    private val onInstalled: suspend (String) -> Unit = {},
    val isMetered: () -> Boolean = { false },
    val manifest: LocalModelManifest = LocalModelManifest.load(),
    private val usableSpace: (File) -> Long = { it.usableSpace },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val installMutex = Mutex()
    private var job: Job? = null

    @Volatile
    private var call: Call? = null

    private val _downloadState = MutableStateFlow<ModelDownloadState>(ModelDownloadState.Idle)
    val downloadState: StateFlow<ModelDownloadState> = _downloadState.asStateFlow()

    private val _installedIds: MutableStateFlow<Set<String>>
    val installedIds: StateFlow<Set<String>>

    init {
        rootDir.mkdirs()
        // Recover from a process death between the two renames of a swap.
        for (model in manifest.models) {
            val old = File(rootDir, ".old-${model.id}")
            if (old.exists() && !modelDir(model.id).exists()) old.renameTo(modelDir(model.id))
        }
        _installedIds = MutableStateFlow(scanInstalled())
        installedIds = _installedIds.asStateFlow()
    }

    fun model(modelId: String): LocalModel =
        manifest.models.firstOrNull { it.id == modelId } ?: error("Unknown model: $modelId")

    fun modelDir(modelId: String): File = File(rootDir, model(modelId).id)

    fun isInstalled(modelId: String): Boolean {
        val model = manifest.models.firstOrNull { it.id == modelId } ?: return false
        return model.files.all { File(modelDir(modelId), it.fileName).length() == it.installedSizeBytes }
    }

    private fun scanInstalled(): Set<String> = manifest.models.map { it.id }.filter { isInstalled(it) }.toSet()

    /** Fire-and-forget download for the UI; a second request while one runs is ignored. */
    @Synchronized
    fun download(modelId: String, allowMetered: Boolean = false) {
        if (job?.isActive == true) return
        job = scope.launch { install(modelId, allowMetered) }
    }

    @Synchronized
    fun cancelDownload() {
        job?.cancel()
        call?.cancel()
        if (_downloadState.value is ModelDownloadState.NeedsMeteredConfirmation) {
            _downloadState.value = ModelDownloadState.Idle
        }
    }

    suspend fun delete(modelId: String) {
        installMutex.withLock {
            beforeSwap()
            modelDir(modelId).deleteRecursively()
            stagingDir(modelId).deleteRecursively()
            _installedIds.value = scanInstalled()
            _downloadState.value = ModelDownloadState.Idle
        }
    }

    /** Downloads, verifies and activates a model. Returns false (state says why) unless it ends up installed. */
    suspend fun install(modelId: String, allowMetered: Boolean = false): Boolean = installMutex.withLock {
        val model = model(modelId)
        if (!allowMetered && !isInstalled(modelId) && isMetered()) {
            _downloadState.value = ModelDownloadState.NeedsMeteredConfirmation(modelId, model.downloadBytes)
            return false
        }
        try {
            withContext(Dispatchers.IO) {
                if (!isInstalled(modelId)) fetchIntoStaging(model)
                coroutineContext.ensureActive()
                // The swap must not be half-cancelled.
                withContext(NonCancellable) { activate(model) }
            }
            _downloadState.value = ModelDownloadState.Installed(modelId)
            true
        } catch (e: CancellationException) {
            _downloadState.value = ModelDownloadState.Cancelled(modelId)
            throw e
        } catch (e: InstallException) {
            fail(modelId, e.message!!)
        } catch (_: Exception) {
            if (!coroutineContext[Job]!!.isActive) {
                _downloadState.value = ModelDownloadState.Cancelled(modelId)
                false
            } else {
                fail(modelId, "모델 다운로드에 실패했습니다. 다시 시도하면 이어받습니다.")
            }
        } finally {
            _installedIds.value = scanInstalled()
        }
    }

    private fun fail(modelId: String, message: String): Boolean {
        _downloadState.value = ModelDownloadState.Failed(modelId, message)
        return false
    }

    private fun stagingDir(modelId: String) = File(rootDir, ".staging-$modelId")

    private suspend fun fetchIntoStaging(model: LocalModel) {
        val staging = stagingDir(model.id).apply { mkdirs() }
        val present = staging.listFiles().orEmpty().sumOf { it.length() }
        val needed = 2 * model.files.sumOf { it.installedSizeBytes } - present
        if (usableSpace(rootDir) < needed) {
            throw InstallException("저장 공간이 부족합니다. ${needed / 1_000_000}MB 이상 비워 주세요.")
        }

        var doneBytes = 0L
        for (file in model.files) {
            val target = File(staging, file.fileName)
            if (target.length() == file.installedSizeBytes && sha256(target) == file.installedSha256) {
                doneBytes += file.sizeBytes
                continue
            }
            val part = File(staging, "${file.fileName}.part")
            downloadFile(model, file, part, doneBytes)
            _downloadState.value = ModelDownloadState.Verifying(model.id)
            if (part.length() != file.sizeBytes || sha256(part) != file.sha256) {
                part.delete()
                throw InstallException("다운로드한 파일의 무결성 검사에 실패했습니다. 다시 시도해 주세요.")
            }
            when (file.compression) {
                "gzip" -> {
                    gunzip(part, target, file.installedSizeBytes)
                    if (target.length() != file.installedSizeBytes || sha256(target) != file.installedSha256) {
                        target.delete()
                        part.delete()
                        throw InstallException("압축 해제한 파일의 무결성 검사에 실패했습니다.")
                    }
                    part.delete()
                }
                "none" -> if (!part.renameTo(target)) throw InstallException("모델 파일을 저장할 수 없습니다.")
                else -> throw InstallException("지원하지 않는 압축 형식입니다: ${file.compression}")
            }
            doneBytes += file.sizeBytes
        }
    }

    private suspend fun downloadFile(model: LocalModel, file: LocalModelFile, part: File, doneBefore: Long) {
        if (part.length() > file.sizeBytes) part.delete()
        var have = part.length()
        _downloadState.value = ModelDownloadState.Downloading(model.id, doneBefore + have, model.downloadBytes)
        if (have == file.sizeBytes) return

        val request = Request.Builder().url(file.url)
            .apply { if (have > 0) header("Range", "bytes=$have-") }
            .build()
        val call = client.newCall(request).also { this.call = it }
        coroutineContext.ensureActive()
        call.execute().use { response ->
            val resumed = response.code == 206 &&
                response.header("Content-Range")?.startsWith("bytes $have-") == true
            if (!resumed && response.code != 200) {
                if (response.code == 416 || response.code == 206) part.delete()
                throw InstallException("모델 서버 오류 (HTTP ${response.code})")
            }
            if (!resumed) have = 0L
            FileOutputStream(part, resumed).use { out ->
                val input = response.body!!.byteStream()
                val buffer = ByteArray(64 * 1024)
                var reported = have
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    have += read
                    if (have > file.sizeBytes) {
                        part.delete()
                        throw InstallException("다운로드한 파일이 예상보다 큽니다.")
                    }
                    out.write(buffer, 0, read)
                    if (have - reported >= 256 * 1024 || have == file.sizeBytes) {
                        reported = have
                        _downloadState.value =
                            ModelDownloadState.Downloading(model.id, doneBefore + have, model.downloadBytes)
                    }
                }
                out.fd.sync()
            }
        }
        if (part.length() < file.sizeBytes) {
            throw InstallException("다운로드가 중단되었습니다. 다시 시도하면 이어받습니다.")
        }
    }

    private suspend fun gunzip(source: File, target: File, maxBytes: Long) {
        GZIPInputStream(source.inputStream().buffered()).use { input ->
            FileOutputStream(target).use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw InstallException("압축 해제 크기가 예상보다 큽니다.")
                    out.write(buffer, 0, read)
                }
                out.fd.sync()
            }
        }
    }

    private suspend fun sha256(file: File): String {
        val context = coroutineContext
        return sha256Hex(file) { context.ensureActive() }
    }

    private suspend fun activate(model: LocalModel) {
        val target = modelDir(model.id)
        val staging = stagingDir(model.id)
        beforeSwap()
        if (staging.exists() && !isInstalled(model.id)) {
            val old = File(rootDir, ".old-${model.id}")
            old.deleteRecursively()
            if (target.exists() && !target.renameTo(old)) throw InstallException("기존 모델을 교체할 수 없습니다.")
            if (!staging.renameTo(target)) {
                old.renameTo(target)
                throw InstallException("모델 활성화에 실패했습니다. 기존 모델을 유지합니다.")
            }
        }
        onInstalled(model.id)
        // Only now that the new model is selected, drop every other model and leftover.
        rootDir.listFiles().orEmpty().filter { it.name != model.id }.forEach { it.deleteRecursively() }
    }
}
