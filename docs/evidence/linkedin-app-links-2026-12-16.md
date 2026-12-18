# Bằng chứng App Links #90 — 16/12/2026

## Phạm vi và nguồn

Snapshot áp dụng cho APK Android `766588c` và BFF `9c0097d` bên dưới. Người dùng cung cấp artifact/hash, ảnh Render, output ADB và kết quả OAuth; agent đọc ảnh, đối chiếu transcript/source và kiểm tra endpoint public, không truy cập dashboard Render, không nhận APK để tự băm và không tự chạy OAuth/ADB.

Dữ liệu có cấu trúc: [JSON](linkedin-app-links-2026-12-16.json). Đây là bằng chứng theo thời điểm, không phải kết luận đủ mọi AC hoặc được phép merge.

## APK dùng chung

| Mục | Giá trị |
|---|---|
| Người build | Đặng Hồng Minh |
| Android source full SHA | `766588c730b2c8632dbe3c99c81fd444f88aa08b` |
| APK | `social-agent-90-766588c730b2-debug.apk` |
| SHA-256 file APK, người dùng cung cấp | `7AEB2642C92AAF8E815910ECFB2ACF69071F4862526214B37BD2743F3A29C15E` |
| SHA-256 chứng chỉ | `AA:7C:6B:5D:C2:24:C4:60:6C:0D:19:7B:30:0E:1F:E8:41:3C:05:DD:50:4B:A7:B6:9F:B1:AD:3F:2C:95:25:D9` |
| Chữ ký | Android Debug, apksigner báo Verifies và v2=true theo output người dùng |
| Link phân phối nội bộ | Chưa cung cấp |

Nhóm chọn cùng một artifact đã ký để nghiệm thu, không chia sẻ khóa ký. Người nhận đối chiếu hash file và cài đúng APK. Một Emulator đạt không chứng minh mọi thiết bị đã cài artifact; APK tự build khác chứng chỉ cần đăng ký fingerprint riêng.

[CI 49465343655](https://github.com/Bthangnguyen/Mobile-Project-/actions/runs/49465343655) success tại `766588c`. Không dùng CI hoặc APK này chứng minh bản sau tích hợp main/sửa tài liệu có CI mới hoặc APK mới đã được nghiệm thu.

## BFF Render

| Mục | Giá trị và nguồn |
|---|---|
| Repo / configured branch | `dhminh678/social-agent-linkedin-bff`, `feature/90-linkedin-app-links` — người dùng xác nhận |
| Live full SHA | `9c0097dbe64cd5154bb98024215ebc7bbb7564a0` — người dùng cung cấp; prefix khớp ảnh/source |
| Deployment | Live, **16/12/2026 12:51:45 GMT+07** — ảnh dashboard |
| APP_REDIRECT_URI có hiệu lực | `https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback` — người dùng xác nhận; chưa có ảnh Environment riêng |
| Provider callback | `/auth/linkedin/callback`; giữ cấu hình Portal, không đổi thành App Link |
| BFF main | Không ghi nhận đã merge; source ở branch feature riêng |

![Render Live: source 9c0097d, 16/12/2026 12:51:45 GMT+07](linkedin-app-links/render-live-2026-12-16.webp)

Ảnh chứng minh trạng thái Live, source prefix và thời điểm. Ảnh không hiện branch/full SHA hoặc env; các phần đó giữ nguồn xác nhận của người dùng, không suy ra từ ảnh hoặc HTTP 200.

## Domain và OAuth sau deploy

[Transcript ADB người dùng cung cấp](linkedin-app-links/adb-emulator-2026-12-16.txt):

| Mục | Kết quả |
|---|---|
| Thiết bị | Emulator `emulator-5554` |
| Model | `sdk_gphone64_x86_64` |
| Android / API | `17` / `37` theo getprop được cung cấp |
| Chứng chỉ app đã cài | Khớp fingerprint APK chung |
| Domain | `social-agent-linkedin-bff.onrender.com: verified` |
| OAuth mới sau deploy BFF | **PASS — người dùng xác nhận** |

Không có timestamp OAuth cụ thể hoặc video/ảnh tài khoản mới trong lần cung cấp này; không tự điền thời điểm. Không ghi Emulator thành điện thoại vật lý hoặc xác nhận một người thử được đồng nghĩa toàn nhóm đã thử.

Agent kiểm tra GET không có dữ liệu OAuth tại khoảng **18:29:52 GMT+07 ngày 16/12/2026**:

- `/healthz`: HTTP 200, ok.
- `/.well-known/assetlinks.json`: HTTP 200, relation handle_all_urls, đúng package và chứa chứng chỉ APK chung.
- `/oauth/linkedin/app-callback`: HTTP 200, HTML tĩnh, no-store/no-referrer/nosniff.

Thời điểm/header/JSON trả về được giữ trong snapshot JSON. HTTP public không chứng minh Live SHA/env hoặc thay thế OAuth. BFF `9c0097d` còn trả tham số bằng query; cải tiến fragment chưa được ghi nhận là Live và cần smoke test mới nếu triển khai ở đợt khác.

## Phần còn mở

- Điện thoại Android vật lý: **NOT RUN**.
- App fixture đăng ký scheme cũ: **NOT RUN**.
- Chứng chỉ và nghiệm thu release/Play App Signing: **NOT VERIFIED**.
- CI đúng HEAD sau bản tích hợp main/bản patch mới: **NOT VERIFIED**.
- Link phân phối và kết quả các thiết bị/thành viên khác: **chưa cung cấp**.

PR tiếp tục dùng **Refs #90**, không tích đủ AC hoặc đóng issue. Reviewer/nhóm quyết định phạm vi merge dựa trên bằng chứng, kiểm tra nhánh và quy định Approve; snapshot này không tự cấp phép merge.
