# Hợp đồng API (cho frontend)

Base URL production: `https://api.thepocketshoes.store/api`. Mọi thời gian trả về theo ISO-8601 UTC (`2026-10-22T03:00:00Z`).
Thời gian gửi lên không kèm offset được hiểu theo giờ `Asia/Ho_Chi_Minh`.

## 1. Envelope

Thành công:

```json
{ "success": true, "message": "OK", "data": { ... } }
```

Lỗi:

```json
{
  "success": false,
  "code": "VALIDATION_ERROR",
  "message": "Validation failed",
  "data": null,
  "errors": [ { "field": "name", "message": "must not be blank" } ]
}
```

- `code` là mã ổn định, FE rẽ nhánh và dịch theo `code`. Các mã đã công bố không bao giờ bị đổi tên.
- `message` chỉ để debug hoặc làm fallback. Nội dung có thể đổi.
- Chỉ lỗi validate mới có `errors[]` (lỗi theo từng trường). Không có lỗi trường thì bỏ hẳn key `errors`.

## 2. HTTP status

| Status | Khi nào |
|---|---|
| 200 | Thành công. Kể cả `POST /coupons/validate` khi mã không dùng được (xem mục 6). |
| 400 | Request sai: validate (`VALIDATION_ERROR`), JSON hỏng (`INVALID_REQUEST_BODY`), id tham chiếu trong body không tồn tại (vd. `CATEGORY_NOT_FOUND` khi tạo sản phẩm), quy tắc nghiệp vụ (`OUT_OF_STOCK`, `COUPON_EXPIRED`...), sai mật khẩu hoặc refresh token (`AUTH_INVALID_CREDENTIALS`, `AUTH_REFRESH_TOKEN_INVALID`). |
| 401 | Chỉ với API admin: thiếu token (`AUTH_REQUIRED`), token sai hoặc hết hạn (`AUTH_TOKEN_INVALID`). FE gọi refresh khi gặp 401. |
| 403 | `ACCESS_DENIED`, `BACKUP_TICKET_INVALID` |
| 404 | Tài nguyên ở **path** không tồn tại hoặc đã xoá: `/products/{slug}`, `/blogs/{slug}`, `/collections/{slug}`, `/pages/{key}`, `/admin/.../{id}`. Dùng để hiển thị trang 404. |
| 409 | Trùng giá trị duy nhất (`SLUG_ALREADY_EXISTS`, `SKU_CODE_ALREADY_EXISTS`, `EMAIL_ALREADY_EXISTS`, `PHONE_ALREADY_EXISTS`...) hoặc ghi đồng thời (`CONCURRENT_UPDATE`, có thể thử lại). Đang có lượt sao lưu khác: `BACKUP_IN_PROGRESS`. |
| 413 / 415 / 429 / 503 | `FILE_TOO_LARGE`/`PAYLOAD_TOO_LARGE`, `FILE_TYPE_NOT_SUPPORTED`/`UNSUPPORTED_MEDIA_TYPE`, `LOG_STREAM_LIMIT_REACHED`/`TOO_MANY_ORDERS`, `STORAGE_UNAVAILABLE`/`SERVER_BUSY`/`ANALYTICS_UNAVAILABLE`. |
| 500 | `INTERNAL_ERROR` |

## 3. Danh mục mã lỗi

Nguồn: `src/main/java/com/fss/backend/common/ErrorCode.java`.

| Nhóm | Mã |
|---|---|
| Chung | `BAD_REQUEST`, `VALIDATION_ERROR`, `INVALID_REQUEST_BODY`, `NOT_FOUND`, `METHOD_NOT_ALLOWED`, `NOT_ACCEPTABLE`, `UNSUPPORTED_MEDIA_TYPE`, `CONFLICT`, `CONCURRENT_UPDATE`, `DUPLICATE_VALUE`, `PAYLOAD_TOO_LARGE`, `TOO_MANY_REQUESTS`, `ACCESS_DENIED`, `SERVICE_UNAVAILABLE`, `INTERNAL_ERROR` |
| Xác thực | `AUTH_REQUIRED`, `AUTH_TOKEN_INVALID`, `AUTH_INVALID_CREDENTIALS`, `AUTH_REFRESH_TOKEN_INVALID`, `AUTH_REGISTRATION_DISABLED`, `ADMIN_USER_NOT_FOUND`, `EMAIL_ALREADY_EXISTS` |
| Catalog | `PRODUCT_NOT_FOUND`, `VARIANT_NOT_FOUND`, `SKU_NOT_FOUND`, `CATEGORY_NOT_FOUND`, `BRAND_NOT_FOUND`, `SIZE_NOT_FOUND`, `SIZE_INACTIVE`, `DEFAULT_SIZE_NOT_CONFIGURED`, `COLOR_NOT_FOUND`, `COLOR_INACTIVE`, `SLUG_ALREADY_EXISTS`, `SKU_CODE_ALREADY_EXISTS`, `SIZE_ALREADY_EXISTS`, `COLOR_ALREADY_EXISTS` |
| Nội dung | `BLOG_POST_NOT_FOUND`, `COLLECTION_NOT_FOUND`, `BANNER_NOT_FOUND`, `SITE_PAGE_NOT_FOUND`, `FAQ_NOT_FOUND`, `CUSTOMER_FEEDBACK_NOT_FOUND` |
| File | `FILE_NOT_FOUND`, `FILE_UNAVAILABLE`, `FILE_EMPTY`, `FILE_TYPE_NOT_SUPPORTED`, `FILE_TOO_LARGE`, `IMAGE_TOO_LARGE`, `IMAGE_CORRUPTED`, `STORAGE_UNAVAILABLE`, `SERVER_BUSY` |
| Khách hàng, đơn hàng | `CUSTOMER_NOT_FOUND`, `PHONE_ALREADY_EXISTS`, `ORDER_NOT_FOUND`, `SKU_UNAVAILABLE`, `OUT_OF_STOCK`, `INVALID_PHONE`, `TOO_MANY_ORDERS` |
| Mã giảm giá | `COUPON_NOT_FOUND`, `COUPON_INVALID`, `COUPON_NOT_STARTED`, `COUPON_EXPIRED`, `COUPON_USAGE_LIMIT_REACHED`, `COUPON_MIN_SUBTOTAL`, `COUPON_CODE_ALREADY_EXISTS` |
| Công cụ admin | `LOG_STREAM_LIMIT_REACHED`, `ANALYTICS_UNAVAILABLE`, `BACKUP_IN_PROGRESS`, `BACKUP_TICKET_INVALID`, `BACKUP_DRIVE_NOT_CONFIGURED` |

Các mã cho khách đã có message tiếng Việt, FE có thể hiển thị luôn:
- `OUT_OF_STOCK`: `Sản phẩm "<tên>" không đủ số lượng trong kho.`
- `SKU_UNAVAILABLE`: sản phẩm trong giỏ không còn bán.
- `INVALID_PHONE`, `TOO_MANY_ORDERS` khi đặt hàng (xem mục 7).
- Các mã `COUPON_*`.

## 4. Danh sách

Danh sách phân trang trả về `data`:

```json
{ "items": [ ... ], "page": 1, "limit": 20, "total": 57, "totalPages": 3 }
```

- Tham số: `page` (bắt đầu từ 1) và `limit` (1–100, mặc định 20).
- `page`/`limit` sai kiểu hoặc ngoài khoảng trả 400 `VALIDATION_ERROR`, với `errors[].field` là tên tham số.

Chỉ hai endpoint trả mảng thường (`data: [...]`): `GET /products/featured` (tham số `limit`, tối đa 30) và `GET /admin/orders/{id}/status-history`.
`GET /admin/master-data` trả về một object.

## 5. Sản phẩm

### Sắp xếp: `GET /products?sort=`

| Giá trị | Thứ tự |
|---|---|
| `newest` (mặc định khi bỏ trống) | `createdAt` giảm dần |
| `featured` | Sản phẩm nổi bật trước (theo `featuredOrder` tăng dần), sau đó mới nhất |
| `price_asc` / `price_desc` | Theo giá bán thấp nhất (giá sale nếu có, không thì giá gốc). Sản phẩm chưa có giá luôn xếp cuối. |
| `name_asc` | Theo tên. Collation tiếng Việt, không phân biệt hoa thường, so số theo giá trị (`B9` đứng trước `b10`). |
| `discount_desc` | Theo `maxDiscountPercent` giảm dần. Sản phẩm không giảm giá xếp cuối. |

- Server sắp xếp **toàn bộ** kết quả đã lọc rồi mới phân trang.
- Không phân biệt hoa thường, và chấp nhận cả `-` thay cho `_` (`price-asc`).
- Giá trị khác trả 400 `VALIDATION_ERROR`.
- Trang danh sách muốn mặc định "nổi bật" thì FE phải gửi `sort=featured`.

Các bộ lọc khác: `categoryId`, `categorySlug`, `brandId`, `brandSlug`, `gender`, `keyword`, `size`, `color`, `minPrice`, `maxPrice`, `minDiscount`.
- `minPrice`/`maxPrice` so với giá bán (giá sale nếu có).
- `minDiscount` (1–100): chỉ lấy sản phẩm có ít nhất một SKU giảm từ chừng ấy phần trăm trở lên. VD mục "đang sale
  mạnh" ở trang chủ: `GET /products?minDiscount=20&sort=discount-desc`.

### `maxDiscountPercent`

Summary sản phẩm (danh sách, `/products/featured`, bộ sưu tập) có `maxDiscountPercent`:
- Mức giảm lớn nhất (phần trăm nguyên, làm tròn xuống) trong các SKU được tính, `0` khi không SKU nào giảm giá.
- Mỗi size có thể có giá riêng, nên `minPrice` và `minSalePrice` có thể thuộc hai SKU khác nhau. Hiển thị phần trăm
  giảm thì dùng `maxDiscountPercent`, đừng tự tính từ hai giá đó.

### `updatedAt`

Các đối tượng sau đều có `createdAt` và `updatedAt`:
- Sản phẩm: summary trong danh sách, `/products/featured`, chi tiết.
- Bộ sưu tập.
- Bài viết blog.

`updatedAt` của sản phẩm là mốc mới nhất trong các thay đổi sau:
- Sản phẩm.
- Biến thể và SKU, gồm cả tồn kho giảm khi có đơn hàng.

Dùng cho `<lastmod>` của sitemap và để làm mới cache.

### Dữ liệu public

API public (không cần token) chỉ trả những gì đang bán hoặc đã xuất bản.

Sản phẩm:
- Sản phẩm `ACTIVE`, danh mục `ACTIVE`, thương hiệu `ACTIVE` (hoặc không có thương hiệu).
- Chi tiết chỉ gồm biến thể `ACTIVE` và SKU `ACTIVE` thuộc biến thể `ACTIVE` (hoặc SKU không gắn biến thể).
- `minPrice`, `minSalePrice`, `totalStock`, bộ lọc giá/size/màu và sắp xếp theo giá chỉ tính các SKU đó. API admin tính tất cả SKU chưa xoá.
- Đặt hàng một SKU bị ẩn trả 400 `SKU_UNAVAILABLE`.

Nội dung khác:
- Blog: `ACTIVE` và `publishedAt` ≤ hiện tại. Bài hẹn giờ và bài nháp trả 404 theo slug.
- Banner: `ACTIVE`, đang trong khoảng `startsAt`–`endsAt`.
- Bộ sưu tập: `ACTIVE`.
- FAQ: `ACTIVE`.
- Ảnh feedback khách hàng: `ACTIVE`.

## 6. Mã giảm giá: `POST /coupons/validate`

Request: `{ "code": "SALE10", "subtotalAmount": 200000 }`. Mã được trim và không phân biệt hoa thường.

Luôn trả 200. Lỗi validate request (thiếu `code` hoặc `subtotalAmount`) vẫn trả 400.

Hợp lệ:

```json
{ "valid": true, "code": null, "message": null, "couponId": "…", "couponCode": "SALE10",
  "discountAmount": 20000.00, "finalAmount": 180000.00 }
```

Không dùng được:

```json
{ "valid": false, "code": "COUPON_MIN_SUBTOTAL", "message": "Đơn hàng cần tối thiểu 500.000 đ để dùng mã này.",
  "couponId": null, "couponCode": null, "discountAmount": 0.00, "finalAmount": 200000.00 }
```

- `code` là **lý do** không dùng được, thuộc `COUPON_NOT_FOUND`, `COUPON_INVALID`, `COUPON_NOT_STARTED`, `COUPON_EXPIRED`, `COUPON_USAGE_LIMIT_REACHED`, `COUPON_MIN_SUBTOTAL`.
- Mã giảm giá đã chuẩn hoá nằm ở `couponCode`.
- Khi đặt hàng với mã không hợp lệ, `POST /orders` trả 400 với cùng `code` và `message`.

## 7. Đặt hàng: `POST /orders`

```json
{ "customerName": "…", "customerPhone": "0901234567", "customerEmail": "…",
  "contactLink": "https://facebook.com/…", "shippingAddress": "…", "note": "…",
  "couponCode": "SALE10", "shippingFee": 30000,
  "items": [ { "skuId": "…", "quantity": 2 } ] }
```

Response:
- `data.order` gồm `id`, `orderCode` (dạng `SHOE-…`), `subtotalAmount`, `discountAmount`, `shippingFee`, `totalAmount`, `status`, `paymentStatus`, `shippingStatus`.
- `data.items[]` gồm `unitPrice`, `lineTotal`, `size`...

Mã đơn để hiển thị là `data.order.orderCode`.

Server tự tính lại đơn giá (giá sale nếu có), tạm tính, giảm giá và tồn kho từ dữ liệu hiện tại, bỏ qua giá FE gửi lên. Toàn bộ chạy trong một transaction:
- Thiếu hàng trả 400 `OUT_OF_STOCK`, không trừ kho và không tính lượt dùng mã.
- Ghi đồng thời bị xung đột trả 409 `CONCURRENT_UPDATE`.

`shippingFee` hiện vẫn lấy từ request.

Kiểm tra thông tin khách:
- `customerPhone` phải là số di động Việt Nam (đầu 03, 05, 07, 08, 09; nhận cả `+84…`, `84…` và số có dấu cách, chấm, gạch). Sai trả 400 `INVALID_PHONE`. Số được lưu và trả về ở dạng 10 chữ số bắt đầu bằng `0`.
- `contactLink` không bắt buộc: link Facebook, số Zalo hoặc cách liên hệ khác, tối đa 300 ký tự. Trả về trong `data.order.contactLink` (`null` khi trống).
- Giới hạn độ dài: `customerName` 100, `customerEmail` 254, `shippingAddress` 500, `note` 1000, tối đa 50 dòng `items`. Vượt quá trả 400 `VALIDATION_ERROR`.

Chống đơn ảo: vượt một trong hai giới hạn dưới đây trả 429 `TOO_MANY_ORDERS`, không tạo đơn và không trừ kho. Đơn bị từ chối vì lý do khác (hết hàng, mã giảm giá sai) không bị tính.

| Giới hạn | Env | Mặc định |
|---|---|---|
| Số đơn mỗi địa chỉ IP trong 1 giờ | `ORDER_MAX_PER_IP_PER_HOUR` | 5 |
| Số đơn mỗi số điện thoại trong 24 giờ (tính cả đơn đã xoá) | `ORDER_MAX_PER_PHONE_PER_DAY` | 3 |

Đặt `0` để tắt một giới hạn. Giới hạn theo IP nằm trong bộ nhớ nên được đặt lại khi backend khởi động lại.

## 8. Đăng nhập admin và refresh token

| Endpoint | Body | Ghi chú |
|---|---|---|
| `POST /admin/auth/login` | `{ email, password }` | Trả `{ accessToken, refreshToken }` và set cookie |
| `POST /admin/auth/refresh` | `{ refreshToken }` hoặc trống | Token trong body được ưu tiên, không có thì đọc cookie. Token được xoay vòng: token cũ hết hiệu lực, trả cặp token mới và set cookie mới. |
| `POST /admin/auth/logout` | `{ refreshToken }` hoặc trống | Thu hồi token (body hoặc cookie), xoá cookie. Luôn trả 200. |

Cookie:

```
fss_refresh_token=<token>; Path=/api/admin/auth; Max-Age=<APP_JWT_REFRESH_TOKEN_DAYS ngày>; Secure; HttpOnly; SameSite=Strict
```

Cấu hình:

| Property | Env | Mặc định |
|---|---|---|
| `app.auth.refresh-cookie.secure` | `APP_AUTH_REFRESH_COOKIE_SECURE` | `true` |
| `app.auth.refresh-cookie.same-site` | `APP_AUTH_REFRESH_COOKIE_SAME_SITE` | `Strict` (`Lax`/`None`; `None` bắt buộc `secure=true`) |

- `Strict` dùng được khi trang admin và API cùng site (`*.thepocketshoes.store`).
- Ở local, FE và API phải cùng host (cùng `localhost` hoặc cùng `127.0.0.1`, khác port vẫn được).

Chuyển FE sang dùng cookie (FE hiện tại vẫn chạy được, không bắt buộc đổi ngay):
1. Gọi `login`, `refresh`, `logout` với `credentials: 'include'` (axios: `withCredentials: true`). CORS đã cho phép credentials với các origin được cấu hình.
2. Bỏ lưu `refreshToken` ở `localStorage`. Gọi `refresh` với body trống.
3. Access token chỉ giữ trong bộ nhớ, gửi bằng header `Authorization: Bearer <accessToken>`.

Lỗi:
- Sai mật khẩu: 400 `AUTH_INVALID_CREDENTIALS`.
- Thiếu, sai, hết hạn hoặc đã dùng refresh token: 400 `AUTH_REFRESH_TOKEN_INVALID`. FE chuyển về trang đăng nhập.

## 9. HTML rich text

Server làm sạch `descriptionHtml` (sản phẩm), `contentHtml` (blog, trang nội dung), `answerHtml` (FAQ) và nội dung bộ
sưu tập theo whitelist trước khi lưu (`content/html/HtmlSanitizerService.java`). Whitelist khớp với HTML mà editor
Tiptap của admin sinh ra; sanitizer của FE phải theo đúng danh sách này.

FE vẫn nên sanitize khi render dữ liệu cũ.

### Thẻ

`p`, `br`, `hr`, `div`, `span`, `h1`–`h6`, `strong`, `b`, `em`, `i`, `u`, `s`, `mark`, `sub`, `sup`, `code`, `pre`,
`ul`, `ol`, `li`, `blockquote`, `a`, `img`, `figure`, `figcaption`, `table`, `colgroup`, `col`, `thead`, `tbody`,
`tfoot`, `tr`, `th`, `td`, `iframe`.

Thẻ khác bị bỏ nhưng giữ lại chữ bên trong; nội dung của `script` và `style` bị bỏ hẳn.

### Thuộc tính

| Thẻ | Thuộc tính được giữ |
|---|---|
| mọi thẻ | `style` (lọc theo bảng bên dưới) |
| `a` | `href`, `title`, `target`. `rel` luôn bị ghi đè thành `noopener noreferrer`. |
| `img` | `src`, `alt`, `title`, `width`, `height` |
| `figure` | `data-align` |
| `div` | `data-youtube-video`, `data-special-container`, `data-page-break`, `data-align`, `class` (chỉ giữ giá trị `rte-page-break`) |
| `iframe` | `src`, `width`, `height`, `allowfullscreen` |
| `ol` | `start` |
| `p`, `h1`–`h6` | `dir`, `id` |
| `table` | `data-borderless`, `data-align`, `width` |
| `col` | `width` |
| `th`, `td` | `colspan`, `rowspan`, `colwidth` |

Mọi thuộc tính khác (`on*`, `srcdoc`, `srcset`, `class` ở thẻ khác...) bị bỏ. Ngoài `href`, `src`, `class` và `style`,
giá trị của thuộc tính không bị kiểm tra.

### URL

- `a[href]`: URL tuyệt đối phải là `http`, `https`, `mailto` hoặc `tel`. Link tương đối (`/san-pham/x`, `#muc-1`)
  được giữ. `//host`, `/\host`, `\\host` và mọi scheme khác (`javascript:`, `data:`...) thì bỏ `href`, thẻ `a` vẫn còn.
- `img[src]`: chỉ ảnh từ storage của hệ thống, tức `/files/<path>` dạng tương đối, hoặc `http(s)://<host>/files/<path>`
  với host thuộc `app.content.allowed-image-hosts` hay host của URL file công khai. Ảnh khác bị bỏ; `figure` không còn
  `img` nào cũng bị bỏ.
- `iframe[src]`: bắt buộc `https://` và host là `www.youtube.com`, `youtube.com` hoặc `www.youtube-nocookie.com`
  (không userinfo, cổng chỉ được là `:443`). `iframe` khác bị bỏ, kèm `div[data-youtube-video]` bao ngoài nếu div đó
  rỗng. Nội dung bên trong `iframe` luôn bị xoá.

### `style`

Mỗi khai báo `thuộc-tính: giá-trị` được xét riêng, khai báo không hợp lệ bị bỏ. Giá trị được so sau khi trim; từ khoá
và số đo được đổi về chữ thường. Bỏ mọi khai báo có `url(`, `expression(`, `@import`, `javascript:`, `data:`, `<`, `\`,
`/*` hoặc `!important`. Kết quả ghi lại dạng `color: #ff0000; font-size: 16px;`.

Ký hiệu: `N` là số không âm `\d+(\.\d+)?`. `MÀU` là một trong:
- `#` + 3, 4, 6 hoặc 8 chữ số hex;
- `rgb(r, g, b)` / `rgba(r, g, b, a)`, `hsl(h, s%, l%)` / `hsla(h, s%, l%, a)` với `r g b h s l` là số nguyên 1–3 chữ số;
- một từ 3–20 chữ cái (`red`, `transparent`...).

| Thuộc tính | Thẻ | Giá trị |
|---|---|---|
| `text-align` | mọi thẻ | `left`, `right`, `center`, `justify`, `start`, `end` |
| `color`, `background-color`, `border-color` | mọi thẻ | `MÀU` |
| `background` | mọi thẻ | `MÀU`; được ghi lại thành `background-color` |
| `font-size` | mọi thẻ | `N` + `px`/`rem`/`em`/`%`, hoặc `xx-small`, `x-small`, `small`, `medium`, `large`, `x-large`, `xx-large`, `smaller`, `larger` |
| `font-weight` | mọi thẻ | `normal`, `bold`, `bolder`, `lighter`, `100`–`900` (bội của 100) |
| `font-style` | mọi thẻ | `normal`, `italic`, `oblique` |
| `font-family` | mọi thẻ | Tối đa 160 ký tự, chỉ gồm chữ cái, chữ số, khoảng trắng và `, ' " -` |
| `text-decoration`, `text-decoration-line` | mọi thẻ | Một hay nhiều từ cách nhau bằng khoảng trắng: `none`, `underline`, `line-through`, `overline` |
| `line-height` | mọi thẻ | `normal`, hoặc `N` có thể kèm `px`/`rem`/`em`/`%` |
| `letter-spacing` | mọi thẻ | `N` + `px`/`rem`/`em`, được phép âm |
| `width`, `height` | mọi thẻ | `auto`, hoặc `N` + `px`/`rem`/`em`/`%` |
| `margin-left` | mọi thẻ | `N` + `px`/`rem`/`em`/`%` |
| `padding` | mọi thẻ | 1–4 giá trị `N` + `px`/`rem`/`em` |
| `border` | mọi thẻ | `none`, `0`, hoặc `Npx <solid\|dashed\|dotted\|double\|none> MÀU` |
| `border-width` | mọi thẻ | 1–4 giá trị `Npx` |
| `border-style` | mọi thẻ | `none`, `solid`, `dashed`, `dotted`, `double` |
| `vertical-align` | mọi thẻ | `top`, `middle`, `bottom`, `baseline` |
| `page-break-after` | mọi thẻ | `always`, `auto`, `avoid` |
| `border-radius` | chỉ `img` | 1–3 chữ số (có thể có phần thập phân) + `px` |
| `--image-hspace`, `--image-vspace` | chỉ `figure` | 1–3 chữ số + `px` |

Thuộc tính CSS khác (`position`, `max-width`, `min-width`, `margin`, `display`...) bị bỏ. Editor có ghi
`max-width: 100%` cho ảnh và `min-width` cho bảng/cột: cả hai không được lưu, trang hiển thị tự đặt bằng CSS.

## 10. Trang nội dung: `/pages/{key}`

Các trang tĩnh do admin soạn. Danh sách khoá cố định:

| `key` | Trang | Tiêu đề mặc định |
|---|---|---|
| `about` | Giới thiệu | `Về chúng tôi` |
| `purchase-shipping` | Tab "Cách mua hàng và hình thức vận chuyển" ở trang sản phẩm | `Cách mua hàng và hình thức vận chuyển` |
| `privacy-policy` | Trang chính sách bảo mật (`/chinh-sach-bao-mat`) | `Chính sách bảo mật` |

```json
{ "key": "about", "title": "Về chúng tôi", "summary": "…", "contentHtml": "<p>…</p>",
  "createdAt": "2026-10-29T03:00:00Z", "updatedAt": "2026-10-29T03:00:00Z" }
```

| Endpoint | Ghi chú |
|---|---|
| `GET /pages/{key}` | Public. Trang chưa từng lưu vẫn trả 200 với tiêu đề mặc định, `summary`, `contentHtml`, `createdAt`, `updatedAt` là `null`. Riêng `privacy-policy` có sẵn `summary` và `contentHtml` mặc định (bản nháp trong `src/main/resources/site-pages/`) cho tới khi admin lưu lần đầu. |
| `GET /admin/pages` | Danh sách phân trang gồm tất cả khoá theo thứ tự trên (`page` 1, `limit` = `total` = số khoá). |
| `GET /admin/pages/{key}` | Như bản public. |
| `PUT /admin/pages/{key}` | Body `{ title, summary, contentHtml }`, tạo mới hoặc ghi đè. `title` bắt buộc (≤ 200 ký tự), `summary` ≤ 500 ký tự, rỗng thì lưu `null`. |

- Khoá không thuộc danh sách trả 404 `SITE_PAGE_NOT_FOUND`.
- Không có API xoá trang.

## 11. FAQ: `/faqs`

```json
{ "id": "…", "question": "Bao lâu thì nhận được hàng?", "answerHtml": "<p>…</p>", "sortOrder": 0,
  "status": "ACTIVE", "createdAt": "…", "updatedAt": "…" }
```

| Endpoint | Ghi chú |
|---|---|
| `GET /faqs?page=&limit=` | Public, chỉ FAQ `ACTIVE`. |
| `GET /admin/faqs?status=&keyword=&page=&limit=` | `status` là `ACTIVE`/`INACTIVE`. `keyword` tìm trong câu hỏi, không phân biệt hoa thường. |
| `GET /admin/faqs/{id}` | |
| `POST /admin/faqs` | Body `{ question, answerHtml, sortOrder, status }`. Trả `{ "id": "…" }`. |
| `PUT /admin/faqs/{id}` | Cùng body với `POST`. |
| `PUT /admin/faqs/{id}/position` | Kéo thả sắp xếp, xem mục 14. |
| `DELETE /admin/faqs/{id}` | Xoá mềm. |

- Danh sách sắp xếp theo `sortOrder` tăng dần, rồi `createdAt` tăng dần.
- `question` bắt buộc (≤ 300 ký tự). `answerHtml` bắt buộc, kể cả sau khi làm sạch (chỉ có `<script>` cũng bị từ chối): 400 `VALIDATION_ERROR`.
- `sortOrder` tuỳ chọn, xem mục 14 (không gửi: tạo mới thì tự xếp, sửa thì giữ nguyên). `status` mặc định `ACTIVE`.
- Id không tồn tại hoặc đã xoá trả 404 `FAQ_NOT_FOUND`.

## 12. Landing banner: ảnh desktop và ảnh mobile

```json
{ "id": "…", "title": "…", "subtitle": "…", "linkUrl": "…", "fileId": "…", "imageUrl": "https://…",
  "mobileFileId": "…", "mobileImageUrl": "https://…", "status": "ACTIVE", "sortOrder": 0,
  "startsAt": null, "endsAt": null, "createdAt": "…" }
```

- `POST`/`PUT /admin/landing-banners` nhận thêm `mobileFileId` (tuỳ chọn): ảnh dọc riêng cho điện thoại
  (khuyến nghị 1080×1920, 9:16; FE đặt chữ đè lên khoảng 40% phía dưới ảnh). Bỏ trường này hoặc gửi
  `null` để xoá ảnh mobile.
- Không có ảnh mobile thì `mobileFileId` và `mobileImageUrl` là `null`; FE tự cắt ảnh desktop.
- Ảnh mobile theo cùng vòng đời file với ảnh desktop: được kích hoạt khi lưu, giải phóng khi bị thay hoặc
  khi xoá banner.
- Hai nút trên banner: `linkUrl` là nút "Buy now", `pdfUrl` là nút "Download a PDF". Cả hai tuỳ chọn; chuỗi rỗng
  được lưu thành `null`. Banner tạo trước khi có `pdfUrl` trả `null`.

## 13. Ảnh feedback khách hàng: `/customer-feedbacks`

```json
{ "id": "…", "fileId": "…", "imageUrl": "https://…", "customerName": null, "description": null, "sortOrder": 0,
  "status": "ACTIVE", "createdAt": "…", "updatedAt": "…" }
```

| Endpoint | Ghi chú |
|---|---|
| `GET /customer-feedbacks?page=&limit=` | Public, chỉ ảnh `ACTIVE`. |
| `GET /admin/customer-feedbacks?status=&page=&limit=` | `status` là `ACTIVE`/`INACTIVE`. |
| `GET /admin/customer-feedbacks/{id}` | |
| `POST /admin/customer-feedbacks` | Body `{ fileId, customerName, description, sortOrder, status }`. Trả `{ "id": "…" }`. |
| `PUT /admin/customer-feedbacks/{id}` | Cùng body với `POST`. |
| `PUT /admin/customer-feedbacks/{id}/position` | Kéo thả sắp xếp, xem mục 14. |
| `DELETE /admin/customer-feedbacks/{id}` | Xoá mềm, giải phóng ảnh. |

- `fileId` bắt buộc. Thường chỉ có ảnh: `customerName` (≤ 120 ký tự) và `description` (văn bản thường, ≤ 1000
  ký tự) tuỳ chọn, chuỗi rỗng lưu thành `null`.
- Sắp xếp theo `sortOrder` tăng dần, rồi mới nhất trước. `sortOrder` tuỳ chọn, xem mục 14 (không gửi: tạo mới thì
  tự xếp, sửa thì giữ nguyên). `status` mặc định `ACTIVE`.
- Id không tồn tại hoặc đã xoá trả 404 `CUSTOMER_FEEDBACK_NOT_FOUND`.

## 14. Thứ tự hiển thị: `sortOrder` và kéo thả `PUT …/position`

Áp dụng cho 8 danh sách: `landing-banners`, `categories`, `brands`, `collections`, `faqs`, `customer-feedbacks`,
`sizes`, `colors`. Danh sách (public và admin) luôn sắp theo `sortOrder` tăng dần; các bản ghi cùng `sortOrder` theo
thứ tự phụ:

| Danh sách | Khi `sortOrder` bằng nhau |
|---|---|
| `landing-banners`, `categories`, `brands`, `collections`, `customer-feedbacks` | Mới tạo trước (`createdAt` giảm dần). |
| `faqs` | Tạo trước đứng trước (`createdAt` tăng dần). |
| `sizes` | Theo `value`. |
| `colors` | Theo tên. |

### Kéo thả: `PUT /admin/<resource>/{id}/position`

Body có **đúng một** trong hai trường:

```json
{ "beforeId": "<uuid>" }
```

```json
{ "afterId": "<uuid>" }
```

- `beforeId`: đặt bản ghi `{id}` ngay **trước** bản ghi đó. `afterId`: ngay **sau** bản ghi đó.
- Thành công:

```json
{ "success": true, "message": "Updated", "data": { "id": "<uuid>", "sortOrder": 2500 } }
```

| Lỗi | Khi nào |
|---|---|
| 400 `VALIDATION_ERROR` | Gửi cả hai trường hoặc không gửi trường nào; mốc là chính bản ghi `{id}`; mốc không tồn tại, đã xoá hoặc thuộc danh sách khác; `{id}` trên path không đúng dạng UUID. |
| 400 `INVALID_REQUEST_BODY` | Không có body, JSON hỏng, hoặc `beforeId`/`afterId` không đúng dạng UUID. |
| 404 `BANNER_NOT_FOUND`, `CATEGORY_NOT_FOUND`, `BRAND_NOT_FOUND`, `COLLECTION_NOT_FOUND`, `FAQ_NOT_FOUND`, `CUSTOMER_FEEDBACK_NOT_FOUND`, `SIZE_NOT_FOUND`, `COLOR_NOT_FOUND` | `{id}` không tồn tại hoặc đã xoá. |
| 401 | Như mọi API admin. |
| 409 `CONCURRENT_UPDATE` | Nhiều thao tác sắp xếp cùng lúc; có thể thử lại. |

- Vị trí được tính trên **toàn bộ** danh sách (mọi bản ghi chưa xoá, kể cả `INACTIVE`), theo đúng thứ tự
  `GET /admin/<resource>` trả về khi không lọc. `categories` là một danh sách phẳng, không chia theo `parentId`.
- Bình thường chỉ `sortOrder` của bản ghi được kéo thay đổi (lấy giá trị giữa hai bản ghi kề bên, hoặc ±1000 ở
  đầu/cuối danh sách; có thể âm). Khi hai bản ghi kề bên không còn khoảng trống (vd. danh sách chưa từng sắp xếp,
  mọi `sortOrder` đều là `0`), cả danh sách được đánh số lại `1000, 2000, 3000…` theo thứ tự mới. Vì vậy sau khi
  kéo thả, FE giữ thứ tự đang hiển thị hoặc tải lại danh sách; không suy ra `sortOrder` của các dòng khác.
- Kéo thả chỉ ghi `sortOrder`: `updatedAt` không đổi.
- Với `collections`, đây là thứ tự của bộ sưu tập; `products[].sortOrder` bên trong không liên quan.

### `sortOrder` khi tạo và sửa

- `POST` không gửi `sortOrder` (hoặc `null`): nếu danh sách đã được sắp xếp, bản ghi mới nằm **cuối** danh sách
  (`sortOrder` lớn nhất + 1000). Nếu danh sách chưa từng sắp xếp (rỗng, hoặc mọi bản ghi cùng một `sortOrder`),
  bản ghi mới nhận cùng giá trị đó (`0` khi rỗng) và vị trí theo thứ tự phụ ở bảng trên.
- `PUT` không gửi `sortOrder` (hoặc `null`): giữ nguyên vị trí hiện tại.
- Gửi một số nguyên thì dùng đúng số đó, cho cả `POST` và `PUT`.

## 15. Thống kê truy cập: `GET /admin/analytics/traffic`

Số liệu lấy từ Google Analytics 4 (GA4). Website gửi lượt xem trang lên GA4, backend đọc lại qua GA4 Data API.

Tham số `days` (7–365, mặc định 30): số ngày của kỳ thống kê, tính cả hôm nay. Sai kiểu hoặc ngoài khoảng trả 400
`VALIDATION_ERROR`. Cần token admin (401 như mọi API admin).

```json
{
  "configured": true,
  "range": { "from": "2026-11-26", "to": "2026-12-25", "days": 30 },
  "totals": { "views": 1520, "visitors": 410, "sessions": 530 },
  "previousTotals": { "views": 1100, "visitors": 300, "sessions": 390 },
  "daily": [ { "date": "2026-11-26", "views": 0, "visitors": 0 } ],
  "topProducts": [ { "slug": "giay-a", "name": "Giày A", "path": "/products/giay-a", "views": 120, "visitors": 80 } ],
  "topBlogs": [ { "slug": "bai-viet-b", "name": null, "path": "/blogs/bai-viet-b", "views": 40, "visitors": 35 } ],
  "generatedAt": "2026-12-25T03:00:00Z"
}
```

- `views` là lượt xem trang, `visitors` là số người dùng khác nhau, `sessions` là số phiên truy cập (các metric
  `screenPageViews`, `totalUsers`, `sessions` của GA4).
- Kỳ thống kê là `days` ngày lịch gần nhất theo giờ `Asia/Ho_Chi_Minh`. GA4 chia ngày theo múi giờ của property, nên
  property phải đặt múi giờ Việt Nam. `previousTotals` là `days` ngày liền trước kỳ.
- `daily`: mỗi ngày một phần tử, cũ nhất trước; ngày không có truy cập vẫn có với giá trị `0`. Tổng `visitors` của
  `daily` có thể lớn hơn `totals.visitors` vì một người vào nhiều ngày chỉ được tính một lần trong cả kỳ.
- `topProducts`, `topBlogs`: tối đa 10 trang chi tiết xem nhiều nhất, không gồm trang danh sách `/products` và `/blogs`.
  `name` là tên hiện tại trong hệ thống, `null` khi không còn bản ghi có slug đó. Các đường dẫn khác cách viết của cùng
  một slug được gộp lại; khi đó `visitors` là con số gần đúng.
- Kết quả được giữ trong bộ nhớ khoảng 10 phút theo từng giá trị `days`; `generatedAt` là lúc lấy số liệu. Bản thân GA4
  cũng cần thời gian xử lý, nên số liệu của một hai ngày gần nhất có thể còn tăng.
- Chưa cấu hình (thiếu một trong hai biến bên dưới): vẫn trả 200 với `configured: false`, `range` đầy đủ, các tổng bằng
  `0` và các danh sách rỗng.
- Không gọi được Google, quá thời gian chờ, hoặc cấu hình sai: 503 `ANALYTICS_UNAVAILABLE`. Nguyên nhân nằm trong log của
  backend (dòng `Could not read Google Analytics`).

### Các bước bật thống kê (chủ shop)

1. Trong Google Analytics, mở property GA4 của website → **Admin → Property details**: đặt **Reporting time zone** là
   Việt Nam (GMT+07:00) và ghi lại **Property ID** (dãy số; không phải mã `G-…`).
2. Vào [Google Cloud Console](https://console.cloud.google.com), tạo hoặc chọn một project → **APIs & Services →
   Library** → tìm **Google Analytics Data API** → **Enable**.
3. **IAM & Admin → Service Accounts → Create service account** (không cần gán role). Mở service account vừa tạo →
   **Keys → Add key → Create new key → JSON**; file key được tải về máy.
4. Quay lại Google Analytics → **Admin → Property access management** → thêm email của service account
   (`…@….iam.gserviceaccount.com`) với quyền **Viewer**.
5. Đặt hai biến trên Heroku (app tự khởi động lại):

```bash
heroku config:set -a <app-name> \
  GA4_PROPERTY_ID='<property-id>' \
  GA4_SERVICE_ACCOUNT_JSON="$(base64 < key.json | tr -d '\n')"
```

`GA4_SERVICE_ACCOUNT_JSON` nhận nội dung file JSON hoặc base64 của nó. File key là bí mật: không commit, không gửi cho
người khác; đặt biến xong thì xoá file. Nếu lộ, xoá key trong Google Cloud rồi tạo key mới.

## 16. Sao lưu dữ liệu

Chỉ tài khoản có vai trò `ADMIN` hoặc `super_admin` (đọc từ database, không phải từ token); vai trò khác nhận 403
`ACCESS_DENIED`. Mỗi lúc chỉ chạy một lượt sao lưu; gọi thêm trả 409 `BACKUP_IN_PROGRESS`. Khi bật thông báo Telegram,
mỗi lượt tải (`GET /backups/download` và `GET /admin/backups/images`) báo một tin vào nhóm: tài khoản, thời gian, địa chỉ IP.

- `GET /admin/backups` → `{ "collections": 19, "documents": 21849, "images": 1800, "imageBytes": 335491200, "running": false,
  "imageMonths": [ { "month": "2026-12", "images": 120, "imageBytes": 35491200 } ] }`. `imageMonths`: các tháng có ảnh,
  mới nhất trước, để chọn khi chỉ sao lưu ảnh của một tháng.
- `GET /admin/backups/images[?month=2026-12]` → `{ "guide": "…", "month": null, "files": [ { "path": "2026/12/25/a.jpg", "url": "https://img…/files/2026/12/25/a.jpg", "sizeBytes": 59957 } ] }`:
  danh sách mọi ảnh đang lưu (xếp theo `path`, mảng thường, không phân trang) để trang quản trị tự tải thẳng từ địa chỉ
  ảnh công khai và đóng ZIP ngay trong trình duyệt. Nhanh hơn nhiều so với tải qua backend, nhưng bucket R2 phải có CORS
  cho phép `GET` từ origin của trang quản trị. `guide` là nội dung `HUONG-DAN-KHOI-PHUC.txt`.
- `POST /admin/backups/tickets` với `{ "type": "DATABASE" | "IMAGES", "month": "2026-12" }` → `{ "ticket": "…", "expiresInSeconds": 60 }`.
  `month` không bắt buộc và chỉ có nghĩa với `IMAGES`.
- Tháng (`yyyy-MM`, sai định dạng trả 400) lấy theo thư mục tải lên của ảnh: `2026/12/25/…` với ảnh mới, `2026-12-25/…`
  với ảnh tải lên trước khi chia thư mục theo năm/tháng/ngày. Ảnh không nằm trong thư mục ngày thì tính theo thời điểm tạo
  (giờ Việt Nam).
- `GET /backups/download?ticket=…`: trả thẳng file ZIP (`Content-Disposition: attachment`, không có `Content-Length`). Không
  cần header `Authorization` để trình duyệt tự tải được; vé chỉ dùng một lần. Vé sai, hết hạn hoặc đã dùng: 403
  `BACKUP_TICKET_INVALID`.

Sao lưu tự động lên Google Drive (bật khi có ba biến `GOOGLE_DRIVE_*`, xem tài liệu deploy mục 4):

- `GET /admin/backups` có thêm `drive`, cũng là kết quả của `GET /admin/backups/drive`:
  `{ "configured": true, "running": false, "folderUrl": "https://drive.google.com/drive/folders/…", "lastDatabaseDay": "2026-12-25",
  "databaseHour": 3, "databaseIntervalDays": 7, "databaseRetention": 12, "lastRun": { "trigger": "SCHEDULED" | "MANUAL", "startedAt": "…Z", "finishedAt": "…Z",
  "ok": true, "message": "…", "files": [ { "name": "database-2026-12-25-0300.zip", "sizeBytes": 3355443 } ] } }`.
  `folderUrl`, `lastDatabaseDay` và `lastRun` là `null` khi chưa có lượt nào; `message` là tiếng Việt, hiển thị được cho admin.
- `GET /admin/backups/drive/runs?page=1&limit=20`: lịch sử, mỗi lượt sao lưu một bản ghi, mới nhất trước, dạng danh sách
  chuẩn. Mỗi phần tử: `{ "id", "trigger": "SCHEDULED" | "MANUAL", "status": "RUNNING" | "SUCCESS" | "FAILED",
  "requestedBy": "tài khoản bấm nút" | null, "startedAt", "finishedAt": "…Z" | null, "message": "…" | null,
  "files": [ { "name", "sizeBytes" } ], "totalBytes" }`. Lượt bị ngắt vì máy chủ khởi động lại được trả về là `FAILED`.
- `POST /admin/backups/drive/run`: bắt đầu một lượt sao lưu chạy nền và trả ngay trạng thái như trên (`running: true`). Theo
  dõi bằng `GET /admin/backups/drive` cho tới khi `running` là `false`. Chưa kết nối Drive: 400
  `BACKUP_DRIVE_NOT_CONFIGURED`; đang có lượt khác chạy: 409 `BACKUP_IN_PROGRESS`.

Nội dung file:

- `DATABASE`: `dump/<db>/<collection>.bson` và `.metadata.json` (index), đúng định dạng của `mongodump`. Không có
  `refresh_tokens` (phiên đăng nhập).
- `IMAGES`: `files/<path>`, trùng key trên R2. Ảnh có trong database nhưng không đọc được thì ghi vào `ANH-BI-THIEU.txt`.
- Cả hai có `HUONG-DAN-KHOI-PHUC.txt` và kết thúc bằng `manifest.json`. Lỗi giữa chừng thì kết nối bị ngắt và ZIP không mở
  được, nên không nhầm bản thiếu với bản đủ.

File chứa dữ liệu khách hàng: không lưu lên bucket R2 của ảnh vì bucket đó công khai. Cách khôi phục:
[deploy-heroku-mongodb-r2.md](deploy-heroku-mongodb-r2.md), mục 7.
