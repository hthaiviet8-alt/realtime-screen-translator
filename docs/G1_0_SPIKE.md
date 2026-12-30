# G1.0 — Spike xác minh trên máy (vivo OriginOS)

Tài liệu theo mục **G1.0** trong kế hoạch Overlay v3.2.
Mục đích: kiểm chứng các giả định kỹ thuật mà mục **1 (Ràng buộc kỹ thuật)** phụ thuộc vào trước khi vào code sản phẩm (`G1.1`).

> Commit chứa `SpikeG10Probe.kt` là commit spike tạm thời, **không phải code sản phẩm**. Sau khi ghi xong kết quả vào bảng dưới, có thể `git revert` commit này trước khi bắt đầu `G1.1 FrameCoordinator`.

## 1. Phần đã kiểm tra từ mã nguồn & tài liệu Android

| Hạng mục | Kết quả | Ghi chú |
|---|---|---|
| `minSdk` / `compileSdk` / `targetSdk` | `26` / `34` / `34` | Xem `android-app/app/build.gradle.kts` |
| API `VirtualDisplay.resize(w, h, dpi)` | Có từ **API 21** | Thỏa `minSdk = 26`; vẫn phải test thực tế với `ImageReader` trên vivo |
| `foregroundServiceType` | Đã khai báo `mediaProjection` | Xem `android-app/app/src/main/AndroidManifest.xml` |
| Quyền `FOREGROUND_SERVICE_MEDIA_PROJECTION` | Đã khai báo | Có sẵn trong Manifest |

### Lưu ý kỹ thuật quan trọng cần xác minh trên máy
`ImageReader.newInstance(width, height, ...)` có kích thước cố định; khi gọi `VirtualDisplay.resize(newW, newH, newDpi)` mà vẫn giữ nguyên `Surface` của `ImageReader` cũ, cần xem trên vivo OriginOS:
- `image.width` / `image.height` có đổi theo `newW` / `newH` không, hay giữ kích thước cũ (bị scale/letterbox)?
- Nếu giữ kích thước cũ, `VirtualDisplay.setSurface(newImageReader.surface)` trên cùng `VirtualDisplay` (không tạo `VirtualDisplay` thứ hai) có hoạt động ổn định trên Android 14+ không?

## 2. Cách chạy spike trên điện thoại vivo

1. Cài bản APK debug của nhánh `feat/v3-pkg1` (hoặc build từ workflow / máy dev).
2. Cắm cáp USB và mở logcat:
   ```bash
   adb logcat -c
   adb logcat -s SpikeG10
   ```
3. Mở app, cấp quyền Overlay + MediaProjection, bấm nút nổi **Dịch** 1 lần ở màn hình dọc.
4. Xoay máy sang **ngang** → chờ 1–2 giây → bấm **Dịch** lại để xem log sau `resize`.
5. Xoay lại màn hình **dọc** → bấm **Dịch** lần nữa.
6. *(Tùy chọn, kiểm tra tạo `VirtualDisplay` thứ hai)* Chạy lệnh:
   ```bash
   adb shell am startservice -n com.translator/.service.FloatingTranslatorService -a com.translator.ACTION_SPIKE_TEST_SECOND_VD
   ```

## 3. Bảng kết quả cần điền từ logcat

| Cần kiểm chứng | Giả định hiện tại (Mục 1) | Kết quả đo trên vivo | Đạt / Cần sửa |
|---|---|---|---|
| Đồng hồ của `Image.getTimestamp()` | `System.nanoTime()` hoặc `elapsedRealtimeNanos()` | *(điền `deltaVsNanoMs`, `deltaVsElapsedMs`)* | Chờ đo |
| Kích thước frame sau khi xoay (`resize`) | `image.width/height` khớp kích thước mới | *(điền `display=WxH`, `image=WxH`)* | Chờ đo |
| `rowStride` thực tế | `rowStride >= width * pixelStride`, có thể có padding | *(điền `width`, `pixelStride`, `rowStride`, `rowPadding`)* | Chờ đo |
| `VirtualDisplay.resize(...)` | Không crash, trả về frame mới đúng kích thước | *(điền OK/exception + hành vi frame)* | Chờ đo |
| Tạo `VirtualDisplay` thứ 2 trên cùng token | Android 14 từ chối / ném `SecurityException` | *(điền OK/exception class + message)* | Chờ đo |
| `minSdk` & API cho `resize` | `minSdk = 26`, API 21+ | `minSdk = 26`, API 21+ | Đạt |

## 4. Cổng (Gate) sang G1.1

Chỉ chốt mục 1.1, 1.3, 1.4, 1.6 và triển khai phần phụ thuộc sau khi xác nhận các dòng trên:
- Nếu `image.timestamp` khớp `elapsedRealtimeNanos()` → dùng `SystemClock.elapsedRealtimeNanos()` làm mốc cổng frame sạch (mục 1.4). Nếu khớp `nanoTime()` → dùng `System.nanoTime()`. Nếu khác cả hai → phải tính offset hoặc đổi tiêu chí cổng.
- Nếu `VirtualDisplay.resize()` không đổi được `image.width/height` → cập nhật mục 1.6 (dùng `setSurface(newReader.surface)` hoặc yêu cầu người dùng bắt đầu lại phiên chụp).
