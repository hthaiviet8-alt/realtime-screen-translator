# G1.11 — Replay test cục bộ (debug, không commit dataset)

Tài liệu theo mục **G1.11** trong kế hoạch Overlay v3.2.

## 1. Quy tắc riêng tư (Mục 8)
- Dataset frame thật chứa nội dung màn hình cá nhân và có thể có bản quyền — **tuyệt đối không commit lên repo** và **không đóng gói vào APK phát hành**.
- `.gitignore` đã chặn sẵn `replay-dataset/`, `android-app/replay-dataset/`, `*.replay.tsv`, `*.replay.json`.
- `ReplayHarness.kt` nằm dưới `android-app/app/src/test/` nên không bao giờ đi vào APK debug hay release.

## 2. Cấu trúc dataset (30–50 frame ban đầu)
Đặt file `manifest.tsv` trong `android-app/replay-dataset/` (hoặc thư mục bất kỳ chỉ định qua `-Dreplay.dataset.dir=...`), phủ đều các nhóm **A–H** (mục 7.1):

| Nhóm | Nội dung |
|---|---|
| A | Câu thoại bình thường |
| B | Câu thoại nhiều dòng |
| C | Chữ nhỏ |
| D | Popup và menu |
| E | Nền chuyển động |
| F | Hiệu ứng che chữ (lấp lánh, mưa, ánh sáng) |
| G | Chữ sát cạnh màn hình |
| H | Nhiều block cạnh nhau (`Cancel` / `Resume`) |

Định dạng các cột (cách nhau bằng `TAB`, dòng bắt đầu bằng `#` được bỏ qua):
```text
frame_id	group	width	height	block_id	text	left	top	right	bottom	conf	expected_keep	expected_valid	base_luma	followup_lumas
```

Ví dụ (dữ liệu giả lập):
```text
f01	A	1080	1920	b1	When winter comes	100	1400	900	1500	0.92	true	true	30	32,31
f02	D	1080	1920	b1	Continue Career	300	800	780	900	0.95	true	false	20	240,240
```

## 3. Cách chạy
- Chạy kiểm tra tự động với dữ liệu giả lập (luôn chạy trong CI/local):
  ```bash
  gradle -p android-app testDebugUnitTest --tests "com.translator.replay.ReplayHarnessTest"
  ```
- Chạy với dataset cục bộ thật (mặc định đọc `android-app/replay-dataset/manifest.tsv`):
  ```bash
  gradle -p android-app testDebugUnitTest --tests "com.translator.replay.ReplayHarnessTest.localDataset_runsWhenPresentInGitignoredDirectory" \
    -Dreplay.dataset.dir=/duong/dan/replay-dataset
  ```

Báo cáo xuất ra:
- `false_hide` / `false_hide_rate`
- `false_keep` / `false_keep_rate`
- `bbox_errors` / `state_mismatches`
- `latency_avg_ms` / `latency_p95_ms`
