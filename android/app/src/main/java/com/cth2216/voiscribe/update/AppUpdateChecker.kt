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
    private val SEMVER = Regex("""v?(\d{1,9})\.(\d{1,9})\.(\d{1,9})(-[0-9A-Za-z.-]+)?(?:\+[0-9A-Za-z.-]+)?""")

    data class UpdateInfo(
        val currentVersion: String,
        val latestVersion: String,
        val updateAvailable: Boolean,
        val releaseUrl: String,
    )

    /** A failure carries a message that can be shown to the user. */
    suspend fun check(apiUrl: String = LATEST_RELEASE_API): Result<UpdateInfo> {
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
        val now = SEMVER.matchEntire(current)?.groupValues ?: return null
        val latest = SEMVER.matchEntire(tag)?.groupValues ?: return null
        val order = (1..3).map { latest[it].toInt().compareTo(now[it].toInt()) }.firstOrNull { it != 0 } ?: 0
        // shortcut: two pre-releases of the same version count as equal, because GitHub's "latest" is never one.
        val leavesPreRelease = order == 0 && now[4].isNotEmpty() && latest[4].isEmpty()
        return UpdateInfo(
            currentVersion = current,
            latestVersion = tag.removePrefix("v"),
            updateAvailable = order > 0 || leavesPreRelease,
            releaseUrl = safeReleaseUrl(page),
        )
    }

    /** A page of this project's releases, whatever [candidate] says. */
    internal fun safeReleaseUrl(candidate: String): String =
        // Parsing first resolves `..` and `\`, which a plain prefix check would let through.
        candidate.toHttpUrlOrNull()?.toString()?.takeIf { it.startsWith(RELEASES_PREFIX) } ?: LATEST_RELEASE_PAGE
}
