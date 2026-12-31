package com.cth2216.voiscribe.update

import com.cth2216.voiscribe.BuildConfig
import com.cth2216.voiscribe.providers.ApiHttp
import com.cth2216.voiscribe.providers.ProviderException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/** Looks up the official GitHub release, only when the user asks for it. */
object AppUpdateChecker {
    private const val LATEST_RELEASE_API = "https://api.github.com/repos/cth2216/voiscribe/releases/latest"
    private const val RELEASES_PREFIX = "https://github.com/cth2216/voiscribe/releases/"
    internal const val LATEST_RELEASE_PAGE = "https://github.com/cth2216/voiscribe/releases/latest"
    private const val TIMEOUT_SEC = 10L
    internal const val MAX_RESPONSE_BYTES = 1024 * 1024
    private val SEMVER = Regex("""v?(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})\.(0|[1-9][0-9]{0,8})(?:-([0-9A-Za-z.-]+))?(?:\+([0-9A-Za-z.-]+))?""")

    data class UpdateInfo(
        val currentVersion: String,
        val latestVersion: String,
        val updateAvailable: Boolean,
        val releaseUrl: String,
    )

    /** A failure carries a message that can be shown to the user. */
    suspend fun check(): Result<UpdateInfo> = fetchLatest(LATEST_RELEASE_API)

    internal suspend fun fetchLatest(apiUrl: String): Result<UpdateInfo> {
        val request = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "Voiscribe/${BuildConfig.VERSION_NAME}")
            .build()
        return try {
            val body = ApiHttp.json(ApiHttp.client(TIMEOUT_SEC), request, "GitHub", MAX_RESPONSE_BYTES)
            Result.success(
                compare(BuildConfig.VERSION_NAME, body.text("tag_name"), body.text("html_url"))
                    ?: throw ProviderException.ParseError(),
            )
        } catch (e: ProviderException) {
            Result.failure(Exception(message(e)))
        }
    }

    private fun message(e: ProviderException): String = when {
        e is ProviderException.Http && (e.status == 403 || e.status == 429) ->
            "GitHub 요청 한도를 초과했습니다. 잠시 후 다시 시도해 주세요."
        e is ProviderException.Http ->
            "업데이트를 확인하지 못했습니다 (HTTP ${e.status}). 잠시 후 다시 시도해 주세요."
        e is ProviderException.Network || e is ProviderException.Timeout ->
            "업데이트를 확인하지 못했습니다. 인터넷 연결을 확인하고 다시 시도해 주세요."
        else -> "업데이트 정보를 해석할 수 없습니다. 잠시 후 다시 시도해 주세요."
    }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    /** Null when either version is not SemVer. */
    internal fun compare(current: String, tag: String, page: String): UpdateInfo? {
        val now = parseVersion(current) ?: return null
        val latest = parseVersion(tag) ?: return null
        val order = (1..3).map { latest[it].toInt().compareTo(now[it].toInt()) }.firstOrNull { it != 0 } ?: 0
        return UpdateInfo(
            currentVersion = current,
            latestVersion = tag.removePrefix("v"),
            updateAvailable = order > 0 || (order == 0 && comparePreRelease(latest[4], now[4]) > 0),
            releaseUrl = safeReleaseUrl(page),
        )
    }

    private fun parseVersion(value: String): List<String>? {
        val parts = SEMVER.matchEntire(value)?.groupValues ?: return null
        for (index in 4..5) {
            if (parts[index].isEmpty()) continue
            for (id in parts[index].split('.')) {
                if (id.isEmpty()) return null
                if (index == 4 && id.length > 1 && id.startsWith('0') && id.all(Char::isDigit)) return null
            }
        }
        return parts
    }

    private fun comparePreRelease(left: String, right: String): Int {
        if (left == right) return 0
        if (left.isEmpty()) return 1
        if (right.isEmpty()) return -1
        val a = left.split('.')
        val b = right.split('.')
        for (i in 0 until minOf(a.size, b.size)) {
            val x = a[i]
            val y = b[i]
            if (x == y) continue
            val numericX = x.all(Char::isDigit)
            val numericY = y.all(Char::isDigit)
            if (numericX != numericY) return if (numericX) -1 else 1
            if (numericX && x.length != y.length) return x.length.compareTo(y.length)
            return x.compareTo(y)
        }
        return a.size.compareTo(b.size)
    }

    /** A page of this project's releases, whatever [candidate] says. */
    internal fun safeReleaseUrl(candidate: String): String =
        // Parsing first resolves `..` and `\`, which a plain prefix check would let through.
        candidate.toHttpUrlOrNull()?.toString()?.takeIf { it.startsWith(RELEASES_PREFIX) } ?: LATEST_RELEASE_PAGE
}
