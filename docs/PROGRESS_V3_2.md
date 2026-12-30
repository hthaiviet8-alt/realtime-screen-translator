# Điểm neo tiến độ — Overlay v3.2 (Gói 1)

Tệp này đánh dấu vị trí dừng hiện tại của kế hoạch **Overlay v3.2** trên nhánh `feat/v3-pkg1` để người tiếp nhận / phiên làm việc sau nắm ngay trạng thái mà không cần đọc lại toàn bộ lịch sử chat.

- **Nhánh làm việc:** `feat/v3-pkg1` (chưa merge vào `main`, chưa đụng Release `latest`)
- **Tag rollback nền:** `pre-v3-pkg1` → `b499521`
- **Điểm dừng hiện tại:** Đã hoàn thành **G1.0 → G1.12** (toàn bộ phần code, test JVM, replay harness và LeakCanary của Gói 1)
- **Bước kế tiếp:** **G1.13 — Đo đạc & kiểm thử thực tế trên vivo OriginOS** (gồm điền bảng kết quả spike **G1.0** trong `docs/G1_0_SPIKE.md`)

---

## Các bước đã hoàn thành (mỗi bước 1 commit độc lập)

| Bước | Commit | Nội dung chính | Kiểm thử |
|---|---|---|---|
| Baseline | `b499521` (tag `pre-v3-pkg1`) | Bản ổn định trước khi bắt đầu Gói 1 | — |
| **G1.0** | `6871049` | Spike probe tạm `SpikeG10Probe.kt` + hướng dẫn đo vivo `docs/G1_0_SPIKE.md` (đã xác nhận `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34`, `VirtualDisplay.resize` từ API 21+, `foregroundServiceType="mediaProjection"`) | `gradle assembleDebug` PASS |
| **G1.1** | `d0b1d72` | `FrameCoordinator.kt` (thuần JVM, chủ sở hữu duy nhất của frame, cổng frame sạch theo timestamp, timeout, đóng đúng 1 lần trong `finally`, helper `pixelOffset` / `readPixelLuma`) + `ImageReaderFrameSource.kt` + tích hợp vào `FloatingTranslatorService.kt` | `FrameCoordinatorTest` (5/5) PASS |
| **G1.2** | `c44c45e` | `BorderSampler.kt` (thuần JVM, 4 vùng viền ngoài trên/dưới/trái/phải, lưới `16×16` luma `(R*77 + G*150 + B*29) >> 8`, 3 mức `STABLE` / `SUSPECT` / `INVALID`, yêu cầu ≥ 2 vùng trong 2 lần liên tiếp mới ẩn, log bằng chứng) + vòng kiểm tra `500 ms` + đăng ký/hủy động `ACTION_SCREEN_OFF` + fail-safe xóa overlay khi lỗi | `BorderSamplerTest` (6/6) PASS |
| **G1.3** | `6435b30` | `OverlayStateMachine.kt` (thuần JVM, tách riêng `OverlayState { IDLE, SCANNING, SHOWING }` và `ScanResult { SUCCESS, EMPTY, FAILED, CANCELLED, TIMEOUT }`, chống bấm lặp khi `SCANNING`, quy tắc gợi ý quét lại khi mất hiệu lực ≥ 2 block & > 50% hoặc 0 còn lại hoặc 1/1 block) + tích hợp vào nút nổi và monitor | `OverlayStateMachineTest` (7/7) PASS |
| **G1.4** | `f518a37` | `RotationResizeGuard.kt` (thuần JVM, theo dõi kích thước kỳ vọng sau xoay, trạng thái `READY`/`AWAITING_SIZE_MATCH`/`REQUIRES_RESTART`, timeout `1500 ms`) + `onConfigurationChanged` reset state/xóa block/gọi `VirtualDisplay.resize` 1 lần/kiểm tra frame qua `FrameCoordinator`, báo *"Cần bắt đầu lại phiên chụp"* nếu lỗi/timeout | `RotationResizeGuardTest` (6/6) PASS |
| **G1.5** | `704fe52` | `BlockOverlapResolver.kt` (thuần JVM, 3 thao tác tách biệt: Suppress `IoU > 0.7` & tương đồng / giữ confidence cao hơn, Merge cùng đoạn theo hướng đọc + khoảng cách dòng + mép trái + liền mạch, Reposition dịch theo thứ tự đọc; không xóa block ngắn như `Cancel`/`Resume`) + tích hợp vào `FloatingTranslatorService.kt` (log tag `BlockOverlap`) | `BlockOverlapResolverTest` (8/8) PASS |
| **G1.6** | `c1cfe3f` | `DebugRoiFilter.kt` (thuần JVM, vùng chuẩn hóa `(0.05, 0.45, 0.95, 0.95)`, thích ứng dọc/ngang) + bật/tắt ngay trong phiên chơi tại `FloatingTranslatorService.kt` (**giữ lâu nút nổi** có rung haptic & **action `ROI: BẬT/TẮT` trên notification**), viền đứt nét debug không màu nền trên `TransparentOverlayView.kt`, log `DebugRoi` khi đổi cờ và mỗi lần quét (không chạm `MainActivity.kt`) | `DebugRoiFilterTest` (4/4) PASS |
| **G1.7** | `c83d468` | Xóa `ScrollTrackingService.kt`, `res/xml/accessibility_service_config.xml` và chuỗi `accessibility_service_description` trong `strings.xml` (giữ `<resources>` rỗng hợp lệ, không còn tham chiếu treo) | `testDebugUnitTest` + `assembleDebug` PASS |
| **G1.8** | `8b087a5` | `TranslationFallbackPolicy.kt` (thuần JVM, tiền tố `[OCR]` / `[Tải gói]`, bật/tắt debug, log `fallback_summary` gồm `total`/`fallback`/`failed`/`timeout`) + timeout dịch `3000 ms` + `AtomicBoolean` đảm bảo mỗi block hoàn tất 1 lần + hiển thị mờ `alpha=180` không nền trên `TransparentOverlayView.kt` + action `OCR dự phòng: BẬT/TẮT` trên notification (đã dọn luôn warning `Notification.Action.Builder` sang `Icon.createWithResource`) | `TranslationFallbackPolicyTest` (4/4) PASS |
| **G1.9** | `abc569a` | `ScanObservability.kt` (thuần JVM, tag thống nhất `TranslatorObs`, logcat cục bộ, không ghi nội dung màn hình; debug ghi đầy đủ `session_id`, `scan_id`, `generation`, `frame_timestamp`, `capture_ms`/`ocr_ms`/`translate_ms`/`render_ms`/`total_ms`, `block_before`/`block_filtered`/`block_remaining`, `dropped_frame_count`, `outcome`, `reason`; release chỉ ghi `ERROR`) + tích hợp vào `FloatingTranslatorService.kt` | `ScanObservabilityTest` (4/4) PASS |
| **G1.10** | `a536a37` | Tách logic thuần JVM `OcrNoiseFilter.kt` (lọc số/timer/tỉ lệ/tọa độ nút nổi, giữ `Cancel`/`Resume`) & `MonitorStopPolicy.kt` (mục 1.7: dừng khi hết block/`SCREEN_OFF`/`onStop`/`Đang`/xoay/lỗi/`onDestroy`, **không** dừng khi `MainActivity` xuống nền) + tích hợp vào `FloatingTranslatorService.kt` | `OcrNoiseFilterTest` (4/4) + `MonitorStopPolicyTest` (3/3) PASS |
| **G1.11** | `321c662` | `ReplayHarness.kt` (nằm trong `src/test/`, không đóng gói vào APK) chạy lại `OcrNoiseFilter` + `BlockOverlapResolver` + `BorderSampler` + `OverlayStateMachine`, xuất `false_hide`, `false_keep`, `bbox_errors`, `latency_avg_ms`/`latency_p95_ms`; chặn dataset cục bộ trong `.gitignore` (`replay-dataset/`, `android-app/replay-dataset/`, `*.replay.tsv`, `*.replay.json`) + hướng dẫn `docs/G1_11_REPLAY.md` | `ReplayHarnessTest` (2 pass, 1 skipped do chưa có dataset cục bộ) |
| **G1.12** | `1fb964b` | Thêm `debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")` vào `android-app/app/build.gradle.kts` (chỉ có trong bản debug) | `assembleDebug` (`app-debug.apk` 35 MB) + `testDebugUnitTest` PASS |
| **G1.13 (chuẩn bị)** | xem `git log` | Sửa `ACTION_SCREEN_OFF` xóa `overlayView` + reset `lastSignature`/`lastRenderedSignature`, bọc an toàn `windowManager.removeView` trong `onDestroy`, và thêm tài liệu nghiệm thu thực tế `docs/G1_13_VERIFICATION.md` | `testDebugUnitTest` (53/54 PASS, 1 skipped) + `assembleDebug` (`app-debug.apk` 35 MB) PASS |

> **Lưu ý kiểm thử:** `testDebugUnitTest` PASS **53/54 test** (11 suite, 1 skipped là `localDataset_runsWhenPresentInGitignoredDirectory` do chưa đặt dataset thật cục bộ, 0 lỗi) và `assembleDebug` PASS (`app-debug.apk` 35 MB, 0 warning Kotlin). Trên VM build lần này `repo.maven.apache.org` trả HTTP `429`, nên Gradle chạy qua mirror chính thức của Google (`maven-central.storage-download.googleapis.com`) bằng `--init-script` tạm ngoài repo (không sửa cấu hình repo). Chưa kiểm thử thực tế trên điện thoại vivo OriginOS vì môi trường build là VM Linux không gắn `adb`.

---

## Quyết định tạm đang áp dụng

1. **`minSdk = 26`:** Đã xác nhận từ `android-app/app/build.gradle.kts`.
2. **Release keystore (Mục 9):** Tạm giữ `debug.keystore` trong Gói 1; chuyển sang release keystore (GitHub Secrets) là thay đổi riêng trước bản phát hành công khai tiếp theo.
3. **Dataset Gói 2:** Bắt đầu với 30–50 frame gán nhãn thủ công (lưu cục bộ, không commit lên repo).
4. **Đồng hồ `Image.getTimestamp()` (Mục 1.4):** Đang tạm để `gateClockNanos = { SystemClock.elapsedRealtimeNanos() }` tại `FloatingTranslatorService.kt` — **cần đối chiếu log `SpikeG10` trên vivo** khi đo thực tế để xác nhận hoặc đổi sang `System.nanoTime()`.
5. **Commit G1.0 (`6871049`):** Là probe spike tạm (`SpikeG10Probe.kt`), giữ lại để lấy log trên vivo; sau khi ghi xong bảng kết quả trong `docs/G1_0_SPIKE.md` có thể gỡ bỏ sạch.
6. **Xoay màn hình & `ImageReader` (Mục 1.6):** Đã triển khai `VirtualDisplay.resize(...)` + xác minh kích thước frame đầu tiên; nếu spike vivo cho thấy `ImageReader` cũ giữ kích thước cũ (scale/letterbox), sẽ chuyển sang `setSurface(newReader.surface)` trên cùng `VirtualDisplay`.
7. **Ngưỡng G1.5 (`BlockOverlapResolver`) & vùng G1.6 (`DebugRoiFilter`):** Là ngưỡng/vùng khởi đầu để đo benchmark (`suppressIoU=0.7`, `overlapAreaRatio=0.3`, `ROI=(0.05,0.45,0.95,0.95)`), sẽ tinh chỉnh sau khi có dataset replay.

---

## Các bước còn lại của Gói 1

- [x] **G1.4** — Xử lý xoay màn hình (`onConfigurationChanged` → tăng `generation`, xóa block, về `IDLE`, gọi `VirtualDisplay.resize`, xác minh kích thước frame đầu tiên khớp; nếu lỗi/timeout thì báo *"Cần bắt đầu lại phiên chụp"*)
- [x] **G1.5** — Khử chồng block (3 thao tác tách biệt: Suppress / Merge / Reposition; không xóa block ngắn)
- [x] **G1.6** — ROI debug bật/tắt trong phiên chơi (`FloatingTranslatorService`: giữ lâu nút nổi hoặc action trên notification)
- [x] **G1.7** — Dọn cấu hình `AccessibilityService` cũ (`ScrollTrackingService.kt`, `accessibility_service_config.xml`, chuỗi mô tả)
- [x] **G1.8** — Hiển thị dự phòng OCR gốc khi dịch `FAILED` / `TIMEOUT`
- [x] **G1.9** — Observability bản gọn (log có cấu trúc: `session_id`, `scan_id`, `generation`, `frame_timestamp`, thời gian từng bước, `block_count`, `dropped_frame_count`)
- [x] **G1.10** — Hoàn thiện bộ unit test JVM (thêm lọc rác OCR `OcrNoiseFilter`, điều kiện dừng monitor `MonitorStopPolicy`)
- [x] **G1.11** — Replay test cục bộ (debug, không commit dataset)
- [x] **G1.12** — LeakCanary (`debugImplementation`)
- [ ] **G1.13** — Đo đạc & kiểm thử thực tế trên vivo OriginOS theo [`docs/G1_13_VERIFICATION.md`](G1_13_VERIFICATION.md) (điền kết quả spike **G1.0**, chạy bộ kịch bản lặp 10 lần, chạy 30 phút kiểm tra LeakCanary, đo pin 15 phút có/không ROI) *(chờ thiết bị thật)*
