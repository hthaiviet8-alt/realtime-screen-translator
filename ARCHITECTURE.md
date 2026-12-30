# Tổng hợp Kiến trúc Dự án: Realtime Screen Translator

Tài liệu tổng hợp toàn bộ cấu trúc, luồng dữ liệu, phụ thuộc và các thành phần chính của ứng dụng **Realtime Screen Translator** (Android Kotlin + Windows Tauri v2/Rust).

---

## Sơ đồ 4 Hộp Tổng thể

```mermaid
flowchart TB
    subgraph UI["1. GIAO DIỆN (UI)"]
        A1["MainActivity.kt (Android)<br/>Cấp quyền Overlay, Bắt đầu/Dừng"]
        A2["TransparentOverlayView.kt<br/>Overlay trong suốt, StaticLayout, viền tương phản"]
        A3["Floating Bubble ('Dịch'/'Đang')<br/>Kéo thả, chạm 1 lần để quét"]
        W1["windows-app/src/index.html, style.css, overlay.js<br/>Overlay trong suốt (WebView/Tauri)"]
    end

    subgraph LOGIC["2. LOGIC NGHIỆP VỤ"]
        L1["FloatingTranslatorService.kt<br/>MediaProjection, ImageReader, auto-poll diff 32×48,<br/>timestamp-verified clean capture, lọc số/timer, offset cutout"]
        L2["HybridTranslator.kt<br/>Điều phối cache, Online API & Offline fallback"]
        L3["ScrollTrackingService.kt (tuỳ chọn cũ)<br/>Phát hiện cuộn màn hình + debounce"]
        WL1["capture.rs (Windows)<br/>Frame diff & đo độ sáng nền (luminance)"]
        WL2["translator.rs (Windows)<br/>whatlang auto-detect + fallback"]
    end

    subgraph DATA["3. DỮ LIỆU & CẤU HÌNH"]
        D1["translationCache (LinkedHashMap 300 mục)<br/>& lastRenderedSignature (Android)"]
        D2["cache.rs (LRU Cache 2048 mục, Rust)"]
        D3["TranslatedBlock (data class)<br/>text, bounds: RectF, bgLuminance"]
        D4["spec/schema.json & spec/prompts.md<br/>Cấu hình chế độ, glossary, prompt"]
        D5["ML Kit On-Device Model (~30 MB EN→VI)<br/>Tải tự động về thiết bị"]
        D6["android-app/app/debug.keystore<br/>Chữ ký cố định để cài đè update"]
    end

    subgraph NET["4. MẠNG / SERVER"]
        N1["Google ML Kit Model Download<br/>(Lần đầu mở app tải gói dịch offline)"]
        N2["Gemini Flash API (Windows / Online mode)<br/>generativelanguage.googleapis.com (timeout 1.5s)"]
        N3["GitHub Actions + Releases<br/>Tự build app-debug.apk & phát hành bản latest"]
    end

    UI --> LOGIC
    LOGIC --> DATA
    LOGIC --> NET
```

---

## 1. Cấu trúc thư mục và module

```text
realtime-screen-translator/
├── .github/workflows/
│   └── build-android-apk.yml          # CI: tự động build & xuất app-debug.apk lên GitHub Release
├── spec/                              # Đặc tả & prompt dùng chung
│   ├── schema.json                    # Schema cấu hình (mode, provider, timing, overlay, glossary)
│   └── prompts.md                     # Prompt tối ưu dịch game/manga/chat
├── android-app/                       # Ứng dụng Android (Kotlin Native)
│   ├── build.gradle.kts               # Plugin Android Gradle 8.5.2 & Kotlin 1.9.24
│   ├── settings.gradle.kts            # Khai báo root project & module :app
│   ├── gradle.properties              # Cấu hình JVM & AndroidX
│   └── app/
│       ├── build.gradle.kts           # Cấu hình SDK, arm64-v8a, signing, auto-version, dependencies
│       ├── debug.keystore             # Key ký APK cố định để cập nhật đè không cần gỡ
│       └── src/main/
│           ├── AndroidManifest.xml    # Quyền & khai báo MainActivity, FloatingTranslatorService
│           ├── res/
│           │   ├── values/strings.xml
│           │   └── xml/accessibility_service_config.xml
│           └── java/com/translator/
│               ├── MainActivity.kt                    # Entry point & màn hình điều khiển
│               ├── service/FloatingTranslatorService.kt # Chụp màn hình, OCR, dịch, nút nổi
│               ├── overlay/TransparentOverlayView.kt  # Vẽ chữ dịch trong suốt không nền
│               ├── capture/ScrollTrackingService.kt   # Service theo dõi cuộn (tuỳ chọn cũ)
│               └── translator/HybridTranslator.kt     # Bộ điều phối cache + Online/Offline
└── windows-app/                       # Ứng dụng PC (Tauri v2 + Rust)
    ├── src/
    │   ├── index.html                 # Khung overlay trong suốt
    │   ├── style.css                  # CSS không nền, stroke/shadow tự động tương phản
    │   └── overlay.js                 # Render text block lên bounding box
    └── src-tauri/
        ├── Cargo.toml                 # Dependencies Rust
        ├── tauri.conf.json            # Cấu hình cửa sổ overlay không viền, trong suốt
        └── src/
            ├── main.rs                # Entry point Tauri & IPC command translate_text
            ├── capture.rs             # Frame diff & tính độ sáng nền
            ├── cache.rs               # LRU cache chuẩn hóa chuỗi
            └── translator.rs          # Auto-detect ngôn ngữ + Gemini API + offline fallback
```

---

## 2. Điểm vào (Entry point)

- **Android:** [`MainActivity`](file:///home/antigravity/realtime-screen-translator/android-app/app/src/main/java/com/translator/MainActivity.kt)
  - Kiểm tra quyền `SYSTEM_ALERT_WINDOW` (Overlay) trong `onResume()`.
  - Khi người dùng bấm **Bắt đầu**, gọi `MediaProjectionManager.createScreenCaptureIntent()` để xin quyền chụp màn hình rồi khởi chạy `FloatingTranslatorService` bằng `startForegroundService(...)`.
- **Windows:** [`main`](file:///home/antigravity/realtime-screen-translator/windows-app/src-tauri/src/main.rs)
  - Khởi tạo `AppState` với `TranslationCache::new(2048)` và đăng ký lệnh IPC `translate_text`.

---

## 3. Các màn hình và thành phần giao diện

| Thành phần | Tệp | Chức năng |
| :--- | :--- | :--- |
| Màn hình chính (Android) | [`MainActivity.kt`](file:///home/antigravity/realtime-screen-translator/android-app/app/src/main/java/com/translator/MainActivity.kt) | 3 nút: Cấp quyền Overlay, Bắt đầu (nút nổi), Dừng dịch + hiển thị trạng thái quyền |
| Nút nổi (Floating Bubble) | [`FloatingTranslatorService.kt`](file:///home/antigravity/realtime-screen-translator/android-app/app/src/main/java/com/translator/service/FloatingTranslatorService.kt) | Nút tròn mờ `48dp` (`alpha 0.48–0.55`), kéo thả tự do. Chạm **`Dịch`** bật chế độ tự dịch liên tục; chạm **`Đang`** dừng và xóa overlay |
| Lớp phủ bản dịch (Android) | [`TransparentOverlayView.kt`](file:///home/antigravity/realtime-screen-translator/android-app/app/src/main/java/com/translator/overlay/TransparentOverlayView.kt) | Overlay **không màu nền**, dùng `StaticLayout` tự xuống dòng, cỡ chữ `34–54px`, viền tương phản tự động theo độ sáng nền |
| Lớp phủ bản dịch (Windows) | [`index.html`](file:///home/antigravity/realtime-screen-translator/windows-app/src/index.html), [`style.css`](file:///home/antigravity/realtime-screen-translator/windows-app/src/style.css), [`overlay.js`](file:///home/antigravity/realtime-screen-translator/windows-app/src/overlay.js) | Cửa sổ trong suốt không viền (`WS_EX_TRANSPARENT`), render bằng `renderTranslations(blocks)` |

---

## 4. Tầng logic nghiệp vụ

- **Android — `FloatingTranslatorService.kt`:**
  - `pollRunnable` + `checkScreenChangeAndScan()`: Mỗi `550 ms` đọc nhanh lưới RGB `32×48` trực tiếp từ `ByteBuffer` (không cấp phát `Bitmap`, loại trừ vùng nút nổi) và so sánh với `dirtyBaseline` để chỉ quét OCR khi vùng chữ/hộp thoại hoặc cảnh màn hình thay đổi thật sự — giảm nhấp nháy khi đứng yên đọc.
  - `triggerCleanScan()` + `waitForCleanFrame()`: Giữ bản dịch cũ khi ẩn overlay tạm trong vài frame (`postOnAnimation`), kiểm tra `image.timestamp` để tránh đọc frame cũ chứa overlay (ngăn vòng lặp tự dịch chồng).
  - `setupVirtualDisplay()`: Đăng ký `MediaProjection.Callback` (bắt buộc trên Android 14+) trước khi tạo `VirtualDisplay` và `ImageReader`.
  - **Căn chỉnh tọa độ & cutout:** Dùng `FLAG_LAYOUT_NO_LIMITS`, `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS` / `SHORT_EDGES` và trừ `overlayView.getLocationOnScreen()` để khớp pixel giữa `MediaProjection` và overlay.
  - **Lọc rác OCR:** Bỏ qua vùng tọa độ nút nổi, bỏ qua bộ đếm/tỉ lệ (`:`/`/` kèm số như `00:18`, `50/100`), bỏ qua khối có quá nhiều chữ số (`digits > letters / 2`) hoặc ít hơn 4 chữ cái, và không vẽ lại khối có bản dịch trùng nguyên văn.
  - **Tránh vẽ lại thừa:** So sánh `lastRenderedSignature` — nếu chữ và vị trí không đổi thì không vẽ lại overlay; tự quét lại khi gói ML Kit tải xong.
  - `sampleLuminance()`: Tính độ sáng nền tại tâm bounding box để chọn màu chữ trắng/đen và viền tương phản.
- **Android — `HybridTranslator.kt`:** Điều phối cache LRU → Online API → fallback Offline ML Kit.
- **Windows — `capture.rs` & `translator.rs`:** Tính `frame_diff_ratio()` để bỏ qua frame tĩnh, `average_luminance()` cho tương phản, `whatlang::detect_lang()` để nhận diện ngôn ngữ `<1 ms`.

---

## 5. Tầng dữ liệu

- **Mô hình dữ liệu:**
  - Android: `data class TranslatedBlock(text: String, bounds: RectF, bgLuminance: Int)`
  - Windows: `CaptureRect`, `CaptureMode`, `TranslateRequest`, `TranslateResult`
- **Lưu trữ cục bộ (in-memory):**
  - Android: `translationCache = LinkedHashMap<String, String>(256, 0.75f, true)` (giới hạn 300 mục).
  - Windows: `TranslationCache` bọc `lru::LruCache` (2048 mục) trong `Mutex`.
- **Model offline trên thiết bị:** Google ML Kit Translate tải gói Anh → Việt (~30 MB) lưu cục bộ trong app data.
- **Cấu hình dùng chung:** `spec/schema.json` và `spec/prompts.md`.

---

## 6. Giao tiếp mạng

- **Android (hiện tại chạy offline sau lần tải đầu):**
  - ML Kit `downloadModelIfNeeded(...)` tải gói ngôn ngữ Anh → Việt lần đầu có mạng.
  - Sau khi tải xong, OCR và dịch chạy hoàn toàn **offline trên thiết bị**, độ trễ thấp và không cần API key.
- **Windows (chế độ Online / Hybrid):**
  - Endpoint: `https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent?key={api_key}`
  - Định dạng: JSON (`contents`, `generationConfig: { temperature: 0.1 }`).
  - Timeout: `1500 ms`; nếu lỗi hoặc quá thời gian sẽ tự fallback sang `offline_local`.
- **CI/CD phát hành:** GitHub Actions build `app-debug.apk` và xuất trực tiếp lên GitHub Release tag `latest`.

---

## 7. Cấu hình và biến môi trường

- `GITHUB_RUN_NUMBER`: Tự động tăng `versionCode` và `versionName = "0.1.$buildNum"` trong `android-app/app/build.gradle.kts`.
- `GH_TOKEN`: Token do GitHub Actions cấp để xóa/cập nhật Release `latest`.
- `android-app/app/debug.keystore`: Khóa ký cố định (`alias: androiddebugkey`) giúp cài đè bản mới không cần gỡ app cũ.
- `abiFilters += "arm64-v8a"`: Chỉ đóng gói thư viện native cho điện thoại hiện đại để giảm dung lượng APK.
- `api_key` / `model` (Windows): Truyền trong `TranslateRequest`, không hard-code vào mã nguồn.

---

## 8. Phụ thuộc bên thứ ba

### Android (`android-app/app/build.gradle.kts`)
| Thư viện | Phiên bản | Lý do chọn |
| :--- | :--- | :--- |
| `androidx.core:core-ktx` | `1.13.1` | Tiện ích Kotlin chuẩn cho Android |
| `androidx.appcompat:appcompat` | `1.7.0` | Hỗ trợ `AppCompatActivity` tương thích ngược |
| `com.google.android.material:material` | `1.12.0` | Theme Material3 (`NoActionBar`) |
| `com.google.mlkit:text-recognition` | `16.0.1` | OCR on-device nhanh, không cần API key |
| `com.google.mlkit:translate` | `17.0.3` | Dịch Anh → Việt offline nhẹ trên thiết bị |
| `kotlinx-coroutines-android` | `1.8.1` | Hỗ trợ xử lý bất đồng bộ |

### Windows (`windows-app/src-tauri/Cargo.toml`)
| Crate | Phiên bản | Lý do chọn |
| :--- | :--- | :--- |
| `tauri` | `2` | Desktop framework siêu nhẹ thay Electron |
| `tokio` | `1` | Async runtime cho I/O & HTTP |
| `reqwest` | `0.12` | Gọi API dịch Online với timeout & `rustls-tls` |
| `serde` / `serde_json` | `1` | Serialize/deserialize JSON cấu hình & API |
| `lru` | `0.12` | Bộ nhớ đệm LRU `<1 ms` |
| `whatlang` | `0.16` | Tự động phát hiện ngôn ngữ `<1 ms` |

---

## 9. Luồng dữ liệu chính (Android — Chạm nút `Dịch` để dịch màn hình)

```mermaid
sequenceDiagram
    actor U as Người dùng
    participant B as Nút nổi ("Dịch")
    participant S as FloatingTranslatorService
    participant MP as MediaProjection / ImageReader
    participant OCR as ML Kit Text Recognition
    participant C as translationCache / ML Kit Translate
    participant O as TransparentOverlayView

    U->>B: Chạm 1 lần ("Dịch")
    B->>S: toggleTranslation() -> triggerSingleScan()
    S->>O: Ẩn overlay (View.INVISIBLE) trong 90 ms
    S->>MP: acquireLatestImage() -> copy Bitmap (rewind & close)
    S->>O: Hiện lại overlay (View.VISIBLE)
    S->>OCR: process(InputImage)
    OCR-->>S: Danh sách TextBlock + boundingBox
    S->>S: Lọc bỏ số, timer, tỉ lệ & chữ nút nổi
    S->>S: So sánh lastRenderedSignature (nếu không đổi -> dừng)
    loop Từng TextBlock hợp lệ
        S->>C: Tra translationCache (nếu miss -> dịch EN→VI)
        C-->>S: Bản dịch tiếng Việt
    end
    S->>O: updateBlocks(results) -> StaticLayout (không nền, viền tương phản)
    U->>B: Chạm lại ("Đang") để xóa overlay
```
