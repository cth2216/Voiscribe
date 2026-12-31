package com.cth2216.voiscribe.sync

import com.cth2216.voiscribe.security.SecretRedactor
import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.StorageLock
import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Custom DNS resolver that verifies EVERY resolved IP belongs to Tailscale IPv4 (100.64.0.0/10),
 * Tailscale IPv6 (fd7a:115c:a1e0::/48), or loopback (127.0.0.1 / ::1).
 * Rejects the entire lookup with [UnknownHostException] if empty or if ANY non-allowed IP is present.
 */
class TailscalePinnedDns(
    private val delegate: Dns = Dns.SYSTEM,
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        if (resolved.isEmpty()) {
            throw UnknownHostException("호스트를 해석할 수 없습니다: $hostname")
        }
        val local = PairingUriParser.isLoopbackHost(hostname)
        val disallowed = resolved.firstOrNull {
            !PairingUriParser.isAllowedIpAddress(it) || it.isLoopbackAddress != local
        }
        if (disallowed != null) {
            throw UnknownHostException(
                "Tailscale 사설망 또는 loopback이 아닌 IP로 해석되어 연결을 차단했습니다: $hostname",
            )
        }
        return resolved
    }
}

/**
 * Bi-directional Tailscale sync client compatible with Windows `desktop/src-tauri/src/sync/mod.rs`.
 * - Disables proxies & redirects and enforces Tailscale/loopback IP verification at DNS resolution time.
 * - Sends every non-loopback request through a socket bound to the active VPN, and refuses without one.
 * - Splits oversized outbound payloads into sequential batches (never silently drops events).
 * - Merges all truncated response pages via `nextUsageCursor` / `nextHistoryCursor` and applies
 *   authoritative `monthlyBudgetTotals` ONCE after full convergence.
 * - Throws explicit [SyncException] if pagination cannot complete (maxPages or repeated cursor).
 */
class TailscaleSyncClient(
    private val maxBodyBytes: Int = MAX_SYNC_BODY_BYTES,
    private val maxPages: Int = MAX_SYNC_PAGES,
    private val client: OkHttpClient = createDefaultClient(),
    private val vpnNetwork: () -> TailscaleNetwork? = { TailscaleNetwork.active() },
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
    ): SyncRunSummary = withContext(Dispatchers.IO) {
        validateEndpoint(host, port, bearerToken)
        val url = "http://${PairingUriParser.formatUrlHost(host)}:$port/api/v1/sync"

        // Snapshot local data atomically under the shared storage lock
        val (localDict, localUsage, localHistory, localMonthlyTotals) = StorageLock.withLock {
            SnapshotData(
                dictionary = dictionaryStore.listAllWithTombstones(),
                usageEvents = usageHistoryStore.listUsageEvents(),
                historyItems = if (syncHistory) usageHistoryStore.listHistoryItems() else emptyList(),
                monthlyBudgetTotals = usageHistoryStore.monthlyBudgetTotalsMap(),
            )
        }

        val uploadBatches = buildOutboundBatches(
            deviceId = localDeviceId,
            dictionary = localDict,
            usageEvents = localUsage,
            historyItems = localHistory,
            monthlyBudgetTotals = localMonthlyTotals,
        )

        var pageCount = 0
        var dictInserted = 0
        var dictUpdated = 0
        var usageInserted = 0
        var historyInserted = 0
        var peerDeviceId = ""
        val aggregatedRemoteTotals = mutableMapOf<String, Double>()

        // Phase A: upload any extra local batches (batches 0..N-2) without pulling full streams yet
        if (uploadBatches.size > 1) {
            for (batchIdx in 0 until uploadBatches.size - 1) {
                val batch = uploadBatches[batchIdx]
                val payload = SyncPayload(
                    schemaVersion = SYNC_SCHEMA_VERSION,
                    deviceId = localDeviceId,
                    sentAt = Instant.now().toString(),
                    includeUsage = false,
                    includeHistory = false,
                    monthlyBudgetTotals = batch.monthlyBudgetTotals,
                    dictionary = batch.dictionary,
                    usageEvents = batch.usageEvents,
                    historyItems = batch.historyItems,
                )
                val bodyBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
                val respPayload = postSyncPayload(url, bearerToken, bodyBytes)
                peerDeviceId = respPayload.deviceId
                mergeRemoteTotals(aggregatedRemoteTotals, respPayload.monthlyBudgetTotals)
            }
        }

        // Phase B: final upload batch + full paginated pull convergence loop
        val finalUpload = uploadBatches.last()
        var includeUsage = true
        var includeHistory = syncHistory
        var usageCursor: SyncPageCursor? = null
        var historyCursor: SyncPageCursor? = null
        val seenUsageCursors = mutableSetOf<SyncPageCursor>()
        val seenHistoryCursors = mutableSetOf<SyncPageCursor>()
        var converged = false

        while (pageCount < maxPages) {
            pageCount++
            val isFirstPull = pageCount == 1
            val payload = SyncPayload(
                schemaVersion = SYNC_SCHEMA_VERSION,
                deviceId = localDeviceId,
                sentAt = Instant.now().toString(),
                includeUsage = includeUsage,
                includeHistory = includeHistory,
                usageBeforeCursor = usageCursor,
                historyBeforeCursor = historyCursor,
                monthlyBudgetTotals = if (isFirstPull) finalUpload.monthlyBudgetTotals else emptyMap(),
                dictionary = if (isFirstPull) finalUpload.dictionary else emptyList(),
                usageEvents = if (isFirstPull) finalUpload.usageEvents else emptyList(),
                historyItems = if (isFirstPull) finalUpload.historyItems else emptyList(),
            )
            val bodyBytes = json.encodeToString(payload).toByteArray(Charsets.UTF_8)
            if (bodyBytes.size > maxBodyBytes) {
                throw SyncException("동기화 요청 크기가 5MiB 상한을 초과했습니다.")
            }

            val responsePayload = postSyncPayload(url, bearerToken, bodyBytes)
            peerDeviceId = responsePayload.deviceId

            // Validate incoming records BEFORE acquiring lock / mutating stores
            for (ev in responsePayload.usageEvents) {
                UsageHistoryStore.validateUsageEvent(ev)
            }
            if (syncHistory) {
                for (item in responsePayload.historyItems) {
                    UsageHistoryStore.validateHistoryItem(item)
                }
            }

            // Atomically merge this page into local stores under shared lock
            StorageLock.withLock {
                if (responsePayload.dictionary.isNotEmpty()) {
                    val rep = dictionaryStore.mergeEntries(responsePayload.dictionary)
                    dictInserted += rep.inserted
                    dictUpdated += rep.updated
                }
                if (responsePayload.usageEvents.isNotEmpty()) {
                    usageInserted += usageHistoryStore.mergeUsageEvents(responsePayload.usageEvents)
                }
                if (syncHistory && responsePayload.historyItems.isNotEmpty()) {
                    historyInserted += usageHistoryStore.mergeHistoryItems(responsePayload.historyItems)
                }
            }

            mergeRemoteTotals(aggregatedRemoteTotals, responsePayload.monthlyBudgetTotals)

            if (!responsePayload.truncated) {
                converged = true
                break
            }

            val nextU = responsePayload.nextUsageCursor
            val nextH = if (syncHistory) responsePayload.nextHistoryCursor else null

            val usageRepeated = nextU != null && !seenUsageCursors.add(nextU)
            val historyRepeated = nextH != null && !seenHistoryCursors.add(nextH)

            if (usageRepeated || historyRepeated) {
                if (aggregatedRemoteTotals.isNotEmpty()) {
                    usageHistoryStore.applyRemoteMonthlyBudgetTotals(aggregatedRemoteTotals)
                }
                throw SyncException("동기화가 일부 페이지만 완료되었습니다 (스트림 커서가 반복되어 중단됨).")
            }

            val canFetchMoreUsage = nextU != null
            val canFetchMoreHistory = nextH != null

            if (!canFetchMoreUsage && !canFetchMoreHistory) {
                if (aggregatedRemoteTotals.isNotEmpty()) {
                    usageHistoryStore.applyRemoteMonthlyBudgetTotals(aggregatedRemoteTotals)
                }
                throw SyncException("동기화가 일부 페이지만 완료되었습니다 (다음 페이지 커서가 누락되어 중단됨).")
            }

            includeUsage = canFetchMoreUsage
            includeHistory = canFetchMoreHistory
            usageCursor = if (canFetchMoreUsage) nextU else null
            historyCursor = if (canFetchMoreHistory) nextH else null
        }

        // Recalculate monthly budget floor ONCE after all pages have finished merging
        if (aggregatedRemoteTotals.isNotEmpty()) {
            usageHistoryStore.applyRemoteMonthlyBudgetTotals(aggregatedRemoteTotals)
        }

        if (!converged) {
            throw SyncException("동기화가 최대 페이지 한도(${maxPages}페이지)에 도달해 일부만 완료되었습니다. 다시 동기화해 주세요.")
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

    private data class SnapshotData(
        val dictionary: List<DictionaryEntry>,
        val usageEvents: List<UsageEvent>,
        val historyItems: List<HistoryItem>,
        val monthlyBudgetTotals: Map<String, Double>,
    )

    internal data class OutboundBatch(
        val dictionary: List<DictionaryEntry> = emptyList(),
        val usageEvents: List<UsageEvent> = emptyList(),
        val historyItems: List<HistoryItem> = emptyList(),
        val monthlyBudgetTotals: Map<String, Double> = emptyMap(),
    )

    /**
     * Splits outbound dictionary/usage/history into sequential batches that each fit strictly
     * within [maxBodyBytes], ensuring no local usage events or history items are ever silently dropped.
     */
    internal fun buildOutboundBatches(
        deviceId: String,
        dictionary: List<DictionaryEntry>,
        usageEvents: List<UsageEvent>,
        historyItems: List<HistoryItem>,
        monthlyBudgetTotals: Map<String, Double>,
    ): List<OutboundBatch> {
        val sentAt = Instant.now().toString()
        fun fits(batch: OutboundBatch): Boolean {
            val payload = SyncPayload(
                schemaVersion = SYNC_SCHEMA_VERSION,
                deviceId = deviceId,
                sentAt = sentAt,
                monthlyBudgetTotals = batch.monthlyBudgetTotals,
                dictionary = batch.dictionary,
                usageEvents = batch.usageEvents,
                historyItems = batch.historyItems,
            )
            return json.encodeToString(payload).toByteArray(Charsets.UTF_8).size <= maxBodyBytes
        }

        val full = OutboundBatch(dictionary, usageEvents, historyItems, monthlyBudgetTotals)
        if (fits(full)) {
            return listOf(full)
        }

        val batches = mutableListOf<OutboundBatch>()
        var remDict = dictionary.toList()
        var remUsage = usageEvents.toList()
        var remHistory = historyItems.toList()
        var includeTotals = true

        while (remDict.isNotEmpty() || remUsage.isNotEmpty() || remHistory.isNotEmpty() || includeTotals) {
            val curDict = mutableListOf<DictionaryEntry>()
            val curUsage = mutableListOf<UsageEvent>()
            val curHistory = mutableListOf<HistoryItem>()
            val curTotals = if (includeTotals) monthlyBudgetTotals else emptyMap()
            includeTotals = false

            // Pack dictionary entries
            var dictTaken = 0
            for (d in remDict) {
                curDict.add(d)
                if (!fits(OutboundBatch(curDict, curUsage, curHistory, curTotals))) {
                    curDict.removeAt(curDict.lastIndex)
                    break
                }
                dictTaken++
            }
            remDict = remDict.drop(dictTaken)

            // Pack usage events
            var usageTaken = 0
            for (u in remUsage) {
                curUsage.add(u)
                if (!fits(OutboundBatch(curDict, curUsage, curHistory, curTotals))) {
                    curUsage.removeAt(curUsage.lastIndex)
                    break
                }
                usageTaken++
            }
            remUsage = remUsage.drop(usageTaken)

            // Pack history items
            var historyTaken = 0
            for (h in remHistory) {
                curHistory.add(h)
                if (!fits(OutboundBatch(curDict, curUsage, curHistory, curTotals))) {
                    curHistory.removeAt(curHistory.lastIndex)
                    break
                }
                historyTaken++
            }
            remHistory = remHistory.drop(historyTaken)

            if (curDict.isEmpty() && curUsage.isEmpty() && curHistory.isEmpty() && curTotals.isEmpty()) {
                throw SyncException("단일 동기화 항목이 5MiB 안전 상한을 초과하여 전송할 수 없습니다.")
            }
            batches.add(OutboundBatch(curDict, curUsage, curHistory, curTotals))
        }

        return batches
    }

    private fun mergeRemoteTotals(target: MutableMap<String, Double>, incoming: Map<String, Double>) {
        for ((month, value) in incoming) {
            val existing = target[month]
            if (existing == null || value > existing) {
                target[month] = value
            }
        }
    }

    private fun postSyncPayload(url: String, bearerToken: String, bodyBytes: ByteArray): SyncPayload {
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${bearerToken.trim()}")
            .post(bodyBytes.toRequestBody(jsonMediaType))
            .build()

        val payload = executeRequest(req).use { r ->
            checkHttpStatus(r.code)
            val bodyStr = readBoundedBody(r, maxBodyBytes)
            runCatching { json.decodeFromString<SyncPayload>(bodyStr) }
                .getOrElse { throw SyncException("동기화 응답 형식이 올바르지 않습니다.") }
        }
        if (payload.schemaVersion != SYNC_SCHEMA_VERSION) {
            throw SyncException("지원하지 않는 동기화 스키마 버전입니다: ${payload.schemaVersion}")
        }
        return payload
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

    /** Plain HTTP is safe only inside the tunnel, so it must never leave through Wi-Fi or mobile data. */
    private fun clientFor(host: String): OkHttpClient {
        if (PairingUriParser.isLoopbackHost(host)) return client
        val network = vpnNetwork()
            ?: throw SyncException("Tailscale VPN 연결을 찾을 수 없습니다. Tailscale 앱에서 VPN을 켠 뒤 다시 시도해 주세요.")
        return client.newBuilder().socketFactory(network.sockets).dns(TailscalePinnedDns(network.dns)).build()
    }

    private fun executeRequest(req: Request): Response = try {
        clientFor(req.url.host).newCall(req).execute()
    } catch (e: UnknownHostException) {
        throw SyncException(e.message ?: "Tailscale 사설망 호스트 검증에 실패했습니다.")
    } catch (e: SocketTimeoutException) {
        throw SyncException("Windows 동기화 호스트 응답 시간이 초과되었습니다. Tailscale 연결을 확인해 주세요.")
    } catch (e: IOException) {
        throw SyncException("Windows 동기화 호스트에 연결할 수 없습니다. 비보북이 꺼져 있거나 Tailscale이 오프라인 상태입니다.")
    }

    private fun checkHttpStatus(code: Int) {
        when (code) {
            in 200..299 -> Unit
            in 300..399 -> throw SyncException("동기화 서버의 리디렉션 응답(HTTP $code)은 보안상 차단됩니다.")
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

    companion object {
        fun createDefaultClient(dns: Dns = TailscalePinnedDns()): OkHttpClient =
            OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .dns(dns)
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
    }
}
