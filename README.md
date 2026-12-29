# Realtime Screen Translator

Lightweight, ultra-low-latency **real-time screen OCR & translation** app for **Windows (Tauri v2 + Rust)** and **Android (Kotlin Native)**.

## Key Features
- **3 Real-time Modes:**
  - **PC Hover / Cursor-follow:** Point at text to translate right there.
  - **Fixed Region:** Lock onto a game dialogue box, subtitle, or chat area.
  - **Android Scroll-tracking & Full Screen:** Pauses OCR while scrolling and translates automatically once you stop (`180 ms` debounce).
- **Transparent Overlay (No Background Color):** Translated text renders directly over the original text using the target-language font with a crisp adaptive outline/stroke (`light`/`dark` auto-contrast).
- **Dual Mode (Online + Offline):** Supports fast Online LLM translation (e.g., Gemini Flash with Glossary & rolling context) with automatic Offline fallback and `<1 ms` LRU caching.
- **Auto Language Detection:** Automatically detects source language (EN, JP, ZH, KR, etc.) and translates into the target language (default: Vietnamese).

## Project Structure
```text
realtime-screen-translator/
├── spec/          # Shared JSON schema & optimized translation prompts
├── windows-app/   # Tauri v2 + Rust backend + transparent HTML/CSS/JS overlay
└── android-app/   # Kotlin Native overlay, ScrollTrackingService & HybridTranslator
```

## Quick Start
- **Windows:** Install Rust and Tauri CLI (`npm i -g @tauri-apps/cli`), then run `cargo test` or `cargo tauri dev` inside `windows-app/src-tauri/`.
- **Android:** Open `android-app/` in Android Studio, wire up ML Kit Text Recognition v2, ML Kit Translation, and `MediaProjection`, then build the APK.
