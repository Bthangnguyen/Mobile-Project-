# Triển khai LinkedIn Android App Links (#90, kế thừa OAuth/BFF #88)

## Phạm vi và địa chỉ cố định

Android nhận callback BFF bằng HTTPS App Link, không có custom scheme fallback.
`MainActivity` giữ `onCreate`/`onNewIntent`; callback vẫn đi qua bus tới ViewModel,
chỉ đổi token khi có phiên chờ, `state` đúng và `code_verifier` tương ứng trong RAM.
Không đổi hợp đồng `core/`, Facebook SDK hay chữ ký các API OAuth.

| Mục | Giá trị |
|---|---|
| Android package | `com.lttbdd.socialagent` |
| BFF → Android (`APP_REDIRECT_URI`) | `https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback` |
| LinkedIn → BFF (Developer Portal) | `https://social-agent-linkedin-bff.onrender.com/auth/linkedin/callback` |
| File xác minh | `https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json` |

Hai callback khác nhau. Không thay URL của Developer Portal bằng App Link Android.
`LinkedInBffAuth.CALLBACK_PATH` vẫn là `/auth/linkedin/callback`.

## Kết quả kiểm tra và giới hạn của bản vá

- Base Android: `2d5a81433bb565d9174c4f01c2636fde4e3f1bd6` của `main`.
- `LinkedInBffAuthTest` và `LinkedInAuthRedirectTest`: **25 test PASS** khi biên dịch
  các class thật bằng Kotlin 2.3.21 và chạy JUnit 4.13.2 trên JVM độc lập.
  Đây không phải kết quả toàn bộ `testDebugUnitTest` của Android.
- Bổ sung test ở `ChannelViewModelTest`: URL giả/custom scheme cũ không đổi token,
  không hủy phiên thật; App Link đúng tiếp theo vẫn xử lý được. Test này cần chạy
  trong bộ unit test Android; chưa thực thi tại môi trường tạo patch.
- Đã thử `./gradlew assembleDebug testDebugUnitTest lintDebug signingReport`;
  Wrapper dừng trước khi chạy task do `java.net.SocketException: Network is unreachable`
  khi tải `gradle-9.4.1-bin.zip`. Build, lint, merged manifest và signingReport
  **chưa xác minh**, không phải PASS.
- Đọc endpoint công khai: `assetlinks.json` trả đúng package và fingerprint bên dưới;
  App Link path không có mã/query trả **HTTP 404**. JSON hợp lệ không thay cho bằng chứng
  `verified` trên thiết bị.
- Chưa có thiết bị Android, APK của người dùng hoặc quyền đọc cấu hình Render;
  chưa xác minh fingerprint APK, biến `APP_REDIRECT_URI` đang chạy hay OAuth end-to-end.
- Không đổi production environment, fingerprint, secret hoặc cấu hình LinkedIn Portal.

## Đối chiếu BFF chỉ đọc

Repository: https://github.com/dhminh678/social-agent-linkedin-bff

Ở lần kiểm tra tạo patch, `main` của BFF chỉ có commit khởi tạo không chứa mã ứng dụng.
Mã BFF nằm tại `feature/22-linkedin-bff`, SHA
`6c7d90790c3939a82ce6a69693819ae51a954209`:

| Thành phần | Kết quả đọc source |
|---|---|
| `src/server.js` | Đọc `APP_REDIRECT_URI` từ env, mặc định vẫn là scheme cũ |
| Fingerprint | Đọc `ANDROID_APP_LINK_SHA256_FINGERPRINTS`, tách theo dấu phẩy/khoảng trắng, đổi thành chữ hoa |
| `src/app.js` | Kiểm tra fingerprint SHA-256, phục vụ `/.well-known/assetlinks.json`; chưa cấu hình trả 503 |
| Redirect | Ghép đích từ config cố định; không nhận redirect tùy ý từ request |
| Callback LinkedIn | Giữ `/auth/linkedin/callback`; mã đổi gắn state/challenge và dùng một lần |
| App Link fallback page | Chưa có handler `/oauth/linkedin/app-callback`; endpoint công khai cũng trả 404 |
| Log source đã đọc | Không thấy log token/code/state/verifier; server log cổng/proxy hops, handler lỗi trả mã chung |
| README, `.env.example` | Vẫn mô tả scheme cũ; người phụ trách BFF cần cập nhật cùng đợt triển khai |

Đây là kiểm tra source công khai và endpoint đọc, không chứng minh toàn bộ cấu hình
deployment, access log của hạ tầng hoặc nhánh thực tế Render đang triển khai.

## 1. Áp dụng patch Android

Chạy từ thư mục gốc repo Android, với working tree phù hợp base:

```powershell
git status
git apply --check issue-90-linkedin-app-links.patch
git apply issue-90-linkedin-app-links.patch
.\gradlew.bat assembleDebug testDebugUnitTest lintDebug signingReport
```

Nếu `git apply --check` báo không khớp, không dùng `--reject` hoặc áp dụng lặp lại.
Kiểm tra branch/base và thay đổi đã có trước; lỗi `already exists` có thể là patch đã áp dụng.
Với branch feat #44 có thay đổi riêng ở file test OAuth, có thể cần đối chiếu diff
trước khi áp dụng; bản vá này được tạo từ `main`, không chứa sửa đổi feat #44 đang làm.

Sau build, kiểm tra merged manifest bằng Android Studio tab **Merged Manifest**:

- MainActivity giữ exported và launchMode hiện có.
- LinkedIn có autoVerify, HTTPS, host và path đúng bảng trên.
- Không có filter scheme `com.lttbdd.socialagent` của LinkedIn.
- Launcher và Facebook CustomTab vẫn như trước.

## 2. Đối chiếu chữ ký APK, giữ fingerprint đã cấu hình

Fingerprint server đã được cung cấp và đối chiếu với JSON công khai:

```text
AA:7C:6B:5D:C2:24:C4:60:6C:0D:19:7B:30:0E:1F:E8:41:3C:05:DD:50:4B:A7:B6:9F:B1:AD:3F:2C:95:25:D9
```

Không tự thay giá trị đó. Chạy `signingReport` trên máy build APK và so sánh SHA-256
đúng variant. Debug của máy khác có thể dùng chứng chỉ khác; release/Play App Signing
cũng có chứng chỉ riêng. Nếu cần thêm, người quản lý BFF bổ sung fingerprint được
phép và giữ fingerprint cũ còn sử dụng; không chia sẻ keystore hoặc mật khẩu.

Kiểm tra JSON qua Windows:

```powershell
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json"
```

Yêu cầu HTTP 200, JSON thật, `Content-Type: application/json`, không redirect,
không đăng nhập. Package phải đúng applicationId của APK đang cài.

## 3. Cài APK và xác minh domain trước khi chuyển Render

Android 12 trở lên, thiết bị có Internet và USB debugging:

```powershell
adb devices
adb shell pm set-app-links --package com.lttbdd.socialagent 0 all
adb shell pm verify-app-links --re-verify com.lttbdd.socialagent
```

Đợi vài phút rồi kiểm tra:

```powershell
adb shell pm get-app-links com.lttbdd.socialagent
```

Cần thấy `social-agent-linkedin-bff.onrender.com: verified`. Không ép approved hoặc
bật link thủ công rồi coi đó là bằng chứng domain verification thành công.

Thử phân giải link không chứa mã thật:

```powershell
adb shell am start -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"
```

Không thêm `-p`/component ép mở ứng dụng. App mở nhưng không được tự kết nối tài khoản
vì URL thử không có phiên đăng nhập/mã/state hợp lệ. Nếu chưa verified, kiểm tra
fingerprint, package, JSON/HTTPS và mạng trước; chưa chuyển production OAuth.

## 4. Công việc người quản lý BFF/Render cần thực hiện

Sau khi APK mới đã verified:

1. Đối chiếu nhánh/SHA BFF thật được Render deploy. Cập nhật README và `.env.example`
   để mô tả HTTPS App Link mới, fingerprint và thứ tự triển khai này.
2. Bổ sung route dự phòng `/oauth/linkedin/app-callback` trả trang thông báo tĩnh
   khi trình duyệt không mở app; không echo query, mã hoặc token, không analytics
   trên trang callback. Dùng no-store/no-referrer và rà soát access log hạ tầng.
   Route dự phòng không thay thế Android verification; 404 hiện tại không tự chứng minh
   filter Android sai nhưng cần xử lý để trải nghiệm web phù hợp.
3. Đổi `APP_REDIRECT_URI` sang:
   `https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback`.
4. Giữ callback Developer Portal `/auth/linkedin/callback`, state/PKCE, TTL ≤60 giây,
   mã dùng một lần, không refresh token/log bí mật; không thêm scheme cũ làm fallback.
5. Triển khai có phối hợp với APK mới. APK cũ chỉ nhận scheme sẽ không nhận callback
   mới; nếu rollout lỗi, khôi phục BFF chỉ cùng APK cũ tương ứng, không nới kiểm tra app mới.

Nếu chưa có quyền quản trị Render, chuyển các bước này cho người phụ trách.
Không coi việc sửa constant Android là đã chuyển được cấu hình server.

## 5. OAuth end-to-end và nghiệm thu

- Mở Kênh → kết nối LinkedIn → trình duyệt → LinkedIn → BFF → đúng app.
- Thử app đang ở nền và Activity nhận intent mới; state/verifier đúng mới đổi token.
- Thử hủy, sai state, thiếu mã, URI giả và callback lặp; không tự kết nối ngoài ý muốn.
- Nếu tiến trình mất verifier trong RAM, yêu cầu đăng nhập lại, không bỏ PKCE.
- Thử app giả trên thiết bị thử của nhóm đăng ký scheme cũ; callback mới phải dùng HTTPS.
- Kiểm tra cả APK release nếu dùng demo/phân phối.
- Test adb chỉ chứng minh phân giải URL; phải kiểm tra redirect/Custom Tabs thực tế
  trên trình duyệt dùng để đăng nhập. Không phục hồi custom scheme để làm test xanh.
- Lưu bằng chứng build/test, merged manifest, `verified` và video OAuth; che thông tin
  tài khoản và không lưu URL có mã/token vào log/báo cáo.

Chỉ đánh dấu #90 hoàn thành sau khi có cả bằng chứng domain verified, cấu hình server
đúng và OAuth thật thành công. Bản vá không tự tạo các bằng chứng đó.

## Nguồn

- https://developer.android.com/training/app-links/verify-applinks
- https://developer.android.com/training/app-links/configure-assetlinks
- https://learn.microsoft.com/en-us/linkedin/shared/authentication/authorization-code-flow
