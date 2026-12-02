<!--
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

   http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Task 1: Authentication storage và vòng đời Gateway service account

Phạm vi: PostgreSQL 16, schema `kyuubi_auth` trong DB đã chốt `kyuubi_standalone_test`.
Đây là công cụ quản trị chạy tường minh; Gateway/Notebook không tự chạy DDL hoặc tạo account.

**Chưa áp dụng lên k3s. Chưa chạy unit/integration test.** Không thay LDAP của Notebook,
authentication của Gateway, metadata database, Engine Profile store hay Ranger.

## Hai loại credential khác nhau

- `kyuubi-sa`: logical account trong bảng auth, backend dùng để xác thực với Gateway.
  Secret ngẫu nhiên 256 bit được lưu thành file riêng quyền `0600`; DB chỉ giữ bcrypt hash.
- `kyuubi_auth_reader`: PostgreSQL login để JDBC provider đọc bảng trên.
  Mật khẩu DB riêng, không phải secret của `kyuubi-sa`. Role mới khởi tạo là `NOLOGIN`;
  DBA phải đặt mật khẩu rồi bật LOGIN trước Task 2.

Không cấp một trong hai credential này cho browser/người dùng CLI thông thường.
User Notebook vẫn đăng nhập LDAP. Quyền proxy/effective user và Ranger được nối ở các task sau.

## File và hành vi

- `schema.sql`: kiểm tra/cài `pgcrypto` tại `public`, tạo schema/table auth, kiểm tra dạng
  hash và version, không đụng bảng metadata/Profile.
- `reader-role.sql`: cấp CONNECT, USAGE và SELECT auth table; không cấp DML/DDL hoặc quyền
  đọc metadata. Refuse nếu role có đặc quyền, membership hoặc quyền trên bảng ứng dụng khác.
- `authentication-query.sql`: trả `SELECT 1` chỉ khi account enabled và secret đúng.
  Hash sai định dạng, secret trống/quá dài hoặc account không tồn tại không trả dòng.
- `service_accounts.py`: init, provision, status, verify, disable, enable và rotate.
  Dùng parameter binding; không ghép credential vào SQL hay in hash/secret.
- `tests/`: unit test không cần DB; integration test tự tạo PostgreSQL container riêng.

Init chạy trong một transaction. Không nhận schema/table/reader role có sẵn mà không có marker
do bộ script này tạo; không tự sửa quyền PUBLIC của database dùng chung. Nếu kiểm tra quyền
bị fail, DBA cần rà soát grants trước, không mở quyền rộng để vượt qua.

## 1. Cài dependency vào virtualenv quản trị riêng

Python 3.10+; không cài vào virtualenv dbt.

```bash
cd /root/kyuubi-standalone-compute
python3 -m venv /root/.venvs/kyuubi-jdbc-auth
source /root/.venvs/kyuubi-jdbc-auth/bin/activate
python -m pip install -r deploy/jdbc-auth/requirements.txt
```

## 2. Chạy test trước, chưa thay database đang dùng

Unit test:

```bash
python -m unittest discover -s deploy/jdbc-auth/tests -p 'test_unit.py' -v
```

Integration test cần Docker hoạt động, được quyền chạy container và truy cập image
`postgres:16-alpine`. Không dùng Testcontainers hay thông tin database live:

```bash
KYUUBI_JDBC_AUTH_INTEGRATION=1 \
python -m unittest discover -s deploy/jdbc-auth/tests -p 'test_postgres.py' -v
```

Test chỉ publish PostgreSQL lên cổng loopback ngẫu nhiên, bật SCRAM cho kết nối TCP,
tự dừng đúng container do nó tạo. Các lệnh TRUNCATE/ALTER trong test chỉ nhằm database
container này. Không đọc credential của PostgreSQL trên k3s. Nếu process bị kill cứng,
kiểm tra container test còn chạy trước khi dọn; không dùng prune toàn bộ host.

Phải có kết quả chạy thực tế trước khi đánh dấu PASS. Bộ test SQL này chưa thay thế
test provider JDBC trong Gateway thật và nghiệm thu Notebook/Ranger.

## 3. Chuẩn bị kết nối quản trị — chỉ làm khi đã duyệt áp dụng DB

Dùng libpq service file và passfile ngoài Git, quyền `0600`, thư mục riêng `0700`.
Không truyền password qua tham số CLI/DSN hoặc ghi vào shell history.

Ví dụ service file, không chứa password:

```ini
[kyuubi-auth-admin]
host=127.0.0.1
port=15432
dbname=kyuubi_standalone_test
user=kyuubi
```

Cổng trên chỉ là ví dụ nếu chủ động port-forward PostgreSQL về máy quản trị.
DBA xác nhận đúng endpoint/database; kiểm tra danh tính kết nối trước khi chạy init.
Passfile dùng định dạng libpq và nhập bằng editor bảo mật, không dán mật khẩu vào chat.

```bash
export PGSERVICEFILE=/root/.config/kyuubi-jdbc-auth/pg_service.conf
export PGPASSFILE=/root/.config/kyuubi-jdbc-auth/pgpass
export PGSERVICE=kyuubi-auth-admin

python deploy/jdbc-auth/service_accounts.py status
```

Trước init, status sẽ báo lỗi vì schema chưa tồn tại; đây không phải tín hiệu cho phép
bypass kiểm tra. Có thể kiểm tra kết nối bằng `psql -X -c 'SELECT current_database(), current_user'`.
Script chặn DB khác tên mặc định; `--expected-database` chỉ là guard theo tên DB, không
xác nhận endpoint/cluster thay DBA.

## 4. Init và provision — có ghi DB, không chạy tự động

Quyền quản trị cần đủ để cài extension, tạo schema/table/role và cấp quyền.
Bước này chỉ được thực hiện sau khi chọn đúng DB. Không đưa SQL này vào Flyway Notebook.

```bash
python deploy/jdbc-auth/service_accounts.py --apply init

install -d -m 0700 /root/.local/share/kyuubi-jdbc-auth

python deploy/jdbc-auth/service_accounts.py --apply provision \
  --secret-file /root/.local/share/kyuubi-jdbc-auth/kyuubi-sa-v1.secret

python deploy/jdbc-auth/service_accounts.py status
python deploy/jdbc-auth/service_accounts.py verify \
  --secret-file /root/.local/share/kyuubi-jdbc-auth/kyuubi-sa-v1.secret
```

Mặc định chỉ provision `kyuubi-sa`; chưa tạo các account người dùng LDAP trong bảng này.
Output chỉ có metadata: enabled, version và timestamps. `verify` trả exit 0 khi được nhận,
1 khi bị từ chối, 2 khi kết nối/query/file lỗi; mọi trường hợp lỗi đều không được coi là pass.

Secret file đã tồn tại phải private và hợp lệ. Script không theo symlink/hardlink, không
ghi đè file, không tự sinh secret mới cho account đã tồn tại nhưng mất file.
Chạy lại provision với cùng file giữ nguyên hash/version/enabled, kể cả đã disable.

**Giữ file secret nếu thao tác lỗi hoặc không rõ commit thành công chưa.**
Retry dùng đúng file đó; không xóa rồi tạo credential mới. Nếu file bị mất, dùng quy trình
rotate tường minh, không cố ghi đè account.

Chuyển credential từ file này sang Kubernetes Secret/secret manager là bước triển khai
Task 2/3, sau khi chốt key reference. Không commit file secret hoặc bản YAML chứa secret.

### Bật PostgreSQL reader login

Trong `psql -X` bằng kết nối quản trị đã kiểm tra:

```sql
SET password_encryption = 'scram-sha-256';
\password kyuubi_auth_reader
ALTER ROLE kyuubi_auth_reader LOGIN;
```

`\password` hỏi mật khẩu ở terminal; không viết plaintext vào `ALTER ROLE ... PASSWORD`.
Lưu credential DB reader riêng trong secret manager. JDBC provider sẽ dùng role này,
không dùng PostgreSQL superuser `kyuubi`. Chạy lại init không xóa password hoặc tắt LOGIN.

Kiểm tra query/verify bằng một libpq service riêng đăng nhập `kyuubi_auth_reader`,
không chỉ bằng admin, trước Task 2.

## 5. Disable, enable và rotate

Disable chỉ ngăn lần xác thực sau, không tự đóng session/engine đang mở:

```bash
python deploy/jdbc-auth/service_accounts.py --apply disable
```

Enable phải là thao tác riêng, có đúng secret hiện hành:

```bash
python deploy/jdbc-auth/service_accounts.py --apply enable \
  --secret-file /root/.local/share/kyuubi-jdbc-auth/kyuubi-sa-v1.secret
```

Rotate cần version lấy từ status và một file secret mới:

```bash
python deploy/jdbc-auth/service_accounts.py status

python deploy/jdbc-auth/service_accounts.py --apply rotate --expected-version 1 \
  --secret-file /root/.local/share/kyuubi-jdbc-auth/kyuubi-sa-v2.secret
```

DB dùng một hash hiện hành: sau commit, secret cũ không được nhận nữa. Chạy lại đúng lệnh
với file v2 trả `ROTATION_ALREADY_APPLIED`, không rotate lần nữa. Version lệch khác bị từ chối.
Rotate giữ nguyên disabled/enabled, không ngầm enable.

Không cam kết zero-downtime: khi Gateway dùng JDBC thật, cần cửa sổ bảo trì, cập nhật Secret
cho các backend/runner tin cậy rồi rollout/verify. Nếu disable trước rotate, chỉ enable sau
khi các client đã có credential mới. Không rollback DB bằng file secret cũ; nếu cần khôi phục,
thực hiện rotation mới có kiểm soát.

## 6. Query cho Task 2 và giới hạn

Lấy query một dòng, không kèm license comment:

```bash
python deploy/jdbc-auth/service_accounts.py query
```

Giữ nguyên placeholder `${user}`/`${password}`; JDBC provider sẽ bind từng vị trí.
Không dùng shell `eval`/heredoc có expansion khi chép query. Regex dùng `[$]` thay escape
backslash để tránh bị Properties loader nuốt ký tự. Provider chỉ kiểm tra có dòng trả về,
vì vậy không thay query bằng `SELECT secret_hash = ...` mà vẫn trả một dòng false.

- bcrypt cost mặc định 12, cho phép 10–15; benchmark theo tải xác thực trước production.
  Secret chỉ nhận 32–72 byte ASCII không whitespace để tránh bcrypt truncation.
- `pgcrypto` phải tại `public`; script từ chối namespace khác, không relocate extension dùng chung.
- DDL/DML ngoài auth schema không bị sửa. Reader không được cấp quyền CREATE/DML/đọc metadata;
  PostgreSQL có thể vẫn cấp TEMP qua PUBLIC. Đây không phải quyền ghi bảng ứng dụng.
  Grants mới do DBA cấp về sau cần audit lại.
- Preflight thấy PostgreSQL live đang dùng `trust` cho host authentication. Đặt password role
  chưa đủ chứng minh mật khẩu DB được kiểm tra: DBA phải xử lý pg_hba riêng trước production.
  Container integration dùng SCRAM, nhưng không tự đổi pg_hba của cluster.
- DB query parameter/statement logging và audit cần cấu hình không lưu bound secret.
  Tool không in credential, nhưng không thể thay DBA kiểm soát logging của PostgreSQL.
- Dùng TLS cho PostgreSQL/Gateway/LDAP trên production. Dev không mã hóa chỉ dành cho pilot cô lập.
- Chưa bật JDBC trên Gateway, chưa sửa LDAP bind, proxy ACL, Notebook hoặc trusted runners.
  Task 0 còn gate baseline/source IP; Task 1 không bỏ qua các gate này.
