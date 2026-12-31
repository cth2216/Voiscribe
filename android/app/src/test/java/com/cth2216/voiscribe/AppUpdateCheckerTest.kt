package com.cth2216.voiscribe

import com.cth2216.voiscribe.providers.ApiHttp
import com.cth2216.voiscribe.update.AppUpdateChecker
import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {
    private fun <T> withServer(status: Int, body: String, block: suspend (String, List<Headers>) -> T): T {
        val requests = CopyOnWriteArrayList<Headers>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url = "http://127.0.0.1:${server.address.port}/"
        server.createContext("/") { exchange ->
            requests.add(exchange.requestHeaders)
            exchange.responseHeaders.add("Location", url)
            exchange.responseHeaders.add("Retry-After", "0")
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            // The client may hang up early on an oversized body.
            runCatching { exchange.responseBody.use { it.write(bytes) } }
        }
        server.start()
        return try {
            runBlocking { block(url, requests) }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun versionsCompareAsSemver() {
        fun newer(current: String, tag: String) = AppUpdateChecker.compare(current, tag, "")?.updateAvailable
        assertEquals(false, newer("2.0.1", "v2.0.1"))
        assertEquals(false, newer("2.0.1", "v2.0.0"))
        assertEquals(true, newer("2.0.1", "2.0.2"))
        assertEquals(true, newer("2.0.9", "v2.0.10"))
        assertEquals(false, newer("2.0.1", "v2.0.1-rc.1"))
        assertEquals(true, newer("2.0.1-rc.1", "v2.0.1"))
        assertEquals(false, newer("2.0.1", "v2.0.1+build.5"))
        assertEquals(true, newer("2.0.2", "v2.0.10"))
        assertEquals(true, newer("2.0.1-rc.2", "v2.0.1-rc.10"))
        assertEquals(false, newer("2.0.1-rc.2", "v2.0.1-rc.1"))
        for (tag in listOf("nightly", "v2.01.1", "v2.0.1-rc.01", "2.0.1+a..b")) {
            assertEquals(null, newer("2.0.1", tag))
        }
    }

    @Test
    fun onlyThisProjectsReleasePagesCanBeOpened() {
        val ok = "https://github.com/cth2216/voiscribe/releases/tag/v2.1.0"
        assertEquals(ok, AppUpdateChecker.safeReleaseUrl(ok))
        for (bad in listOf(
            "",
            "http://github.com/cth2216/voiscribe/releases/tag/v1",
            "https://github.com.evil.com/cth2216/voiscribe/releases/tag/v1",
            "https://github.com@evil.com/cth2216/voiscribe/releases/",
            "https://github.com/cth2216/voiscribe/releases/../../../evil/repo",
            "https://github.com/cth2216/voiscribe/releases/%2e%2e/%2e%2e/%2e%2e/evil",
            "https://github.com/cth2216/voiscribe/releases/..\\..\\..\\evil",
            "intent://evil",
        )) {
            assertEquals(bad, AppUpdateChecker.LATEST_RELEASE_PAGE, AppUpdateChecker.safeReleaseUrl(bad))
        }
    }

    @Test
    fun oneAnonymousRequestReportsANewVersion() =
        withServer(200, """{"tag_name":"v99.0.0","html_url":"https://evil.example/"}""") { url, requests ->
            val info = AppUpdateChecker.fetchLatest(url).getOrThrow()
            assertTrue(info.updateAvailable)
            assertEquals("99.0.0", info.latestVersion)
            assertEquals(AppUpdateChecker.LATEST_RELEASE_PAGE, info.releaseUrl)
            val headers = requests.single()
            assertEquals("application/vnd.github+json", headers.getFirst("Accept"))
            assertEquals("Voiscribe/2.1.0", headers.getFirst("User-Agent"))
            assertFalse(headers.containsKey("Authorization"))
        }

    @Test
    fun redirectsErrorsAndOversizedBodiesFailWithoutARetry() {
        val oversized = """{"tag_name":"v99.0.0","x":"${"a".repeat(AppUpdateChecker.MAX_RESPONSE_BYTES)}"}"""
        for ((status, body) in listOf(302 to "", 403 to "", 503 to "", 200 to "not json", 200 to oversized)) {
            withServer(status, body) { url, requests ->
                val error = AppUpdateChecker.fetchLatest(url).exceptionOrNull()
                assertTrue("HTTP $status: $error", error?.message.orEmpty().contains("다시 시도"))
                assertEquals("HTTP $status", 1, requests.size)
            }
        }
    }

    @Test
    fun externalCleartextIsRefusedBeforeAnyConnection() {
        val client = ApiHttp.client(1)
        for (host in listOf("example.com", "192.168.0.10", "8.8.8.8", "100.128.0.1")) {
            val error = runCatching {
                client.newCall(Request.Builder().url("http://$host/").build()).execute()
            }.exceptionOrNull()
            assertTrue("$host: $error", error is IOException && error.message!!.contains("Cleartext"))
        }
        val privateClient = ApiHttp.client(1, directHost = "100.64.0.1")
        val noVpn = runCatching {
            privateClient.newCall(Request.Builder().url("http://100.64.0.1/").build()).execute()
        }.exceptionOrNull()
        assertTrue(noVpn is IOException && noVpn.message!!.contains("VPN"))
        // Self-hosted servers on loopback keep working over HTTP.
        withServer(200, "{}") { url, _ ->
            assertEquals(200, client.newCall(Request.Builder().url(url).build()).execute().use { it.code })
        }
    }
}
