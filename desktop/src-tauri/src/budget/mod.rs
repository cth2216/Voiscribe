mod call_limit;

pub use call_limit::CallLimiter;

use chrono::{DateTime, FixedOffset, Local};
use serde::{Deserialize, Serialize};

use crate::storage::UsageEvent;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum BudgetLevel {
    Ok,
    Warning,
    Exceeded,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct BudgetStatus {
    pub month_key: String,
    pub monthly_spent_usd: f64,
    pub monthly_spent_krw: f64,
    pub monthly_limit_usd: f64,
    pub warn_percent: u8,
    pub warn_threshold_usd: f64,
    pub percent_used: f64,
    pub level: BudgetLevel,
    pub message: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UsageDashboardStats {
    pub today_words: u64,
    pub today_chars: u64,
    pub month_words: u64,
    pub month_chars: u64,
    pub total_words: u64,
    pub total_chars: u64,
    pub month_stt_input_tokens: u64,
    pub month_stt_output_tokens: u64,
    pub month_polish_input_tokens: u64,
    pub month_polish_output_tokens: u64,
    pub total_stt_input_tokens: u64,
    pub total_stt_output_tokens: u64,
    pub total_polish_input_tokens: u64,
    pub total_polish_output_tokens: u64,
    pub month_cost_usd: f64,
    pub month_cost_krw: f64,
    pub total_cost_usd: f64,
    pub total_cost_krw: f64,
    pub total_audio_duration_sec: f64,
    pub total_calls: u64,
    pub avg_latency_ms: u64,
    pub budget: BudgetStatus,
}

pub fn evaluate_budget(
    monthly_spent_usd: f64,
    monthly_limit_usd: f64,
    warn_percent: u8,
    krw_per_usd: f64,
    month_key: String,
) -> BudgetStatus {
    let limit = monthly_limit_usd.max(0.01);
    let warn_pct = warn_percent.clamp(10, 99);
    let warn_threshold_usd = limit * (warn_pct as f64 / 100.0);
    let percent_used = ((monthly_spent_usd / limit) * 100.0).max(0.0);
    let monthly_spent_krw = monthly_spent_usd * krw_per_usd;

    let (level, message) = if monthly_spent_usd >= limit {
        (
            BudgetLevel::Exceeded,
            Some(format!(
                "이번 달 설정한 예산 한도(${limit:.2})에 도달했습니다. 설정에서 한도를 조정할 수 있습니다."
            )),
        )
    } else if monthly_spent_usd >= warn_threshold_usd {
        (
            BudgetLevel::Warning,
            Some(format!(
                "이번 달 예산의 {warn_pct}% 이상(${monthly_spent_usd:.2} / ${limit:.2})을 사용했습니다."
            )),
        )
    } else {
        (BudgetLevel::Ok, None)
    };

    BudgetStatus {
        month_key,
        monthly_spent_usd,
        monthly_spent_krw,
        monthly_limit_usd: limit,
        warn_percent: warn_pct,
        warn_threshold_usd,
        percent_used,
        level,
        message,
    }
}

fn is_same_local_day(created_at: &str, today_ymd: &str) -> bool {
    if let Ok(dt) = DateTime::<FixedOffset>::parse_from_rfc3339(created_at) {
        return dt.with_timezone(&Local).format("%Y-%m-%d").to_string() == today_ymd;
    }
    created_at.starts_with(today_ymd)
}

pub fn aggregate_usage_dashboard(
    events: &[UsageEvent],
    authoritative_monthly_spent_usd: f64,
    today_ymd: &str,
    month_key: &str,
    monthly_limit_usd: f64,
    warn_percent: u8,
    krw_per_usd: f64,
) -> UsageDashboardStats {
    let mut today_words = 0u64;
    let mut today_chars = 0u64;
    let mut month_words = 0u64;
    let mut month_chars = 0u64;
    let mut total_words = 0u64;
    let mut total_chars = 0u64;

    let mut month_stt_in = 0u64;
    let mut month_stt_out = 0u64;
    let mut month_pol_in = 0u64;
    let mut month_pol_out = 0u64;

    let mut total_stt_in = 0u64;
    let mut total_stt_out = 0u64;
    let mut total_pol_in = 0u64;
    let mut total_pol_out = 0u64;

    let mut month_cost_usd = 0.0f64;
    let mut total_cost_usd = 0.0f64;
    let mut total_audio_duration_sec = 0.0f64;
    let mut total_latency_sum = 0u64;
    let total_calls = events.len() as u64;

    for ev in events {
        let w = ev.word_count as u64;
        let c = ev.char_count as u64;
        total_words = total_words.saturating_add(w);
        total_chars = total_chars.saturating_add(c);
        total_stt_in = total_stt_in.saturating_add(ev.stt_input_tokens);
        total_stt_out = total_stt_out.saturating_add(ev.stt_output_tokens);
        total_pol_in = total_pol_in.saturating_add(ev.polish_input_tokens);
        total_pol_out = total_pol_out.saturating_add(ev.polish_output_tokens);
        total_cost_usd += ev.estimated_cost_usd;
        total_audio_duration_sec += ev.audio_duration_sec;
        total_latency_sum = total_latency_sum
            .saturating_add(ev.stt_latency_ms)
            .saturating_add(ev.polish_latency_ms);

        if ev.month_key == month_key {
            month_words = month_words.saturating_add(w);
            month_chars = month_chars.saturating_add(c);
            month_stt_in = month_stt_in.saturating_add(ev.stt_input_tokens);
            month_stt_out = month_stt_out.saturating_add(ev.stt_output_tokens);
            month_pol_in = month_pol_in.saturating_add(ev.polish_input_tokens);
            month_pol_out = month_pol_out.saturating_add(ev.polish_output_tokens);
            month_cost_usd += ev.estimated_cost_usd;
        }

        if is_same_local_day(&ev.created_at, today_ymd) {
            today_words = today_words.saturating_add(w);
            today_chars = today_chars.saturating_add(c);
        }
    }

    let avg_latency_ms = total_latency_sum.checked_div(total_calls).unwrap_or(0);

    let effective_month_cost = authoritative_monthly_spent_usd.max(month_cost_usd);
    let budget = evaluate_budget(
        effective_month_cost,
        monthly_limit_usd,
        warn_percent,
        krw_per_usd,
        month_key.to_string(),
    );

    UsageDashboardStats {
        today_words,
        today_chars,
        month_words,
        month_chars,
        total_words,
        total_chars,
        month_stt_input_tokens: month_stt_in,
        month_stt_output_tokens: month_stt_out,
        month_polish_input_tokens: month_pol_in,
        month_polish_output_tokens: month_pol_out,
        total_stt_input_tokens: total_stt_in,
        total_stt_output_tokens: total_stt_out,
        total_polish_input_tokens: total_pol_in,
        total_polish_output_tokens: total_pol_out,
        month_cost_usd,
        month_cost_krw: month_cost_usd * krw_per_usd,
        total_cost_usd,
        total_cost_krw: total_cost_usd * krw_per_usd,
        total_audio_duration_sec,
        total_calls,
        avg_latency_ms,
        budget,
    }
}

/// Guard check using the authoritative persistent monthly ledger cost.
pub fn check_budget_spent_usd(
    monthly_spent_usd: f64,
    month_key: &str,
    monthly_limit_usd: f64,
    warn_percent: u8,
    krw_per_usd: f64,
) -> Result<BudgetStatus, String> {
    if !monthly_spent_usd.is_finite() || monthly_spent_usd < 0.0 {
        return Err(
            "예산 데이터가 손상되어 안전을 위해 API 호출을 차단했습니다.".to_string(),
        );
    }
    let status = evaluate_budget(
        monthly_spent_usd,
        monthly_limit_usd,
        warn_percent,
        krw_per_usd,
        month_key.to_string(),
    );
    if status.level == BudgetLevel::Exceeded {
        Err(status.message.unwrap_or_else(|| {
            format!(
                "이번 달 설정한 예산 한도(${monthly_limit_usd:.2})에 도달했습니다. 설정에서 한도를 조정할 수 있습니다."
            )
        }))
    } else {
        Ok(status)
    }
}

/// Guard check run immediately before any Gemini API call: returns `Err(korean_message)` when
/// the monthly hard cap is reached so zero network requests are issued.
pub fn check_budget_before_api_call(
    events: &[UsageEvent],
    month_key: &str,
    monthly_limit_usd: f64,
    warn_percent: u8,
    krw_per_usd: f64,
) -> Result<BudgetStatus, String> {
    let spent: f64 = events
        .iter()
        .filter(|e| e.month_key == month_key)
        .map(|e| e.estimated_cost_usd)
        .sum();
    check_budget_spent_usd(spent, month_key, monthly_limit_usd, warn_percent, krw_per_usd)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn mk_event(
        id: &str,
        platform: &str,
        month: &str,
        created_at: &str,
        words: u32,
        cost: f64,
    ) -> UsageEvent {
        UsageEvent {
            event_id: id.into(),
            device_id: format!("dev-{platform}"),
            created_at: created_at.into(),
            month_key: month.into(),
            platform: platform.into(),
            target_app: None,
            mode: "light".into(),
            model: "gemini-3.8-flash".into(),
            word_count: words,
            char_count: words * 3,
            audio_duration_sec: 10.0,
            stt_latency_ms: 300,
            polish_latency_ms: 200,
            stt_input_tokens: 1000,
            stt_output_tokens: 100,
            polish_input_tokens: 300,
            polish_output_tokens: 80,
            estimated_cost_usd: cost,
            status: "ok".into(),
        }
    }

    #[test]
    fn budget_warns_at_8_usd_and_blocks_at_10_usd_across_pc_and_android() {
        let events = vec![
            mk_event("e1", "windows", "2026-12", "2026-12-17T01:00:00+09:00", 50, 5.0),
            mk_event("e2", "android", "2026-12", "2026-12-17T02:00:00+09:00", 40, 3.1),
        ];

        // Combined $8.10 >= $8.00 (80%) -> Warning, still allowed
        let status = check_budget_before_api_call(&events, "2026-12", 10.0, 80, 1450.0)
            .expect("8.10 should warn, not block");
        assert_eq!(status.level, BudgetLevel::Warning);
        assert!(status.message.as_deref().unwrap().contains("80%"));

        // Add $1.90 -> Combined $10.00 >= $10.00 -> Hard cap blocks API call
        let mut capped = events.clone();
        capped.push(mk_event(
            "e3",
            "android",
            "2026-12",
            "2026-12-17T03:00:00+09:00",
            20,
            1.9,
        ));
        let err = check_budget_before_api_call(&capped, "2026-12", 10.0, 80, 1450.0)
            .expect_err("10.00 must block");
        assert!(err.contains("$10.00"));
        assert!(err.contains("예산 한도"));
    }

    #[test]
    fn dashboard_aggregates_words_tokens_cost_and_latency() {
        let events = vec![
            mk_event("e1", "windows", "2026-11", "2026-11-20T10:00:00+09:00", 100, 2.0),
            mk_event("e2", "windows", "2026-12", "2026-12-17T10:00:00+09:00", 30, 1.5),
            mk_event("e3", "android", "2026-12", "2026-12-16T10:00:00+09:00", 20, 0.5),
        ];

        let stats = aggregate_usage_dashboard(&events, 2.0, "2026-12-17", "2026-12", 10.0, 80, 1450.0);
        assert_eq!(stats.today_words, 30);
        assert_eq!(stats.month_words, 50);
        assert_eq!(stats.total_words, 150);
        assert_eq!(stats.month_stt_input_tokens, 2000);
        assert_eq!(stats.total_stt_input_tokens, 3000);
        assert!((stats.month_cost_usd - 2.0).abs() < 1e-9);
        assert!((stats.total_cost_usd - 4.0).abs() < 1e-9);
        assert_eq!(stats.total_calls, 3);
        assert_eq!(stats.avg_latency_ms, 500);
        assert_eq!(stats.budget.level, BudgetLevel::Ok);
    }
}
