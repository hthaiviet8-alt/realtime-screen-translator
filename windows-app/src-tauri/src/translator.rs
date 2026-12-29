use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::time::Duration;

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranslateRequest {
    pub text: String,
    pub target_lang: String,
    pub context: Vec<String>,
    pub glossary: HashMap<String, String>,
    pub engine_mode: String, // "hybrid" | "online_only" | "offline_only"
    pub api_key: Option<String>,
    pub model: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct TranslateResult {
    pub text: String,
    pub detected_lang: String,
    pub provider: String,
}

/// Auto-detects source language in <1 ms using whatlang.
pub fn detect_language(text: &str) -> String {
    whatlang::detect_lang(text)
        .map(|l| l.code().to_string())
        .unwrap_or_else(|| "auto".to_string())
}

/// Hybrid Online + Offline translator with automatic timeout fallback.
pub async fn translate(req: &TranslateRequest) -> TranslateResult {
    let detected = detect_language(&req.text);

    if req.engine_mode != "offline_only" {
        if let Some(ref key) = req.api_key {
            if !key.trim().is_empty() {
                let model = req.model.as_deref().unwrap_or("gemini-2.5-flash");
                if let Ok(online) = call_gemini_flash(req, key, model).await {
                    return TranslateResult {
                        text: online,
                        detected_lang: detected,
                        provider: "online_gemini".to_string(),
                    };
                }
            }
        }
    }

    // Offline fallback hook: plug in CTranslate2 / OPUS-MT / NLLB-200 INT8 runtime here.
    TranslateResult {
        text: format!("[Offline fallback] {}", req.text),
        detected_lang: detected,
        provider: "offline_local".to_string(),
    }
}

async fn call_gemini_flash(
    req: &TranslateRequest,
    api_key: &str,
    model: &str,
) -> Result<String, reqwest::Error> {
    let client = reqwest::Client::builder()
        .timeout(Duration::from_millis(1500))
        .build()?;

    let glossary_str = req
        .glossary
        .iter()
        .map(|(k, v)| format!("{}={}", k, v))
        .collect::<Vec<_>>()
        .join(", ");

    let prompt = format!(
        "Translate to {}. Auto-detect source. Output ONLY the translation.\nGLOSSARY: {}\nCONTEXT: {}\nOCR_TEXT: {}",
        req.target_lang,
        glossary_str,
        req.context.join(" | "),
        req.text
    );

    let url = format!(
        "https://generativelanguage.googleapis.com/v1beta/models/{}:generateContent?key={}",
        model, api_key
    );

    let body = serde_json::json!({
        "contents": [{ "parts": [{ "text": prompt }] }],
        "generationConfig": { "temperature": 0.1 }
    });

    let resp: serde_json::Value = client.post(url).json(&body).send().await?.json().await?;
    let out = resp["candidates"][0]["content"]["parts"][0]["text"]
        .as_str()
        .unwrap_or("")
        .trim()
        .to_string();

    Ok(out)
}
