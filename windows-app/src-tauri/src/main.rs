#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod cache;
mod capture;
mod translator;

use cache::TranslationCache;
use std::sync::Arc;
use tauri::State;
use translator::{TranslateRequest, TranslateResult};

struct AppState {
    cache: Arc<TranslationCache>,
}

#[tauri::command]
async fn translate_text(
    req: TranslateRequest,
    state: State<'_, AppState>,
) -> Result<TranslateResult, String> {
    if let Some(hit) = state.cache.get(&req.text, &req.target_lang) {
        return Ok(TranslateResult {
            text: hit,
            detected_lang: translator::detect_language(&req.text),
            provider: "cache".to_string(),
        });
    }

    let result = translator::translate(&req).await;
    if result.provider != "offline_local" {
        state.cache.insert(&req.text, &req.target_lang, result.text.clone());
    }
    Ok(result)
}

fn main() {
    let state = AppState {
        cache: Arc::new(TranslationCache::new(2048)),
    };

    tauri::Builder::default()
        .manage(state)
        .invoke_handler(tauri::generate_handler![translate_text])
        .run(tauri::generate_context!())
        .expect("error while running realtime-screen-translator");
}
