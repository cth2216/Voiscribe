package com.cth2216.voiscribe

import com.cth2216.voiscribe.storage.DictionaryEntry
import com.cth2216.voiscribe.storage.DictionaryStore
import com.cth2216.voiscribe.storage.HistoryItem
import com.cth2216.voiscribe.storage.UsageEvent
import com.cth2216.voiscribe.storage.UsageHistoryStore
import com.cth2216.voiscribe.sync.PairingParseException
import com.cth2216.voiscribe.sync.PairingUriParser
import com.cth2216.voiscribe.sync.SyncException
import com.cth2216.voiscribe.sync.SyncHealthResponse
import com.cth2216.voiscribe.sync.SyncPageCursor
import com.cth2216.voiscribe.sync.SyncPayload
import com.cth2216.voiscribe.sync.TailscaleNetwork
import com.cth2216.voiscribe.sync.TailscalePinnedDns
import com.cth2216.voiscribe.sync.TailscaleSyncClient
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TailscaleSyncClientTest {

    private val json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
        explicitNulls = false
    }

    @Test
    fun pairingUriParserValidatesTailscaleAddressesAndRejectsPublicIps() {
        val valid = PairingUriParser.parse(
            "voiscribe://pair?host=100.100.10.5&port=48215&token=0123456789abcdef0123456789abcdef&deviceId=win-vivo",
        )
        assertEquals("100.100.10.5", valid.host)
        assertEquals(48215, valid.port)
        assertEquals("win-vivo", valid.peerDeviceId)

        assertTrue(PairingUriParser.isAllowedSyncHost("127.0.0.1"))
        assertTrue(PairingUriParser.isAllowedSyncHost("100.64.0.1"))
        assertTrue(PairingUriParser.isAllowedSyncHost("100.127.255.254"))
        assertTrue(PairingUriParser.isAllowedSyncHost("fd7a:115c:a1e0::1"))
        assertTrue(PairingUriParser.isAllowedSyncHost("vivo.tail1234.ts.net"))
        assertFalse(PairingUriParser.isAllowedSyncHost("8.8.8.8"))
        assertFalse(PairingUriParser.isAllowedSyncHost("192.168.1.10"))
        assertFalse(PairingUriParser.isAllowedSyncHost("example.com"))

        try {
            PairingUriParser.parse("voiscribe://pair?host=8.8.8.8&port=48215&token=0123456789abcdef0123456789abcdef")
            fail("Public IP must be rejected")
        } catch (_: PairingParseException) {
            // expected
        }
    }

    @Test
    fun pairingUriParserDecodesEscapedValuesAndRejectsInjectedParameters() {
        val base = "voiscribe://pair?host=100.100.10.5&port=48215&token=0123456789abcdef0123456789abcdef"

        // What Windows now emits for a hostile device ID, and for an IPv6 host.
        val escaped = PairingUriParser.parse("$base&deviceId=node1%26host%3D100.64.9.9%26port%3D80")
        assertEquals("100.100.10.5", escaped.host)
        assertEquals(48215, escaped.port)
        assertEquals("node1&host=100.64.9.9&port=80", escaped.peerDeviceId)
        val ipv6 = "voiscribe://pair?host=fd7a%3A115c%3Aa1e0%3A%3A1&port=1&token=0123456789abcdef"
        assertEquals("fd7a:115c:a1e0::1", PairingUriParser.parse(ipv6).host)

        for (extra in listOf(
            "&deviceId=node1&host=100.64.9.9",
            "&%68ost=100.64.9.9",
            "&port=80",
            "&token=ffffffffffffffffffffffffffffffff",
            "&deviceId=a&deviceId=a",
            "&redirect=1",
            "&Host=100.64.9.9",
        )) {
            assertTrue(extra, runCatching { PairingUriParser.parse(base + extra) }.exceptionOrNull() is PairingParseException)
        }
    }

    @Test
    fun nonLoopbackSyncIsRefusedWithoutVpnAndOtherwiseUsesVpnSockets() = runTest {
        val token = "0123456789abcdef"
        for (host in listOf("100.100.10.5", "fd7a:115c:a1e0::1", "vivo.tail1234.ts.net", "vivo")) {
            val error = runCatching { TailscaleSyncClient().checkHealth(host, 1, token) }.exceptionOrNull()
            assertTrue(host, error is SyncException && error.message!!.contains("VPN"))
        }

        // Stands in for the VPN network: every socket it makes reaches the local test server.
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/health") { ex ->
            ex.sendResponseHeaders(401, -1)
            ex.close()
        }
        server.start()
        try {
            var vpnSockets = 0
            val vpn = object : SocketFactory() {
                override fun createSocket(): Socket {
                    vpnSockets++
                    return object : Socket() {
                        override fun connect(endpoint: SocketAddress, timeout: Int) {
                            assertEquals("100.100.10.5", (endpoint as InetSocketAddress).address.hostAddress)
                            super.connect(server.address, timeout)
                        }
                    }
                }
                override fun createSocket(host: String, port: Int) = error("unused")
                override fun createSocket(host: String, port: Int, local: InetAddress, localPort: Int) = error("unused")
                override fun createSocket(host: InetAddress, port: Int) = error("unused")
                override fun createSocket(host: InetAddress, port: Int, local: InetAddress, localPort: Int) = error("unused")
            }
            val dns = object : Dns {
                override fun lookup(hostname: String) = listOf(InetAddress.getByName("100.100.10.5"))
            }
            val client = TailscaleSyncClient(vpnNetwork = { TailscaleNetwork(vpn, dns) })
            val viaVpn = runCatching { client.checkHealth("100.100.10.5", 18420, token) }.exceptionOrNull()
            assertTrue("$viaVpn", viaVpn?.message.orEmpty().contains("토큰"))
            assertEquals(1, vpnSockets)

            val magic = runCatching { client.checkHealth("vivo.tail1234.ts.net", 18420, token) }.exceptionOrNull()
            assertTrue("$magic", magic?.message.orEmpty().contains("토큰"))
            assertEquals(2, vpnSockets)
            val local = runCatching { client.checkHealth("localhost", server.address.port, token) }.exceptionOrNull()
            assertTrue("$local", local?.message.orEmpty().contains("토큰"))
            assertEquals("loopback must not need the VPN", 2, vpnSockets)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun syncClientConvergesMultipleTruncatedPagesAndAppliesMonthlyTotalsAndLww() = runTest {
        val bearerToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        val receivedRequests = CopyOnWriteArrayList<SyncPayload>()

        val evPage1 = UsageEvent(
            eventId = "win-u2",
            deviceId = "win-vivo",
            createdAt = "2026-12-17T02:00:00Z",
            monthKey = "2026-12",
            platform = "windows",
            mode = "coding",
            model = "gemini-3.8-flash",
            wordCount = 20,
            charCount = 60,
            audioDurationSec = 4.0,
            sttLatencyMs = 200,
            polishLatencyMs = 150,
            sttInputTokens = 500,
            sttOutputTokens = 40,
            polishInputTokens = 100,
            polishOutputTokens = 30,
            estimatedCostUsd = 1.25,
            status = "ok",
        )
        val evPage2 = evPage1.copy(
            eventId = "win-u1",
            createdAt = "2026-11-10T01:00:00Z",
            monthKey = "2026-11",
            estimatedCostUsd = 0.75,
        )
        val histPage1 = HistoryItem(
            eventId = "win-h2",
            deviceId = "win-vivo",
            createdAt = "2026-12-17T02:00:00Z",
            platform = "windows",
            mode = "coding",
            model = "gemini-3.8-flash",
            rawText = "raw 2",
            polishedText = "polished 2",
            wordCount = 2,
            charCount = 10,
            sttInputTokens = 100,
            sttOutputTokens = 10,
            polishInputTokens = 50,
            polishOutputTokens = 10,
            estimatedCostUsd = 0.01,
            estimatedCostKrw = 14.5,
            totalLatencyMs = 300,
            status = "ok",
        )
        val histPage2 = histPage1.copy(
            eventId = "win-h1",
            createdAt = "2026-11-10T01:00:00Z",
            rawText = "raw 1",
            polishedText = "polished 1",
        )

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/health") { ex ->
            assertEquals("Bearer $bearerToken", ex.requestHeaders.getFirst("Authorization"))
            val body = json.encodeToString(
                SyncHealthResponse(
                    status = "ok",
                    schemaVersion = 1,
                    deviceId = "win-vivo",
                    syncHistoryEnabled = true,
                    timestamp = "2026-12-17T03:00:00Z",
                ),
            ).toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/api/v1/sync") { ex ->
            assertEquals("Bearer $bearerToken", ex.requestHeaders.getFirst("Authorization"))
            val rawReq = String(ex.requestBody.readBytes(), Charsets.UTF_8)
            // Ensure API key or audio data is never present in sync payload
            assertFalse(rawReq.contains("AIza"))
            val req = json.decodeFromString<SyncPayload>(rawReq)
            receivedRequests.add(req)

            val resp = if (req.usageBeforeCursor == null && req.historyBeforeCursor == null) {
                SyncPayload(
                    schemaVersion = 1,
                    deviceId = "win-vivo",
                    sentAt = "2026-12-17T03:00:00Z",
                    truncated = true,
                    nextUsageCursor = SyncPageCursor("2026-12-17T02:00:00Z", "win-u2"),
                    nextHistoryCursor = SyncPageCursor("2026-12-17T02:00:00Z", "win-h2"),
                    monthlyBudgetTotals = mapOf("2026-12" to 4.50),
                    dictionary = listOf(
                        DictionaryEntry(
                            id = "d-1",
                            term = "voiscribe",
                            aliases = listOf("보이스크라이브"),
                            updatedAt = "2026-12-17T02:00:00Z",
                        ),
                    ),
                    usageEvents = listOf(evPage1),
                    historyItems = if (req.includeHistory) listOf(histPage1) else emptyList(),
                )
            } else {
                SyncPayload(
                    schemaVersion = 1,
                    deviceId = "win-vivo",
                    sentAt = "2026-12-17T03:00:01Z",
                    truncated = false,
                    monthlyBudgetTotals = mapOf("2026-12" to 4.50),
                    usageEvents = if (req.includeUsage) listOf(evPage2) else emptyList(),
                    historyItems = if (req.includeHistory) listOf(histPage2) else emptyList(),
                )
            }
            val bytes = json.encodeToString(resp).toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()

        val dir = Files.createTempDirectory("voiscribe_sync_test").toFile()
        try {
            val port = server.address.port
            val client = TailscaleSyncClient()
            val health = client.checkHealth("127.0.0.1", port, bearerToken)
            assertEquals("ok", health.status)
            assertEquals("win-vivo", health.deviceId)

            val dictStore = DictionaryStore(File(dir, "dictionary.json"))
            val usageStore = UsageHistoryStore(dir)

            val summary = client.syncWithPeer(
                host = "127.0.0.1",
                port = port,
                bearerToken = bearerToken,
                localDeviceId = "android-s24",
                syncHistory = true,
                dictionaryStore = dictStore,
                usageHistoryStore = usageStore,
            )

            assertEquals(2, summary.pagesFetched)
            assertEquals(1, summary.dictionaryInserted)
            assertEquals(2, summary.usageInserted)
            assertEquals(2, summary.historyInserted)
            assertEquals(2, receivedRequests.size)
            assertEquals(SyncPageCursor("2026-12-17T02:00:00Z", "win-u2"), receivedRequests[1].usageBeforeCursor)
            assertEquals(SyncPageCursor("2026-12-17T02:00:00Z", "win-h2"), receivedRequests[1].historyBeforeCursor)

            // Authoritative monthlyBudgetTotals ($4.50) from Windows must be reflected in local budget ledger
            assertEquals(4.50, usageStore.monthlyBudgetSpentUsd("2026-12"), 1e-6)
            assertEquals(2, usageStore.listUsageEvents().size)
            assertEquals(2, usageStore.listHistoryItems().size)
            assertEquals("voiscribe", dictStore.listActive().single().term)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }

    @Test
    fun pinnedDnsRejectsMixedOrPublicIpsAndRedirectBlocked() = runTest {
        val mixedDns = TailscalePinnedDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> = listOf(
                    InetAddress.getByName("100.100.10.5"),
                    InetAddress.getByName("8.8.8.8"),
                )
            },
        )
        try {
            mixedDns.lookup("vivo.tail.ts.net")
            fail("Mixed Tailscale + public IP must be rejected")
        } catch (_: UnknownHostException) {
            // expected
        }

        val allowedDns = TailscalePinnedDns(
            delegate = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("100.100.10.5"))
            },
        )
        assertTrue(runCatching { allowedDns.lookup("localhost") }.exceptionOrNull() is java.net.UnknownHostException)
        assertFalse(TailscaleNetwork.isTunnelAddress(InetAddress.getByName("127.0.0.1")))
        assertFalse(TailscaleNetwork.isTunnelAddress(InetAddress.getByName("192.168.0.1")))
        assertTrue(TailscaleNetwork.isTunnelAddress(InetAddress.getByName("100.64.0.1")))
        assertEquals(1, allowedDns.lookup("vivo.tail.ts.net").size)

        // HTTP 302 redirect must NOT be followed
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/health") { ex ->
            ex.responseHeaders.add("Location", "http://8.8.8.8/leak")
            ex.sendResponseHeaders(302, -1)
            ex.close()
        }
        server.start()
        try {
            val client = TailscaleSyncClient()
            try {
                client.checkHealth("127.0.0.1", server.address.port, "0123456789abcdef0123456789abcdef")
                fail("302 redirect must be rejected")
            } catch (e: SyncException) {
                assertTrue(e.message!!.contains("리디렉션"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun syncSplitsOversizedOutboundBatchesAndErrorsOnIncompletePagination() = runTest {
        val client = TailscaleSyncClient(maxBodyBytes = 1200, maxPages = 2)
        val events = (1..6).map { i ->
            UsageEvent(
                eventId = "ev-$i",
                deviceId = "android-s24",
                createdAt = "2026-12-17T01:0$i:00Z",
                monthKey = "2026-12",
                platform = "android",
                mode = "light",
                model = "gemini-3.8-flash",
                wordCount = 10,
                charCount = 30,
                audioDurationSec = 3.0,
                sttLatencyMs = 100,
                polishLatencyMs = 100,
                sttInputTokens = 100,
                sttOutputTokens = 20,
                polishInputTokens = 50,
                polishOutputTokens = 10,
                estimatedCostUsd = 0.1,
                status = "ok",
            )
        }
        val batches = client.buildOutboundBatches(
            deviceId = "android-s24",
            dictionary = emptyList(),
            usageEvents = events,
            historyItems = emptyList(),
            monthlyBudgetTotals = mapOf("2026-12" to 0.6),
        )
        assertTrue("Oversized payload must split into multiple batches instead of dropping", batches.size >= 2)
        assertEquals(6, batches.sumOf { it.usageEvents.size })

        // Per-stream repeated cursor (usage repeats even while history advances) must fail immediately
        val bearerToken = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"
        var callCount = 0
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/v1/sync") { ex ->
            val ignored = ex.requestBody.readBytes()
            assertTrue(ignored.isNotEmpty())
            callCount++
            val stuckResp = SyncPayload(
                schemaVersion = 1,
                deviceId = "win-vivo",
                sentAt = "2026-12-17T03:00:00Z",
                truncated = true,
                nextUsageCursor = SyncPageCursor("2026-12-17T02:00:00Z", "stuck-usage-id"),
                nextHistoryCursor = SyncPageCursor("2026-12-17T02:00:00Z", "advancing-hist-$callCount"),
            )
            val bytes = json.encodeToString(stuckResp).toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        val dir = Files.createTempDirectory("voiscribe_stuck_sync").toFile()
        try {
            val dictStore = DictionaryStore(File(dir, "dictionary.json"))
            val usageStore = UsageHistoryStore(dir)
            try {
                TailscaleSyncClient(maxPages = 5).syncWithPeer(
                    host = "127.0.0.1",
                    port = server.address.port,
                    bearerToken = bearerToken,
                    localDeviceId = "android-s24",
                    syncHistory = true,
                    dictionaryStore = dictStore,
                    usageHistoryStore = usageStore,
                )
                fail("Repeated single-stream cursor must throw SyncException immediately")
            } catch (e: SyncException) {
                assertTrue(e.message!!.contains("반복"))
                assertEquals("Must stop on 2nd page when usage cursor repeats", 2, callCount)
            }
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }
    }
}
