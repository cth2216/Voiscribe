use std::path::PathBuf;
use std::sync::Mutex;

use chrono::{DateTime, Local};
use serde::{Deserialize, Serialize};

use crate::storage::atomic_write;

/// Survives restarts, so quitting the app does not reset the daily limit.
#[derive(Debug, Default, Serialize, Deserialize)]
struct DailyCount {
    day: String,
    calls: u32,
    #[serde(default)]
    recent_ms: Vec<i64>,
}

/// Caps billable API calls per minute and per day. Free paths never touch it.
pub struct CallLimiter {
    path: PathBuf,
    lock: Mutex<()>,
}

impl CallLimiter {
    pub fn new(path: PathBuf) -> Self {
        Self {
            path,
            lock: Mutex::new(()),
        }
    }

    /// Refuses without counting; used before recording starts.
    pub fn check(&self, per_minute: u32, per_day: u32, now: DateTime<Local>) -> Result<(), String> {
        self.apply(per_minute, per_day, now, false)
    }

    /// Counts one call that is about to be sent.
    pub fn acquire(
        &self,
        per_minute: u32,
        per_day: u32,
        now: DateTime<Local>,
    ) -> Result<(), String> {
        self.apply(per_minute, per_day, now, true)
    }

    fn apply(
        &self,
        per_minute: u32,
        per_day: u32,
        now: DateTime<Local>,
        count: bool,
    ) -> Result<(), String> {
        let _guard = self
            .lock
            .lock()
            .map_err(|_| "API 호출 횟수를 확인하지 못했습니다.")?;
        let today = now.format("%Y-%m-%d").to_string();
        let mut daily = match std::fs::read_to_string(&self.path) {
            Ok(raw) => serde_json::from_str::<DailyCount>(&raw)
                .map_err(|_| "API 호출 기록이 손상되어 호출을 차단했습니다.")?,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => DailyCount::default(),
            Err(_) => return Err("API 호출 기록을 읽지 못해 호출을 차단했습니다.".into()),
        };
        if daily.day != today {
            daily.day = today;
            daily.calls = 0;
        }
        let at = now.timestamp_millis();
        daily.recent_ms.retain(|t| *t > at - 60_000);
        if daily.recent_ms.len() >= per_minute as usize {
            return Err(format!(
                "API 호출이 분당 {per_minute}회 한도에 도달했습니다. 잠시 후 다시 시도해 주세요."
            ));
        }
        if daily.calls >= per_day {
            return Err(format!(
                "오늘 API 호출이 {per_day}회 한도에 도달했습니다. 설정에서 한도를 조정할 수 있습니다."
            ));
        }
        if count {
            daily.calls += 1;
            daily.recent_ms.push(at);
            let json = serde_json::to_vec(&daily).map_err(|e| e.to_string())?;
            atomic_write(&self.path, &json)
                .map_err(|e| format!("API 호출 횟수를 저장하지 못해 호출을 차단했습니다: {e}"))?;
        }
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use chrono::{Duration, TimeZone};
    use tempfile::tempdir;

    use super::*;

    #[test]
    fn limits_per_minute_and_per_day_across_restarts() {
        let dir = tempdir().unwrap();
        let path = dir.path().join("api_calls.json");
        let limiter = CallLimiter::new(path.clone());
        let start = Local.with_ymd_and_hms(2026, 12, 31, 12, 0, 0).unwrap();

        for _ in 0..10 {
            limiter.check(10, 200, start).unwrap();
            limiter.acquire(10, 200, start).unwrap();
        }
        assert!(limiter
            .acquire(10, 200, start)
            .unwrap_err()
            .contains("분당 10회"));
        assert!(limiter
            .check(10, 200, start + Duration::seconds(59))
            .is_err());
        assert!(CallLimiter::new(path.clone())
            .check(10, 200, start)
            .is_err());
        let later = start + Duration::seconds(60);
        limiter.acquire(10, 200, later).unwrap();

        // 11 calls so far; a fresh process still sees them.
        let restarted = CallLimiter::new(path.clone());
        assert!(restarted
            .acquire(10, 11, later)
            .unwrap_err()
            .contains("11회"));
        restarted.acquire(10, 12, later).unwrap();
        assert!(restarted.check(10, 12, later).is_err());
        assert!(restarted.check(10, 12, start + Duration::days(1)).is_ok());
        std::fs::write(path, "broken").unwrap();
        assert!(restarted.acquire(10, 200, later).is_err());
    }
}
