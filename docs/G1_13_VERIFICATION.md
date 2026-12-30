# G1.13 — Hướng dẫn đo đạc & nghiệm thu trên vivo OriginOS

Tài liệu theo mục **G1.13** trong kế hoạch **Overlay v3.2 (Gói 1)**.
Toàn bộ phần code, test JVM, ReplayHarness và LeakCanary (**G1.0 → G1.12**) đã hoàn tất trên nhánh `feat/v3-pkg1`. Tài liệu này dùng để chạy và điền kết quả nghiệm thu thực tế trên điện thoại **vivo OriginOS**.

> **Lưu ý:** Môi trường build hiện tại là Linux VM không có thiết bị `adb` gắn kèm, nên các bảng kết quả dưới đây để trống chờ đo trên máy thật — tuyệt đối không điền số giả.

---

## 1. Chuẩn bị máy & thu logcat

1. Cài bản debug APK của nhánh `feat/v3-pkg1`:
   ```bash
   adb install -r android-app/app/build/outputs/apk/debug/app-debug.apk
   ```
2. Xóa log cũ và mở logcat đúng các tag quan trọng (lưu file cục bộ, **không commit** log thật lên repo nếu có thông tin cá nhân):
   ```bash
   adb logcat -c
   adb logcat -s SpikeG10 TranslatorObs FrameCoordinator BorderSampler BlockOverlap DebugRoi TranslateFallback RotationGuard LeakCanary | tee g1_13_logcat.txt
   ```
3. Mở app, cấp quyền **Hiển thị trên ứng dụng khác (Overlay)** và **Chụp màn hình (MediaProjection)**.

---

## 2. Xác nhận Spike G1.0 (cổng kỹ thuật)

Thực hiện các bước trong [`docs/G1_0_SPIKE.md`](G1_0_SPIKE.md) và điền trực tiếp vào bảng kết quả ở file đó:
- [ ] Đối chiếu `deltaVsNanoMs` vs `deltaVsElapsedMs` để chốt `gateClockNanos` tại `FloatingTranslatorService.kt` (`SystemClock.elapsedRealtimeNanos()` hay `System.nanoTime()`).
- [ ] Xác nhận sau xoay màn hình (`PORT ↔ LAND`): `image.width/height` có đổi theo `VirtualDisplay.resize(...)` hay giữ kích thước cũ (nếu giữ kích thước cũ → chuyển sang `setSurface(newReader.surface)` trên cùng `VirtualDisplay`).
- [ ] Xác nhận `rowStride`, `pixelStride`, `rowPadding`.
- [ ] Chạy thử intent tạo `VirtualDisplay` thứ 2:
  ```bash
  adb shell am startservice -n com.translator/.service.FloatingTranslatorService -a com.translator.ACTION_SPIKE_TEST_SECOND_VD
  ```

---

## 3. Bộ kịch bản lặp 10 lần (Pass / Fail)

| # | Kịch bản kiểm thử | Kết quả mong đợi | Số lần đạt / 10 | Ghi chú / Log |
|---|---|---|---|---|
| 1 | Chạm nút nổi **Dịch** ở màn hình thoại tĩnh | Chuyển `IDLE → SCANNING → SHOWING`, không tự dịch lại chữ overlay cũ | ___ / 10 | |
| 2 | Đang `SCANNING`, chạm lặp nhanh vào nút nổi | Không restart scan, không crash, không tăng double generation | ___ / 10 | |
| 3 | Đổi cảnh/dialog khi đang `SHOWING` | `BorderSampler` ẩn block mất hiệu lực (≥ 2 vùng, 2 tick liên tiếp); đủ ngưỡng thì hiện gợi ý quét lại sau khi nút về **Dịch** | ___ / 10 | |
| 4 | Xoay màn hình dọc ↔ ngang khi đang `SHOWING` / `IDLE` | Xóa block cũ, về `IDLE`, resize/xác minh kích thước; nếu fail/timeout báo *"Cần bắt đầu lại phiên chụp"* | ___ / 10 | |
| 5 | Tắt/mở khóa màn hình (`ACTION_SCREEN_OFF`) khi đang `SHOWING` | Dừng monitor, xóa overlay, xóa chữ ký frame, nút về **Dịch** (không còn block cũ khi mở khóa) | ___ / 10 | |
| 6 | Thu hồi quyền MediaProjection / dừng phiên chụp | `onStop()` dừng monitor, xóa overlay, toast báo dừng và dừng service sạch | ___ / 10 | |
| 7 | Bật/tắt **ROI debug** (giữ lâu nút nổi hoặc action trên notification) | Hiện/ẩn viền đứt nét không nền; log `DebugRoi` hiển thị `roi_filtered` / `kept` | ___ / 10 | |
| 8 | Chưa có model dịch / tắt mạng (mô phỏng lỗi dịch) & bật/tắt **OCR dự phòng** | Khi bật: hiện `[OCR]` / `[Tải gói]` mờ `alpha=180` không nền; khi tắt: không hiện text dự phòng | ___ / 10 | |
| 9 | Đưa `MainActivity` xuống nền khi đang `SHOWING` | Monitor **không** tự dừng (`MonitorStopPolicy`), overlay vẫn hoạt động bình thường | ___ / 10 | |
| 10 | Kiểm tra chữ sát cạnh / nhiều block ngắn (`Cancel` / `Resume`) | Không xóa nhầm block ngắn; không chồng đè nặng | ___ / 10 | |

---

## 4. Kiểm tra ổn định 30 phút & LeakCanary

1. Chạy phiên dịch bình thường xen kẽ quét, đổi cảnh, xoay màn hình, tắt/bật màn hình trong **30 phút**.
2. Kiểm tra log `FrameCoordinator` khi kết thúc service:
   - `acquired` == `closed` (không rò rỉ `Image`).
3. Kiểm tra thông báo **LeakCanary** (chỉ có trong bản debug):

| Hạng mục | Kết quả đo | Đạt / Cần sửa |
|---|---|---|
| Thời gian chạy liên tục | ___ phút | Chờ đo |
| Crash / ANR | ___ lần | Chờ đo |
| `FrameCoordinator` (`acquired` / `closed` / `dropped`) | ___ / ___ / ___ | Chờ đo |
| Số leak do LeakCanary phát hiện | ___ leak (nếu có, ghi class/path) | Chờ đo |
| Latency trung bình / P95 (`total_ms` từ `TranslatorObs`) | ___ ms / ___ ms | Chờ đo |

---

## 5. Đo pin 15 phút: không ROI vs có ROI

Reset thống kê pin trước mỗi lần chạy (ngắt sạc trước khi đo):
```bash
adb shell dumpsys batterystats --reset
```
Sau 15 phút chơi/quét cùng kịch bản, xuất thống kê:
```bash
adb shell dumpsys batterystats com.translator > g1_13_battery_roi_off.txt
# hoặc
adb shell dumpsys batterystats com.translator > g1_13_battery_roi_on.txt
```

| Chế độ | Pin đầu → cuối (%) | Sụt (%) / 15 phút | `total_ms` trung bình | Ghi chú |
|---|---|---|---|---|
| **ROI TẮT** (toàn màn hình) | ___% → ___% | ___% | ___ ms | |
| **ROI BẬT** (vùng thoại dưới) | ___% → ___% | ___% | ___ ms | |

---

## 6. Cổng hoàn tất Gói 1 (sau khi điền xong G1.13)

1. Điền bảng kết quả vào `docs/G1_0_SPIKE.md` và file này.
2. Nếu cần điều chỉnh từ kết quả vivo:
   - Cập nhật `gateClockNanos` (`elapsedRealtimeNanos` vs `nanoTime`).
   - Nếu `VirtualDisplay.resize` không đổi `image.width/height`, đổi sang `setSurface(newReader.surface)`.
3. Gỡ bỏ probe spike tạm `SpikeG10Probe.kt` (và các chỗ gọi trong `FloatingTranslatorService.kt`).
4. Thu thập dataset cục bộ 30–50 frame (không commit) để chạy `ReplayHarnessTest` và tinh chỉnh ngưỡng `BlockOverlapResolver` / `DebugRoiFilter`.
5. Chuyển **PR #1** khỏi trạng thái Draft và quyết định merge vào `main` (riêng release keystore / GitHub Secrets làm ở thay đổi phát hành riêng).
