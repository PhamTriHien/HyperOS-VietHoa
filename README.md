# HyperOS Việt Hoá

Tác giả: **@phamtrihien**

Bộ công cụ trích xuất, Việt hoá toàn diện giao diện gốc **HyperOS** (`.mtz`) và ứng dụng cài đặt **Android Rust** độc lập cho máy Xiaomi / Redmi / POCO.

## Tính năng chính

- **Việt hoá mặc định Xiaomi (`HyperOS_Stock_Full_VH.mtz`):**
  - Trích xuất trực tiếp từ các APK hệ thống trên HyperOS CN (giữ nguyên 100% giao diện, biểu tượng, hình nền, màn hình khoá và phông chữ **MiSans** mặc định Xiaomi).
  - Loại bỏ chuỗi dư thừa (Tier 1 đã có sẵn Tiếng Việt gốc và chuỗi không đổi) cùng việc gắn đúng `package="android.miui"` và giới hạn chặt `framework-miui-res` giúp áp dụng nhanh và mượt hơn rõ rệt.
  - Đồng bộ chế độ **Sáng / Tối** (`theme_values.xml` ↔ `nightmode/theme_values.xml`).
  - Bảo vệ toàn bộ biến định dạng (`%s`, `%1$d`, thẻ HTML) để tránh lỗi crash ứng dụng.
- **Ứng dụng cài đặt Android tối giản quyền (`HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk`):**
  - **Không phụ thuộc Shizuku**, không kèm thư viện Java bên thứ ba: tự động kết nối Gỡ lỗi không dây (TLS 1.3) hoặc Gỡ lỗi USB tích hợp bằng Rust.
  - **An toàn hơn với ứng dụng ngân hàng:** không đăng ký dịch vụ Trợ năng (`AccessibilityService`), không có `ShizukuProvider`, không `INTERACT_ACROSS_USERS_FULL`, không Root và không `ApkFileProvider`. Chỉ giữ `REQUEST_INSTALL_PACKAGES` để cập nhật trực tiếp trong app qua Android `PackageInstaller.Session`.
  - **Tự động tương thích đa thiết bị HyperOS 1 / 2 / 3 / 4 & MIUI 14:** tự nhận diện `ro.mi.os.version.code` / `ro.miui.ui.version.code` để gắn đúng `platform` và `miuiAdapterVersion` trên từng máy (Xiaomi 13/14/15, Redmi K50 Gaming, K60, K70 / K70 Gaming / K70 Pro / K70 Ultra / K70E, K80, POCO…).
  - Tích hợp sẵn gói giao diện `.mtz`, kiểm tra toàn vẹn SHA-256 trước khi nạp.
  - **Tự động nạp, áp dụng & khôi phục gốc chạy ngầm không chuyển task:** chạy `ThemeDetailActivity` trên màn hình ảo ẩn nội bộ khi có kết nối Gỡ lỗi, giúp toàn bộ thao tác cài đặt, áp dụng lại, khôi phục gốc và tự khôi phục nền diễn ra mượt ngay trong ứng dụng mà không bật/nhảy sang ứng dụng Chủ đề.
  - Tự động đổi ngôn ngữ hệ thống mặc định sang **Tiếng Việt (`vi-VN`)** bằng `settings put system system_locales vi-VN` + `cmd locale set-device-locale vi-VN`.
  - **Tự động giữ & Việt hoá lại khi chạy ngầm (an toàn ngân hàng):** dịch vụ nền gọn nhẹ kết hợp `JobScheduler` định kỳ (không dùng Trợ năng) theo dõi trạng thái giao diện và ngôn ngữ `vi-VN`; khi HyperOS tự đặt lại chủ đề về mặc định sẽ tự động áp dụng lại giao diện Tiếng Việt (tự nạp lại dữ liệu nếu thiếu khi đang bật Gỡ lỗi, hoặc hiện thông báo 1 chạm áp dụng ngay khi đã tắt Gỡ lỗi) và tự tắt khi bạn khôi phục cấu hình gốc.
  - **Khôi phục cấu hình gốc 1 chạm:** gỡ sạch toàn bộ tệp Việt hoá đã nạp (không ảnh hưởng chủ đề gốc hay chủ đề khác), tự động áp dụng lại chủ đề **Mặc định** của Xiaomi và khôi phục ngôn ngữ ban đầu.
  - **Tự động kiểm tra & cập nhật trực tiếp trong app:** kiểm tra bản mới từ GitHub Releases (`PhamTriHien/HyperOS-VietHoa`) ngay khi mở app, hiện hộp thoại thông báo bản mới, xác minh bắt buộc theo `SHA256SUMS.txt` trong bộ nhớ đệm riêng của app và cài trực tiếp qua `PackageInstaller.Session` mà không tải ra thư mục `Download/` hay mở trình duyệt ngoài.

## Hướng dẫn cài đặt trên điện thoại Xiaomi / Redmi / POCO

1. Tải `HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk` từ trang [Releases](https://github.com/PhamTriHien/HyperOS-VietHoa/releases/latest) và cài đặt.
2. Mở **HyperOS Việt Hoá** → bật **Tùy chọn nhà phát triển → Gỡ lỗi không dây** (hoặc **Gỡ lỗi USB**) → nhấn **Ghép nối không dây** và nhập mã 6 số ngay trên thông báo (chỉ 1 lần duy nhất).
3. Nhấn **Cài đặt & Áp dụng Việt hoá**.
4. Khởi động lại máy để ngôn ngữ mặc định `vi-VN` áp dụng đầy đủ cho mọi ứng dụng.
5. Sau khi áp dụng xong, bạn có thể **tắt Gỡ lỗi USB / Gỡ lỗi không dây** khi sử dụng các ứng dụng ngân hàng.

## Hợp đồng tệp phát hành (dành cho tự động cập nhật)

Mỗi GitHub Release `vX.Y.Z` đính kèm:

- `HyperOS_VietHoa_Mi-vX.Y.Z-arm64.apk` (ký bằng cùng release keystore cố định để cập nhật đè không mất dữ liệu)
- `HyperOS_Stock_Full_VH-vX.Y.Z.mtz`
- `SHA256SUMS.txt` (định dạng `sha256sum`: `<64-hex>  <filename>`)

## Cấu trúc dự án

- `mtz_tool.py` — Giải nén, kiểm tra (`audit`) và đóng gói (`.mtz`) giữ nguyên kiểu nén và XML.
- `build_stock_vh.py` — Pipeline trích xuất APK hệ thống (`aapt2`), giải quyết chuỗi 4 tầng và đóng gói `HyperOS_Stock_Full_VH.mtz`.
- `HyperOSVietHoaApp/` — Ứng dụng Android lõi **Rust thuần** (`arm64-v8a`, chuẩn căn trang `16 KB`, toàn bộ logic cài đặt/khôi phục giao diện, chạy ngầm giữ Việt hoá, kiểm tra trạng thái, phiên ADB/Wireless Debugging TLS và cập nhật HTTPS + xác minh SHA-256 đều nằm trong `libhyper_vh.so`; lớp Java chỉ giữ vỏ API bắt buộc của Android, build trực tiếp bằng `scripts/build-android.ps1` không cần Gradle).

## Build APK cục bộ (Windows PowerShell)

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File HyperOSVietHoaApp\scripts\build-android.ps1
```

Script chạy `cargo test`, `clippy -- -D warnings`, biên dịch `libhyper_vh.so` (`aarch64-linux-android`), `javac --release 17 -Xlint:all -Werror`, `d8`, `zipalign -P 16 4` và ký release bằng keystore cố định tại `%USERPROFILE%\.android\hyperos-viethoa-release.jks`.
