package com.cth2216.voiscribe.security

/**
 * Redacts Gemini API keys, Tailscale Bearer tokens, and query-param credentials
 * so secrets are never written to logs, exceptions, or UI error banners.
 */
object SecretRedactor {
    private val AIZA_REGEX = Regex("""AIza[A-Za-z0-9_\-]{8,}""")
    private val PREFIXED_KEY_REGEX = Regex("""\b(?:sk-(?:proj-|ant-)?|gsk_)[A-Za-z0-9_\-]{8,}""")
    private val BEARER_REGEX = Regex("""(?i)(Bearer\s+)[A-Za-z0-9._\-+/=]{8,}""")
    private val QUERY_KEY_REGEX = Regex("""([?&](?:key|token|api_key)=)[^&\s"'<>]+""", RegexOption.IGNORE_CASE)
    private val HEX_64_TOKEN_REGEX = Regex("""\b[0-9a-fA-F]{64}\b""")

    fun redact(input: String, vararg knownSecrets: String?): String {
        var out = input
        for (secret in knownSecrets) {
            val trimmed = secret?.trim().orEmpty()
            if (trimmed.isNotEmpty()) {
                out = out.replace(trimmed, "[REDACTED_KEY]")
            }
        }
        out = AIZA_REGEX.replace(out, "[REDACTED_KEY]")
        out = PREFIXED_KEY_REGEX.replace(out, "[REDACTED_KEY]")
        out = BEARER_REGEX.replace(out, "$1[REDACTED_TOKEN]")
        out = QUERY_KEY_REGEX.replace(out, "$1[REDACTED]")
        out = HEX_64_TOKEN_REGEX.replace(out, "[REDACTED_TOKEN]")
        return out
    }

    fun maskForDisplay(secret: String?): String {
        val trimmed = secret?.trim().orEmpty()
        if (trimmed.isEmpty()) return "미설정"
        if (trimmed.length <= 8) return "••••••••"
        return "${trimmed.take(4)}••••••${trimmed.takeLast(4)}"
    }

    fun friendlyHttpError(status: Int, provider: String = "Gemini"): String = when (status) {
        401, 403 -> "API 키가 올바르지 않거나 권한이 없습니다. 설정에서 $provider API 키를 확인해 주세요."
        429 -> "요청 한도를 초과했습니다. 잠시 후 다시 시도하거나 $provider 할당량을 확인해 주세요."
        in 500..599 -> "$provider 서버가 일시적으로 불안정합니다. 잠시 후 다시 시도해 주세요."
        else -> "요청 처리 중 오류가 발생했습니다 (HTTP $status)."
    }

    fun friendlyNetworkError(isTimeout: Boolean): String = if (isTimeout) {
        "응답 시간이 초과되었습니다. 네트워크 상태를 확인하고 다시 시도해 주세요."
    } else {
        "네트워크에 연결할 수 없습니다. 인터넷 연결을 확인해 주세요."
    }
}
