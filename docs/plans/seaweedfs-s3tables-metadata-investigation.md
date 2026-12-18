# Kiểm tra lỗi `s3tables.metadata` khi dbt tạo bảng trên SeaweedFS

Phạm vi: chỉ đọc source, không truy cập cluster. Source đã đọc: SeaweedFS tag `4.33` và `4.56`, Apache Iceberg tag `apache-iceberg-1.10.0`. Mọi `file:line` dưới đây là ở tag được nêu. Chỗ chưa kiểm chứng được ghi rõ "chưa kiểm chứng".

## 0. Kết luận ngắn

- **Hướng B (stage-create tự tạo entry rồi đọc lại) không đúng ở 4.33.** Nhánh stage-create không tạo entry nào ở đường dẫn bảng. Lỗi xảy ra ở bước kiểm tra tồn tại, *trước khi* stage-create ghi bất cứ thứ gì.
- **Hướng A đúng ở mức cơ chế:** lỗi chỉ xuất hiện khi trên filer đã có sẵn thư mục `/buckets/<bucket>/<ns>/<table>` mà thiếu xattr `s3tables.metadata`. Source cho thấy các đường tạo ra thư mục như vậy (mục 3, câu 4). Việc `hooo3` cụ thể bị theo đường nào: chưa kiểm chứng (cần xem filer).
- **Nguyên nhân gốc ở 4.33:** hai handler xử lý cùng một entry theo hai cách khác nhau. `loadTable` đọc lỗi thành 404, còn `createTable` đọc lỗi thành 500.
- **Đã sửa:** GetTable trả 404 cho entry thiếu xattr từ tag **4.36** (commit `c95401b11`), tổng quát hoá ở **4.52** (commit `7d8b72c2b`). Bản mới nhất là 4.56.

## 1. Luồng client (Iceberg)

Bản Iceberg khớp stack trace: **1.10.0 hoặc 1.10.1** (hai bản giống hệt nhau ở mọi dòng đã so). So khớp các dòng `RESTSessionCatalog.java` 801/901/923, `ErrorHandlers.java` 124/243, `HTTPClient.java` 240, `BaseHTTPClient.java` 100, `CachingCatalog.java` 302, `SparkCatalog.java` (v3.5) 303. 1.7.x, 1.8.x, 1.9.x và 1.10.2 lệch ở ít nhất một dòng. Bản chính xác vẫn nên xác nhận bằng tên jar trong image.

| Bước | Dẫn chứng (`core/src/main/java/org/apache/iceberg/rest/`) |
|---|---|
| `createOrReplaceTransaction` thử replace trước, bắt `NoSuchTableException` thì chuyển sang create | `RESTSessionCatalog.java:898-902` |
| `replaceTransaction`: check endpoint, `viewExists`, rồi `loadInternal` (tức `GET` table) | `RESTSessionCatalog.java:828-834` |
| `createTransaction` gọi `stageCreate()` | `RESTSessionCatalog.java:799-801` |
| `stageCreate` gửi `POST` tới `paths.tables(namespace)` với `CreateTableRequest.builder().stageCreate()` (`stage-create: true`), kèm location nếu có | `RESTSessionCatalog.java:905-928` |
| Map lỗi: 404 → `NoSuchTableException` (hoặc `NoSuchNamespaceException`), 409 → `AlreadyExistsException`, 500 → `ServiceFailureException("Server error: %s: %s")` | `ErrorHandlers.java:111-125`, `ErrorHandlers.java:242-243` |

Hệ quả: nếu `GET table` trả 404 thì client coi bảng chưa tồn tại và gửi `POST` stage-create. Nếu `POST` trả 500 thì ra đúng `ServiceFailureException` trong log.

## 2. Luồng server SeaweedFS 4.33

Hằng số xattr: `ExtendedKeyMetadata = "s3tables.metadata"` (`weed/s3api/s3tables/handler.go:25`).

| Việc | Vị trí |
|---|---|
| Ghi xattr khi tạo bảng | `s3tables/handler_table.go:217-228` (`ensureDirectory` → `setExtendedAttribute`) |
| Đọc xattr khi `GetTable` | `s3tables/handler_table.go:306`; lỗi được map ở khoảng dòng 316-320 |
| Sinh lỗi `attribute not found` | `s3tables/filer_ops.go:14`, `filer_ops.go:98-105` |
| Chuỗi `failed to get table: %v` (500) | `s3tables/handler_table.go:320` |
| Tiền tố `all filers failed, last error:` | `weed/s3api/s3api_handlers.go:114` (chỉ là lớp bọc khi thử các filer, không phải nguyên nhân) |

## 3. Trả lời 5 câu hỏi (4.33)

**1. `handleCreateTable` có đọc `stage-create` không? Làm gì trên filer, theo thứ tự nào?**
Có. `iceberg/types.go:79` khai báo trường, `iceberg/handlers_table.go:111` đọc cờ. Thứ tự trong `handleCreateTable` (`handlers_table.go:93`):
1. Kiểm tra tồn tại bằng `GetTable` (dòng 184-203).
2. Nếu `StageCreate` (dòng 208): ghi metadata vào vùng staging `.iceberg_staged/...` (`stage_create.go:21,42` và `handlers_table.go:209-211`), ghi marker (dòng 215), rồi trả `LoadTableResult` (dòng 217-222).
3. Nhánh stage-create không tạo entry nào ở `/buckets/<bucket>/<ns>/<table>` và không ghi xattr. Xattr chỉ được ghi ở nhánh không stage (dòng 226 trở đi) và ở lúc commit.

**2. Trước khi tạo có gọi get table không? Entry thiếu xattr trả 404 hay 500?**
Có, ở `handlers_table.go:184-203`. Gặp entry thiếu xattr thì trả **500**, vì chuỗi gọi như sau:
- `GetTable` trả `S3TablesError{Type: InternalError, "failed to get table: attribute not found: ..."}` (`handler_table.go:320`, `s3tables/manager.go:72-79`).
- `isNoSuchTableError` (`handlers_table.go:524-534`) dùng `errors.As` thấy kiểu `S3TablesError` và trả `false` ngay khi `Type` khác `NoSuchTable`/`NoSuchNamespace`. Nhánh so chuỗi `"not found"` phía dưới không bao giờ chạy với lỗi này.
- Dòng 201-204 trả 500 `InternalServerError` kèm đúng chuỗi trong log.

**3. `handleLoadTable` gặp entry thiếu xattr trả mã gì?**
Trả **404**. `handlers_table.go:345` dùng `strings.Contains(err.Error(), "not found")`, mà chuỗi `attribute not found` chứa "not found". Đây là điểm tạo ra hành vi lệch: client nhận 404 và chuyển sang create, còn create trả 500.

**4. Có đường nào để lại entry không có xattr?**
Có, theo source (chưa kiểm chứng đường nào đã xảy ra với `hooo3`):
- `saveMetadataFile` (`iceberg/metadata_files.go:26-57`) tạo từng cấp thư mục tới `<ns>/<table>` bằng `CreateEntry` không có xattr. Nó chạy *trước* `CreateTable` ghi xattr, ở cả `handlers_table.go:226` và `commit_helpers.go:157`. Khi `CreateTable` lỗi, code chỉ xoá file metadata (`commit_helpers.go`, nhánh `createErr`), không xoá thư mục.
- Location của stage-create là `s3://<bucket>/<ns>/<table>` (vì đường dẫn bảng và đường dẫn dữ liệu trùng nhau). Khi Spark ghi file dữ liệu bằng S3FileIO, thư mục `<ns>/<table>/data/...` được tạo qua S3 API, cũng không có xattr. Job bị huỷ hoặc commit lỗi thì thư mục còn lại.
- Ghi trực tiếp vào đường dẫn đó bằng bất kỳ S3 client nào. `s3tables.CreateTable` tự ghi chú "may already be created by object storage clients" (`handler_table.go:215-216`).

Ghi chú: log cho thấy lần chạy đầu tiên (13/11) đã lỗi, nên thư mục phải có từ trước đó. Việc `POST` bị từ chối không làm hỏng thêm gì, nên các lần chạy lại tiếp tục lỗi cho tới khi thư mục bị xoá.

**5. Sau stage-create, client commit bằng request nào? Server có xử lý không?**
Có. Client gửi `POST .../tables/{table}` (update table) với requirement `assert-create`. Server xử lý ở `iceberg/handlers_commit.go:71-95` rồi `finalizeCreateOnCommit` (`commit_helpers.go:85`). Ở lần commit này, `GetTable` gặp entry thiếu xattr được coi là "không tìm thấy" nhờ `isS3TablesNotFound` so chuỗi (`commit_helpers.go:52-62`), nên đường commit *không* lỗi như create. Sau đó `s3tables.CreateTable` chấp nhận entry thiếu xattr (`handler_table.go:169-187`) và ghi xattr.

## 4. Kết luận A/B

| Giả thuyết | Kết luận | Dẫn chứng |
|---|---|---|
| A – entry mồ côi | **Đúng về cơ chế**, vì lỗi chỉ phát sinh khi entry đã có mà thiếu xattr. Nguồn gốc cụ thể của `hooo3`: chưa kiểm chứng | mục 3, câu 2 và 4 |
| B – stage-create tự tạo entry rồi đọc lại | **Bị bác bỏ ở 4.33** | nhánh stage-create không chạm vào đường dẫn bảng (`handlers_table.go:208-222`); lỗi xảy ra ở bước kiểm tra tồn tại (dòng 184-203) |

Cần xem trên filer để chốt: `/buckets/sqllabtest/db_test/hooo3` có tồn tại không, có xattr `s3tables.metadata` không, bên trong có `data/` hay `metadata/` không. Việc này cần truy cập cluster nên chưa làm.

## 5. Bản sửa

| Mốc | Nội dung | Dẫn chứng |
|---|---|---|
| 4.36 | `GetTable` trả 404 cho entry thiếu xattr (comment "A directory without the table-metadata xattr is not a table"). 4.35 không có đoạn này (đã so `git show`), 4.34 chưa kiểm tra | commit `c95401b11` (2026-06-23, "iceberg: support table rename", #10068). Cùng bản có `e744b5f2e` (#10075, nhận biết table-exists qua lỗi bọc) |
| 4.52 | Tổng quát hoá: `tableMetadata()` báo thiếu xattr là cả `ErrNotFound` lẫn `ErrAttributeNotFound` | commit `7d8b72c2b` (2026-10-31, #12258) |
| 4.53 | Bảng không có location được tạo ở `<ns>/<name>-<uuid>`, không còn dùng thẳng `<ns>/<name>`; mỗi create ghi vào thư mục riêng | commits `5b1450b06` (#12473), `4f24b756b` (#12475) |
| 4.54 | Thư mục thiếu được tạo độc quyền, giảm đua giữa các create đồng thời | commit `aa901b7ac` (#12600) |
| Sau 4.56 (master, 2026-11-30) | Create có location chỉ nhận location còn trống, nếu không trả 400 | commit `8bb5c069e` (#13160), chưa thuộc tag nào |

Ở 4.56, đã đọc lại 5 câu trên: `handleGetTable` (`s3tables/handler_table.go:439`) trả 404 khi thiếu xattr; `tableMetadata()` ở `handler_table.go:1385-1396`; kiểm tra tồn tại ở `iceberg/handlers_table.go:247-258`; nhánh stage-create (dòng 277 trở đi) ghi vào vùng staging như 4.33. Chưa kiểm chứng end-to-end bằng chạy thật.

Tìm trong issue/PR của SeaweedFS với từ khoá `stage-create`, `s3tables.metadata`, `attribute not found`: không có issue nào mô tả đúng lỗi này. Các PR gần nhất là #12258, #12473, #12475, #13160 ở trên.

## 6. Thay đổi khi nâng cấp 4.33 → 4.56

Đã đọc release notes 4.34–4.56 qua lọc từ khoá (breaking, migrate, flag, helm, format...), chưa đọc toàn văn từng bản. Các thay đổi có thể ảnh hưởng:

- **Layout location của bảng mới** (4.53, #12473/#12475): bảng tạo không kèm location nằm ở `<ns>/<name>-<uuid>`. Bảng cũ giữ nguyên. Công cụ nào giả định đường dẫn `<ns>/<name>` (script dọn dẹp, phân quyền theo prefix, lifecycle) cần kiểm tra.
- **Kiểm tra quyền chặt hơn** trên catalog: `authorizeCreateTable` và `ValidateMetadataLocation` trước khi ghi (4.56, `handlers_table.go:~262-276`), ghi nhận access key theo request (#11901), xử lý prefix `/v1` kép (#11767). Có thể ảnh hưởng tới cấu hình sigv4 và identity hiện tại.
- **`RenameTable` và request S3 Tables không định tuyến** (4.53, #12446): request không route được bị từ chối.
- **Tính năng mới từ 4.36**: view, rename, register, multi-table commit (commit `0403e47ef`, `c95401b11`, `628ce5762`, `1ca628d3e`).
- **Helm** (4.52–4.56): thêm `shareProcessNamespace`, SIGHUP sidecar nạp lại S3 identities, khoá JWT mạnh hơn và security config chuyển sang Secret (#12836), `namespaceOverride`, `commonLabels`. Cần so lại `values` khi bump chart.
- **Cờ dòng lệnh**: `-idleTimeout` cho filer/webdav/iam/sftp (4.52, #12136), `filer.redirectOnRead` bị bỏ khỏi Helm (4.50, #12040).
- **Chưa kiểm chứng**: thay đổi format metadata trong filer giữa 4.33 và 4.56, và có cần migrate dữ liệu hay không.

## 7. Tái hiện

**Chưa làm.** Máy này có Docker nhưng `docker pull` các image `chrislusf/seaweedfs:4.33` và `apache/spark:3.5.5` bị từ chối xác thực, và không có `weed`, Spark hay Go cài sẵn. Tái hiện cần tải binary hoặc image bên ngoài (SeaweedFS 4.33, Spark 3.5.5, jar Iceberg 1.10.x và AWS bundle), việc này chờ bạn đồng ý.

| Lệnh | 4.33 | 4.56 |
|---|---|---|
| `CREATE OR REPLACE TABLE t1 AS SELECT 1` trên namespace sạch | chưa kiểm chứng | chưa kiểm chứng |
| Tạo thư mục `<ns>/t1` bằng S3 PUT, rồi lặp lại câu trên | chưa kiểm chứng (dự đoán: 500) | chưa kiểm chứng (dự đoán: OK) |
| `CREATE TABLE t2 (id INT)` rồi `INSERT` | chưa kiểm chứng | chưa kiểm chứng |

## 8. Đề xuất

1. **Nâng SeaweedFS lên 4.56** (bản mới nhất lúc kiểm tra, 2026-11-30). Bản này chứa cả 404 cho entry thiếu xattr và các sửa create/location. Tối thiểu là 4.36 nếu chỉ cần sửa riêng lỗi này, nhưng tôi chưa kiểm chứng 4.36 end-to-end.
2. **Trước khi nâng, xử lý `hooo3`:** xem rồi xoá thư mục mồ côi trên filer (`weed shell`: `fs.ls`, `fs.rm`), sau đó chạy lại. Việc xoá là quyết định của bạn, tôi chưa làm.
3. **Kiểm tra trên filer** các bảng/thư mục khác trong `db_test` cùng tình trạng (thư mục có nội dung nhưng không có xattr) trước khi nâng cấp, vì sau nâng cấp chúng đọc là "không phải bảng" thay vì lỗi 500.
4. Xác nhận phiên bản jar Iceberg trong image engine (`/opt/spark/jars/iceberg-spark-runtime-*.jar`).
