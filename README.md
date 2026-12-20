# Social Agent

Ứng dụng Android dùng **AI Agent để xây dựng kênh mạng xã hội**: nhập một topic, agent viết bài và sinh ảnh
riêng cho từng kênh (Facebook Page, LinkedIn). Người dùng duyệt rồi đăng một lần lên nhiều kênh. App còn
đọc và trả lời comment, và theo dõi tăng trưởng. Người dùng tự dùng API key LLM của mình (BYOK); key chỉ
lưu trên máy.

Đồ án cuối kỳ môn Lập trình thiết bị di động (LTTBDD).

## Tổng quan nhanh

| | |
| --- | --- |
| **Bài toán** | Chủ shop nhỏ và người làm nội dung phải tự viết lại một bài cho từng mạng xã hội, đăng thủ công từng nơi và trả lời comment rải rác ở nhiều kênh. |
| **Sản phẩm** | Một app Android có AI agent: mỗi kênh có một sub-agent viết bài và sinh ảnh riêng, chạy song song; **người dùng luôn duyệt trước khi đăng**; đăng nhiều kênh một lần qua hàng đợi offline có chống đăng trùng; hộp thư comment chung có AI gợi ý trả lời. |
| **An toàn** | Cảnh báo trước khi đăng khi bài có số liệu không nguồn, thông tin cá nhân hoặc nội dung nhạy cảm; khóa API của người dùng lưu mã hóa trên máy; trần ngân sách LLM theo ngày/tháng; tự chuyển nhà cung cấp LLM khi lỗi. |
| **Kết quả** | Hơn 330 commit, 48 pull request đã merge sau review chéo (mỗi PR cần 2 người duyệt); 125 file unit test; CI Android trên GitHub Actions. |
| **Vai trò của tôi** | **Nguyễn Quang Thắng – trưởng nhóm (4 thành viên)**: kiến trúc lõi và hợp đồng `core/`, cơ sở dữ liệu Room, CI, tính năng đăng bài (F5) và cài đặt (F9). |

## Tính năng

| | Tính năng | Trạng thái |
|---|---|---|
| F1 | Kết nối nhiều mạng xã hội (OAuth) | ✅ |
| F2 | AI Agent viết bài + sinh ảnh, chạy song song mỗi kênh | ✅ |
| F3 | Nhập topic + brief | ✅ |
| F4 | Duyệt và chỉnh sửa bài | ✅ |
| F5 | Đăng nhiều kênh, hàng đợi offline, chống đăng trùng | ✅ |
| F6 | Hộp thư comment, AI phân loại và soạn trả lời | 🟡 hộp thư và AI soạn trả lời xong; AI phân loại đang review |
| F7 | Số liệu và dashboard tăng trưởng | 🟡 đang làm (pull request đang mở) |
| F8 | Nhập API key LLM (BYOK), theo dõi chi phí | ✅ |
| F9 | Giao diện VI/EN, dùng được khi offline | ✅ |

Chi tiết yêu cầu: [docs/requirements.md](docs/requirements.md)

## Thành viên

| Thành viên | GitHub | Mảng phụ trách |
|---|---|---|
| Nguyễn Quang Thắng (A) | [@Bthangnguyen](https://github.com/Bthangnguyen) | Core, DB, CI, F5 Đăng bài, F9 Cài đặt |
| Đặng Hồng Minh (B) | [@dhminh678](https://github.com/dhminh678) | F1 Kết nối kênh, client Facebook/LinkedIn, F6 Comment, thu thập số liệu |
| Đặng Quang Sang (C) | [@sangcotdo2407](https://github.com/sangcotdo2407) | F8 BYOK, F2 AI Agent |
| Lưu Đình Quân (D) | [@quaanluuw0210](https://github.com/quaanluuw0210) | UI chung, F3 Nhập topic, F4 Duyệt bài, F7 Dashboard |

## Tech stack

- **Ngôn ngữ / UI:** Kotlin, XML layout + ViewBinding, Material 3
- **Kiến trúc:** MVVM theo [Android app architecture](https://developer.android.com/topic/architecture)
- **Thư viện:** Hilt, Coroutines/Flow, Navigation Component, Room, WorkManager, OkHttp, kotlinx.serialization
- **Build:** Gradle 9.4.1, AGP 9.2.1, Kotlin 2.3, minSdk 26, targetSdk 36

## Cài đặt và chạy

**Yêu cầu:** Android Studio **Panda 4 (2025.3.4)** trở lên, Android SDK 36.

1. Clone repo:
   ```bash
   git clone <repo-url>
   ```
2. Mở thư mục bằng Android Studio và chờ Gradle sync. Android Studio tự tạo `local.properties` trỏ tới SDK.
3. Chọn máy ảo hoặc điện thoại thật rồi bấm **Run ▶**.

Chạy bằng dòng lệnh (dùng JDK đi kèm Android Studio):
```bash
./gradlew assembleDebug
./gradlew testDebugUnitTest
```

Hiện app chạy hoàn toàn bằng dữ liệu giả (`data/fake/`), chưa cần API key hay tài khoản mạng xã hội.

## Cấu trúc dự án

```
app/src/main/java/com/lttbdd/socialagent/
├── core/       hợp đồng chung: model + interface (không tự ý sửa — xem docs/architecture.md)
├── data/       implementation thật và bản giả (fake)
├── di/         Hilt module
└── feature/    màn hình + ViewModel theo từng tính năng
```

Chi tiết: [docs/architecture.md](docs/architecture.md)

## Quy trình làm việc

- Quản lý task trên **GitHub Project**: mỗi ticket có Assignee, Estimate, Milestone.
- Mỗi ticket một branch → PR → **2 thành viên approve** → merge.
- Chi tiết: [docs/git-workflow.md](docs/git-workflow.md)

## Làm việc với AI

Repo có sẵn hướng dẫn cho AI coding agent ở [AGENTS.md](AGENTS.md) (Claude Code đọc qua [CLAUDE.md](CLAUDE.md)).
Gồm kiến trúc, quy ước code, các quy tắc bắt buộc (không sửa hợp đồng `core/`, không hard-code chuỗi,
không làm lộ API key) và quy trình Git.
