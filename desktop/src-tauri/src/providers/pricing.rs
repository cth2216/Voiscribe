use std::collections::HashMap;

use chrono::NaiveDate;
use serde::{Deserialize, Serialize};

use super::traits::TokenUsage;

const EMBEDDED_PRICING_JSON: &str = include_str!("../../../../shared/schema/pricing.v1.json");

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PricingTable {
    pub schema_version: u32,
    pub currency: String,
    pub default_krw_per_usd: f64,
    pub models: HashMap<String, ModelPricing>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ModelPricing {
    pub role: String,
    pub unit: String,
    pub schedules: Vec<PriceSchedule>,
}

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PriceSchedule {
    pub effective_from: NaiveDate,
    pub effective_through: Option<NaiveDate>,
    #[serde(default)]
    pub input_per_1m_usd: f64,
    #[serde(default)]
    pub output_per_1m_usd: f64,
    /// USD per hour or minute of audio, depending on the model's `unit`.
    #[serde(default)]
    pub price_per_unit_usd: f64,
    #[serde(default)]
    pub min_billable_sec: f64,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CostBreakdown {
    pub stt_usd: f64,
    pub polish_usd: f64,
    pub total_usd: f64,
    pub total_krw: f64,
}

impl PricingTable {
    pub fn load_embedded() -> Self {
        serde_json::from_str(EMBEDDED_PRICING_JSON)
            .expect("embedded shared/schema/pricing.v1.json must be valid")
    }

    pub fn estimate_model_cost_usd(
        &self,
        model_id: &str,
        input_tokens: u64,
        output_tokens: u64,
        date: NaiveDate,
    ) -> f64 {
        let Some((_, s)) = self.resolve_schedule(model_id, date) else {
            return 0.0;
        };

        let in_cost = (input_tokens as f64 / 1_000_000.0) * s.input_per_1m_usd;
        let out_cost = (output_tokens as f64 / 1_000_000.0) * s.output_per_1m_usd;
        in_cost + out_cost
    }

    /// Cost of duration-billed models; 0 for token-billed ones.
    pub fn estimate_audio_cost_usd(&self, model_id: &str, audio_sec: f64, date: NaiveDate) -> f64 {
        let Some((unit, s)) = self.resolve_schedule(model_id, date) else {
            return 0.0;
        };
        let unit_sec = match unit {
            "per_hour" => 3600.0,
            "per_minute" => 60.0,
            _ => return 0.0,
        };
        audio_sec.max(s.min_billable_sec) / unit_sec * s.price_per_unit_usd
    }

    fn resolve_schedule(&self, model_id: &str, date: NaiveDate) -> Option<(&str, &PriceSchedule)> {
        let model = self.models.get(model_id)?;
        let schedule = model
            .schedules
            .iter()
            .find(|s| {
                date >= s.effective_from
                    && s.effective_through
                        .map(|through| date <= through)
                        .unwrap_or(true)
            })
            .or_else(|| model.schedules.last())?;
        Some((&model.unit, schedule))
    }

    pub fn usd_to_krw(&self, usd: f64) -> f64 {
        usd * self.default_krw_per_usd
    }

    pub fn calculate_breakdown(
        &self,
        stt_model: &str,
        stt_usage: &TokenUsage,
        audio_sec: f64,
        polish: Option<(&str, &TokenUsage)>,
        date: NaiveDate,
    ) -> CostBreakdown {
        let stt_usd = self.estimate_model_cost_usd(
            stt_model,
            stt_usage.input_tokens,
            stt_usage.output_tokens,
            date,
        ) + self.estimate_audio_cost_usd(stt_model, audio_sec, date);
        let polish_usd = polish
            .map(|(m, u)| self.estimate_model_cost_usd(m, u.input_tokens, u.output_tokens, date))
            .unwrap_or(0.0);
        let total_usd = stt_usd + polish_usd;
        let total_krw = self.usd_to_krw(total_usd);
        CostBreakdown {
            stt_usd,
            polish_usd,
            total_usd,
            total_krw,
        }
    }
}

pub fn count_words_and_chars(text: &str) -> (u32, u32) {
    let words = text.split_whitespace().count() as u32;
    let chars = text.chars().count() as u32;
    (words, chars)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pricing_applies_promo_and_standard_dates() {
        let table = PricingTable::load_embedded();
        assert_eq!(table.schema_version, 1);
        assert_eq!(table.default_krw_per_usd, 1450.0);

        let dec_2026 = NaiveDate::from_ymd_opt(2026, 12, 31).unwrap();
        let jan_2027 = NaiveDate::from_ymd_opt(2027, 1, 1).unwrap();

        // gemini-3.8-flash: $0.75 / $3.75 through 2026-12-31
        let cost_2026 = table.estimate_model_cost_usd("gemini-3.8-flash", 1_000_000, 1_000_000, dec_2026);
        assert!((cost_2026 - 4.50).abs() < 1e-9);

        // gemini-3.8-flash: $1.50 / $7.50 from 2027-01-01
        let cost_2027 = table.estimate_model_cost_usd("gemini-3.8-flash", 1_000_000, 1_000_000, jan_2027);
        assert!((cost_2027 - 9.00).abs() < 1e-9);

        // gemini-transcribe-1: $1.25 / $7.50
        let stt_cost = table.estimate_model_cost_usd("gemini-transcribe-1", 1_000_000, 1_000_000, dec_2026);
        assert!((stt_cost - 8.75).abs() < 1e-9);

        // gemini-3.5-flash-lite: $0.30 / $2.50
        let lite_cost = table.estimate_model_cost_usd("gemini-3.5-flash-lite", 1_000_000, 1_000_000, jan_2027);
        assert!((lite_cost - 2.80).abs() < 1e-9);
    }

    #[test]
    fn audio_pricing_applies_unit_and_minimum() {
        let table = PricingTable::load_embedded();
        let date = NaiveDate::from_ymd_opt(2027, 1, 1).unwrap();
        for (model, sec, usd) in [
            ("groq/whisper-large-v3-turbo", 3600.0, 0.04),
            ("groq/whisper-large-v3-turbo", 1.0, 0.04 * 10.0 / 3600.0),
            ("openai/gpt-transcribe", 60.0, 0.0045),
            ("openai/whisper-1", 30.0, 0.003),
            ("local/tinyasr-ko", 600.0, 0.0),
            ("gemini-transcribe-1", 600.0, 0.0),
            ("openai/gpt-4o-mini-transcribe", 600.0, 0.0),
        ] {
            let cost = table.estimate_audio_cost_usd(model, sec, date);
            assert!((cost - usd).abs() < 1e-9, "{model}: {cost}");
        }
    }

    #[test]
    fn every_selectable_model_is_priced() {
        use crate::storage::{PolisherModel, SttApiModel};
        let table = PricingTable::load_embedded();
        for id in [
            SttApiModel::GeminiTranscribe1.as_str(),
            SttApiModel::GroqWhisperLargeV3Turbo.as_str(),
            SttApiModel::OpenAiGptTranscribe.as_str(),
            SttApiModel::OpenAiGpt4oMiniTranscribe.as_str(),
            SttApiModel::OpenAiWhisper1.as_str(),
            PolisherModel::Gemini38Flash.as_str(),
            PolisherModel::Gemini35FlashLite.as_str(),
            PolisherModel::OpenAiGpt6Luna.as_str(),
            PolisherModel::ClaudeHaiku55.as_str(),
            PolisherModel::ClaudeSonnet56.as_str(),
        ] {
            assert!(table.models.contains_key(id), "{id} would be recorded as free");
        }
        let date = NaiveDate::from_ymd_opt(2027, 1, 1).unwrap();
        let luna = table.estimate_model_cost_usd("openai/gpt-6-luna", 1_000_000, 1_000_000, date);
        assert!((luna - 0.60).abs() < 1e-9);
    }

    #[test]
    fn local_models_have_zero_price_and_pinned_files() {
        let manifest: serde_json::Value = serde_json::from_str(include_str!(
            "../../../../shared/schema/local_models.v1.json"
        ))
        .unwrap();
        let table = PricingTable::load_embedded();
        let models = manifest["models"].as_array().unwrap();
        assert_eq!(models.len(), 3);
        for model in models {
            let id = model["id"].as_str().unwrap();
            let price = &table.models[&format!("local/{id}")];
            assert_eq!(price.schedules[0].price_per_unit_usd, 0.0);
            assert!(manifest["engines"][model["engine"].as_str().unwrap()].is_object());
            for file in model["files"].as_array().unwrap() {
                assert!(file["url"].as_str().unwrap().starts_with("https://"));
                assert!(file["sizeBytes"].as_u64().unwrap() > 0);
                assert_eq!(file["sha256"].as_str().unwrap().len(), 64);
                assert_eq!(file["installedSha256"].as_str().unwrap().len(), 64);
            }
        }
    }

    #[test]
    fn word_and_char_counting() {
        let (words, chars) = count_words_and_chars("안녕하세요 voiscribe 테스트입니다.");
        assert_eq!(words, 3);
        assert_eq!(chars, 23);
    }
}
