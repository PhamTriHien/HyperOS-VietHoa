# HyperOS Việt Hoá

Bộ công cụ trích xuất, Việt hoá toàn diện giao diện gốc **HyperOS** (`.mtz`) và ứng dụng cài đặt **Android Rust** độc lập cho máy Xiaomi / Redmi / POCO.

## Tính năng chính

- **Việt hoá gốc toàn hệ thống (`HyperOS_Stock_Full_VH.mtz`):**
  - Trích xuất trực tiếp từ các APK hệ thống trên HyperOS CN (giữ nguyên biểu tượng, hình nền, màu sắc và hiệu ứng gốc).
  - Đồng bộ chế độ **Sáng / Tối** (`theme_values.xml` ↔ `nightmode/theme_values.xml`), kèm font Roboto hỗ trợ đầy đủ dấu tiếng Việt (`74/74`).
  - Bảo vệ toàn bộ biến định dạng (`%s`, `%1$d`, thẻ HTML) để tránh lỗi crash ứng dụng.
- **Ứng dụng cài đặt Android (`HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk`):**
  - Tích hợp sẵn gói giao diện `.mtz`, kiểm tra toàn vẹn SHA-256 trước khi nạp.
  - Nạp thẳng vào ứng dụng **Chủ đề** qua **Shizuku** (hoặc **Root**) chỉ với 1 chạm, đồng thời hỗ trợ lưu file `.mtz` ra `Download/` để nhập thủ công.
  - Tự động đổi ngôn ngữ hệ thống mặc định sang **Tiếng Việt (`vi-VN`)** bằng `settings put system system_locales vi-VN` + `cmd locale set-device-locale vi-VN`.
  - **Tự động kiểm tra bản cập nhật mới** từ GitHub Releases (`PhamTriHien/HyperOS-VietHoa`), xác minh bắt buộc theo `SHA256SUMS.txt` và mở trình cài đặt cập nhật trực tiếp.

## Hướng dẫn cài đặt trên điện thoại Xiaomi / Redmi / POCO

1. Tải `HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk` từ trang [Releases](https://github.com/PhamTriHien/HyperOS-VietHoa/releases/latest) và cài đặt.
2. Mở **Shizuku** và khởi động dịch vụ (hoặc dùng máy đã Root).
3. Mở **HyperOS Việt Hoá** → nhấn **Cấp quyền** → nhấn **Cài đặt Việt hoá ngay**.
4. Nhấn **Mở Chủ đề** → **Hồ sơ** → **Chủ đề** → chọn **HyperOS Stock Việt Hoá Full** → **Áp dụng**.
5. Khởi động lại máy để ngôn ngữ mặc định `vi-VN` áp dụng đầy đủ cho mọi ứng dụng.

## Hợp đồng tệp phát hành (dành cho tự động cập nhật)

Mỗi GitHub Release `vX.Y.Z` đính kèm:

- `HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk` (ký bằng cùng release keystore cố định để cập nhật đè không mất dữ liệu)
- `HyperOS_Stock_Full_VH-vX.Y.Z.mtz`
- `SHA256SUMS.txt` (định dạng `sha256sum`: `<64-hex>  <filename>`)

## Cấu trúc dự án

- `mtz_tool.py` — Giải nén, kiểm tra (`audit`) và đóng gói (`.mtz`) giữ nguyên kiểu nén và XML.
- `build_stock_vh.py` — Pipeline trích xuất APK hệ thống (`aapt2`), giải quyết chuỗi 4 tầng và đóng gói `HyperOS_Stock_Full_VH.mtz`.
- `HyperOSVietHoaApp/` — Ứng dụng Android Rust (`arm64-v8a`, chuẩn căn trang `16 KB`, tích hợp Shizuku 13.1.5, build trực tiếp bằng `scripts/build-android.ps1` không cần Gradle).

## Build APK cục bộ (Windows PowerShell)

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File HyperOSVietHoaApp\scripts\build-android.ps1
```

Script tự tải các JAR Shizuku 13.1.5 & `androidx.annotation 1.3.0` nếu thiếu, chạy `cargo test`, `clippy -- -D warnings`, biên dịch `libhyper_vh.so` (`aarch64-linux-android`), `javac --release 17 -Xlint:all -Werror`, `d8`, `zipalign -P 16 4` và ký release bằng keystore cố định tại `%USERPROFILE%\.android\hyperos-viethoa-release.jks`.
