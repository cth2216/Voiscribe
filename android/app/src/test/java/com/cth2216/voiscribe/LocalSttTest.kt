package com.cth2216.voiscribe

import com.cth2216.voiscribe.providers.local.LocalModel
import com.cth2216.voiscribe.providers.local.LocalModelFile
import com.cth2216.voiscribe.providers.local.LocalModelManager
import com.cth2216.voiscribe.providers.local.LocalModelManifest
import com.cth2216.voiscribe.providers.local.LocalSttEngine
import com.cth2216.voiscribe.providers.local.LocalSttProvider
import com.cth2216.voiscribe.providers.local.LocalSttRuntime
import com.cth2216.voiscribe.providers.local.ModelDownloadState
import com.cth2216.voiscribe.providers.local.TinyAsrBridge
import com.cth2216.voiscribe.providers.local.loadNativeEngine
import com.cth2216.voiscribe.providers.local.verifyInstalledFiles
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalSttTest {
    private val root = Files.createTempDirectory("models").toFile()
    private val payload = ByteArray(300_000) { (it % 251).toByte() }
    private val gzPayload = ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(payload) } }
        .toByteArray()
    private val ranges = CopyOnWriteArrayList<String?>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { exchange ->
            val body = if (exchange.requestURI.path.endsWith(".gz")) gzPayload else payload
            val range = exchange.requestHeaders.getFirst("Range")
            ranges.add(range)
            val from = range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
            if (from > 0) exchange.responseHeaders.add("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
            exchange.sendResponseHeaders(if (from > 0) 206 else 200, (body.size - from).toLong())
            exchange.responseBody.use { it.write(body, from, body.size - from) }
        }
        start()
    }

    @After
    fun tearDown() {
        server.stop(0)
        root.deleteRecursively()
    }

    private fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun model(id: String, gzip: Boolean = false, sha256: String? = null): LocalModel {
        val wire = if (gzip) gzPayload else payload
        return LocalModel(
            id = id,
            displayName = id,
            engine = "tinyasr",
            files = listOf(
                LocalModelFile(
                    role = "model",
                    url = "http://127.0.0.1:${server.address.port}/$id${if (gzip) ".gz" else ""}",
                    fileName = "$id.bin",
                    compression = if (gzip) "gzip" else "none",
                    sizeBytes = wire.size.toLong(),
                    sha256 = sha256 ?: sha(wire),
                    installedSizeBytes = payload.size.toLong(),
                    installedSha256 = sha(payload),
                ),
            ),
        )
    }

    private fun manager(
        vararg models: LocalModel,
        metered: Boolean = false,
        space: Long = Long.MAX_VALUE,
        events: MutableList<String> = mutableListOf(),
    ) = LocalModelManager(
        rootDir = root,
        beforeSwap = { events.add("unload") },
        onInstalled = { events.add("selected:$it") },
        isMetered = { metered },
        manifest = LocalModelManifest(1, models.first().id, models.toList()),
        usableSpace = { space },
    )

    @Test
    fun shippedManifestListsTheThreePinnedModels() {
        val manifest = LocalModelManifest.load()
        assertEquals(
            listOf("tinyasr-ko", "whisper-small-q5", "whisper-large-v3-turbo-q5"),
            manifest.models.map { it.id },
        )
    }

    @Test
    fun gzipInstallVerifiesSwapsAndRemovesPreviousModel() = runBlocking {
        val events = mutableListOf<String>()
        val manager = manager(model("a"), model("b", gzip = true), events = events)
        assertTrue(manager.install("a"))
        assertTrue(manager.install("b"))
        assertArrayEquals(payload, File(root, "b/b.bin").readBytes())
        assertFalse(File(root, "a").exists())
        assertEquals(setOf("b"), manager.installedIds.value)
        assertEquals(listOf("unload", "selected:a", "unload", "selected:b"), events)
    }

    @Test
    fun unknownModelCannotResolveOutsideRoot() {
        val manager = manager(model("a"))
        assertTrue(runCatching { manager.modelDir("../other") }.isFailure)
    }

    @Test
    fun hashMismatchKeepsPreviousModel() = runBlocking {
        val manager = manager(model("a"), model("bad", sha256 = "0".repeat(64)))
        assertTrue(manager.install("a"))
        assertFalse(manager.install("bad"))
        assertTrue(manager.downloadState.value is ModelDownloadState.Failed)
        assertTrue(manager.isInstalled("a"))
        assertFalse(File(root, ".staging-bad/bad.bin.part").exists())
    }

    @Test
    fun sameSizeTamperingIsRefusedWhenTheModelLoads() = runBlocking {
        val manager = manager(model("a"))
        assertTrue(manager.install("a"))
        verifyInstalledFiles(manager.model("a"), manager.modelDir("a"))

        File(root, "a/a.bin").writeBytes(payload.copyOf().also { it[0] = 99 })
        assertTrue("size alone does not reveal it", manager.isInstalled("a"))
        val error = runCatching { loadNativeEngine(manager.model("a"), manager.modelDir("a")) }.exceptionOrNull()
        assertTrue("$error", error?.message.orEmpty().contains("다시 설치"))
    }

    @Test
    fun partialDownloadResumesWithRange() = runBlocking {
        val manager = manager(model("a"))
        File(root, ".staging-a").mkdirs()
        File(root, ".staging-a/a.bin.part").writeBytes(payload.copyOf(1000))
        assertTrue(manager.install("a"))
        assertEquals(listOf<String?>("bytes=1000-"), ranges.toList())
        assertArrayEquals(payload, File(root, "a/a.bin").readBytes())
    }

    @Test
    fun meteredNetworkAndLowSpaceDownloadNothing() = runBlocking {
        val metered = manager(model("a"), metered = true)
        assertFalse(metered.install("a"))
        assertTrue(metered.downloadState.value is ModelDownloadState.NeedsMeteredConfirmation)

        val full = manager(model("a"), space = payload.size.toLong())
        assertFalse(full.install("a"))
        assertTrue(full.downloadState.value is ModelDownloadState.Failed)
        assertTrue(ranges.isEmpty())
    }

    private class FakeEngine(private val block: Boolean) : LocalSttEngine {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        @Volatile var closed = false
        override fun resetCancel() = Unit
        override fun cancel() = cancelled.countDown()
        override fun transcribe(pcm: FloatArray, prompt: String): String {
            started.countDown()
            if (block) cancelled.await(5, TimeUnit.SECONDS)
            return "text"
        }
        override fun close() {
            closed = true
        }
    }

    @Test
    fun runtimeUnloadsWhenIdle() = runBlocking {
        val engine = FakeEngine(block = false)
        val runtime = LocalSttRuntime(load = { _, _ -> engine }, idleMillis = 50)
        assertEquals("text", runtime.transcribe(model("a"), root, FloatArray(1), ""))
        delay(500)
        assertTrue(engine.closed)
    }

    @Test
    fun cancellingTheCallerCancelsNativeInference() = runBlocking {
        val engine = FakeEngine(block = true)
        val runtime = LocalSttRuntime(load = { _, _ -> engine })
        val job = launch(Dispatchers.Default) { runtime.transcribe(model("a"), root, FloatArray(1), "") }
        assertTrue(engine.started.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        assertTrue(engine.cancelled.await(1, TimeUnit.SECONDS))
        runtime.unloadNow()
        assertTrue(engine.closed)
    }

    @Test
    fun pcmConversionAndTinyAsrOutputParsing() {
        val floats = LocalSttProvider.pcm16ToFloat(byteArrayOf(0, -128, -1, 127))
        assertEquals(-1.0f, floats[0], 0f)
        assertEquals(32767 / 32768f, floats[1], 0f)
        assertEquals(17_600, floats.size)
        assertEquals(
            "안녕 하세요",
            TinyAsrBridge.parseSegments("[{\"text\":\"안녕\",\"start\":0}]\n[{\"text\":\"하세요\"}]\n"),
        )
    }

    @Test
    fun tinyAsrPiecesFollowTheJoinFlag() {
        val expected = "보이스크라이브를 업데이트해서 타이니 ASR로 입력 테스트 중입니다."
        // One piece per syllable; "ASR" stays one piece and only a word's first piece lacks `join`.
        val pieces = expected.split(' ').flatMap { word ->
            Regex("[A-Za-z]+|.").findAll(word).mapIndexed { i, piece ->
                """{"text":"${piece.value}","start":0.00,"end":0.10${if (i > 0) ",\"join\":true" else ""}}"""
            }.toList()
        }
        // The word boundary and the join flag must also hold across lines.
        val lines = pieces.chunked(5).joinToString("\n") { it.joinToString(",", "[", "]") }
        assertEquals(expected, TinyAsrBridge.parseSegments(lines))

        assertEquals(
            "AI2입니다, 3.5점!",
            TinyAsrBridge.parseSegments(
                """[{"text":" AI "},{"text":"2","join":true},{"text":"입니다","join":true},{"text":",","join":true},
                {"text":" "},{"text":"3","join":false},{"text":".","join":true},{"text":"5","join":true},
                {"text":"점","join":true},{"text":"!","join":true}]""".replace("\n", ""),
            ),
        )
        assertEquals("가 나", TinyAsrBridge.parseSegments("""[{"text":"가","join":true},{"text":"나","join":false}]"""))
        assertEquals("", TinyAsrBridge.parseSegments("\n[]\n"))
    }
}
