/// Redacts API keys and sensitive tokens from strings before logging or returning errors.
pub fn redact_secrets(input: &str, known_secret: Option<&str>) -> String {
    let mut out = input.to_string();
    if let Some(secret) = known_secret {
        let trimmed = secret.trim();
        if !trimmed.is_empty() {
            out = out.replace(trimmed, "[REDACTED_KEY]");
        }
    }

    static BEARER: std::sync::OnceLock<regex::Regex> = std::sync::OnceLock::new();
    let bearer =
        BEARER.get_or_init(|| regex::Regex::new(r"(?i)\b(Bearer[ \t]+)[a-z0-9._~+/=-]+").unwrap());
    out = bearer
        .replace_all(&out, "${1}[REDACTED_TOKEN]")
        .into_owned();

    // Mask Google API key patterns (AIza...)
    out = redact_prefix_token(&out, "AIza", "[REDACTED_KEY]");
    // Mask OpenAI / Anthropic (sk-, sk-proj-, sk-ant-) and Groq (gsk_) key patterns
    out = redact_prefix_token(&out, "sk-", "[REDACTED_KEY]");
    out = redact_prefix_token(&out, "gsk_", "[REDACTED_KEY]");
    // Mask query parameter patterns (?key=... or &key=...)
    out = redact_query_param(&out, "?key=");
    out = redact_query_param(&out, "&key=");
    out
}

fn redact_prefix_token(input: &str, prefix: &str, replacement: &str) -> String {
    let mut result = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = rest.find(prefix) {
        result.push_str(&rest[..pos]);
        let after = &rest[pos..];
        let token_len = after
            .bytes()
            .take_while(|b| b.is_ascii_alphanumeric() || *b == b'_' || *b == b'-')
            .count();
        if token_len >= 12 {
            result.push_str(replacement);
            rest = &after[token_len..];
        } else {
            result.push_str(prefix);
            rest = &after[prefix.len()..];
        }
    }
    result.push_str(rest);
    result
}

fn redact_query_param(input: &str, key_eq: &str) -> String {
    let mut result = String::with_capacity(input.len());
    let mut rest = input;
    while let Some(pos) = rest.find(key_eq) {
        let end_key = pos + key_eq.len();
        result.push_str(&rest[..end_key]);
        let after = &rest[end_key..];
        let val_len = after
            .bytes()
            .take_while(|b| !b.is_ascii_whitespace() && *b != b'&' && *b != b'"' && *b != b'\'')
            .count();
        result.push_str("[REDACTED]");
        rest = &after[val_len..];
    }
    result.push_str(rest);
    result
}

pub fn friendly_http_error(status: u16) -> String {
    match status {
        401 | 403 => {
            "API 키가 올바르지 않거나 권한이 없습니다. 설정에서 Gemini API 키를 확인해 주세요."
                .to_string()
        }
        429 => {
            "요청 한도를 초과했습니다. 잠시 후 다시 시도하거나 Google AI Studio 할당량을 확인해 주세요."
                .to_string()
        }
        500..=599 => {
            "Gemini 서버가 일시적으로 불안정합니다. 잠시 후 다시 시도해 주세요.".to_string()
        }
        _ => format!("요청 처리 중 오류가 발생했습니다 (HTTP {status})."),
    }
}

/// `friendly_http_error` for providers other than Gemini.
pub fn friendly_provider_http_error(provider: &str, status: u16) -> String {
    match status {
        401 | 403 => format!(
            "{provider} API 키가 올바르지 않거나 권한이 없습니다. 설정에서 키를 확인해 주세요."
        ),
        404 => format!("{provider}에서 요청한 모델이나 주소를 찾을 수 없습니다."),
        429 => format!(
            "{provider} 요청 한도를 초과했습니다. 잠시 후 다시 시도하거나 사용량을 확인해 주세요."
        ),
        500..=599 => {
            format!("{provider} 서버가 일시적으로 불안정합니다. 잠시 후 다시 시도해 주세요.")
        }
        _ => format!("{provider} 요청 처리 중 오류가 발생했습니다 (HTTP {status})."),
    }
}

pub fn friendly_network_error(is_timeout: bool) -> String {
    if is_timeout {
        "응답 시간이 초과되었습니다. 네트워크 상태를 확인하고 다시 시도해 주세요.".to_string()
    } else {
        "네트워크에 연결할 수 없습니다. 인터넷 연결을 확인해 주세요.".to_string()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn redacts_known_and_pattern_api_keys() {
        let fake_key = "AIzaSyFakeTestKey1234567890abcd";
        let raw = format!(
            "HTTP error for x-goog-api-key={fake_key} url=https://example.com?key=secret999&foo=1"
        );
        let cleaned = redact_secrets(&raw, Some(fake_key));
        assert!(!cleaned.contains(fake_key));
        assert!(!cleaned.contains("secret999"));
        assert!(cleaned.contains("[REDACTED_KEY]"));
        assert!(cleaned.contains("key=[REDACTED]&foo=1"));
    }

    #[test]
    fn redacts_openai_anthropic_and_groq_keys_without_known_secret() {
        for key in [
            "sk-FakeLegacyKey1234567890",
            "sk-proj-Fake_Project-Key1234567890",
            "sk-ant-api03-FakeKey1234567890",
            "gsk_FakeGroqKey1234567890",
        ] {
            let cleaned = redact_secrets(&format!("bad key '{key}' rejected"), None);
            assert_eq!(cleaned, "bad key '[REDACTED_KEY]' rejected");
        }
        assert_eq!(redact_secrets("task-list", None), "task-list");
    }

    #[test]
    fn redacts_bearer_without_known_secret() {
        assert_eq!(
            redact_secrets("Authorization: bEaReR\tabc.~+/=-123", None),
            "Authorization: bEaReR\t[REDACTED_TOKEN]"
        );
    }

    #[test]
    fn friendly_messages_are_korean_and_clear() {
        assert!(friendly_http_error(401).contains("API 키"));
        assert!(friendly_http_error(403).contains("API 키"));
        assert!(friendly_http_error(429).contains("한도"));
        assert!(friendly_http_error(503).contains("불안정"));
        assert!(friendly_network_error(true).contains("시간"));
        assert!(friendly_network_error(false).contains("네트워크"));
    }
}
