# Truyện Audio (`com.personal.truyenaudio`)

Mã nguồn Kotlin + Gradle được tái tạo từ APK debug `v2.0.5` (`versionCode = 7`).

## Cấu trúc dự án

- `app/src/main/java/com/personal/truyenaudio/`
  - `data/AppPrefs.kt`: Quản lý `SharedPreferences` (tiến độ nghe, metadata truyện, đánh dấu Đã nghe / Không nghe, tốc độ phát, thư mục SAF ngoài, thông tin đăng nhập mặc định).
  - `network/CatalogRepository.kt`: Kết nối & bóc tách (Jsoup) kho truyện từ `https://www.truyenreviewhay.com`, quản lý cookie (`PersistentCookieJar`) và đăng nhập tự động.
  - `download/AudioFileDownloader.kt`: Tải ảnh bìa & các tập audio về thư mục `Music/TruyenOffline` của app với thông báo tiến trình.
  - `offline/OfflineLibraryManager.kt`: Quét thư viện audio trong app & các thư mục SAF người dùng thêm, sắp xếp tự nhiên (`NaturalSortComparator`).
  - `service/OfflinePlaybackService.kt`: Dịch vụ phát audio nền dùng Media3 (`ExoPlayer` + `MediaSessionService`).
  - `ui/MainActivity.kt`, `ui/CatalogAdapters.kt`, `ui/OfflineAdapters.kt`: Giao diện 3 tab (Kho truyện, Nghe Offline, Cài đặt), mini player, full player bottom sheet, hẹn giờ tắt.
- `app/src/main/res/`: Toàn bộ layout XML, drawables, menu, mipmap, colors, strings, themes của app.

## Cách mở rộng thêm cấu hình / nguồn truyện mới

- Điểm chính cần mở rộng: `network/CatalogRepository.kt` và `download/AudioFileDownloader.kt` (hiện đang gắn cứng `truyenreviewhay.com` và CSS selector của trang đó).
- Có thể tách interface `AudioSource` / bộ đọc file cấu hình JSON để hỗ trợ thêm nhiều nguồn web mới hoặc chỉnh sửa thông tin đăng nhập/selector trong tab Cài đặt.

## Build APK & lưu ý khi cài đặt

1. Mở thư mục `TruyenAudio` bằng **Android Studio** (JDK 17, Android SDK 34, Gradle 8.7).
2. Sync Gradle và chạy **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
3. **Lưu ý chữ ký APK:** Bản APK build mới sẽ dùng `debug.keystore` khác với APK đang cài sẵn trên điện thoại. Nếu cài đè cùng `applicationId`, bạn cần gỡ bản cũ trước (hoặc đổi `applicationId` trong `app/build.gradle.kts` để cài song song).
