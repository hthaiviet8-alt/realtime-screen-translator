# Điểm neo tiến độ — Overlay v3.2 (Gói 1)

Tệp này đánh dấu vị trí dừng hiện tại của kế hoạch **Overlay v3.2** trên nhánh `feat/v3-pkg1` để người tiếp nhận / phiên làm việc sau nắm ngay trạng thái mà không cần đọc lại toàn bộ lịch sử chat.

- **Nhánh làm việc:** `feat/v3-pkg1` (chưa merge vào `main`, chưa đụng Release `latest`)
- **Tag rollback nền:** `pre-v3-pkg1` → `b499521`
- **Điểm dừng hiện tại:** Đã hoàn thành **G1.0 → G1.4**
- **Bước kế tiếp:** **G1.5 — Khử chồng block** (3 thao tác tách biệt: Suppress / Merge / Reposition; không xóa block ngắn)

---

## Các bước đã hoàn thành (mỗi bước 1 commit độc lập)

| Bước | Commit | Nội dung chính | Kiểm thử |
|---|---|---|---|
| Baseline | `b499521` (tag `pre-v3-pkg1`) | Bản ổn định trước khi bắt đầu Gói 1 | — |
| **G1.0** | `6871049` | Spike probe tạm `SpikeG10Probe.kt` + hướng dẫn đo vivo `docs/G1_0_SPIKE.md` (đã xác nhận `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34`, `VirtualDisplay.resize` từ API 21+, `foregroundServiceType="mediaProjection"`) | `gradle assembleDebug` PASS |
| **G1.1** | `d0b1d72` | `FrameCoordinator.kt` (thuần JVM, chủ sở hữu duy nhất của frame, cổng frame sạch theo timestamp, timeout, đóng đúng 1 lần trong `finally`, helper `pixelOffset` / `readPixelLuma`) + `ImageReaderFrameSource.kt` + tích hợp vào `FloatingTranslatorService.kt` | `FrameCoordinatorTest` (5/5) PASS |
| **G1.2** | `c44c45e` | `BorderSampler.kt` (thuần JVM, 4 vùng viền ngoài trên/dưới/trái/phải, lưới `16×16` luma `(R*77 + G*150 + B*29) >> 8`, 3 mức `STABLE` / `SUSPECT` / `INVALID`, yêu cầu ≥ 2 vùng trong 2 lần liên tiếp mới ẩn, log bằng chứng) + vòng kiểm tra `500 ms` + đăng ký/hủy động `ACTION_SCREEN_OFF` + fail-safe xóa overlay khi lỗi | `BorderSamplerTest` PASS |
| **G1.3** | `6435b30` | `OverlayStateMachine.kt` (thuần JVM, tách riêng `OverlayState { IDLE, SCANNING, SHOWING }` và `ScanResult { SUCCESS, EMPTY, FAILED, CANCELLED, TIMEOUT }`, chống bấm lặp khi `SCANNING`, quy tắc gợi ý quét lại khi mất hiệu lực ≥ 2 block & > 50% hoặc 0 còn lại hoặc 1/1 block) + tích hợp vào nút nổi và monitor | `OverlayStateMachineTest` PASS |
| **G1.4** | *(commit hiện tại)* | `RotationResizeGuard.kt` (thuần JVM, theo dõi kích thước kỳ vọng sau xoay, trạng thái `READY`/`AWAITING_SIZE_MATCH`/`REQUIRES_RESTART`, timeout `1500 ms`) + `onConfigurationChanged` reset state/xóa block/gọi `VirtualDisplay.resize` 1 lần/kiểm tra frame qua `FrameCoordinator`, báo *"Cần bắt đầu lại phiên chụp"* nếu lỗi/timeout | `RotationResizeGuardTest` PASS |

> **Lưu ý kiểm thử:** `gradle testDebugUnitTest --no-daemon` chạy PASS toàn bộ. Chưa kiểm thử thực tế trên điện thoại vivo OriginOS vì môi trường build là VM Linux không gắn `adb`.

---

## Quyết định tạm đang áp dụng

1. **`minSdk = 26`:** Đã xác nhận từ `android-app/app/build.gradle.kts`.
2. **Release keystore (Mục 9):** Tạm giữ `debug.keystore` trong Gói 1; chuyển sang release keystore (GitHub Secrets) là thay đổi riêng trước bản phát hành công khai tiếp theo.
3. **Dataset Gói 2:** Bắt đầu với 30–50 frame gán nhãn thủ công (lưu cục bộ, không commit lên repo).
4. **Đồng hồ `Image.getTimestamp()` (Mục 1.4):** Đang tạm để `gateClockNanos = { SystemClock.elapsedRealtimeNanos() }` tại `FloatingTranslatorService.kt` — **cần đối chiếu log `SpikeG10` trên vivo** khi đo thực tế để xác nhận hoặc đổi sang `System.nanoTime()`.
5. **Commit G1.0 (`6871049`):** Là probe spike tạm (`SpikeG10Probe.kt`), giữ lại để lấy log trên vivo; sau khi ghi xong bảng kết quả trong `docs/G1_0_SPIKE.md` có thể gỡ bỏ sạch.
6. **Xoay màn hình & `ImageReader` (Mục 1.6):** Đã triển khai `VirtualDisplay.resize(...)` + xác minh kích thước frame đầu tiên; nếu spike vivo cho thấy `ImageReader` cũ giữ kích thước cũ (scale/letterbox), sẽ chuyển sang `setSurface(newReader.surface)` trên cùng `VirtualDisplay`.

---

## Các bước còn lại của Gói 1

- [x] **G1.4** — Xử lý xoay màn hình (`onConfigurationChanged` → tăng `generation`, xóa block, về `IDLE`, gọi `VirtualDisplay.resize`, xác minh kích thước frame đầu tiên khớp; nếu lỗi/timeout thì báo *"Cần bắt đầu lại phiên chụp"*)
- [ ] **G1.5** — Khử chồng block (3 thao tác tách biệt: Suppress / Merge / Reposition; không xóa block ngắn)
- [ ] **G1.6** — ROI debug bật/tắt trong phiên chơi (`FloatingTranslatorService`: giữ lâu nút nổi hoặc action trên notification)
- [ ] **G1.7** — Dọn cấu hình `AccessibilityService` cũ (`ScrollTrackingService.kt`, `accessibility_service_config.xml`, chuỗi mô tả)
- [ ] **G1.8** — Hiển thị dự phòng OCR gốc khi dịch `FAILED` / `TIMEOUT`
- [ ] **G1.9** — Observability bản gọn (log có cấu trúc: `session_id`, `scan_id`, `generation`, `frame_timestamp`, thời gian từng bước, `block_count`, `dropped_frame_count`)
- [ ] **G1.10** — Hoàn thiện bộ unit test JVM (thêm lọc rác OCR, khử chồng, điều kiện dừng monitor)
- [ ] **G1.11** — Replay test cục bộ (debug, không commit dataset)
- [ ] **G1.12** — LeakCanary (`debugImplementation`)
- [ ] **G1.13** — Đo đạc & kiểm thử thực tế trên vivo OriginOS (gồm điền kết quả spike **G1.0**)
