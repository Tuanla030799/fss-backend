# Triển khai: Heroku + MongoDB Atlas + Cloudflare R2

Tài liệu này mô tả cách đưa backend lên Heroku với MongoDB bên ngoài Heroku (Atlas) và ảnh trên Cloudflare R2,
cách chuyển dữ liệu PostgreSQL/ảnh cũ, cách rollback và các giới hạn còn lại.

> Các thông tin về giá/giới hạn gói dịch vụ thay đổi theo thời gian — kiểm tra lại trang chính thức của Heroku,
> MongoDB Atlas và Cloudflare trước khi chọn gói.

## 1. Kiến trúc

```
Frontend ──HTTPS──> Heroku web dyno (Spring Boot, 512 MB)
                      ├── MongoDB Atlas (replica set, transaction)   metadata + dữ liệu nghiệp vụ
                      └── Cloudflare R2 (S3 API, credentials ở backend)  ảnh: files/<yyyy>/<MM>/<dd>/<uuid>-<tên>.<ext>
Trình duyệt ──HTTPS──> R2 custom domain (https://img.example.com/files/...)   tải ảnh trực tiếp, không qua dyno
```

### Mô hình dữ liệu MongoDB
| Collection | Ghi chú |
|---|---|
| `admin_users`, `refresh_tokens` (TTL theo `expiresAt`), `customers` | `emailKey` lower-case cho unique không phân biệt hoa thường |
| `categories`, `brands`, `sizes`, `colors` | soft delete bằng `deleted` + `deletedAt` |
| `products` | ảnh gallery nhúng trong `images[]`; `htmlFilePaths[]` = ảnh dùng trong `descriptionHtml` |
| `product_variants`, `skus` | collection riêng: sửa từng cái, tham chiếu từ đơn hàng, trừ tồn kho nguyên tử |
| `orders` | `items[]` và `statusHistory[]` nhúng; tiền là Decimal128 scale 2 |
| `coupons` | `usedCount` chỉ tăng bằng `$inc` có điều kiện `usedCount < usageLimit` |
| `collections` (`products[]` nhúng), `blog_posts`, `landing_banners` | `htmlFilePaths[]` cho HTML |
| `files` | chỉ metadata: `path`, `objectKey`, `storageProvider`, `status`, kích thước, lịch sử dọn dẹp |

- `_id` giữ nguyên UUID (BSON binary subtype 4, `uuid-representation=standard`), nên `id`/`fileId` trả về frontend không đổi.
- Unique của PostgreSQL (`WHERE deleted_at IS NULL`) được thay bằng unique index partial `{deleted: false}`
  (slug, skuCode, email, phone, coupon code, size/màu). Service vẫn kiểm tra trước để trả đúng thông báo lỗi cũ;
  index là lớp bảo vệ khi có request đồng thời (trả `400 Duplicate value already exists`).
- Index được tạo khi app khởi động (`createIndex` idempotent, không phải migration dữ liệu).

### Đơn hàng, tồn kho, coupon
`POST /api/orders` chạy trong **một MongoDB transaction** (`MongoTransactionManager`, cần replica set):
1. Đọc SKU/sản phẩm, tính tiền bằng `BigDecimal` (scale 2).
2. Mỗi SKU: `updateOne({_id, deleted:false, status:'ACTIVE', stock: {$gte: qty}}, {$inc: {stock: -qty}})`.
   Không khớp ⇒ lỗi “Not enough stock” ⇒ **abort toàn bộ** (không trừ kho SKU nào, không tạo đơn, không dùng coupon).
3. Coupon: `$inc usedCount` chỉ khi `usageLimit` null hoặc `usedCount < usageLimit`.
4. Ghi đơn cùng `items[]` và lịch sử trạng thái đầu tiên.

Hai đơn cùng SKU chạy đồng thời gây *write conflict* (`TransientTransactionError`); `MongoTransactionRunner` chạy lại
cả transaction (tối đa 10 lần, có backoff). Hết lượt thử ⇒ `409`. Test tích hợp xác nhận: 20 request tranh 5 sản phẩm ⇒
đúng 5 đơn, tồn kho 0; coupon giới hạn 3 với 12 request ⇒ đúng 3 lần dùng.

### Vòng đời file
```
UPLOADING ──(đã lưu object)──> INACTIVE <──(gắn vào bản ghi / bỏ gắn)──> ACTIVE
     │ (upload chết giữa chừng, >1h)        │ (không dùng quá TTL, mặc định 24h)
     └────────────────────> DELETING ──(xóa object thành công)──> xóa metadata
```
- Upload: kiểm tra & xử lý ảnh → **ghi metadata `UPLOADING` trước** → `PutObject` lên R2 → đổi sang `INACTIVE`.
  R2 lỗi ⇒ xóa metadata, trả `503`. MongoDB lỗi sau khi upload ⇒ xóa object (bù trừ); nếu bù trừ cũng lỗi, bản ghi
  `UPLOADING` cũ được job dọn dẹp xử lý sau ⇒ không có object R2 “mồ côi” không được theo dõi.
- Gắn file vào sản phẩm/bài viết…: cập nhật nguyên tử `status ∈ {INACTIVE, ACTIVE} → ACTIVE`; file đang `DELETING`
  hoặc `UPLOADING` không gắn được (báo “please re-upload”).
- Bỏ gắn: chỉ chuyển `INACTIVE` khi không còn tham chiếu sống nào (ảnh gallery, variant, logo/size guide brand,
  banner, cover blog, ảnh collection, ảnh trong HTML qua `htmlFilePaths`). Một file nhiều tham chiếu vẫn `ACTIVE`.
- Dọn dẹp (mỗi 5 phút, mọi dyno đều chạy được): mỗi file được **claim nguyên tử** (`findAndModify` → `DELETING` +
  `leaseUntil`), kiểm tra lại tham chiếu (cả bản ghi đã soft delete, như SQL cũ), xóa object R2 (idempotent), rồi mới
  xóa metadata. Xóa R2 lỗi ⇒ giữ metadata `DELETING`, tăng `deleteAttempts`, thử lại theo backoff (2, 4, 8… phút, tối đa
  24h). Dyno chết giữa chừng ⇒ lease hết hạn, dyno khác tiếp tục.
- TTL file không dùng: `APP_FILE_CLEANUP_INACTIVE_TTL` (mặc định 24h, bản cũ là 10 phút tính từ lúc tạo) — tính từ lần
  đổi trạng thái gần nhất, nên ảnh vừa upload trong lúc soạn bài/sản phẩm không bị xóa.

### Xử lý ảnh (512 MB)
- Nhận diện định dạng bằng magic bytes (JPEG, PNG, GIF, WebP), không tin MIME/đuôi file. HEIC/HEIF/AVIF (iPhone) bị từ
  chối với thông báo rõ ràng (chưa có decoder Java thuần đáng tin cậy, không dùng thư viện native). File không phải ảnh bị từ chối.
- Đọc kích thước từ header, từ chối nếu vượt `APP_IMAGE_MAX_PIXELS` **trước khi decode**.
- Ảnh lớn được decode với *source subsampling* (raster gần kích thước đích thay vì toàn bộ 24–40 MP), resize giữ tỉ lệ,
  không phóng to, tối đa 1600×1600, xoay theo EXIF orientation, ghi lại **không kèm metadata** (EXIF/GPS bị loại bỏ).
  JPEG chất lượng `APP_IMAGE_JPEG_QUALITY` (0.85), PNG giữ trong suốt, WebP → PNG (có alpha) hoặc JPEG. GIF giữ nguyên
  (để không mất animation). Không ép dung lượng cố định.
- Semaphore giới hạn số ảnh xử lý đồng thời (`APP_IMAGE_MAX_CONCURRENT`, mặc định 2); quá 20 giây chờ ⇒ `503`.
- Thư viện: JDK ImageIO + TwelveMonkeys (JPEG CMYK/WebP) + metadata-extractor — đều thuần Java, không cần buildpack native.

### Bộ nhớ JVM trên dyno 512 MB
Procfile:
```
MALLOC_ARENA_MAX=2 java -Xmx${JVM_MAX_HEAP:-200m} -Xss512k -XX:+UseSerialGC -XX:MaxMetaspaceSize=128m
  -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=64m -XX:+ExitOnOutOfMemoryError ...
```
- Heap 200 MB (Heroku mặc định 300 MB cho Basic/Standard-1X): để chừa ~300 MB cho metaspace (~65 MB), code cache,
  thread stack, symbol/GC/native buffer của MongoDB driver/AWS SDK và glibc.
- SerialGC: ít overhead bộ nhớ nhất cho dyno ít CPU. `MALLOC_ARENA_MAX=2` hạn chế phân mảnh malloc.
- Tomcat tối đa 32 thread, MongoDB pool đặt trong URI (`maxPoolSize=10`).
- `ExitOnOutOfMemoryError`: hết heap thì dyno restart sạch thay vì chạy ở trạng thái hỏng.

**Đo trong container của phiên phát triển này (không phải Heroku):** app khởi động ~5 s, RSS sau khởi động ~290 MB;
upload liên tục ảnh JPEG 24 MP (6000×4000) với 1/2/4/8 request đồng thời ⇒ RSS đỉnh ~435 MB (NMT committed ~390 MB),
không OOM, mỗi ảnh ~5–7 s CPU. Với heap 256 MB đỉnh lên ~490 MB — quá sát 512 MB nên mặc định giảm xuống 200 MB.

**Cần đo lại trên Heroku** (CPU/bộ nhớ dyno khác container test):
```bash
heroku labs:enable log-runtime-metrics   # log memory_rss, memory_quota mỗi ~20 s
heroku logs --tail | grep -E "memory_|R14|R15|H12"
# Tạm thời để xem chi tiết native memory:
heroku config:set JAVA_OPTS="-XX:NativeMemoryTracking=summary"
heroku ps:exec --dyno=web.1    # rồi: jcmd $(pgrep java) VM.native_memory summary
```
Nếu thấy R14 (vượt quota): giảm `JVM_MAX_HEAP` (180m), `APP_IMAGE_MAX_CONCURRENT=1`, hoặc `APP_IMAGE_MAX_PIXELS`.
Nếu thấy H12 (request > 30 s) khi nhiều người upload cùng lúc: giảm số request upload song song phía frontend.

## 2. Tạo MongoDB Atlas
1. Tạo project và cluster (gói Free/Flex cho thử nghiệm; production nên dùng gói có backup tự động). Mọi cluster
   Atlas đều là replica set nên hỗ trợ transaction.
2. **Database Access:** tạo user riêng cho app với quyền `readWrite` trên database `fss`. Mật khẩu dài, ngẫu nhiên.
3. **Network Access:** dyno Heroku không có IP cố định. Lựa chọn: cho phép `0.0.0.0/0` (bắt buộc dùng mật khẩu mạnh,
   TLS luôn bật với `mongodb+srv`), hoặc dùng add-on IP tĩnh/Private Space nếu cần allowlist IP.
4. **Connect → Drivers:** lấy URI dạng
   `mongodb+srv://<user>:<password>@<cluster>/fss?retryWrites=true&w=majority&maxPoolSize=10`
   (URL-encode ký tự đặc biệt trong mật khẩu).
5. Nếu sẽ chuyển dữ liệu cũ: **chưa** khởi động API lên database này trước khi chạy `migrate-db` (hoặc đặt
   `APP_SEED_MASTER_DATA=false`), vì API sẽ seed bảng màu/size làm trùng khóa với dữ liệu chuyển sang.

## 3. Tạo Cloudflare R2
1. Cloudflare Dashboard → R2 → **Create bucket** (ví dụ `fss-images`), location tự động.
2. **Domain public:** bucket → Settings → *Custom Domains* → gắn `img.<domain-của-bạn>` (domain phải ở Cloudflare).
   `r2.dev` chỉ nên dùng thử (bị giới hạn tốc độ). Đây là `R2_PUBLIC_BASE_URL` (ví dụ `https://img.example.com`).
   Ảnh được phục vụ tại `https://img.example.com/files/<path>` và có `Cache-Control: public, max-age=31536000, immutable`.
3. **API token:** R2 → *Manage R2 API Tokens* → Create → quyền **Object Read & Write**, giới hạn đúng bucket.
   Ghi lại Access Key ID và Secret Access Key (chỉ hiện một lần) → `R2_ACCESS_KEY_ID`, `R2_SECRET_ACCESS_KEY`.
4. Endpoint S3: `https://<ACCOUNT_ID>.r2.cloudflarestorage.com` → `R2_ENDPOINT`.
5. Không cần CORS trên bucket cho thẻ `<img>`; chỉ cần nếu frontend `fetch()`/vẽ canvas từ ảnh.
6. Credentials R2 chỉ đặt trên Heroku. Frontend chỉ nhận URL public, không bao giờ nhận key.

Ghi chú kỹ thuật: client dùng AWS SDK for Java v2 với `region=auto`, path-style, tắt `aws-chunked` encoding, chỉ gửi
checksum khi bắt buộc (các SDK mới mặc định gửi CRC mà R2 có thể không hỗ trợ đầy đủ). Test tự động chỉ kiểm tra định
dạng request với S3 giả lập; hãy smoke test với bucket thật sau khi cấu hình (mục 5).

## 4. Heroku
Chọn region: Common Runtime của Heroku chỉ có `us` (Virginia) và `eu` (Ireland); các region châu Á (Tokyo, Singapore…)
chỉ có ở Private Spaces (gói Enterprise, chi phí cao). Từ Việt Nam độ trễ tới cả hai đều khoảng 200–300 ms; đặt app
`--region eu` và Atlas cùng chỗ (AWS `eu-west-1`, Ireland) để app ↔ DB < 5 ms. Ảnh đi qua Cloudflare (gần người dùng)
nên không bị ảnh hưởng. Đo thực tế trước khi chốt: `curl -o /dev/null -w "%{time_connect}\n" https://<app>.herokuapp.com/api/health`.

```bash
heroku login
heroku create <app-name> --region eu # region không đổi được sau khi tạo
heroku stack                        # dùng stack hiện hành mặc định
heroku buildpacks:set heroku/gradle # Heroku tự nhận Gradle; lệnh này để chắc chắn

heroku config:set \
  SPRING_PROFILES_ACTIVE=heroku \
  MONGODB_URI='mongodb+srv://...' \
  APP_JWT_SECRET="$(openssl rand -base64 64 | tr -d '\n')" \
  APP_CORS_ALLOWED_ORIGINS='https://example.com,https://www.example.com' \
  STORAGE_PROVIDER=r2 \
  R2_ENDPOINT='https://<account-id>.r2.cloudflarestorage.com' \
  R2_BUCKET='fss-images' \
  R2_ACCESS_KEY_ID='...' R2_SECRET_ACCESS_KEY='...' \
  R2_PUBLIC_BASE_URL='https://img.example.com' \
  APP_CONTENT_ALLOWED_IMAGE_HOSTS='example.com,www.example.com'
# Chỉ khi database mới, không chuyển dữ liệu cũ:
heroku config:set APP_BOOTSTRAP_ADMIN_EMAIL=admin@example.com APP_BOOTSTRAP_ADMIN_PASSWORD='<>=12 ký tự>'

git push heroku dev_02:main         # build: ./gradlew stage (Java 21 theo system.properties)
heroku ps:scale web=1:basic         # Basic/Standard-1X = 512 MB (Eco ngủ khi không có request)
```
Kiểm tra:
```bash
curl https://<app>.herokuapp.com/api/health          # {"status":"ok"}
curl https://<app>.herokuapp.com/actuator/health     # {"status":"UP"} (không lộ chi tiết)
heroku logs --tail                                   # log ra stdout, có dòng "MongoDB connected replicaSet=..."
heroku releases                                      # danh sách bản deploy
```
Profile `heroku` tự chặn: thiếu `MONGODB_URI`/`APP_JWT_SECRET`/`APP_CORS_ALLOWED_ORIGINS`, JWT secret mặc định hoặc
< 64 ký tự, `STORAGE_PROVIDER=local`, CORS `*`, MongoDB standalone (không transaction). Đăng ký admin công khai bị tắt.
Ứng dụng không chạy migration dữ liệu khi boot (chỉ tạo index và seed master data khi collection rỗng).

### Thông báo Telegram (tuỳ chọn)
Backend báo vào một nhóm Telegram khi có **đơn hàng mới**, khi có người **tải bản sao lưu** và khi có **lỗi** (mọi dòng
log mức `ERROR`). Tắt khi thiếu `TELEGRAM_BOT_TOKEN` hoặc `TELEGRAM_CHAT_ID`.

1. Trong Telegram, nhắn [@BotFather](https://t.me/BotFather) lệnh `/newbot` để tạo bot và nhận token. Dùng một bot riêng
   cho việc này; token là bí mật, không commit, không gửi cho người khác.
2. Tạo nhóm nhận thông báo và thêm bot vào nhóm (không cần cho bot làm quản trị viên).
3. Chạy `python3 scripts/telegram-setup.py`: dán token (nhập ẩn), script tìm mã nhóm, gửi một tin thử vào nhóm rồi hỏi có
   lưu hai biến lên Heroku không (app khởi động lại một lần).

- Tin được gửi nền, sau khi đơn đã lưu xong: Telegram chậm hay lỗi không ảnh hưởng việc đặt hàng. Gửi hỏng thì thử lại
  tối đa 3 lần rồi bỏ, ghi một dòng `WARN` (`Telegram notification not delivered: ...`).
- Cùng một lỗi chỉ báo một lần mỗi 10 phút (tin sau ghi số lần lặp lại), tất cả lỗi tối đa 20 tin mỗi giờ. Khách ngắt
  kết nối giữa chừng không tính là lỗi.
- Mỗi lượt tải bản sao lưu ở trang quản trị (database hoặc ảnh) báo một tin gồm tài khoản, thời gian và địa chỉ IP. Thấy
  một lượt tải không phải của người trong shop thì đổi mật khẩu tài khoản đó ngay: file database chứa toàn bộ thông tin
  khách hàng.
- Ai ở trong nhóm cũng đọc được tên, số điện thoại và địa chỉ của khách: chỉ thêm người cần biết.
- Khi app sập hẳn hoặc không khởi động được thì không còn gì để gửi tin. Muốn biết cả trường hợp đó, dùng thêm một dịch vụ
  theo dõi bên ngoài gọi `GET /api/health` (ví dụ UptimeRobot).
- Đổi nhóm: chạy lại script. Nếu Telegram nâng nhóm thành supergroup, mã nhóm đổi; backend tự dùng mã mới đến lần khởi
  động lại và ghi `WARN` kèm giá trị cần đặt cho `TELEGRAM_CHAT_ID`.

### Tự sao lưu lên Google Drive (tuỳ chọn)
Backend tự chép bản sao lưu lên Google Drive của chủ shop. Tắt khi thiếu một trong ba biến `GOOGLE_DRIVE_CLIENT_ID`,
`GOOGLE_DRIVE_CLIENT_SECRET`, `GOOGLE_DRIVE_REFRESH_TOKEN`.

- **Database**: mỗi tuần một bản (`GOOGLE_DRIVE_BACKUP_INTERVAL_DAYS`, mặc định 7 ngày kể từ bản gần nhất, tính cả bản
  bấm tay; đặt 1 để sao lưu mỗi ngày), từ 3 giờ sáng giờ Việt Nam (`GOOGLE_DRIVE_BACKUP_HOUR`), giữ 12 bản gần nhất
  (`GOOGLE_DRIVE_DATABASE_RETENTION`). Backend kiểm tra 15 phút một lần xem đã đến hạn chưa, nên dyno khởi động lại
  đúng giờ hẹn cũng không làm sót lượt. Đơn hàng và khách hàng phát sinh sau bản gần nhất chưa có trong bản sao: bấm
  "Sao lưu lên Drive ngay" khi cần một bản mới hơn.
- **Ảnh**: mỗi tháng một file `images-<yyyy-MM>.zip`, tải lên khi tháng đó kết thúc. Tháng nào chưa có file trên Drive thì
  được tải lên lại: lượt chạy đầu tiên chép toàn bộ các tháng cũ, và file lỡ xoá trên Drive sẽ tự có lại.
- **Bấm tay** ở trang quản trị (Sao lưu dữ liệu > "Sao lưu lên Drive ngay"): chạy đúng job trên, kèm ảnh của tháng hiện tại
  tính đến hôm nay (`images-<yyyy-MM>-den-ngay-<dd>.zip`, bị thay khi có file của cả tháng).
- Thư mục trên Drive: `The Pocket Shoes - Sao luu/Database` và `…/Ảnh` (đổi tên thư mục gốc bằng
  `GOOGLE_DRIVE_BACKUP_FOLDER`; đừng đổi tên thư mục trực tiếp trên Drive, backend tìm theo tên).
- Mỗi lượt xong đều báo kết quả vào nhóm Telegram (riêng khi đặt sao lưu mỗi ngày thì bản database hằng ngày không
  báo) và để lại một dòng trong bảng "Lịch sử sao lưu" ở trang quản trị (collection `backup_runs`). Lượt lỗi
  ghi log `ERROR` (cũng báo Telegram) và tự thử lại sau 6 giờ.

Thiết lập một lần (dùng tài khoản Google sẽ chứa bản sao lưu; service account không dùng được vì không có dung lượng Drive):

1. Trong Google Cloud Console, chọn hoặc tạo một project, bật **Google Drive API**.
2. Mở **Google Auth Platform**: khai báo ứng dụng loại **External**, rồi ở mục **Audience** bấm **Publish app** để chuyển
   sang "In production". Để ở "Testing" thì quyền hết hạn sau 7 ngày. Ứng dụng chỉ xin quyền `drive.file` (chỉ thấy file do
   chính nó tạo), loại quyền không cần Google xét duyệt.
3. Ở mục **Clients**, tạo OAuth client loại **Desktop app**. Client secret là bí mật: không commit, không gửi cho người khác.
4. Chạy `python3 scripts/google-drive-setup.py`: dán Client ID, dán Client secret (nhập ẩn), trình duyệt mở trang Google để
   bấm **Cho phép** (màn hình "Google chưa xác minh ứng dụng này" là bình thường với ứng dụng tự dùng: chọn Nâng cao > Tiếp
   tục). Script tạo thư mục sao lưu để kiểm tra rồi hỏi có lưu ba biến lên Heroku không (app khởi động lại một lần).
5. Vào trang quản trị > Sao lưu dữ liệu, bấm "Sao lưu lên Drive ngay" để chạy lượt đầu và kiểm tra file trên Drive.

- Google thu hồi quyền khi chủ tài khoản gỡ ứng dụng trong phần bảo mật tài khoản, hoặc khi quyền không được dùng 6 tháng.
  Khi đó trang quản trị và Telegram báo cần cấp quyền lại: chạy lại script ở bước 4.
- Ai mở được Drive đó là đọc được thông tin khách hàng trong bản sao database: bật xác minh 2 bước cho tài khoản Google.
- Drive miễn phí có 15 GB dùng chung với Gmail. Hết dung lượng thì lượt sao lưu lỗi và được báo như trên.

## 5. Smoke test sau deploy
1. Đăng nhập admin, lấy access token.
2. `POST /api/admin/files/upload` một ảnh JPEG từ điện thoại → response có `fileId` (UUID) và `url` trên domain R2;
   mở URL được ảnh, ảnh đúng chiều, không còn EXIF GPS.
3. Tạo sản phẩm dùng `fileId` đó, mở trang sản phẩm trên frontend.
4. Đặt một đơn thử với SKU có tồn kho 1, đặt lần hai ⇒ lỗi “Not enough stock”.
5. Upload một ảnh rồi không dùng: sau TTL (24h) object biến mất khỏi bucket.

## 6. Chuyển dữ liệu cũ (PostgreSQL → MongoDB, uploads → R2)
Công cụ: `migration-tool` (chạy tay trên máy có quyền đọc PostgreSQL cũ và thư mục `uploads/`, ví dụ VM cũ).
Không chạy tự động, không ghi vào PostgreSQL, không xóa file local.

```bash
# 0. Backup trước (VM cũ): ./scripts/backup-prod.sh  → backups/<timestamp>/fss_db.dump + uploads.tar.gz
# 1. Tạm dừng ghi (bảo trì frontend/admin) để dữ liệu không đổi trong lúc chuyển.
export PG_URL=jdbc:postgresql://localhost:5432/fss PG_USER=... PG_PASSWORD=...
export MONGODB_URI='mongodb+srv://...' MONGODB_DATABASE=fss

./gradlew :migration-tool:run --args="migrate-db --dry-run"   # đọc & chuyển đổi, không ghi
./gradlew :migration-tool:run --args="migrate-db"             # upsert theo _id, chạy lại an toàn
./gradlew :migration-tool:run --args="verify"                 # đối chiếu, exit code 1 nếu lệch

export UPLOAD_DIR=/opt/fds-backend/uploads R2_ENDPOINT=... R2_BUCKET=... R2_ACCESS_KEY_ID=... R2_SECRET_ACCESS_KEY=...
./gradlew :migration-tool:run --args="sync-files --dry-run"
./gradlew :migration-tool:run --args="sync-files"             # copy uploads/<path> → R2 files/<path>, idempotent
```
- `migrate-db`: giữ nguyên mọi UUID và quan hệ (fileId, categoryId, skuId trong đơn…), copy cả bản ghi đã soft delete,
  tiền chuyển sang Decimal128 scale 2, tính `htmlFilePaths`/`emailKey`/`effectivePrice`, nhúng ảnh sản phẩm, item và
  lịch sử đơn, sản phẩm của collection. Đọc trong một snapshot `REPEATABLE READ`. Từ chối chạy nếu database đích có
  document không đến từ PostgreSQL (trừ khi `--allow-extra-documents`).
- `verify`: so sánh số lượng từng bảng/collection (kể cả mảng nhúng), tổng tồn kho, tổng tiền đơn, tổng lượt dùng
  coupon, số file ACTIVE, và liệt kê tham chiếu file bị treo.
- `sync-files`: bỏ qua object đã có cùng kích thước, chỉ đổi metadata sang `r2` sau khi object tồn tại, báo file thiếu
  trên disk (exit code 1).
- Liên kết ảnh cũ vẫn hoạt động: path giữ nguyên, URL public mới là `R2_PUBLIC_BASE_URL/files/<path>`. HTML cũ chứa
  `/files/...` hoặc `https://<domain-cũ>/files/...` được viết lại sang domain hiện tại khi trả API (domain cũ phải nằm
  trong `APP_CONTENT_ALLOWED_IMAGE_HOSTS`), và `GET <api>/files/<path>` chuyển hướng 301 sang R2.
- Chạy lại `migrate-db` sau khi API đã nhận dữ liệu mới sẽ ghi đè các document trùng id bằng bản PostgreSQL — chỉ
  chạy trước khi chuyển hẳn.
- Độ chính xác thời gian giảm từ micro giây (PostgreSQL) xuống mili giây (BSON Date).

### 6b. Chuyển từ file backup (dump PostgreSQL + file zip ảnh)
Không cần VM cũ còn chạy; làm trên máy cá nhân có Docker và JDK 21.

```bash
# 1. Dựng PostgreSQL tạm và khôi phục backup (dump dạng -Fc của scripts/backup-prod.sh)
docker run -d --name legacy-pg -e POSTGRES_PASSWORD=postgres -e POSTGRES_DB=fss -p 5433:5432 postgres:16-alpine
docker cp fss_db.dump legacy-pg:/tmp/fss_db.dump
docker exec legacy-pg pg_restore -U postgres -d fss --no-owner --no-privileges /tmp/fss_db.dump
#    (nếu backup là file .sql thuần: docker exec -i legacy-pg psql -U postgres -d fss < backup.sql)

# 2. Giải nén ảnh. Bên trong phải là <thư mục>/<yyyy-MM-dd>/<tên file> đúng như cột files.path
unzip uploads.zip -d legacy && ls legacy        # ví dụ legacy/uploads/2026-06-01/...

# 3. Tối ưu ảnh sang thư mục mới (giữ nguyên đường dẫn và đuôi file; file gốc không bị sửa)
./gradlew :migration-tool:run --args="optimize-files --source-dir $PWD/legacy/uploads --target-dir $PWD/legacy/optimized --dry-run"
./gradlew :migration-tool:run --args="optimize-files --source-dir $PWD/legacy/uploads --target-dir $PWD/legacy/optimized"

# 4. Chuyển DB và đẩy ảnh đã tối ưu lên R2
export PG_URL=jdbc:postgresql://localhost:5433/fss PG_USER=postgres PG_PASSWORD=postgres
export MONGODB_URI='mongodb+srv://...' MONGODB_DATABASE=fss
./gradlew :migration-tool:run --args="migrate-db"
./gradlew :migration-tool:run --args="verify"
export UPLOAD_DIR=$PWD/legacy/optimized R2_ENDPOINT=... R2_BUCKET=... R2_ACCESS_KEY_ID=... R2_SECRET_ACCESS_KEY=...
./gradlew :migration-tool:run --args="sync-files"
```
`optimize-files` áp dụng cùng quy tắc với API upload: giữ tỉ lệ, không phóng to, tối đa 1600×1600 (`--max-size`),
xoay theo EXIF, bỏ EXIF/GPS, JPEG chất lượng 0.85 (`--quality`). JPEG/PNG giữ nguyên định dạng (đuôi file trong DB vẫn
đúng); file không cần xử lý mà nén lại bị to hơn thì giữ bản gốc. GIF, WebP, HEIC hoặc file lỗi được copy nguyên và
liệt kê trong báo cáo. Giữ lại zip gốc làm bản lưu trữ.

### 6c. Chuyển ảnh cũ sang thư mục năm/tháng/ngày
Ảnh tải lên trước khi đổi cách đặt thư mục nằm ở `files/<yyyy-MM-dd>/...`; ảnh mới nằm ở `files/<yyyy>/<MM>/<dd>/...`.
`ImageFolderMigration` chuyển ảnh cũ sang cách đặt mới. Công cụ chỉ chạy khi tiến trình được khởi động với
`-Dapp.image-folder-migration.mode=...`, chạy xong thì tự thoát; web dyno không bao giờ đặt thuộc tính này.

Mỗi lần chạy làm ba việc:
1. Sao chép object sang key mới. Object cũ được giữ nguyên, nên trang đã cache và link ở bên ngoài vẫn mở được ảnh.
2. Sửa `path` và `objectKey` của bản ghi `files`; giá trị cũ lưu ở `legacyPath` và `legacyObjectKey`.
3. Tìm trong mọi collection khác các chuỗi còn ghi đường dẫn cũ của ảnh đã chuyển (HTML mô tả, `htmlFilePaths`) và
   sửa lại.

Ảnh không đọc được object, ảnh có tên lạ, ảnh đang tải lên hoặc đang xoá được giữ nguyên và ghi trong báo cáo. Chạy
lại nhiều lần không sao: ảnh đã chuyển được bỏ qua, và lần chạy sau sửa nốt các chuỗi mà lần trước chưa kịp sửa.

```bash
# 0. Sao lưu database trước (trang quản trị > Sao lưu dữ liệu > Sao lưu lên Drive ngay) và chọn giờ vắng khách.
#    Đóng các tab trang quản trị đang soạn nội dung; mở lại sau khi chạy xong.
# 1. Chạy thử: đọc toàn bộ ảnh và dữ liệu, không ghi gì. Xem dòng "IMAGE FOLDER MIGRATION REPORT".
heroku run -a <app> -- 'java -Xmx200m -Xss512k -XX:+UseSerialGC -Dspring.profiles.active=heroku -Dserver.port=0 \
  -Dapp.backup.drive.initial-delay-ms=86400000 -Dapp.file-cleanup.initial-delay-ms=86400000 \
  -Dapp.image-folder-migration.mode=dry-run -jar build/libs/app.jar'
# 2. Chạy thật: đổi mode thành apply. Chạy lại lần nữa để kiểm tra: moved=0 và rewritten={} là xong.
# 3. Quay lại cách đặt cũ nếu cần: mode=revert (chỉ dùng được khi object cũ chưa bị xoá).
```
Hai thuộc tính `initial-delay-ms` giữ cho tiến trình chạy một lần này không tự chạy job sao lưu và job dọn file.

Sau khi chuyển:
- Các file `images-<yyyy-MM>.zip` đã có trên Google Drive chứa đường dẫn cũ. Xoá chúng trong thư mục `Ảnh` rồi bấm
  "Sao lưu lên Drive ngay" để tạo lại.
- Nội dung lưu từ một tab soạn thảo mở trước khi chuyển vẫn ghi đường dẫn cũ. Ảnh vẫn hiển thị (object cũ còn) và
  vẫn được tính là đang dùng; chạy lại `apply` để sửa chuỗi đó.
- Object cũ (`files/<yyyy-MM-dd>/...`) chỉ xoá sau vài tháng, khi chạy thử báo `files=0`, `rewritten={}` và
  `leftovers={}`. Sau khi xoá object cũ thì không còn `revert` được nữa.

## 7. Rollback
- **Code trên Heroku:** `heroku releases` → `heroku rollback v<N>` (quay về release trước, giữ config vars).
- **Quay lại hệ thống PostgreSQL cũ:** dữ liệu PostgreSQL và `uploads/` không bị công cụ sửa/xóa. Có thể trỏ DNS/
  frontend về VM cũ (nhánh `dev` trước khi merge, hoặc tag release cũ). Lưu ý: đơn hàng/thay đổi phát sinh trên MongoDB
  sau khi chuyển sẽ **không** tự quay về PostgreSQL — cần xuất tay nếu rollback sau khi đã nhận đơn.
- **R2:** object không bị xóa khi rollback; local `uploads/` vẫn còn nguyên.
- **MongoDB:** gói Atlas miễn phí không có backup tự động. Trước các thay đổi lớn hãy tải bản sao ở trang quản trị → **Sao lưu dữ
  liệu** (hoặc `mongodump --uri "$MONGODB_URI"`).

### Khôi phục từ bản sao lưu của trang quản trị
Giải nén file ZIP rồi chạy trong thư mục đó (file `HUONG-DAN-KHOI-PHUC.txt` có sẵn lệnh đúng tên database):

```bash
# Database: --drop thay toàn bộ dữ liệu hiện có của từng collection. Tải bản sao hiện tại trước khi chạy.
mongorestore --uri="$MONGODB_URI" --db=fss --drop dump/fss
# Ảnh: chỉ thêm file thiếu hoặc khác, không xóa. Remote `r2` tạo theo https://developers.cloudflare.com/r2/examples/rclone/
rclone copy files r2:<bucket>/files --progress --header-upload "Cache-Control: public, max-age=31536000, immutable"
```
Khôi phục database xong thì đăng nhập lại trang quản trị (phiên đăng nhập không được sao lưu).

## 8. Giới hạn còn lại / việc nên làm tiếp
- Spring Boot 3.3.x đã hết hỗ trợ OSS; nên nâng lên dòng 3.5.x/4.x trong một thay đổi riêng (driver MongoDB đã được
  nâng lên 5.5.1 để tương thích MongoDB 8 trên Atlas).
- HEIC/HEIF chưa được hỗ trợ (bị từ chối). Frontend có thể chuyển sang JPEG trước khi upload, hoặc iPhone chọn
  Camera → Formats → *Most Compatible*.
- GIF không được resize (giữ animation).
- `POST /api/files/upload` vẫn không yêu cầu đăng nhập (giữ như cũ); cân nhắc yêu cầu auth hoặc rate limit để tránh lạm
  dụng dung lượng R2.
- Lọc sản phẩm theo size/màu/giá dựng danh sách id trong bộ nhớ — phù hợp catalog vài nghìn sản phẩm; catalog rất lớn
  nên denormalize (lưu size/giá vào product) và dùng index tổng hợp.
- Tìm kiếm keyword dùng regex không phân biệt hoa thường (tương đương `ILIKE '%...%'`), quét collection; với dữ liệu
  lớn nên dùng Atlas Search.
- Endpoint `/api/admin/logs/stream` đọc file log trên ổ đĩa tạm của dyno (tối đa khoảng 20 MB). File mất mỗi khi dyno
  khởi động lại (deploy, đổi config, và khoảng 24 giờ một lần) và không có log của router Heroku (H12, R14...). Cần
  những thứ đó thì dùng `heroku logs --tail` hoặc log drain.
- Chưa kiểm chứng với MongoDB Atlas, bucket R2 và dyno Heroku thật (không có credentials trong môi trường phát triển).
