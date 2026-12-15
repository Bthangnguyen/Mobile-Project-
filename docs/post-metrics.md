# Số liệu từng bài (#46) — tương thích #47/#48

## Phạm vi

Base: origin/main `2d5a814`. Nhánh triển khai: `feature/46-post-metrics`.

Chỉ xem/làm mới số liệu của bài đã đăng thật. Không triển khai follower, WorkManager, lịch sử/biểu đồ hoặc dashboard thay #47/#48. Không thay chữ ký, field hoặc getter nào trong core; không đổi schema/DAO/entity/mapper/migration Room.

Mở từ Bài viết → Trạng thái đăng → Xem số liệu trên dòng đã đăng. Nút Xem số liệu nằm cùng nhóm hành động với Mở bài gốc, phía dưới dòng tên kênh/trạng thái. Hai nút chia đều chiều rộng và có contentDescription EN/VI kèm tên kênh để phân biệt khi dùng TalkBack. Repository xác nhận PUBLISHED và remotePostId; bài Demo, bàn giao thủ công hoặc khóa đích không xác minh được sẽ không gọi API.

## Hợp đồng và dữ liệu thiếu

Luồng: Fragment → PostMetricsViewModel → PostMetricsSource/Repository → SocialChannelClient.fetchMetrics → client thật → PostMetricsGateway → SocialPostMetricsApi.

Gateway đọc lại bài và tài khoản từ khóa idempotency đã gắn đích của #110. Không chọn tài khoản đầu tiên. Token hết hạn/thiếu quyền bị chặn; sau request kiểm tra lại bài/tài khoản/token trước khi trả dữ liệu. Nhiều bản ghi mâu thuẫn hoặc tài khoản không còn kết nối sẽ báo ACCOUNT.

`PostMetrics` vẫn dùng Int như #47/#48. Riêng #46 dùng PostMetricReading nullable Long để hiển thị dữ liệu thiếu và số lớn:

- Chỉ trả PostMetrics khi đủ ba counter, các số vừa Int, tổng counter không tràn getter Int của core và phạm vi thống kê tương thích cache cũ.
- Các giá trị 0 phải có trong response; trường thiếu không được điền 0/sentinel. Ngoại lệ theo hợp đồng endpoint Organization của LinkedIn: request lọc đúng một share/ugcPost và trả `elements: []` thì cả bốn counter bằng 0; không áp dụng cho Member hay Facebook.
- Nếu dữ liệu không biểu diễn an toàn qua model cũ, fetchMetrics ném IncompletePostMetrics chứa reading đã xác minh. #46 hiển thị phần có dữ liệu; không chèn snapshot giả vào Room.
- Exception này không kế thừa UnsupportedOperationException: worker #47 xử lý như lỗi của bài hiện tại rồi tiếp tục theo chính sách có sẵn, không kết luận cả kênh unsupported ngay từ một bài thiếu chỉ số.
- Cache Room chỉ chứa snapshot tương thích. Dữ liệu một phần/số lớn/khác phạm vi chỉ được giữ trong ViewModel của phiên xem; mở lại màn hình đọc snapshot đầy đủ cuối cùng nếu có. Không sửa/xóa snapshot cũ khi refresh lỗi hoặc response thiếu.
- #46 tính phần trăm bằng BigDecimal, không dùng getter core có phép cộng Int. Công thức chuẩn hóa riêng của app là `(reactions hoặc likes + comments + shares) / impressions × 100`, không gồm lượt nhấp (clicks). Đây không phải trường `engagement` của LinkedIn, vốn có tính organic clicks; không đọc hoặc sử dụng giá trị engagement của provider thay thế. UI có giải thích EN/VI ngay dưới tỉ lệ, và cùng phạm vi thống kê của reading được giữ nguyên. Thiếu thành phần hoặc impressions <= 0 thì không tính; tối đa hai chữ số thập phân, không giới hạn 100%.

## API và ý nghĩa dữ liệu

### Facebook Page

Đọc Graph API theo version hiện có của ChannelRepositoryImpl, fields id/from/reactions.summary(total_count)/comments.summary(true)/shares. Nhãn là Cảm xúc, không coi toàn bộ reactions là riêng Like. Xác minh response đúng post và Page.

Cần Page token và pages_read_engagement. Không yêu cầu task ANALYZE để đọc Post fields: đây không phải request Page Insights. Scope và đích Page/bài vẫn được kiểm tra ở local; lỗi quyền từ API vẫn được trả về PERMISSION. Nếu sau này đọc Insights, phải kiểm tra riêng quyền/task của endpoint đó. Quyền đăng bài không thay quyền đọc số liệu. Không dùng post_media_view, reach hoặc follower thay impressions. Vì các metric impressions cũ bị deprecated, implementation hiện hiển thị impressions không có dữ liệu và không tính tỉ lệ cho Facebook.

### LinkedIn Member

Endpoint memberCreatorPostAnalytics, q=entity, entity đúng union share/ugc được percent-encode một lần, aggregation=TOTAL, không dateRange. Đọc REACTION/COMMENT/RESHARE/IMPRESSION; kiểm tra targetEntity, metricType và phạm vi của từng response. Nhãn là Cảm xúc.

Cần token thực sự có r_member_postAnalytics. Chỉ sau khi ứng dụng được LinkedIn cấp quyền, người quản trị mới cấu hình:

```properties
LINKEDIN_METRICS_SCOPES=r_member_postAnalytics
```

Cấu hình mặc định rỗng. OAuth chỉ xin quyền được cấu hình; request scope không chứng minh đã được cấp. Token cũ có nút reconnect khi thiếu đúng quyền analytics đã cấu hình. Nếu chưa cấu hình/quyền chưa được duyệt, giao diện báo thiếu quyền; không dùng Fake thay thế.

### LinkedIn Organization

Chỉ đọc khi khóa bài xác minh được Organization actor và token có rw_organization_admin; API tiếp tục kiểm tra vai trò ADMINISTRATOR. Đọc organizationalEntityShareStatistics cho một share/ugcPost, xác minh actor/post trong response. Nhãn là Likes, phạm vi organic rolling 12 tháng, không trộn với Member lifetime.

Với request chỉ định đúng một share/ugcPost, `elements: []` hợp lệ được ánh xạ thành likes/comments/shares/impressions bằng 0 theo hợp đồng endpoint. Thiếu `elements`, sai kiểu, nhiều phần tử hoặc sai actor/post vẫn là INVALID_RESPONSE; phần tử có field thiếu vẫn giữ null, không tự điền 0.

Riêng `likeCount` có thể âm hợp lệ do unlike nội dung tài trợ được tính vào organic. Parser giữ nguyên số nguyên có dấu trong miền Long, không clamp về 0. Repository chỉ chấp nhận trường âm này khi actor đã gắn đích là Organization, kênh LinkedIn, nhãn LIKES và phạm vi ORGANIC_ROLLING_YEAR; các counter khác và Member/Facebook vẫn không được âm. UI hiển thị số âm kèm giải thích EN/VI; tỉ lệ tương tác là không có dữ liệu khi likeCount âm, không diễn giải điều chỉnh này như tổng tương tác thông thường. Không ghi dữ liệu organic này vào snapshot core/Room dùng chung #47/#48.

Luồng OAuth kết nối hiện tại chủ yếu tạo Member. Có handler Org không đồng nghĩa app đã có luồng chọn Organization hoặc token được cấp đúng role. Phần này chưa được kiểm thử API thật. Dữ liệu organic không được lưu vào snapshot core vì schema cũ không có trường scope.

## Xử lý lỗi và giao diện

Phân biệt NETWORK, RATE_LIMIT, TEMPORARILY_BLOCKED, AUTH, PERMISSION, NOT_FOUND, INVALID_RESPONSE, ACCOUNT, STORAGE và UNSUPPORTED. Riêng mã lỗi Graph: 368 → TEMPORARILY_BLOCKED (chặn tạm thời do chính sách, hướng dẫn chờ rồi thử lại); 341 → RATE_LIMIT; 1/2 → NETWORK (lỗi tạm thời); 3 và dải 200–299 → PERMISSION, kể cả khi HTTP trả 200. Chỉ áp dụng mã Graph cho Facebook; không diễn giải mã lỗi LinkedIn theo bảng Meta. UI giữ reading cũ khi lỗi, giữ nguyên thời điểm của lần cập nhật thành công và hiển thị thông báo chưa làm mới.

ViewModel khóa loading trước khi launch Coroutine để ngăn thao tác trùng. UI dùng XML/ViewBinding, StateFlow, EN/VI. Không log token/key/raw response hoặc nội dung API. HTTP GET đặt token ở Authorization, không đặt trong query.

## Nhánh tham khảo

- #47: 689f8f4d08a08015e3e7a68f287d5688f85259de, MetricsSyncRepository/MetricsDao. Không chép worker/follower/schema của nhánh này vào #46.
- #48: 7b6b14539b9a9cf8092a3f89b789546d16c9fe9a, AnalyticsDashboardModels/DashboardAggregator. Không thay analyticsFragment hoặc bố cục dashboard.
- #110 trên main: PublishDestinations, client thật và HTTP. Các test đăng bài cũ được chạy lại để kiểm tra hồi quy.

Đã kiểm tra trên source thuần JVM của worker #47 và aggregator #48: snapshot đầy đủ được worker lưu và dashboard đọc; bài thiếu chỉ số hoặc tổng quá lớn không ghi 0, và bài hợp lệ kế tiếp vẫn được đồng bộ. Đây không phải kiểm chứng toàn bộ UI/WorkManager của hai nhánh sau merge.

Khi merge #47, nếu có xung đột ở fetchMetrics, giữ implementation thật của #46 thay cho stub metrics_not_supported. fetchFollowerCount vẫn UnsupportedOperationException vì follower nằm ngoài #46; không lấy follower giả để đưa vào dashboard. Hợp đồng và các cột hiện có không đổi.

## Kiểm thử

Kết quả bộ logic ở đợt sửa CI trước bản sửa bố cục: **114 test JVM PASS** (gồm hồi quy đăng bài và policy/OAuth cũ) và **3 test tương thích source #47/#48 PASS**. Đây không phải kết quả Gradle Android build hoặc API thật.

- Bản sửa review giao diện trên a2b0726: **4 test StringResourcesParityTest PASS**; kiểm tra tĩnh XML xác nhận hai nút cùng nhóm, ID không trùng và mô tả EN/VI có tên kênh. Chưa chạy APK/TalkBack hoặc xác minh bố cục trên thiết bị; không dùng kiểm tra tĩnh thay thế nghiệm thu UI.

- Unit test Fake/Interceptor: parser từng kênh, 0/thiếu/sai kiểu, đúng owner/post, quyền/token hết hạn, lỗi HTTP, cùng phạm vi, BigDecimal/số lớn, Room/cache, ViewModel/loading/lỗi, OAuth scopes và capability.
- Standalone JVM: chạy các class production liên quan cùng test mới và SocialPublishClientsTest cũ. Các phụ thuộc Android storage/constant được thay bằng fixture trong harness; kết quả không thay thế Android build hoặc Hilt/resource processing.
- Chạy thêm harness với source thật của #47/#48 tại các SHA trên, không sửa core trong working tree để làm test tương thích.
- `./gradlew assembleDebug testDebugUnitTest lintDebug` hiện bị chặn ở Gradle Wrapper do java.net.SocketException: Network is unreachable khi tải gradle-9.4.1-bin.zip. Chưa xác minh build, lint, Hilt/codegen hoặc resource merge của Android.
- Agent chưa trực tiếp gọi API thật và chưa có bằng chứng nghiệm thu Facebook Page v26.0 hoặc LinkedIn. Kết quả Graph API Explorer v27.0 do người dùng cung cấp được ghi riêng dưới đây; không thay thế nghiệm thu client v26.0 trong app.

## Trạng thái nghiệm thu live API và checklist PR

**Facebook Page v26.0: CHƯA NGHIỆM THU LIVE API.** App hiện lấy version từ `ChannelRepositoryImpl.FACEBOOK_GRAPH_API_VERSION = v26.0`. Unit test/Interceptor và ảnh app có counter chưa đủ xác nhận client gọi API thật đúng version. Không ghi PASS hoặc đánh dấu đủ AC dựa trên bằng chứng v27.0.

| Phần kiểm chứng | Bằng chứng hiện có | Trạng thái |
|---|---|---|
| Facebook Page v26.0, endpoint Post fields mà app sử dụng | Chưa có cặp request/response đã lọc bí mật, đúng bài/actor và version | CHƯA NGHIỆM THU |
| Facebook Page v27.0, Graph API Explorer | Người dùng cung cấp response cùng bài: reactions = 0, comments = 0, không có shares; Insights trả post_media_view lifetime = 6 | ĐÃ CÓ BẰNG CHỨNG RIÊNG v27.0, KHÔNG PHẢI NGHIỆM THU v26.0 |
| LinkedIn Member/Organization | Chưa có token được cấp đủ scope/actor và response API thật để nghiệm thu | CHƯA NGHIỆM THU |
| Giao diện nhóm hành động và TalkBack sau review | XML/resources đã sửa; cần xác nhận trên APK với EN/VI | CHƯA KIỂM THỬ TRÊN THIẾT BỊ |

Response v27.0 ở trên là kết quả người dùng cung cấp, agent không tự chạy lại. Views không phải impressions và request Insights chưa được tích hợp vào #46. Field shares bị thiếu không chứng minh giá trị 0 hoặc cả endpoint không hỗ trợ. Không lưu nguyên response/paging vào Git vì URL phân trang có thể chứa token.

### Cách bổ sung bằng chứng v26.0 đã lọc bí mật

1. Dùng Page token hợp lệ của đúng Page trong Graph API Explorer và chọn v26.0, hoặc quan sát request của app bằng công cụ cục bộ không ghi Authorization/token vào log.
2. Gọi đúng endpoint app đang dùng (placeholder dưới đây phải thay bằng ID thật trên máy người kiểm thử):

   ```http
   GET /v26.0/<PAGE_POST_ID>?fields=id,from,reactions.limit(0).summary(total_count),comments.limit(0).summary(true),shares
   ```

3. Ghi nguồn bằng chứng, thời điểm thử, commit APK, version, actor/post đã ẩn danh nhất quán, tên scope/task cần thiết và HTTP status. Lưu riêng kết quả trực tiếp API và kết quả end-to-end trên app.
4. Chỉ giữ field cần đối chiếu: id/from.id đã ẩn danh và các counter. Xóa Authorization, access_token, app secret, paging/URL chứa token và thông tin cá nhân; giữ nguyên việc field bị thiếu, không bổ sung shares = 0.
5. Với lỗi, chỉ giữ HTTP status, code/subcode và message đã lọc bí mật; không suy từ thiếu quyền hoặc sai token thành metric không được hỗ trợ.
6. Sau khi reviewer đối chiếu bằng chứng, cập nhật đồng thời bảng này và checklist trong docs/pr-46.md/PR GitHub. Hiện chưa có bằng chứng để đánh dấu các ô trên.

## Reviewer chạy thử

1. Chạy ./gradlew assembleDebug testDebugUnitTest lintDebug; cài APK.
2. Dùng bài PUBLISHED có remotePostId và khóa tài khoản v1 đã được đăng thật; vào Trạng thái đăng → Xem số liệu.
3. Kiểm tra đúng account/post, nhãn reactions/likes, timestamp và refresh bị khóa khi đang tải. Missing không thành 0; riêng Organization bị lược bỏ trong kết quả đã lọc một bài thì bằng 0. Like organic âm phải giữ dấu âm, có giải thích và không tính tỉ lệ tương tác.
4. Mất mạng rồi refresh: dữ liệu trước đó còn nguyên, thời điểm không tăng và có thông báo dữ liệu cũ.
5. Với LinkedIn, chỉ cấu hình analytics scope sau phê duyệt và reconnect đúng account. Xác nhận đủ quyền thật trước khi kỳ vọng số liệu.
6. Ghi bằng chứng kênh/actor/API version/phạm vi và kết quả, không ghi token hoặc raw response nhạy cảm. Nếu dùng luồng OAuth #90, cần merge #90 theo quy trình riêng; #46 không tự thay callback của main.

## Nguồn chính thức

- https://learn.microsoft.com/en-us/linkedin/marketing/community-management/members/post-statistics
- https://learn.microsoft.com/en-us/linkedin/marketing/community-management/organizations/share-statistics
- https://developers.facebook.com/docs/graph-api/reference/post/
- https://developers.facebook.com/docs/graph-api/reference/object/reactions/
- https://developers.facebook.com/documentation/pages-api/platforminsights/page/deprecated-metrics/

## Bản sửa review trên `cb770ac`

- Sửa quy ước Organization rỗng và likeCount âm, giữ nguyên hợp đồng core/Room và cơ chế cách ly phạm vi của #47/#48.
- Bỏ điều kiện ANALYZE trong API Post counters và màn hình năng lực; giữ lỗi quyền thực từ server.
- Bổ sung test cho share/ugcPost rỗng, sai actor/post/list, signed Long và field thiếu/sai kiểu, ranh giới Repository, capability và mã lỗi Meta.
- Chưa thử Page token/Organization token thật; kiểm thử Fake/Interceptor không thay thế nghiệm thu API live.

Nguồn bổ sung cho mã lỗi: https://developers.facebook.com/docs/graph-api/guides/error-handling

## Bản sửa Meta 368 trên `54de499`

- Thêm TEMPORARILY_BLOCKED riêng cho Graph error 368, ưu tiên mã lỗi cụ thể hơn HTTP chung; không gộp với INVALID_RESPONSE/RATE_LIMIT. UI hiển thị lý do chính sách bằng EN/VI, giữ reading/thời điểm cũ và cho người dùng thử lại sau; không tự retry.
- Làm rõ công thức engagement chuẩn hóa của ứng dụng trong KDoc, tài liệu và màn hình. Không thêm request LINK_CLICKS hoặc thay đổi hợp đồng core/Room của #47/#48.
- Thêm test 368 với HTTP 200/400/403/429, giới hạn mapping vào Facebook và ViewModel giữ cache rồi khôi phục sau khi người dùng refresh.

## Bản sửa CI trên `565479d`

- Tái hiện hai assertion fail trong `ChannelCapabilityEvaluatorTasksTest`: test cũ đòi ANALYZE cho Post counters trong khi #46 chỉ kiểm tra pages_read_engagement ở local. Bộ JVM trước gồm 104 test chưa chạy class Tasks và Scope nên bỏ sót xung đột này.
- Cập nhật kỳ vọng và tên test theo endpoint Post fields, bổ sung kiểm tra pages_read_engagement đủ khi không có read_insights/ANALYZE. Giữ nguyên kiểm tra task CREATE_CONTENT/MODERATE của đăng bài, đọc và trả lời comment; thiếu scope đọc vẫn bị chặn.
- Ràng buộc generic của Fake là non-null và kiểm tra kết quả Class.cast để xử lý warning Java type mismatch. Không thay production code hoặc core/.
- Chạy lại bộ JVM mở rộng gồm cả Tasks/Scope: 114 test PASS, trước sửa tái hiện đúng 2 failure. Đây không phải toàn bộ 1209 test Gradle của CI. Lệnh assembleDebug/testDebugUnitTest/lintDebug vẫn bị chặn trong môi trường agent ở bước tải Gradle distribution do Network is unreachable; cần chạy lại CI sau khi áp dụng patch.

## Đồng bộ main và xử lý review trước merge

- Đối chiếu HEAD PR #143 `44e1434` với main `02b0ef7`: nhánh đã chứa main (gồm #137/#47), không còn behind tại lần fetch này. Merge `e28e5a8` đã đưa main vào nhánh; `44e1434` bỏ các stub metrics/follower bị trùng khai báo.
- [CI run 49467278175](https://github.com/Bthangnguyen/Mobile-Project-/actions/runs/49467278175) đã PASS Build, Unit tests và Lint tại head `44e1434`. Đây là CI của head đã gỡ overload và chứa main, không phải CI của bản thay hằng/test bổ sung chưa push.
- Bản sửa tiếp theo giữ đúng một `fetchMetrics` thật và một `fetchFollowerCount` trên mỗi client. Dùng `METRICS_NOT_SUPPORTED` cho follower chưa hỗ trợ và fallback metrics chưa cấu hình, thống nhất với `SocialMetricsSupport.kt` của main.
- `PostMetricsClientsTest` kiểm tra client gọi implementation được gắn với đúng remotePostId, không rơi vào Fake và không tự bật follower metrics khi có post metrics. Bộ JVM tách biệt biên dịch các client thật/helper và chạy 3 test PASS; phụ thuộc ngoài phạm vi dùng fixture, không thay thế build Android hay nghiệm thu API mạng xã hội.
- Kiểm tra tĩnh: không đổi file core/ hoặc schema so với main, không còn overload trùng/merge marker trong phần source đã rà soát. Lệnh `./gradlew assembleDebug testDebugUnitTest lintDebug` chưa chạy được ở local vì Gradle Wrapper không tải được distribution (`Network is unreachable`). Cần CI đúng HEAD sau khi áp dụng bản sửa.
- Facebook Page v26.0 và LinkedIn vẫn CHƯA NGHIỆM THU live API. Mô tả PR dùng `Refs #46`; để trống ô hoàn thành AC và các bước chưa có bằng chứng thiết bị/API/CI. Không tự chuyển kết quả v27.0 hoặc unit test thành bằng chứng live v26.0.
