package com.cth2216.voiscribe.sync

import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Bi-directional Tailscale sync client compatible with Windows `desktop/src-tauri/src/sync/mod.rs`.
 * - Enforces Tailscale/loopback host check and 5 MiB request/response caps.
 * - Never transmits Gemini API keys or audio files.
 * - Loops through `nextUsageCursor` / `nextHistoryCursor` with `includeUsage` / `includeHistory`
 *   until full multi-page convergence (guarded by [maxPages] and strict cursor progression).
 */
class TailscaleSyncClient(
    private val maxBodyBytes: Int = MAX_SYNC_BODY_BYTES,
    private val maxPages: Int = MAX_SYNC_PAGES,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build(),
) {
    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun checkHealth(
        host: String,
        port: Int,
        bearerToken: String,
    ): SyncHealthResponse = withContext(Dispatchers.IO) {
        validateEndpoint(host, port, bearerToken)
        val url = "http://${PairingUriParser.formatUrlHost(host)}:$port/api/v1/health"
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${bearerToken.trim()}")
            .get()
            .build()

        val resp = executeRequest(req)
        resp.use { r ->
            checkHttpStatus(r.code)
            val bodyStr = readBoundedBody(r, maxBodyBytes)
            runCatching { json.decodeFromString<SyncHealthResponse>(bodyStr) }
                .getOrElse { throw SyncException("동기화 서버 상태 응답을 해석할 수 없습니다.") }
        }
    }

    suspend fun syncWithPeer(
        host: String,
        port: Int,
        bearerToken: String,
        localDeviceId: String,
        syncHistory: Boolean,
        dictionaryStore: DictionaryStore,
        usageHistoryStore: UsageHistoryStore,
        currentMonthKey: String = UsageHistoryStore.currentMonthKey(),
    ): SyncRunSummary = withContext(Dispatchers.IO) {
        validateEndpoint(host, port, bearerToken)
        val url = "http://${PairingUriParser.formatUrlHost(host)}:$port/api/v1/sync"

        val localDict = dictionaryStore.listAllWithTombstones()
        val localUsage = usageHistoryStore.listUsageEvents()
        val localHistory = if (syncHistory) usageHistoryStore.listHistoryItems() else emptyList()
        val localMonthlyTotals = usageHistoryStore.monthlyBudgetTotalsMap()

        var pageCount = 0
        var dictInserted = 0
        var dictUpdated = 0
        var usageInserted = 0
        var historyInserted = 0
        var peerDeviceId = ""

        var includeUsage = true
        var includeHistory = syncHistory
        var usageCursor: SyncPageCursor? = null
        var historyCursor: SyncPageCursor? = null
        val seenUsageCursors = mutableSetOf<SyncPageCursor>()
        val seenHistoryCursors = mutableSetOf<SyncPageCursor>()

        while (pageCount < maxPages) {
            pageCount++
            val isFirstPage = pageCount == 1
            val payloadBytes = buildBoundedRequestBytes(
                deviceId = localDeviceId,
                includeUsage = includeUsage,
                includeHistory = includeHistory,
                usageBeforeCursor = usageCursor,
                historyBeforeCursor = historyCursor,
                monthlyBudgetTotals = if (isFirstPage) localMonthlyTotals else emptyMap(),
                dictionary = if (isFirstPage) localDict else emptyList(),
                usageEvents = if (isFirstPage) localUsage else emptyList(),
                historyItems = if (isFirstPage) localHistory else emptyList(),
                currentMonthKey = currentMonthKey,
            )

            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${bearerToken.trim()}")
                .post(payloadBytes.toRequestBody(jsonMediaType))
                .build()

            val responsePayload = executeRequest(req).use { r ->
                checkHttpStatus(r.code)
                val bodyStr = readBoundedBody(r, maxBodyBytes)
                runCatching { json.decodeFromString<SyncPayload>(bodyStr) }
                    .getOrElse { throw SyncException("동기화 응답 형식이 올바르지 않습니다.") }
            }

            if (responsePayload.schemaVersion != SYNC_SCHEMA_VERSION) {
                throw SyncException("지원하지 않는 동기화 스키마 버전입니다: ${responsePayload.schemaVersion}")
            }

            peerDeviceId = responsePayload.deviceId

            // Validate incoming usage & history BEFORE mutating any local store
            for (ev in responsePayload.usageEvents) {
                UsageHistoryStore.validateUsageEvent(ev)
            }
            if (syncHistory) {
                for (item in responsePayload.historyItems) {
                    UsageHistoryStore.validateHistoryItem(item)
                }
            }

            // Merge dictionary (LWW with tombstone tie-break)
            if (responsePayload.dictionary.isNotEmpty()) {
                val rep = dictionaryStore.mergeEntries(responsePayload.dictionary)
                dictInserted += rep.inserted
                dictUpdated += rep.updated
            }

            // Merge usage events (dedup by eventId) and apply authoritative monthlyBudgetTotals
            if (responsePayload.usageEvents.isNotEmpty()) {
                usageInserted += usageHistoryStore.mergeUsageEvents(responsePayload.usageEvents)
            }
            if (responsePayload.monthlyBudgetTotals.isNotEmpty()) {
                usageHistoryStore.applyRemoteMonthlyBudgetTotals(responsePayload.monthlyBudgetTotals)
            }

            // Merge history items only when syncHistory toggle is ON
            if (syncHistory && responsePayload.historyItems.isNotEmpty()) {
                historyInserted += usageHistoryStore.mergeHistoryItems(responsePayload.historyItems)
            }

            if (!responsePayload.truncated) {
                break
            }

            val nextU = responsePayload.nextUsageCursor
            val nextH = if (syncHistory) responsePayload.nextHistoryCursor else null

            val canFetchMoreUsage = nextU != null && seenUsageCursors.add(nextU)
            val canFetchMoreHistory = nextH != null && seenHistoryCursors.add(nextH)

            if (!canFetchMoreUsage && !canFetchMoreHistory) {
                break
            }

            includeUsage = canFetchMoreUsage
            includeHistory = canFetchMoreHistory
            usageCursor = if (canFetchMoreUsage) nextU else null
            historyCursor = if (canFetchMoreHistory) nextH else null
        }

        SyncRunSummary(
            peerDeviceId = peerDeviceId,
            pagesFetched = pageCount,
            dictionaryInserted = dictInserted,
            dictionaryUpdated = dictUpdated,
            usageInserted = usageInserted,
            historyInserted = historyInserted,
            syncedAt = Instant.now().toString(),
        )
    }

    internal fun buildBoundedRequestBytes(
        deviceId: String,
        includeUsage: Boolean,
        includeHistory: Boolean,
        usageBeforeCursor: SyncPageCursor?,
        historyBeforeCursor: SyncPageCursor?,
        monthlyBudgetTotals: Map<String, Double>,
        dictionary: List<DictionaryEntry>,
        usageEvents: List<UsageEvent>,
        historyItems: List<HistoryItem>,
        currentMonthKey: String,
    ): ByteArray {
        val sortedUsage = usageEvents.sortedByDescending {
            UsageHistoryStore.parseTsMillis(it.createdAt) ?: 0L
        }.toMutableList()
        val sortedHistory = historyItems.sortedByDescending {
            UsageHistoryStore.parseTsMillis(it.createdAt) ?: 0L
        }.toMutableList()
        val sentAt = Instant.now().toString()

        while (true) {
            val payload = SyncPayload(
                schemaVersion = SYNC_SCHEMA_VERSION,
                deviceId = deviceId,
                sentAt = sentAt,
                includeUsage = includeUsage,
                includeHistory = includeHistory,
                usageBeforeCursor = usageBeforeCursor,
                historyBeforeCursor = historyBeforeCursor,
                monthlyBudgetTotals = monthlyBudgetTotals,
                dictionary = dictionary,
                usageEvents = sortedUsage,
                historyItems = sortedHistory,
            )
            val bytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
            if (bytes.size <= maxBodyBytes) {
                return bytes
            }
            if (sortedHistory.isNotEmpty()) {
                sortedHistory.removeAt(sortedHistory.lastIndex)
                continue
            }
            val oldestNonCurrentIdx = sortedUsage.indexOfLast { it.monthKey != currentMonthKey }
            if (oldestNonCurrentIdx >= 0) {
                sortedUsage.removeAt(oldestNonCurrentIdx)
                continue
            }
            throw SyncException("동기화 요청 크기가 5MiB 상한을 초과했습니다.")
        }
    }

    private fun validateEndpoint(host: String, port: Int, bearerToken: String) {
        if (!PairingUriParser.isAllowedSyncHost(host)) {
            throw SyncException("Tailscale 사설망 또는 로컬 주소만 동기화할 수 있습니다.")
        }
        if (port !in 1..65535) {
            throw SyncException("유효하지 않은 동기화 포트입니다.")
        }
        if (bearerToken.trim().isEmpty()) {
            throw SyncException("동기화 인증 토큰이 설정되지 않았습니다. 먼저 페어링해 주세요.")
        }
    }

    private fun executeRequest(req: Request): Response = try {
        client.newCall(req).execute()
    } catch (e: SocketTimeoutException) {
        throw SyncException("Windows 동기화 호스트 응답 시간이 초과되었습니다. Tailscale 연결을 확인해 주세요.")
    } catch (e: IOException) {
        throw SyncException("Windows 동기화 호스트에 연결할 수 없습니다. 비보북이 꺼져 있거나 Tailscale이 오프라인 상태입니다.")
    }

    private fun checkHttpStatus(code: Int) {
        when (code) {
            in 200..299 -> Unit
            401 -> throw SyncException("동기화 인증 토큰이 일치하지 않습니다. Windows에서 다시 페어링해 주세요.")
            403 -> throw SyncException("Tailscale 사설망 접근이 거부되었습니다 (HTTP 403).")
            413 -> throw SyncException("동기화 데이터 크기가 5MiB 상한을 초과했습니다 (HTTP 413).")
            else -> throw SyncException(SecretRedactor.friendlyHttpError(code))
        }
    }

    private fun readBoundedBody(response: Response, maxBytes: Int): String {
        val body = response.body ?: throw SyncException("동기화 서버 응답이 비어 있습니다.")
        val contentLength = body.contentLength()
        if (contentLength > maxBytes.toLong()) {
            throw SyncException("동기화 응답 크기가 5MiB 안전 상한을 초과했습니다.")
        }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        body.byteStream().use { input ->
            while (true) {
                val read = input.read(buf)
                if (read == -1) break
                if (out.size() + read > maxBytes) {
                    throw SyncException("동기화 응답 크기가 5MiB 안전 상한을 초과했습니다.")
                }
                out.write(buf, 0, read)
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
