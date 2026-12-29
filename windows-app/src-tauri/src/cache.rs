use lru::LruCache;
use std::num::NonZeroUsize;
use std::sync::Mutex;

/// Fast in-memory LRU cache returning repeated UI/game translations in <1 ms.
pub struct TranslationCache {
    inner: Mutex<LruCache<String, String>>,
}

impl TranslationCache {
    pub fn new(capacity: usize) -> Self {
        let cap = NonZeroUsize::new(capacity.max(64)).unwrap();
        Self {
            inner: Mutex::new(LruCache::new(cap)),
        }
    }

    pub fn normalize_key(text: &str, target_lang: &str) -> String {
        let normalized: String = text
            .split_whitespace()
            .collect::<Vec<_>>()
            .join(" ")
            .to_lowercase();
        format!("{}:{}", target_lang, normalized)
    }

    pub fn get(&self, text: &str, target_lang: &str) -> Option<String> {
        let key = Self::normalize_key(text, target_lang);
        self.inner.lock().ok()?.get(&key).cloned()
    }

    pub fn insert(&self, text: &str, target_lang: &str, translated: String) {
        let key = Self::normalize_key(text, target_lang);
        if let Ok(mut guard) = self.inner.lock() {
            guard.put(key, translated);
        }
    }
}
