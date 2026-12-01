# Bổ sung mô tả PR #116 sau review #110

Closes #110. Liên quan #124.

## Phạm vi và cách xử lý ảnh LinkedIn

Nhánh `feature/110-publish-social-clients` đã có luồng ảnh LinkedIn ngay trong #110:
khởi tạo Images API, PUT ảnh, kiểm tra trạng thái có giới hạn, rồi gắn image URN và alt text
vào Posts API. Không bỏ ảnh khỏi bản nháp đã được người dùng duyệt để đăng thành bài chữ.
Khi token không được đọc trạng thái ảnh (403), vẫn gửi bài kèm image URN sau khi PUT thành công;
hành vi end-to-end với App thật **chưa xác minh**.

Tất cả body tạo bài và body PUT ảnh đều đánh dấu chỉ gửi một lần; OkHttp không tự thử lại kết nối
hoặc theo redirect. Poll trạng thái ảnh có giới hạn là bước riêng, không gửi lại request tạo bài.

## Quyết định về lỗi chưa rõ kết quả — cần chủ #110 xác nhận

| Giai đoạn | Lỗi | Xử lý hiện tại |
| --- | --- | --- |
| Tạo bài Facebook/LinkedIn | HTTP 429 | `RetryableError(RATE_LIMITED)` với `Retry-After` dạng giây hoặc HTTP-date |
| Tạo bài Facebook/LinkedIn | HTTP 5xx | Ném `IOException`; hàng đợi chờ người dùng xác nhận kết quả |
| Tạo bài Facebook | Graph code 1/2 | Ném `IOException`, kể cả HTTP 400 |
| Upload/kiểm tra ảnh LinkedIn, trước khi tạo bài | 5xx/408/409/429 hoặc timeout | `RetryableError`; chưa tạo bài nên an toàn để hàng đợi thử lại |
| Kết nối chưa gửi được request | DNS/connect/TLS handshake | Giữ nguyên kiểu exception để hàng đợi xử lý |

5xx và Graph 1/2 có thể xảy ra sau khi đã tạo bài. Tự gửi lại POST có nguy cơ đăng trùng;
vì vậy giữ quyết định chờ xác nhận của hàng đợi. Đây **chưa đạt đúng chữ AC ban đầu**
“429 và 5xx trả RetryableError”. Chủ #110 cần xác nhận quyết định và cập nhật AC;
tự đối soát feed thuộc #94, không được tính là đã triển khai bởi PR này.

## Đối chiếu các mục review còn lại

- KDoc `DestinationRequired` đã nêu 0 hoặc ≥2 tài khoản phù hợp/tài khoản không đủ điều kiện,
  không tạo bài hay lên lịch và thứ tự sau bốn kiểm tra hiện có. Thay đổi contract đã nằm
  trên nhánh trước vòng sửa này; vòng sửa này không thay chữ ký hay thêm mã lỗi trong `core/`.
- `readPublishingAccounts` chỉ lấy `CONNECTED`; lỗi đọc kho ở client được đổi thành lỗi lưu trữ
  thử lại được, còn cancellation được truyền tiếp.
- Ảnh chỉ được đọc qua `content://`; `file://` bị từ chối. Timeout connect là 15 giây,
  đọc/ghi là 30 giây. `parseWebUrl()` không còn là thay đổi ngoài phạm vi so với `main`.
- Đã gộp `origin/main` tại `d7cd819` vào nhánh bằng merge commit `021c8e9`.
  Đây là base mới hơn `15caac5` của bản review được cung cấp; lần gộp này không có conflict.
- Gợi ý Graph 368 còn để ngỏ: hiện vẫn dùng `SERVER_ERROR`, chờ `Retry-After` hoặc backoff
  WorkManager với ngưỡng thử chung. Chưa thêm mã chính sách hoặc tự đặt thời gian chờ của Meta.
- Chưa xác minh được trạng thái xác nhận mới nhất trên #124 hoặc ticket đăng trong Demo #73:
  GitHub CLI chưa có đăng nhập, trang PR trả 404 trong phiên trình duyệt hiện tại.

## Kiểm chứng ngày 01/12/2026

Đối chiếu bằng Codex qua đọc source và test hiện tại; không tuyên bố đã chạy Claude Code
hoặc cơ chế gọi skill tự động. Bộ test `SocialPublishClientsTest` có các ca ảnh LinkedIn,
upload lỗi không rơi về bài chữ, token chỉ gửi tới host LinkedIn, lỗi kho, 429/5xx,
Graph 1/2/368 và chống đổi tài khoản giữa các lượt thử. Bổ sung kiểm tra body PUT ảnh chỉ gửi một lần.

- [x] `git diff --check` không phát hiện lỗi khoảng trắng.
- [ ] `./gradlew assembleDebug testDebugUnitTest`: **chưa xác minh**. Wrapper dừng lúc tải
  `gradle-9.4.1-bin.zip` với `java.net.SocketException: Network is unreachable`; chưa chạy tới build/test.
- [ ] CI trên head sau vòng sửa này: **chưa xác minh**. Không dùng CI của `745194f` làm bằng chứng.
- [ ] Manual test Facebook Page và LinkedIn: **chưa thực hiện**.

Trước merge cần thành viên kiểm tra đủ xác nhận trên #124, chủ #110 chốt AC về 5xx,
và CI xanh trên head mới. Không thay review/approve của con người bằng kết quả AI.

## Kiểm tra thực tế còn cần thực hiện

1. Dùng Page thử nghiệm: duyệt rồi đăng chữ + link và ảnh; xác nhận Bearer header được chấp nhận,
   ID đúng và permalink mở đúng bài gốc.
2. Xác nhận BFF trả scope `w_member_social`; duyệt rồi đăng bài LinkedIn có ảnh sinh từ API
   và ảnh template, kiểm tra nội dung/ảnh/alt text, URN và URL bài.
3. Kiểm tra token chỉ có `w_member_social` với GET ảnh trả 403; xác nhận Posts API xử lý
   ảnh sau PUT như mong đợi. Nếu bị từ chối do chưa xử lý xong, ghi bằng chứng để điều chỉnh luồng.
4. Thực hiện đăng bài Demo trong ticket riêng theo #73; ghi số ticket vào PR khi đã tạo.
   Không dùng việc unit test giả lập thành công để xác nhận đã đăng thật.
