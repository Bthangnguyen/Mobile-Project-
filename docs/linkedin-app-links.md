# LinkedIn Android App Links — triển khai và nghiệm thu #90

## Hợp đồng callback

Android nhận LinkedIn callback bằng HTTPS App Link, không có custom scheme fallback. MainActivity xử lý onCreate/onNewIntent; LinkedInAuthRedirect kiểm tra đúng URI và state. Phiên chờ, PKCE S256, code_verifier trong RAM và mã đổi dùng một lần vẫn được giữ nguyên. Không đổi core/ hoặc luồng Facebook.

| Mục | Giá trị |
|---|---|
| Package | `com.lttbdd.socialagent` |
| BFF → Android, APP_REDIRECT_URI | `https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback` |
| LinkedIn → BFF, Redirect URL trong Developer Portal | `https://social-agent-linkedin-bff.onrender.com/auth/linkedin/callback` |
| Digital Asset Links | `https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json` |

Provider callback vẫn là /auth/linkedin/callback. App Link /oauth/linkedin/app-callback là đích BFF chuyển về Android; không hoán đổi hai URL trong Developer Portal.

## Bằng chứng hiện có

Rà soát ngày **10/12/2026 (Asia/Bangkok)**. Snapshot chỉ chứa thông tin công khai: [evidence/linkedin-app-links-2026-12-10.json](evidence/linkedin-app-links-2026-12-10.json).

| Hạng mục | Kết quả | Phạm vi bằng chứng |
|---|---|---|
| Source Android | `fabed56fb2b814d2342bd3adcb9cc102a84e8afe` | Nhánh feature/90-linkedin-app-links, PR #142 có base main tại 2d5a814; không đồng nghĩa PR đã merge |
| Build, Unit tests, Lint | **PASS** | [Android CI run 48004828324](https://github.com/Bthangnguyen/Mobile-Project-/actions/runs/48004828324), đúng head fabed56; cả ba step success |
| CI của lần cập nhật tài liệu này | Chưa chạy | CI ở trên xác minh source Android; chưa có commit/run mới cho phần tài liệu |
| Source BFF | `feature/90-linkedin-app-links`, `9c0097dbe64cd5154bb98024215ebc7bbb7564a0` | [Repository BFF](https://github.com/dhminh678/social-agent-linkedin-bff/tree/feature/90-linkedin-app-links); đang hơn main 72d2f59 hai commit, không behind; chưa merge vào main |
| BFF npm test | **48 PASS, 0 fail, 0 skipped** | Chạy local trên source 9c0097d bằng Fake LinkedIn/local HTTP; không phải OAuth thật hoặc CI BFF |
| Assetlinks public | **HTTP 200** | Đúng package, relation handle_all_urls và một fingerprint bên dưới; không redirect |
| App Link fallback public | **HTTP 200** | HTML, no-store, no-referrer, nosniff và CSP; không phải bằng chứng đổi token/OAuth thành công |
| Health public | **HTTP 200**, ok | /healthz; không chứng minh SHA/env đang Live |
| Emulator | **Người dùng đã xác nhận** | Build/cài APK, domain verified, Chrome chuyển về MainActivity, tài khoản kết nối và đăng bài LinkedIn thật thành công ở lần thử trước |
| Render Live SHA và APP_REDIRECT_URI thực tế | **CHƯA XÁC NHẬN** | Cần người quản lý kiểm tra dashboard; default trong source hoặc HTTP 200 không chứng minh env production |
| OAuth sau deployment BFF mới nhất | **CHƯA XÁC NHẬN** | Không dùng kết quả Emulator trước đó thay cho lần smoke test sau deploy |
| Máy Android vật lý, app kiểm thử scheme cũ | **CHƯA NGHIỆM THU** | Kế hoạch và tiêu chí bên dưới |
| Fingerprint mọi APK thành viên, release/Play App Signing | **CHƯA XÁC NHẬN ĐẦY ĐỦ** | Chưa có danh sách APK/chứng chỉ được nhóm chốt |

Bằng chứng source BFF được đối chiếu trên nhánh #90; trạng thái source, endpoint công khai và deployment production được ghi riêng, không suy ra lẫn nhau.

## Đồng bộ Render và chứng chỉ trước khi merge

1. Chọn đúng service, ghi branch và SHA **đang Live** từ deployment thành công. Source Live phải chứa thay đổi App Links #90; source có trên nhánh BFF chưa chứng minh đã deploy. Nếu deploy nhánh #90 trực tiếp thì ghi rõ, không gọi đó là đã merge main.
2. Kiểm tra env production:

   ```text
   APP_REDIRECT_URI=https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback
   ```

   Giữ nguyên client ID/secret và BFF_PUBLIC_URL đang hoạt động. Provider callback trên LinkedIn Portal vẫn là URL /auth/linkedin/callback trong bảng hợp đồng.
3. Đối chiếu ANDROID_APP_LINK_SHA256_FINGERPRINTS với **chứng chỉ ký từng APK nhóm sẽ dùng**. Biến nhận nhiều fingerprint thật, phân cách dấu phẩy hoặc khoảng trắng; giữ fingerprint còn sử dụng. SHA-256 là dấu vân tay chứng chỉ, không phải bí mật/keystore.
4. Với APK do thành viên tự build, lấy đúng variant:

   ```powershell
   .\gradlew.bat signingReport
   ```

   Chỉ ghi variant, SHA-256 và tên người xác nhận. Nếu mọi người cài cùng một APK đã ký thì có thể dùng cùng fingerprint; nếu tự build bằng khóa debug riêng thì cần đối chiếu từng khóa. Không mặc định một fingerprint hiện tại bao phủ cả nhóm.
5. Nếu phải thay env/source BFF, phối hợp thời điểm deploy với APK mới, đợi service Live rồi kiểm tra public endpoints và OAuth mới. Phiên OAuth trong RAM mất khi BFF restart: bắt đầu lại phiên sau deploy.
6. Trước khi merge Android vào main, nhóm xác nhận APK của những người sẽ dùng đã được cài và domain verified; thực hiện ít nhất một OAuth smoke test mới sau deployment BFF cần nghiệm thu. Nhóm chưa xác nhận các mục này thì trạng thái rollout còn mở.

Fingerprint đang có trên endpoint công khai:

```text
AA:7C:6B:5D:C2:24:C4:60:6C:0D:19:7B:30:0E:1F:E8:41:3C:05:DD:50:4B:A7:B6:9F:B1:AD:3F:2C:95:25:D9
```

Giá trị này trùng fingerprint APK debug đã được người dùng cung cấp trước đây. Chưa có bằng chứng đây là chứng chỉ release/Play App Signing hoặc chứng chỉ debug của mọi thành viên.

| APK/chứng chỉ cần đối chiếu | Hiện trạng | Người quản lý cần ghi thêm |
|---|---|---|
| APK debug đã kiểm tra trên Emulator | Fingerprint nêu trên có trong assetlinks | Tên người xác nhận và APK/variant cụ thể |
| Các APK debug khác của nhóm | Chưa có danh sách | Thành viên, variant, SHA-256, đã có trên endpoint, kết quả verified |
| Release/Play App Signing | Chưa có chứng chỉ đã đối chiếu | Chứng chỉ ký APK phát hành; với Play dùng App signing certificate |

### Kiểm tra endpoint sau deployment

```powershell
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/healthz"
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json"
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"
```

Dùng URL không có query xác thực. Kỳ vọng health ok, assetlinks JSON/package/fingerprint đúng và fallback HTML HTTP 200 với no-store/no-referrer/nosniff. Không đưa URL callback có exchange_code/state thật vào báo cáo hoặc access log. Không suy ra APP_REDIRECT_URI/SHA Live từ việc ba endpoint trả 200.

### Tránh gãy đăng nhập khi rollout

APK cũ chỉ nhận custom scheme sẽ không nhận được callback HTTPS mới. Vì vậy, đối chiếu **source BFF + env + assetlinks + APK** như một đợt triển khai có phối hợp. Nếu Render đã chuyển HTTPS, các thành viên còn APK cũ cần chuyển sang APK App Links đã verified.

Nếu smoke test lỗi, tạm dừng rollout/merge và kiểm tra sai chứng chỉ, APK hoặc env trước. BFF #90 từ chối cấu hình redirect bằng scheme cũ; không sửa env đơn lẻ về scheme cũ, không thêm fallback vào APK mới và không bỏ kiểm tra URI/state/PKCE. Quyết định rollback phải do người phụ trách chọn một bộ source/env/APK đã biết tương thích.

## Kế hoạch nghiệm thu trên máy thật

Nhóm điền **người chạy, lịch chạy và nơi lưu bằng chứng** vào PR trước khi chốt kế hoạch. Các bước dưới đây là kế hoạch, chưa được đánh dấu PASS.

1. Chọn điện thoại Android vật lý, ưu tiên Android 12+ để dùng các lệnh verify bên dưới. Ghi model/OS/trình duyệt, commit APK và SHA-256 chứng chỉ. Cài APK có chữ ký phù hợp; không xóa dữ liệu app chỉ để tạo lại bằng chứng.
2. Đối chiếu assetlinks, rồi xác minh:

   ```powershell
   adb shell pm verify-app-links --re-verify com.lttbdd.socialagent
   adb shell pm get-app-links com.lttbdd.socialagent
   ```

   Đợi hệ thống kiểm tra; cần thấy domain social-agent-linkedin-bff.onrender.com là **verified**. Bật mở link bằng tay hoặc ép approved không được xem là bằng chứng autoVerify.
3. Mở link không có code/state thật:

   ```powershell
   adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"
   ```

   Không thêm -p/component để ép app. Kỳ vọng mở MainActivity, không hiện hộp chọn app và không tự kết nối tài khoản từ link không có phiên. Thử cả app đang mở và cold start.
4. Bắt đầu phiên mới từ app → Kênh → Kết nối LinkedIn → trình duyệt → BFF → app. Kỳ vọng callback HTTPS mở đúng app và tài khoản Đã kết nối. Đây mới là kiểm thử OAuth trọn luồng, không thay bằng lệnh ADB.
5. Thử hủy đăng nhập, callback không hợp lệ và callback lặp theo fixture/unit test. Nếu tiến trình bị kết thúc làm mất verifier RAM, app phải yêu cầu đăng nhập lại; cold start bằng link trống không chứng minh khôi phục phiên OAuth đã mất.
6. Lưu ảnh/video mở app, verified và trạng thái kết nối; che thông tin tài khoản, không ghi token/code/state/verifier hoặc URL callback thật.

## Kế hoạch thử app kiểm thử đăng ký scheme cũ

Chỉ dùng APK kiểm thử do nhóm kiểm soát trên thiết bị thử. App có package khác, đăng ký scheme com.lttbdd.socialagent, host oauth, path /linkedin/callback; Activity chỉ hiển thị trang kiểm thử tĩnh, không thu thập/log URI, code hoặc token.

1. Cài đồng thời APK thật #90 và APK kiểm thử. Mở URI cũ không có query để xác nhận fixture đã đăng ký đúng:

   ```powershell
   adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "com.lttbdd.socialagent://oauth/linkedin/callback"
   ```

2. Xác minh domain của app thật rồi chạy lại OAuth mới qua HTTPS App Link. Kỳ vọng chỉ app thật nhận callback, không có hộp chọn app kiểm thử; APK kiểm thử không mở trong luồng OAuth mới.
3. Ghi model/OS, package fixture, commit APK thật và kết quả; không lưu dữ liệu xác thực. Gỡ APK kiểm thử sau khi hoàn tất.

Đã viết unit test spoof URL không đồng nghĩa đã chạy thử nghiệm hai APK trên điện thoại thật.

## Điều kiện đóng Issue #90

- CI source Android đã PASS; CI cho commit tài liệu mới vẫn phải được theo dõi riêng.
- Người quản lý xác nhận Render Live SHA/env và chứng chỉ APK cần dùng; smoke test OAuth sau deploy thành công.
- Điện thoại thật autoVerify thành verified, App Link mở đúng app không chooser và OAuth chạy trọn luồng.
- Thử app kiểm thử scheme cũ đã có bằng chứng; debug/release fingerprint được đối chiếu theo phạm vi phát hành.
- Không còn custom scheme trong luồng mới và không đổi hợp đồng core/.

Hiện còn các mục production/máy thật/chứng chỉ chưa xác nhận. Mô tả PR dùng **Related to #90**, chưa dùng Closes #90 hoặc đánh dấu đáp ứng đủ AC.

## Nguồn

- [Issue #90](https://github.com/Bthangnguyen/Mobile-Project-/issues/90)
- [PR #142](https://github.com/Bthangnguyen/Mobile-Project-/pull/142)
- https://developer.android.com/training/app-links/verify-applinks
- https://developer.android.com/training/app-links/configure-assetlinks
- https://render.com/docs/deploys
- https://render.com/docs/configure-environment-variables
