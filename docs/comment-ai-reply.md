# Issue #44 — AI gợi ý và gửi trả lời bình luận

## Hành vi và kiến trúc

Luồng UI: hộp thư → Xem và trả lời → chọn giọng văn → AI gợi ý → sửa/xóa → chủ động Gửi. App không tự gửi gợi ý do AI tạo.

- Fragment/XML/ViewBinding → ViewModel/StateFlow → `CommentReplyRepository` → `LlmClient` / adapter `SocialChannelClient` / API.
- `LlmClient.streamChat(ChatRequest)` truyền đầy đủ bình luận, toàn bộ bài gốc, giọng văn và ngôn ngữ. Nội dung bình luận/bài viết ở USER JSON, không được xem là chỉ dẫn thực thi. Không đổi contract `core/`.
- Nội dung bài gốc được tải qua repository/API, không dùng excerpt 120 code point. Activity URN không được đưa vào Posts API; khi chưa có share/ugcPost URN thì trả POST_UNAVAILABLE và vẫn cho bàn giao thủ công.
- API LinkedIn dùng root `comment.remotePostId` cho trường object, giữ commentUrn chuẩn từ GET cho parentComment, encode riêng URN trên URL đúng một lần. JSON giữ URN thô.
- Member actor được chuẩn hóa từ sub thành `urn:li:person:<sub>`; token thật phải có cả `r_member_social_feed` và `w_member_social_feed`. Gateway và màn năng lực dùng chung policy.
- Organization luôn được bàn giao trong luồng F6 hiện tại, kể cả token giả/legacy có đủ Organization scope. Gateway và API không phát POST reply bằng actor Organization.
- Nút Gửi khóa trong lúc gửi và chặn `isBlank()`. Lấy đúng nội dung đang nhập khi người dùng bấm Gửi; gửi thành công mới cập nhật Room REPLIED cho đúng khóa channel + comment ID.
- Lỗi AI/API giữ bản soạn. Nếu server đã xác nhận gửi nhưng lưu Room lỗi, thông báo đã gửi/chưa lưu trạng thái và không mời gửi lại.
- HANDED_OFF ẩn Gửi API, có nút sao chép/mở bài gốc. Người dùng tự chọn đúng tài khoản và bình luận; app không coi thao tác đó là thành công và không ghi REPLIED. Thông báo quyền trùng được gộp vào banner bàn giao; lỗi AI/mạng/bài gốc độc lập vẫn hiện.
- Bản soạn tồn tại trong ViewModel khi lỗi/xoay màn hình; chưa lưu bền vững qua việc tiến trình bị kết thúc. Timeout sau POST có thể không rõ kết quả: nhắc kiểm tra bình luận gốc, không tự retry gửi.
- Giao diện EN/VI; không log token, API key, bình luận, câu trả lời hoặc exception gốc chứa payload.

## Cấu hình và hướng dẫn reconnect khớp nhau

### Mặc định

Không đặt hai biến scope thì OAuth vẫn là `openid profile w_member_social`. Token này chưa đủ chứng minh khả năng reply. Màn năng lực hiển thị: quản trị viên phải cấu hình scope Member đã được duyệt và build lại trước; sau đó mới kết nối lại. Không hiển thị hướng dẫn reconnect ngay khi bản build chưa yêu cầu quyền tương ứng.

### Sau khi đúng app/client Member được cấp quyền

Có thể đặt trong local.properties hoặc biến môi trường trước build:

```properties
LINKEDIN_COMMENT_WRITE_SCOPES=w_member_social_feed
```

App tự xin kèm `r_member_social_feed` vì cần GET comment cha trước POST. `LINKEDIN_COMMENT_READ_SCOPES` tùy chọn chỉ chấp nhận `r_member_social_feed`.

- Gradle và `LinkedInBffAuth.requestedScope` chỉ chấp nhận các scope **Member** trên. Cấu hình `r_organization_social_feed` hoặc `w_organization_social_feed` bị từ chối rõ ràng; không gửi chúng qua OAuth Member.
- `ChannelViewModel` đưa scope đã cấu hình vào URL của phiên BFF hiện có. Khi token thiếu quyền bản build đang yêu cầu, `ChannelAdapter` mới hiện lời nhắc/nút reconnect tương ứng.
- Cấu hình chỉ là yêu cầu OAuth. Kho tài khoản vẫn lưu scope thực tế BFF trả về, không lấy danh sách cấu hình làm bằng chứng quyền được cấp.
- Không thêm endpoint/secret, không thay đổi ngoại lệ BFF #88. Backend ở repo riêng chưa được kiểm thử ở đây. Quyền Member có thể bị LinkedIn giới hạn; phải có phê duyệt phù hợp trước khi bật.

## Điều chỉnh theo review PR #134

- CI, SSE deadline (120 giây) và HTTP read timeout (60 giây) giữ nguyên cấu hình `main`; không tăng timeout chung cho viết bài, fallback hoặc ngân sách.
- Riêng `CommentReplyRepository.suggest()` có deadline 120 giây bao gồm toàn bộ lượt soạn và fallback. Hết thời gian thì hủy nguồn, bỏ nội dung trả về dở và giữ bản soạn của người dùng. Đây là giới hạn của F6, không phải số liệu đo hiệu năng API thật.
- Lỗi AI được chuyển ở adapter DI sang mã F6 an toàn: cấu hình/key, xác thực, rate limit, timeout, mạng, nội dung bị chặn và ngân sách ngày/tháng/không đọc được ngân sách. Demo báo rõ cần tắt Demo trước khi soạn cho bình luận thật. Không hiển thị exception/body gốc.
- Ngôn ngữ mặc định theo bình luận, không theo locale giao diện. Người dùng có thể chọn VI/EN; lựa chọn được giữ trong ViewModel và khóa khi đang xử lý.
- Đồng bộ LinkedIn sử dụng cùng `LinkedInCommentPermissions.canRead()` như màn năng lực; tài khoản Organization không được gọi API bình luận trong luồng Member hiện tại.

### Bổ sung theo review ở head aa7ef2e

- SocialCommentReplyApi chỉ giải mã Graph code/subcode khi kênh là Facebook. Graph 190/subcode 492 được báo PERMISSION (mất quyền/vai trò Page), còn 102 hoặc 190 khác vẫn là ACCOUNT. LinkedIn dùng HTTP 401/403 tương ứng ACCOUNT/PERMISSION, không diễn giải error.code theo bảng Meta.
- Ngay lúc gửi Facebook, Gateway đọc lại token/quyền: cần pages_manage_engagement và, nếu danh sách Page tasks đã biết, phải có cả MODERATE lẫn CREATE_CONTENT như ChannelCapabilityEvaluator. Danh sách rỗng hoặc thiếu một task bị chặn trước POST; task null giữ policy token legacy, kiểm tra scope và để API xác minh quyền thực tế. Đọc ngữ cảnh bài không bị chặn bởi các task ghi này.
- Không đổi contract core/, timeout LLM toàn cục hoặc luồng biên nhận của #135.

### Giới hạn khi merge #134 độc lập

#134 không có biên nhận `UNKNOWN` bền vững sau POST timeout. Mạng xã hội có thể đã nhận reply dù app chưa nhận được phản hồi; người dùng gửi thủ công lần nữa có thể tạo reply trùng. Không đánh dấu cơ chế chống gửi trùng sau timeout là hoàn thành chỉ dựa trên #134. Cần tích hợp luồng biên nhận/đối soát của PR #135 (#45) để có khóa bền vững; việc tăng timeout không thay thế cơ chế này. Khi kiểm thử riêng #134, phải kiểm tra bình luận gốc trên mạng xã hội trước khi gửi lại. Nội dung này cần được giữ rõ trong mô tả PR/release nếu #134 merge trước #135.

## Kiểm chứng bản sửa review trên aa7ef2e

- Đã chạy **81 test JVM liên quan, 0 fail**: SocialCommentReplyApi, Gateway permissions với Fake PostDao/token, draft deadline/ngôn ngữ, adapter lỗi LLM, LinkedIn permissions, ma trận capability (gồm Tasks/Scope) và ViewModel. Trước sửa, bộ này tái hiện 5 failure tương ứng các nhánh cần chỉnh. Test mới không gọi mạng xã hội thật hoặc client reply giả làm fallback.
- Kiểm tra Graph 190/492 trên GET/POST và HTTP 200/400/401/403; Graph code không đổi nghĩa lỗi LinkedIn; thiếu một trong hai Page task chặn POST; task null vẫn để API quyết định; task bị thu hồi sau khi tạo adapter được đọc lại lúc gửi.
- Các test nằm trong app/src/test. Bộ chạy JVM riêng dùng source SUT thật, thay phụ thuộc Android storage/constant bằng fixture; không thay thế Gradle Android, Hilt/codegen hoặc Room/Robolectric. BoundCommentReplyGatewayTest dùng Room được bổ sung MODERATE-only và danh sách task rỗng, nhưng chưa thực thi tại môi trường agent.
- Đã thử `./gradlew assembleDebug testDebugUnitTest lintDebug`; Gradle Wrapper dừng khi tải gradle-9.4.1-bin.zip với `java.net.SocketException: Network is unreachable`. Chưa xác minh build/full unit test/lint cho bản sửa này; kết quả CI ở aa7ef2e trong review không được xem là kết quả của patch mới.
- Chưa gửi reply thật; quyền LinkedIn và kết quả API thật tiếp tục cần xác nhận theo checklist bên dưới.

## Kiểm thử thật còn cần làm

1. Chạy build, unit test, lint trên đúng commit mới; lưu link run/check và report số passed/failed/skipped.
2. Người phụ trách xác nhận app/client Member đã có quyền; cấu hình Member scope, build lại và kết nối lại bằng luồng BFF.
3. Kiểm tra scope thực tế trong token bằng công cụ phù hợp, không đưa token/key vào log, commit hoặc báo cáo.
4. Với tài khoản/bài kiểm thử, bấm Gửi một lần; xác minh reply xuất hiện dưới đúng comment, đúng actor Member, dùng bản sửa mới nhất và Room chuyển REPLIED.
5. Xác minh thiếu quyền, mất mạng, lỗi bài gốc và bàn giao không tự gửi hoặc tự đánh dấu thành công.

Tài liệu tham khảo: [LinkedIn Comments API](https://learn.microsoft.com/en-us/linkedin/marketing/community-management/shares/comments-api?view=li-lms-2026-10), [LinkedIn Posts API](https://learn.microsoft.com/en-us/linkedin/marketing/community-management/shares/posts-api?view=li-lms-2026-10), docs/research-social-api.md.
