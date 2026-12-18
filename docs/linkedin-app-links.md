# LinkedIn Android App Links — triển khai và nghiệm thu #90

## Hợp đồng callback

Android nhận LinkedIn callback bằng HTTPS App Link, không có custom scheme fallback. MainActivity xử lý onCreate/onNewIntent; LinkedInAuthRedirect kiểm tra URI, phiên chờ và state trước khi đổi mã. Giữ PKCE S256, verifier trong RAM, mã đổi dùng một lần và TTL hiện có. Không đổi core/ hoặc luồng Facebook.

| Mục | Giá trị |
|---|---|
| Package | `com.lttbdd.socialagent` |
| BFF → Android, APP_REDIRECT_URI | `https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback` |
| LinkedIn → BFF, Redirect URL trong Developer Portal | `https://social-agent-linkedin-bff.onrender.com/auth/linkedin/callback` |
| Digital Asset Links | `https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json` |

Không hoán đổi hai callback trong Developer Portal. BFF chỉ dùng đích do người quản trị cấu hình, không nhận redirect tùy ý từ request.

Android đọc được tham số trong query hoặc fragment và giữ kiểm tra state/PKCE ở cả hai dạng. BFF `9c0097d` trong snapshot ngày 16/12 dùng query; đề xuất chuyển tham số sang fragment để giảm dữ liệu đi vào HTTP fallback là cải tiến riêng ở repository BFF, không phải thay đổi đã deploy trong bằng chứng này. Không giữ custom scheme cũ.

## Lưu bằng chứng và trạng thái nghiệm thu

[Bằng chứng ngày 16/12/2026](evidence/linkedin-app-links-2026-12-16.md) ghi rõ APK chung, ảnh Render Live, output ADB và OAuth do người dùng xác nhận. Snapshot này áp dụng cho APK/BFF được ghi nhận, không tự chứng minh commit mới hoặc mọi thiết bị đã nghiệm thu.

Tài liệu này là hướng dẫn lâu dài, không phải xác nhận deployment hiện tại. Ghi trạng thái theo ngày, HEAD/CI, SHA Live, APK và kết quả thiết bị trong PR/Issue #90. Các snapshot dưới `docs/evidence/` là bằng chứng lịch sử theo ngày, không chứng minh cấu hình Render đang Live hoặc bản APK mới.

- Giữ `Refs #90` khi còn tiêu chí chưa nghiệm thu. Chỉ dùng `Closes #90` sau khi nhóm xác nhận đủ tiêu chí của issue.
- Chỉ tích checklist có bằng chứng đúng phạm vi; không dùng CI cũ chứng minh HEAD mới hoặc Emulator chứng minh máy thật.
- Ghi riêng code đã có trên branch, commit đã merge main, commit Render đang Live và OAuth thật. Không suy ra mục sau từ mục trước.
- Người quản lý phải xác nhận Live SHA/env. HTTP 200 hoặc default trong source không thay thế xác nhận này.
- Các mục chưa kiểm tra ghi `NOT RUN` hoặc `chưa xác minh`; AI không xác nhận thay người vận hành/reviewer.

## Phương án APK dùng chung của nhóm

Nhóm chọn một APK đã ký để phân phối cho đợt nghiệm thu #90. Người phụ trách build: **Đặng Hồng Minh**. Artifact và một Emulator đã có bằng chứng trong snapshot ngày 16/12; đường dẫn chia sẻ và việc mọi thiết bị khác đã cài đúng APK vẫn cần được ghi nhận. Không suy ra toàn nhóm đã thử từ kết quả của một Emulator.

1. Build từ commit Android đã được kiểm tra, working tree sạch. Ghi full SHA nguồn và CI đúng commit; không lấy HEAD mới để gán cho APK build từ commit cũ.
2. Đo **SHA-256 file APK** bằng `Get-FileHash`: mọi thành viên phải tải cùng artifact và đối chiếu hash.
3. Đo **SHA-256 chứng chỉ ký chính APK đó** bằng `apksigner verify --verbose --print-certs`; chỉ fingerprint chứng chỉ được đưa vào assetlinks. Không dùng hash file APK thay fingerprint.
4. Phân phối APK qua nơi chia sẻ nội bộ, kèm commit, hash và fingerprint; không chia sẻ keystore, mật khẩu hoặc token.
5. Người nhận dùng `adb install -r` với file APK chung. `gradlew installDebug` trên máy người nhận có thể tạo/cài bản tự ký khác và không chứng minh đã dùng artifact chung.
6. Một APK chung không bao phủ mọi bản tự build từ main. Ai dùng APK tự build có chứng chỉ khác phải đăng ký fingerprint thật và xác minh lại; không thay đổi signingConfigs/khóa ký chung trong #90.

Nếu đổi file APK, cập nhật hash, nguồn commit và bằng chứng tương ứng. APK debug chung không thay thế việc xác minh chứng chỉ release/Play App Signing.

## Xác nhận Render và rollout

### 1. Xác định deployment thực tế trước khi thay đổi

- Chọn service đúng hostname trong bảng hợp đồng. Ghi repository/configured branch ở Settings và full commit SHA, thời điểm của deployment đang **Live** từ Deploys.
- Branch cấu hình và HEAD mới nhất trên GitHub không tự chứng minh commit đang chạy. Nếu deploy mới lỗi, kiểm tra bản còn Live.
- Mở source tại SHA Live: phải có App Links, fallback và assetlinks. Nếu deploy từ feature branch, ghi rõ; không coi BFF main đã chứa thay đổi.
- Kiểm tra APP_REDIRECT_URI có hiệu lực; env vừa Save only có thể chưa được áp dụng. Nếu thay env, deploy và chờ Live trước khi nghiệm thu.
- Giữ nguyên client ID/secret, BFF_PUBLIC_URL và provider callback đang đúng. Không chụp hoặc in các secret để làm bằng chứng.

### 2. Chuẩn bị APK và chứng chỉ

Chốt artifact chung, bổ sung fingerprint thật của APK vào `ANDROID_APP_LINK_SHA256_FINGERPRINTS`, giữ các fingerprint còn dùng. Biến nhận nhiều chứng chỉ cách nhau bằng dấu phẩy hoặc khoảng trắng. Không hardcode fingerprint của một máy vào source.

Lệnh xem cấu hình ký và đo APK tại máy build:

```powershell
.\gradlew.bat :app:signingReport --no-configuration-cache
# Dùng đường dẫn APK chung có thật; apksigner thuộc Android SDK Build Tools.
apksigner verify --verbose --print-certs "DUONG_DAN_APK_CHUNG"
Get-FileHash -Algorithm SHA256 -LiteralPath "DUONG_DAN_APK_CHUNG"
```

Cửa sổ PowerShell mới không giữ các biến đường dẫn của cửa sổ cũ. Kiểm tra file tồn tại trước khi chạy công cụ; `Missing APK` không phải kết luận chữ ký sai.

### 3. Phối hợp theo trạng thái Live

**BFF chưa chuyển sang HTTPS:** chuẩn bị APK App Links và assetlinks, cài/xác minh APK trước khi chuyển callback; người quản lý deploy source/env tương thích trong đợt rollout đã thống nhất. Sau Live, bắt đầu OAuth mới để kiểm tra toàn bộ luồng.

**BFF đã chuyển sang HTTPS:** xác nhận Live SHA/env, hoàn tất chứng chỉ và chuyển các thiết bị còn dùng APK cũ sang APK App Links chung, rồi xác minh domain và chạy OAuth mới. Không đổi về custom scheme chỉ để khớp thứ tự hướng dẫn cũ.

APK cũ chỉ nhận scheme sẽ không nhận callback HTTPS. Nhóm cần chốt phạm vi artifact/chứng chỉ trước merge để tránh các bản tự build chưa đăng ký không đăng nhập được. Nếu đổi branch deploy BFF về main, chỉ deploy khi main đã chứa source tương thích. Nếu source BFF được đổi sang fragment ở đợt sau, thực hiện smoke test mới sau deployment đó; bằng chứng cho BFF `9c0097d` không tự xác nhận phiên bản mới.

### 4. Kiểm tra endpoint không có dữ liệu xác thực

```powershell
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/healthz"
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/.well-known/assetlinks.json"
curl.exe -i "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"
```

Kỳ vọng health ok; assetlinks HTTP 200, đúng package/chứng chỉ; fallback HTTP 200 với no-store/no-referrer/nosniff. Fallback không echo query, không có script/analytics, không đổi token và không chứng minh đăng nhập thành công. Không lưu URL callback thật, kể cả khi tham số ở fragment.

## Kiểm thử trên thiết bị

Chọn thiết bị thử bằng `adb devices -l`. Thiết bị phải có Internet; dùng đúng serial nếu kết nối nhiều thiết bị. Cài đúng APK chung, xác nhận mã băm file khớp trước khi cài.

Trên Android 12+:

```powershell
adb shell pm verify-app-links --re-verify com.lttbdd.socialagent
adb shell pm get-app-links com.lttbdd.socialagent
```

Chờ xác minh bất đồng bộ; domain phải là `verified`. Không ép approved hoặc chỉ bật mở link thủ công thay autoVerify. Kiểm tra URI không có code/state thật:

```powershell
adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "https://social-agent-linkedin-bff.onrender.com/oauth/linkedin/app-callback"
```

Không dùng -p/component để ép app. Thử khi app đang chạy và khi tiến trình chưa chạy: cần mở đúng MainActivity, không chooser. Link không có phiên không được tự kết nối tài khoản; đây chỉ là thử điều hướng.

Bắt đầu OAuth mới từ app → Kênh → Kết nối LinkedIn → Chrome → BFF → app. Cần kết nối hoàn tất sau deployment được ghi nhận. Giữ hạn phiên/state/PKCE; khi deploy làm mất phiên RAM hoặc verifier đã mất thì bắt đầu lại, không phát lại callback cũ.

Ghi thiết bị/model/Android, commit và hash APK, fingerprint, BFF Live SHA, thời điểm và kết quả. Điện thoại vật lý là tiêu chí riêng: không ghi Emulator thành máy thật. Khi ghi ảnh/video, che thông tin tài khoản và không thu token/code/state/verifier.

## Kiểm thử app đăng ký scheme cũ

Dùng app fixture do nhóm kiểm soát, package khác, đăng ký scheme `com.lttbdd.socialagent`, host `oauth`, path `/linkedin/callback`. Activity chỉ hiển thị trang tĩnh, không thu/log URI hoặc dữ liệu xác thực.

1. Cài fixture cùng APK #90. Mở URL mẫu vô hại để kiểm tra fixture hoạt động:

   ```powershell
   adb shell am start -W -a android.intent.action.VIEW -c android.intent.category.BROWSABLE -d "com.lttbdd.socialagent://oauth/linkedin/callback"
   ```

2. Giữ fixture trên thiết bị, xác minh domain của app thật, rồi bắt đầu OAuth mới qua HTTPS. Chỉ Social Agent nhận callback; fixture không mở, không chooser và OAuth hoàn tất.
3. Ghi model/OS, package fixture, artifact thật và kết quả đã lọc bí mật. Chưa có fixture hoặc chưa thực hiện thì ghi NOT RUN; unit test spoof URL không thay thế thử hai APK.

## Checklist xác nhận trong PR

Dùng mẫu dưới đây, tích từng mục sau khi có bằng chứng. Đây không phải kết quả kiểm thử đã thực hiện.

- [ ] HEAD Android đã cập nhật main và CI đúng HEAD xanh.
- [ ] Nhóm đã chốt APK chung, người build, commit nguồn, hash file và chứng chỉ.
- [ ] Người quản lý xác nhận Render Live SHA, URI HTTPS có hiệu lực và chứng chỉ APK trong assetlinks.
- [ ] Thiết bị nghiệm thu dùng đúng APK, domain verified và OAuth mới sau deploy thành công.
- [ ] Máy thật và fixture scheme cũ có bằng chứng theo AC.
- [ ] Chứng chỉ release/Play App Signing được đối chiếu theo phạm vi phát hành của issue.

Máy thật, fixture, release và các phần chưa có bằng chứng giữ trạng thái mở trong issue. Nhóm/reviewer quyết định có chấp nhận merge phần triển khai bằng `Refs #90` trước nghiệm thu đầy đủ hay không; CI xanh không thay hai Approve theo quy định nhóm.

## Nguồn

- [Issue #90](https://github.com/Bthangnguyen/Mobile-Project-/issues/90)
- [PR #142](https://github.com/Bthangnguyen/Mobile-Project-/pull/142)
- https://developer.android.com/training/app-links/verify-applinks
- https://developer.android.com/tools/apksigner
- https://render.com/docs/deploys
- https://render.com/docs/configure-environment-variables
