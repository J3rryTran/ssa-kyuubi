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

# Plan: Một Gateway service account JDBC, phân quyền theo người dùng LDAP

Ngày: 09/11/2026.

Trạng thái: **Người dùng báo đã chạy xong test Task 1–4. Task 5 đã cutover test:
Gateway revision 59 dùng JDBC SA, Notebook revision 6 vẫn login LDAP và gọi Gateway bằng
kyuubi-sa. Smoke kỹ thuật đã PASS; chờ người dùng tự đăng nhập hai user pilot để nghiệm thu.
Lỗi Ranger COUNT(*) được tạm hoãn theo phê duyệt, không coi là đã sửa hoặc security PASS.**

Người dùng đã xác nhận ngày 09/11/2026: pilot `hieunm29`/`khoanv26`, authentication schema
`kyuubi_auth` trong DB `kyuubi_standalone_test`, nghiệm thu interactive SQL/PySpark trước,
managed dbt để gate sau. Ngày 10/11/2026 người dùng đồng ý tiếp tục cutover test, tạm bỏ qua
lỗi Ranger đã phát hiện. Chi tiết triển khai, nghiệm thu còn lại và rollback:
[Biên bản Task 5](TASK5_JDBC_SERVICE_ACCOUNT_CUTOVER.md).

Điều chỉnh theo yêu cầu người dùng ngày 09/11/2026: tạm dùng
`hadoop.proxyuser.kyuubi-sa.users=*`, không giới hạn hai user pilot tại proxy ACL.
Yêu cầu tiếp theo cùng ngày: dùng cả `hadoop.proxyuser.kyuubi-sa.hosts=*`.
Giữ NetworkPolicy hiện có, không tự mở ingress; Hadoop proxy ACL không còn giới hạn IP nguồn.

Chi tiết: [Báo cáo Task 0](TASK0_JDBC_SERVICE_ACCOUNT_PREFLIGHT.md).

## 1. Mục tiêu và phạm vi

- Người dùng đăng nhập Notebook bằng LDAP, ví dụ `hieunm29`, `khoanv26`.
- Notebook backend dùng duy nhất một credential `kyuubi-sa` để gọi Gateway.
- `kyuubi-sa` là một bản ghi trong authentication database, không cần tồn tại trong LDAP/Keycloak.
- Gateway xác thực service account bằng JDBC, kiểm tra proxy ACL, rồi sử dụng effective user
  cho Profile, session, allocation và kiểm tra quyền dữ liệu qua Spark AuthZ/Ranger.
- User được Ranger cho phép thì chạy được; user không có quyền bị từ chối dù backend dùng cùng SA.
- Ưu tiên reuse provider/proxy/client hiện có; không thêm auth mode hoặc custom provider mới.
- Giữ nguyên lựa chọn JDBC/S3 Engine Profile store, Spark catalog và cơ chế điều phối compute.

Hai repo triển khai:

| Repo | Phần việc |
| --- | --- |
| `/root/kyuubi-standalone-compute` | Authentication DB scripts, Gateway Helm, proxy ACL, tests |
| `/root/notebook-api` | Credential mapping/Secret, kiểm tra identity, Helm, tests và runbook |

Đợt đầu nghiệm thu interactive Notebook SQL/PySpark. Sau đó kiểm tra managed dbt trên runner
tin cậy nếu tính năng này nằm trong đợt triển khai được duyệt; không mặc định bật scheduled jobs.

Không thuộc phạm vi:

- Xây hệ thống quản lý account/password mới trên UI hoặc API.
- Bỏ LDAP của Notebook, đổi OIDC flow, hoặc thay account người dùng bằng SA trên UI.
- Tạo account LDAP mới, đổi dữ liệu Profile hoặc đổi metadata database tự động.
- Phát shared SA secret cho browser hoặc máy CLI của từng người dùng.
- Bật `doAs`, chỉnh `current_user()`, thay quyền HDFS/S3 hoặc cam kết sandbox cho Python tùy ý.
- Cam kết production-ready/zero-downtime chỉ sau một demo hai user.

## 2. Contract danh tính cần giữ

```text
hieunm29 -> Notebook xác thực LDAP -> phiên đăng nhập hieunm29
                                     |
                                     v
                          Backend xác thực Gateway bằng kyuubi-sa
                          + proxy identity hieunm29
                                     |
                                     v
                          Gateway JDBC xác thực SA
                          + proxy ACL cho người/nguồn được phép
                                     |
                                     v
                          Session effective user = hieunm29
                                     |
                                     v
                          Spark AuthZ -> policy Ranger của hieunm29
```

| Thành phần | Danh tính/nguồn dữ liệu |
| --- | --- |
| Người đăng nhập Notebook | Principal đã xác thực qua LDAP |
| Gateway authenticated/real user | `kyuubi-sa` |
| Gateway effective/session user | User LDAP hoặc Ranger mapping được server cho phép |
| Profile owner/allocation owner | Effective user, không phải SA |
| Ranger access request user | Effective user do Spark Engine truyền vào plugin |
| PostgreSQL login của provider | Role DB chỉ đọc authentication table, khác logical SA |
| Kubernetes ServiceAccount | Quyền Kubernetes, không quyết định danh tính Ranger |

Quy tắc bắt buộc:

- Notebook giữ `auth.mode=ldap`. Gateway dùng `CUSTOM` với
  `JdbcAuthenticationProviderImpl` cho password/Thrift và HTTP Basic theo bộ cấu hình đã trao đổi;
  các tham số DB/query vẫn là `kyuubi.authentication.jdbc.*`. Native `JDBC` là cách chọn provider
  tương đương, không phải một provider khác.
- Principal/proxy user không lấy tùy ý từ body/header/query của browser.
- Không đổi `ComputeIdentityPolicy.Identity.authenticatedUser` của Notebook thành SA:
  field này đang thể hiện danh tính đăng nhập Notebook, không phải Gateway real user.
- Giữ nguyên kiểm tra quyền sở hữu document/session/execution tại backend. Gateway có thể cho
  real-user SA quản lý các session mà SA đã tạo; credential SA không phải credential cho user cuối.
- Proxy không hợp lệ hoặc sai credential phải fail closed; không fallback thành anonymous,
  không chạy dưới danh tính SA và không rẽ sang engine interactive khác để che lỗi.
- LDAP bind/search account và credential backend gọi Gateway là hai chức năng riêng.
  Account LDAP bind hiện hữu có thể vẫn cần thiết; chỉ có một SA dùng gọi Gateway.
- Tắt LDAP không làm JDBC SA ngừng xác thực, nhưng không bảo đảm đăng nhập/recheck Notebook
  tiếp tục hoạt động. Không dùng điều này làm chế độ bypass LDAP.

## 3. Những phần đã có để reuse

- Gateway `kyuubi-common/.../authentication/JdbcAuthenticationProviderImpl.scala`:
  query `${user}`/`${password}` được bind bằng prepared statement; có dòng trả về là auth thành công.
- Gateway `TFrontendService.getProxyUser` và `AuthUtils.verifyProxyAccess`:
  authorize proxy bằng Hadoop configuration rồi lấy session user.
- `ComputeApiSupport`: API quản lý đọc `X-Kyuubi-Proxy-User` sau authentication/proxy validation.
- `SparkOperation`, `ExecutePython`, `AuthZUtils`, `AccessRequest`: truyền session user vào Ranger.
- Notebook `LdapServiceAccount.basicHeader`: tạo Basic header, không bind credential đó vào LDAP.
- Notebook `ComputeIdentityResolver`, `ExecutionComputeIdentity`, `KyuubiRestClient`,
  `GatewayComputeClient`: đã có đường service credential + proxy identity.
- Notebook `ManagedComputeGateway`: đã có Basic credential và proxy header cho managed jobs;
  nhãn LDAP trong code không tự chứng minh Gateway bắt buộc xác thực LDAP, nhưng cần test JDBC thật.
- Helm đã có Secret reference, `hadoopConf.coreSite`, `secretKeys.ldapServiceAccountPassword`.

Các nhận định trên dựa trên source, chưa phải chứng nhận E2E cho tổ hợp Notebook LDAP + Gateway JDBC.

## 4. Các lựa chọn và contract pilot

| Hạng mục | Đề xuất |
| --- | --- |
| Logical Gateway SA | `kyuubi-sa`, không cấp quyền admin |
| Authentication storage | Đã chốt schema `kyuubi_auth` trong DB hiện có `kyuubi_standalone_test` |
| Quan hệ với metadata DB | Có thể dùng cùng DB, nhưng không đổi `kyuubi.metadata.store.jdbc.*` |
| Hash | `pgcrypto` bcrypt, cost benchmark từ mức tối thiểu 10; không MD5/plaintext |
| Secret | Ngẫu nhiên mạnh, ví dụ 32 byte mã hóa base64url; không vượt giới hạn 72 byte của bcrypt |
| User pilot | Đã chốt `hieunm29`, `khoanv26`; đã xác nhận cả hai có trong LDAP |
| Proxy scope pilot | Theo yêu cầu mới: `users=*` và `hosts=*`; giữ NetworkPolicy hiện có |
| Mạng pilot | Môi trường dev cô lập hiện có; TLS bắt buộc trước production |
| Config Notebook | Reuse `auth.ldap.serviceAccount`; ghi rõ đây là credential gọi Gateway |
| UI/custom config | Không thêm UI, không thêm auth mode mới |
| Managed dbt | Gate riêng sau interactive; chỉ runner/CLI host tin cậy |

Hai user mục tiêu đã có trong `ou=notebook-demo,dc=lakehouse,dc=local`, nhưng chưa nằm trong
Notebook userFilter/proxy allowlist hiện tại. Việc cập nhật runtime thuộc Task 2/3, không làm
trong preflight. Có thể dùng Alice/Bob đang được phép để lấy baseline luồng cũ, nhưng không
được đánh đồng baseline này với nghiệm thu pilot hoặc JDBC SA mới.

`users=*` chỉ mở phạm vi user mà SA được proxy, không bỏ xác thực credential SA hoặc quyền
Ranger/Profile. Gateway JDBC không dùng rule này để xác minh user proxy có thật trong LDAP;
Notebook phải lấy effective user từ principal đã đăng nhập, không từ input tùy ý của browser.
Ai giữ credential SA và truy cập được Gateway có thể yêu cầu đại diện bất kỳ username,
kể cả user có quyền dữ liệu cao. Chỉ backend/runner tin cậy giữ secret; rà soát lại phạm vi này
trước production. Hai user pilot vẫn là cặp nghiệm thu, không còn là allowlist Gateway.
Với `hosts=*`, Hadoop proxy ACL không còn lọc source IP; NetworkPolicy vẫn là lớp độc lập.

## 5. Task triển khai

### Task 0 — Chốt contract và preflight chỉ đọc

- [x] Xác nhận DB/schema, hai user pilot và phạm vi interactive trước, managed dbt gate sau.
- [x] Xác nhận hai release Ready; Notebook không còn CrashLoop tại thời điểm khảo sát.
- [x] Kiểm tra DB/PostgreSQL/quyền quản trị: PG 16.15; pgcrypto available nhưng chưa cài;
  schema/table/reader role mới chưa có. Phát hiện pg_hba host authentication đang dùng trust.
- [x] JDBC driver `postgresql-42.7.2.jar` có trên cả hai Gateway.
- [x] Kiểm tra LDAP DN, userFilter, Ranger mapping của hai user; tạo user trong Ranger không
  đồng nghĩa tạo user trong LDAP.
- [ ] Bảng demo/baseline SQL: plugin và policy cache version 26 đã xác nhận, nhưng Metastore
  chưa có schema/bảng `demo_ranger.ranger_probe`; chưa chạy allow/deny SQL/PySpark.
- [x] Ghi nhận release revisions, tag/digest image, non-secret config, old SA/Secret references,
  nguồn IP thực tế mà Gateway nhìn thấy và trạng thái workload đang mở: inventory đã ghi,
  Task 5 đã xác nhận peer IP Notebook cũ là 10.42.0.100 từ audit trước cutover.
  Không dùng IP pod này như địa chỉ cố định sau rollout.
- [x] Rà soát dbt profiles trên host hiện tại và ghi rủi ro direct LDAP/NONE clients.
  Chưa có inventory các client ở máy khác; cần xác nhận riêng trước cutover.

Đạt khi: có baseline hai user và danh sách thay đổi rõ ràng, không còn giả định về DB/DN/source IP.
Hiện Task 0 chưa được đánh dấu PASS toàn bộ. Các thiếu hụt và điều kiện trước cutover được
ghi trong báo cáo; không tạo fixture/đổi ACL hoặc chạy Task 1 tự động để che các gate này.

### Task 1 — Provision authentication storage và lifecycle SA

Repo Gateway; đã thêm `deploy/jdbc-auth/` với SQL, CLI quản trị, unit/integration tests.
Người dùng đã báo chạy test thành công. Task 5 đã cài extension, tạo role/SA/Secrets
và kích hoạt cấu hình; benchmark bcrypt theo tải vẫn là kiểm tra production riêng.
Xem [handoff Task 1](TASK1_JDBC_SERVICE_ACCOUNT_HANDOFF.md) và
[runbook](../deploy/jdbc-auth/README.md).

- [x] Thêm SQL schema/table `kyuubi_auth.kyuubi_service_accounts`: username duy nhất, hash,
  enabled, description, created_at; không lưu plaintext secret.
- [x] Thêm bước init kiểm tra/cài `pgcrypto` có kiểm soát, không từ request authentication.
- [x] Thêm SQL role PostgreSQL đọc auth table; từ chối role đặc quyền/quyền ngoài phạm vi.
  Role mới là NOLOGIN, phải đặt password riêng và bật LOGIN trước Task 2.
- [x] Script provision mặc định một logical SA `kyuubi-sa`, sinh secret vào file private 0600;
  DB chỉ lưu bcrypt, không tự ghi vào Secret của release đang chạy.
- [x] Script chạy lại không tự rotate/enable lại SA, không in secret hoặc đưa vào command history.
- [x] Có disable/enable/rotate với version guard; không hứa rotation không downtime với một hash.
- [x] Không đưa DDL auth account vào Flyway Notebook hoặc tự sinh account trong Gateway startup.
- [x] Viết unit tests và test PostgreSQL container riêng cho đúng/sai/blank secret, account
  không tồn tại/disabled, hash lỗi, DB lỗi, quyền reader, idempotency, concurrency và rotation.
- [x] Người dùng báo đã chạy test Task 1 thành công.
- [ ] Benchmark bcrypt cost theo tải xác thực thực tế trước production.
- [x] Sau khi duyệt áp dụng DB: init/provision thật, đặt credential reader riêng và chuyển
  secret tới Kubernetes Secret/secret manager theo mapping Task 2/3; verify bằng role reader.

Query cần dùng `SELECT 1 ... WHERE ... enabled = TRUE`, không trả một dòng boolean false:
provider hiện tại chỉ kiểm tra có dòng hay không. Query mẫu phải fully qualify bảng/hàm phù hợp
với nơi cài extension và giữ nguyên placeholder prepared statement, không nối chuỗi credential.

Đạt khi: auth storage và bootstrap idempotent, fail closed, không làm thay đổi store Profile.

### Task 2 — Gateway Helm: JDBC authentication và proxy ACL

Repo Gateway; đã thêm `charts/kyuubi/values-jdbc-service-account.yaml`,
[runbook](../charts/kyuubi/JDBC_SERVICE_ACCOUNT.md) và
[handoff Task 2](TASK2_JDBC_SERVICE_ACCOUNT_HANDOFF.md).
Task 2 chuẩn bị source/chart/tests; người dùng đã báo chạy test.
Task 5 mới áp dụng Secret và rollout cấu hình trên cluster test (Gateway revision 59).

- [x] Chọn native provider bằng `CUSTOM` + `custom.class`/`custom.basic.class` như đã trao đổi,
  không viết provider mới; DB/query dùng các key chuẩn `kyuubi.authentication.jdbc.*`.
- [x] Overlay trỏ DB `kyuubi_standalone_test`, bảng/query `kyuubi_auth`, role `kyuubi_auth_reader`;
  chưa coi database thật đã provision hoặc được nghiệm thu.
- [x] Nối Secret file vào launcher Bash; config private 0600 trong RAM, không giả định env tự map.
  Giữ nguyên placeholders và thêm test render cùng Java Properties decoding thật.
- [x] Không đưa password vào values/ConfigMap/Git, JVM args hoặc biến môi trường password.
- [x] Thêm `hadoop.proxyuser.kyuubi-sa.users=*` vào XML hiện có khi bật overlay;
  `hadoop.proxyuser.kyuubi-sa.hosts=*` theo yêu cầu mới nhất, giữ NetworkPolicy.
  `proxyHosts` trong file mẫu là `["*"]`; vẫn hỗ trợ CIDR nếu muốn thu hẹp sau này.
- [x] Không thêm quyền S3/Spark/Ranger hoặc Kubernetes; chỉ thêm proxy ACL và mount Secret.
- [x] Hai replica tham chiếu cùng config/Secret version; launcher lỗi không fallback NONE.
- [x] Pilot overlay tắt managed helper; managed runner/binding để gate sau, không mở ngầm.
- [x] Viết regression cho overlay order và giữ các khối string config; auth được ghi sau cùng.
- [x] Giữ nguyên Spark/Ranger/Iceberg, PVC, Profile store, metadata URL, ZK và image; có test so sánh.
- [x] Viết test render với defaults cũ thiếu nhóm mới, missing/partial Secret và invalid config.
- [x] Người dùng báo đã chạy test chart/launcher Task 2.
- [ ] Hoàn thiện baseline Task 0 và credential Notebook Task 3 trước cutover;
  verify JDBC/REST/Thrift/Ranger thật ở các gate tiếp theo.
  Source IP được giữ làm hạng mục audit, không là điều kiện điền ACL khi `hosts=*`.

Đạt khi: Gateway xác thực JDBC và authorize proxy đúng, render không rò secret/đổi store.

### Task 3 — Notebook: tách credential Gateway khỏi LDAP bind

Repo Notebook: đã thêm `notebook-helm/values-jdbc-service-account.yaml` và test hồi quy.
Handoff: `/root/notebook-api/docs/compute/TASK3_JDBC_SERVICE_ACCOUNT_HANDOFF.md`.
Các mục đánh dấu dưới đây là code review/test đã viết, **không phải test đã chạy PASS**.

- [x] Giữ `auth.mode=ldap`, LDAP URL/DN/TLS hoặc dev guard và cookie/CSRF protection.
  Pilot filter giữ Alice/Bob, thêm `hieunm29`/`khoanv26` đã duyệt.
- [x] Set `auth.ldap.serviceAccount.username=kyuubi-sa`; lấy password từ Secret reference.
  Giai đoạn này giữ key/class legacy để tránh thêm config và phá tương thích.
- [x] Giữ LDAP bind DN/password phục vụ tìm user/recheck; không thay chúng bằng JDBC SA.
  Bỏ fallback chart dùng bind password cho Gateway; test bốn tổ hợp inline/external.
- [x] Nếu dùng Secret key riêng cho Gateway password, tận dụng `secretKeys` hiện có;
  không thay toàn bộ Secret rồi làm mất DB password hoặc encryption key cũ.
- [x] Kiểm tra source và thêm mock HTTP cho identity của API Profile/Start/Stop,
  OpenSession/SQL/Python/cancel/cleanup; không sửa thuật toán lifecycle.
- [x] Giữ `X-Kyuubi-Proxy-User` ở management APIs và key OpenSession hiện có
  `hive.server2.proxy.user` (Gateway cũng hỗ trợ `kyuubi.session.proxy.user`).
- [x] Kiểm tra source: Ranger mapping lấy từ repository/internal-token API, không có public setter;
  user không tự đổi mapping thành user khác hoặc chèn proxy identity từ browser.
- [x] Kiểm tra source và thêm test background reaper/recovery dùng credential đúng mục đích, không đổi
  effective user của session đã lưu và không tự mở session thay thế khi kết quả chưa rõ.
- [x] Viết test hai user cùng Basic credential SA nhưng khác proxy user; kiểm tra Access.toString redaction.
- [x] OIDC/no-oidc giữ hành vi cũ; thêm test chart, giữ các regression auth/CSRF hiện có.
- [x] Người dùng báo đã chạy xong test Task 3; chart đã vá nil guard và defaults-dependent tests.
- [x] Task 5 chuẩn bị Secret key mới, giữ key LDAP bind/DB/encryption và xác nhận không còn session cũ.
- [ ] Nghiệm thu LDAP login + Gateway JDBC/proxy + Ranger thật ở các Task 4/5.

Đạt khi: LDAP login vẫn hoạt động, Gateway credential tách riêng, owner vẫn là người dùng.

### Task 4 — Test integration JDBC/proxy và regression

Code/test được đánh dấu là đã viết, không có nghĩa integration đã chạy PASS.
Xem [handoff Task 4](TASK4_JDBC_SERVICE_ACCOUNT_HANDOFF.md).

- [x] PostgreSQL fixture riêng cho authentication, không dùng DB đang có dữ liệu làm unit test.
- [x] Gateway HTTP Basic thực sự đi qua JDBC provider, không chỉ gọi trực tiếp method mock.
- [x] Thrift OpenSession/SASL đi qua native JDBC + proxy; launch operation bị mock,
  không chứng nhận Spark engine hoặc managed dbt CLI end-to-end.
- [x] Với `users=*` và `hosts=*`, proxy ACL không từ chối chỉ vì username/source ngoài cặp pilot.
  Giữ test sai credential và không để browser thay principal/proxy.
  Thử header giả mạo source trên đường không tin cậy; không dựa vào raw X-Forwarded-For.
- [x] SQL-injection-shaped credentials được thử qua HTTP/JDBC thật, không authenticate.
- [x] Reuse LDAP in-memory test Task 3: Gateway SA không cần tồn tại trong LDAP; bind credential khác
  vẫn hoạt động và recheck user không bị thay bằng JDBC query.
- [x] Thêm HTTP Profile CRUD/ETag/owner, Open/Close và hai REST endpoint.
  Reuse Notebook Connect/Restart/Close, unknown-open recovery, stale cleanup và OIDC regression.
  Hai endpoint cùng fixture không thay thế gate HA với các replica độc lập.
- [x] Reuse Helm render tests Task 2/3 cho missing/partial config, auth query placeholders, default flags,
  overlay order, và secret không xuất hiện trong ConfigMap.
- [x] Thêm Notebook boundary test: security filter/controller/resolver/HTTP client,
  browser không tự đổi principal/proxy/mapping; Gateway phía test này là WireMock.
- [x] Người dùng báo đã chạy hết test Task 4 sau khi sửa lỗi compile.
- [ ] NetworkPolicy enforcement, identity qua Spark/Ranger và independent replica/failover:
  nghiệm thu ở Task 5, không claim từ mock engine/SQLite fixture.

Reuse các suite hiện có:

- Gateway: `JdbcAuthenticationProviderImplSuite`, `EngineProfilesResourceSuite`,
  `ComputeSessionAccessSuite`, `ProfileAwareSessionCoordinatorSuite`.
- Notebook: `ComputeIdentityPolicyTest`, `ComputeIdentityResolverTest`,
  `ExecutionComputeIdentityTest`, `LdapAuthenticatorTest`, `GatewayComputeClientTest`,
  client/profile session tests và `scripts/helm-check.sh`.

Trong giai đoạn triển khai, agent sửa code/tests và cung cấp lệnh; người dùng tự chạy build/test.
Không tự đánh dấu PASS cho test chỉ mới được viết hoặc mới render được chart.

### Task 5 — Cutover test có kiểm soát và nghiệm thu Ranger

Checkpoint mới nhất ngày 10/11/2026: **đã cutover theo yêu cầu tiếp tục, tạm bỏ qua lỗi Ranger**.
Gateway 59 và Notebook 6 đã Ready; HTTP Basic/SASL, owner/proxy, SQL/PySpark đọc cột và
engine tạo lại sau Stop đã có smoke thật. Hai user pilot được proxy trực tiếp bằng SA
trên đường test tin cậy; người dùng vẫn cần tự login LDAP hieunm29/khoanv26 trên UI.
Alice/Bob đã login LDAP và kiểm tra Profile/CSRF/chống giả proxy qua Notebook thật.
COUNT(*)/SELECT 1 FROM bảng vẫn là known issue, không đánh dấu Ranger security PASS.
Chi tiết kết quả và giới hạn nằm trong biên bản Task 5.

- [x] Được duyệt thực hiện Task 5; backup values/manifest/history private, xác minh SA cũ còn dùng được.
- [x] Provision schema/SA/reader role và hai Secret references; giữ nguyên các key cũ.
- [x] Render đối chiếu values mới với release đang chạy trước khi kích hoạt.
- [x] Xác định peer IP Notebook từ audit; chạy baseline trên bảng demo, đóng các session/engine demo.
- [ ] Xử lý và nghiệm thu lỗi no-column projection/COUNT(*) — tạm hoãn theo phê duyệt pilot.
- [x] Được duyệt tiếp tục trên test với ngoại lệ Ranger; xác nhận credentials rollback còn dùng được.
- [x] Chuẩn bị schema/SA/Secret và hai bộ values trước; không phục vụ user với cấu hình nửa cũ/nửa mới.
- [x] Có cửa sổ bảo trì: tạm scale Notebook về 0, xác nhận không còn workload/session cũ,
  đặc biệt các session được tạo bằng real user `notebook-service-demo`.
- [x] Roll Gateway JDBC/proxy ACL, chờ cả hai replica Ready; rồi roll Notebook credential mới.
  Không để traffic auth chạy ngẫu nhiên qua Gateway LDAP/JDBC đang trộn lẫn trong rolling update.
- [x] Dùng `--reset-then-reuse-values` và kiểm tra rendered diff;
  với Helm cũ, dùng bộ values đã reconcile tường minh, không tự `--reset-values` mất Secret/LDAP.
- [x] Không tạo lại PostgreSQL/Ranger/LDAP/Notebook DB; giữ Profile/PVC hiện hữu.
  Chỉ tạo rồi xóa các Profile tạm do lượt test này tạo.
- [x] Giữ nguyên hai image tag; Gateway revision 59, Notebook revision 6, không rebuild image.
  Chỉ rebuild thành phần có code/runtime artifact thay đổi; dùng tag mới nếu phải rebuild.
- [x] Kiểm tra cả hai Gateway replica và engine mới sau Stop; không coi đây là test failover đầy đủ.
- [ ] Người dùng tự login LDAP hieunm29/khoanv26 để nghiệm thu Notebook SQL/PySpark trên UI.

Matrix nghiệm thu, chạy trên bảng demo riêng đã xác nhận tồn tại:

| Case | Kết quả bắt buộc |
| --- | --- |
| User A login LDAP | Đúng canonical username, không hiển thị SA làm người đăng nhập |
| User B login LDAP | Độc lập cookie/session với A |
| A/B gọi Gateway qua Notebook | Cùng authenticated SA, effective user tương ứng A/B |
| A đọc bảng được cấp quyền bằng SQL/PySpark | Thành công |
| B đọc cùng bảng không được cấp quyền | Ranger authorization denied, không phải lỗi thiếu bảng/kết nối |
| B dùng Profile/session/execution handle của A qua Notebook | Bị từ chối bởi kiểm tra quyền backend |
| Forged proxy/mapping từ browser | Không thay được identity đã xác thực |
| Sai SA secret | Bị từ chối; không tạo engine trái phép |
| Nguồn khác với `hosts=*` | Không bị Hadoop proxy ACL chặn chỉ vì IP; kiểm tra NetworkPolicy riêng |
| Không có proxy trên request người dùng cần proxy | Không âm thầm thực thi dưới SA |
| Restart engine / Gateway HA | Identity và owner không đổi, không trộn compute hai user |

Ranger chỉ được cấp quyền cho user/group thực tế; không cấp quyền dữ liệu rộng cho SA để làm
test xanh. Policy theo LDAP group cần kiểm tra group sync/mapping riêng; JDBC không tự đồng bộ group.

Minh chứng gồm real user, effective user, session/allocation/request ID nếu có, kết quả allow/deny
và log quyết định Ranger; không chụp Authorization header/password. Nếu chưa có audit sink,
không tuyên bố đã nghiệm thu Ranger Audit UI. `current_user()` không phải tiêu chí duy nhất.

Đạt khi: toàn bộ matrix interactive PASS, LDAP login không regress, lỗi thiếu proxy fail closed.

### Task 6 — Gate managed dbt/SQL client và hoàn tất bàn giao

- [ ] Nếu được đưa vào scope: kiểm tra `ManagedComputeGateway`, JOB binding, heartbeat,
  SQL/Python connections cùng effective user, completion/cancel và cleanup với JDBC SA thật.
- [ ] Trusted runner config chỉ cho phép managed path; không thay proxy ACL hoặc quyền Ranger.
- [ ] Kiểm tra wrapper/prepare response/log/artifact có lộ shared SA credential hay không.
- [ ] Chỉ chạy CLI có service credential trên runner host tin cậy. Nếu adapter cần SA password
  trên máy user, đường đó chưa được nghiệm thu; binding ngắn hạn không tự thay thế JDBC auth.
- [ ] Không sửa scheduler/UI để demo; không tự mở direct LDAP login vào Gateway khi đang JDBC-only.
- [ ] Viết runbook ngắn: provision, Secret keys, overlay order, import/upgrade khi cần,
  lệnh test, dấu hiệu auth fail/proxy fail/Ranger deny và cách rollback.
- [ ] Ghi rõ account disable không tự bảo đảm mọi session/engine đã mở được đóng ngay;
  có thao tác thu hồi session/binding khi vận hành yêu cầu.

Đạt khi: scope client được công bố rõ, không phát secret chung cho người dùng và không claim
managed jobs PASS chỉ nhờ interactive PASS.

## 6. Rollback

1. Dừng nhận workload mới; đóng/drain session JOB và interactive của cấu hình mới bằng
   đường có quyền, không xóa pod/DB/PVC hàng loạt.
2. Giữ revision values và credential LDAP SA cũ để khôi phục; backup nhạy cảm dùng mode 0600
   và umask trong subshell, không để `umask 077` lan sang quy trình build image.
3. Khôi phục cặp cấu hình tương thích: Gateway LDAP + proxy ACL cũ và Notebook credential cũ.
   Không chỉ rollback một release rồi coi như auth đã khôi phục.
4. Kiểm tra cả hai Gateway replica và Notebook Ready, LDAP login, Profile và một truy vấn baseline.
5. Không drop authentication schema/table hoặc thay đổi metadata/Notebook DB khi rollback.
   Disable SA mới sau khi xác nhận không còn workload phụ thuộc; rotation/drop là bước quản trị riêng.

## 7. Điều kiện trước khi gọi production-ready

- TLS cho LDAP và Notebook -> Gateway; bảo vệ kết nối DB theo yêu cầu môi trường.
- Giới hạn mạng, proxy ACL/group mapping, quyền DB, bảo vệ/rotation Secret và audit đầy đủ.
- Xử lý mất kết nối authentication DB phải fail closed; đánh giá availability vì auth phụ thuộc DB.
- Chính sách thu hồi user LDAP và phiên đang mở được kiểm chứng, không bypass khi directory lỗi.
- Đánh giá thêm Python sandbox, direct S3 credentials và dữ liệu ngoài Spark SQL/DataFrame.
- Không coi shared SA là bằng chứng user cuối đã xác thực; trust boundary nằm ở backend Notebook.

## 8. Thứ tự và checkpoint duyệt

```text
Duyệt contract/scope -> Task 0 -> Task 1 -> Task 2 -> Task 3 -> Task 4
  -> Duyệt cutover -> Task 5 -> Task 6 nếu nằm trong scope
```

- [x] Người dùng yêu cầu bắt đầu Task 0 và xác nhận DB/schema, pilot users, phạm vi interactive.
- [ ] Từng task code hoàn tất, người dùng chạy và xác nhận test tương ứng.
- [ ] Có phê duyệt riêng trước mọi thay đổi DB, LDAP, Secret, policy Ranger hoặc rollout cluster.
- [ ] Interactive và managed/dbt có trạng thái nghiệm thu tách biệt.

## 9. Tài liệu tham chiếu

- [Kyuubi 1.10.3 JDBC authentication](https://kyuubi.readthedocs.io/en/v1.10.3/security/jdbc.html).
- [Hadoop 3.3.4 proxy users](https://hadoop.apache.org/docs/r3.3.4/hadoop-project-dist/hadoop-common/Superusers.html).
- [PostgreSQL 16 pgcrypto](https://www.postgresql.org/docs/16/pgcrypto.html).
- [OWASP password storage](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html).
- [Plan standalone hiện tại](PLAN_STANDALONE_NOTEBOOK_ENGINE_PROFILE.md).
- [Engine Profile store JDBC/S3 hiện tại](JDBC_ENGINE_PROFILE_HANDOFF.md) — khác authentication DB.
