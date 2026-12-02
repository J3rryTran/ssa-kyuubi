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

# Task 2 — Gateway JDBC service account

**Cập nhật Task 5 ngày 10/11/2026:** đã provision DB/Secrets và cutover cluster test:
Gateway revision 59, Notebook revision 6. Giữ images cũ; chỉ đổi chart/Secret mapping.
Smoke kỹ thuật đã PASS; user login pilot và ngoại lệ Ranger được theo dõi trong
[biên bản Task 5](../../plans/TASK5_JDBC_SERVICE_ACCOUNT_CUTOVER.md).
Các bước dưới đây vẫn là runbook cho operator, không phải lệnh cần chạy lại ngay.

## 1. Bạn cần chỉnh gì?

Chỉ chỉnh overlay `charts/kyuubi/values-jdbc-service-account.yaml`:

- `url`: DB auth đã provision ở Task 1; không phải nơi chọn store Engine Profile.
- `passwordSecret.name/key`: Secret chứa password PostgreSQL của `kyuubi_auth_reader`.
- `proxyHosts`: đã đặt `["*"]` theo yêu cầu cho pilot, tức `hosts=*`, không giới hạn IP
  tại proxy ACL. Khi cần thu hẹp lại, thay bằng danh sách CIDR nguồn đã kiểm chứng.

`jdbcAuthentication` chỉ là nhóm giá trị Helm phục vụ render/mount, không phải namespace
config mới trong Kyuubi core. Không viết thêm authentication provider.

Gateway sẽ dùng đúng bộ cấu hình đã trao đổi:

```properties
kyuubi.authentication=CUSTOM
kyuubi.authentication.custom.class=org.apache.kyuubi.service.authentication.JdbcAuthenticationProviderImpl
kyuubi.authentication.custom.basic.class=org.apache.kyuubi.service.authentication.JdbcAuthenticationProviderImpl
kyuubi.authentication.jdbc.driver.class=org.postgresql.Driver
kyuubi.authentication.jdbc.user=kyuubi_auth_reader
```

URL/query được chart bổ sung, password chỉ được ghép ở startup. Khối auth ghi sau cùng nên
LDAP/NONE trong các khối values cũ không đổi provider trở lại. Dòng LDAP cũ có thể còn trong
file; giá trị cuối cùng mới có hiệu lực. Không dùng CLI/JAVA_OPTS để override authentication.

Proxy ACL được nối vào `core-site.xml` hiện có:

```xml
<property>
  <name>hadoop.proxyuser.kyuubi-sa.users</name>
  <value>*</value>
</property>
<property>
  <name>hadoop.proxyuser.kyuubi-sa.hosts</name>
  <value>*</value>
</property>
```

`hosts=*` bỏ giới hạn nguồn tại Hadoop proxy ACL. Vẫn giữ NetworkPolicy hiện hữu
`kyuubi-ldap-demo`, chỉ cho pod Notebook đúng nhãn trong cùng namespace truy cập REST/Thrift.
Tên resource vẫn có “ldap” để tái sử dụng resource cũ, không có nghĩa Gateway còn dùng LDAP.
Nếu muốn nhận nguồn khác/cross-namespace thì phải thiết kế lại scope, không mở ngầm trong overlay này.

`users=*` cho phép SA yêu cầu bất kỳ username, không tự chứng minh user đó có trong LDAP.
Notebook phải lấy danh tính từ principal đăng nhập; không nhận proxy tùy ý từ browser.
Không giao credential SA cho user cuối, kể cả để chạy dbt CLI cá nhân.
Với cả `users=*` và `hosts=*`, ai có credential SA và truy cập được Gateway có thể chọn
bất kỳ danh tính nào. NetworkPolicy là lớp riêng, không phải giới hạn IP của proxy ACL;
không coi cấu hình pilot này là chính sách production mặc định.

## 2. Ba credential không được nhầm lẫn

| Credential | Nơi sử dụng |
| --- | --- |
| Password PostgreSQL `kyuubi_auth_reader` | Gateway JDBC provider kết nối DB; Secret `kyuubi-jdbc-auth-db-v1/password` |
| Secret logical `kyuubi-sa` ở Task 1 | Notebook gọi Gateway; được cấu hình ở Task 3, không dùng làm DB password |
| LDAP bind/search password hiện có | Notebook tìm/recheck user LDAP; không thay bằng secret của SA JDBC |

Overlay không thay metadata password, LDAP bind, S3 credentials, image hoặc PVC.

## 3. Password vào Gateway như thế nào?

1. Kubelet mount một key Secret read-only vào riêng container Gateway. Chart không tạo
   Secret, không đọc giá trị Secret bằng `lookup` và không thêm quyền Kubernetes.
2. Bash launcher đọc file, copy các file config vào thư mục private trong `/dev/shm` (RAM).
3. Escape backslash đúng Java Properties rồi append native JDBC password.
4. Đặt `KYUUBI_CONF_DIR` cho process Gateway tới thư mục mới và exec nguyên command/args cũ.

Không có password trong ConfigMap, JVM args hoặc biến môi trường JDBC password.
SQL giữ nguyên `${user}` và `${password}` cho prepared statement, không shell-expand.
Config runtime có mode 0600, directory 0700; không mount lên PVC, không đổi fsGroup/runAsUser.
Mount Secret mode 0444 để UID không-root hiện tại đọc được mà không sửa ownership PVC;
mount này chỉ có trong Gateway container. Không thêm sidecar không tin cậy vào pod đó.

Launcher nhận password DB reader không rỗng, tối đa 4096 ký tự ASCII in được, không
whitespace/NUL, cho phép một LF cuối file. Độ mạnh password do chính sách DB/DBA kiểm soát;
nên dùng secret ngẫu nhiên mạnh. Đây không phải giới hạn bcrypt 72 byte của logical SA.

Image hiện tại cần Bash/coreutils và `/dev/shm` writable. Thiếu Secret/key hoặc password
không hợp lệ thì pod không mở Gateway, không rơi về NONE. Launcher giữ nguyên locale gốc.
Readiness/liveness vẫn dùng lệnh status local; chúng không đăng nhập JDBC.

Không dùng `cat` file config private, `set -x` hoặc chụp Secret để lấy minh chứng.
DB-side parameter logging cũng phải được kiểm soát; launcher không thay DBA bảo vệ audit/log DB.

## 4. Tự chạy test trước — không cần cluster hoặc rebuild image

Cần Python 3.10+, Helm và JDK 17 (Java source-file mode). Có thể dùng venv quản trị Task 1:

```bash
cd /root/kyuubi-standalone-compute
source /root/.venvs/kyuubi-jdbc-auth/bin/activate
python -m pip install -r charts/kyuubi/tests/requirements.txt

python -m unittest discover \
  -s charts/kyuubi/tests -p 'test_jdbc_authentication.py' -v
```

Test chỉ render chart offline và chạy launcher với dữ liệu giả trong thư mục tạm.
Không gọi Kubernetes/PostgreSQL thật. Case Java đọc config bằng `java.util.Properties` để
kiểm tra escaping/password/placeholders và quyền file thật, rồi dọn thư mục test chính nó tạo.
Thiếu Helm/JDK sẽ có test skip: không coi đây là nghiệm thu đầy đủ.

Các case đã viết: CUSTOM cho REST/Thrift; overlay order; users=* và hosts; Secret reference;
không đổi Spark/Ranger/Profile/metadata/PVC/RBAC; values cũ thiếu nhóm mới; thiếu/sai config;
query đồng bộ Task 1; invalid secret fail closed; actual Java Properties decoding.

Có thể kiểm tra format theo quy trình repo; không cần build dist chỉ để chạy test Helm.

## 5. Chuẩn bị DB/Secret — chỉ sau khi duyệt áp dụng môi trường thật

Đọc `deploy/jdbc-auth/README.md` trước:

- Đúng schema/table/pgcrypto và logical `kyuubi-sa` đã provision.
- Role `kyuubi_auth_reader` có password riêng và LOGIN; verify auth query bằng chính role reader.
- PostgreSQL live hiện có HBA trust theo Task 0: đặt password không tự biến trust thành SCRAM.
  Không claim DB password authentication an toàn trước khi DBA xử lý HBA/mạng.
- Gate baseline Ranger SQL/PySpark vẫn chưa được đóng bởi chart này. Source IP còn hữu ích
  cho audit/thu hẹp policy sau này, nhưng không còn là điều kiện điền proxy ACL với `hosts=*`.

Nếu DBA đã cung cấp password reader trong file private ngoài Git, ví dụ đường dẫn dưới đây,
operator có thể tạo Secret riêng (không tự tạo/đổi password DB bằng lệnh này):

```bash
kubectl create secret generic kyuubi-jdbc-auth-db-v1 -n kyuubi \
  --from-file=password=/root/.local/share/kyuubi-jdbc-auth/reader-v1.password
```

Không dùng file `kyuubi-sa-v1.secret` ở đây. Secret đã tồn tại thì kiểm tra phiên bản, không
xóa/ghi đè mù quáng. Có thể đặt immutable sau khi kiểm tra key/password đúng.
Rotation dùng tên Secret mới, ví dụ v2, và cập nhật overlay để cả hai pod restart cùng version;
đổi nội dung Secret cũ không cập nhật file config đã copy trong RAM của Gateway đang chạy.

## 6. Render/deploy khi đã đủ gate

Giữ thứ tự: values deployment hiện tại đầy đủ → LDAP/dev overlay hiện tại → JDBC overlay cuối.
`kyuubiDefaults`, `extraDefaults`, `sparkDefaults` và `coreSite` là string: không tự merge từng dòng.
Overlay mới không khai báo lại các khối này, không làm mất cấu hình S3/Ranger/metadata.

Sau khi kiểm tra URL/Secret reference trong overlay (mẫu đã đặt `proxyHosts: ["*"]`):

```bash
helm template kyuubi charts/kyuubi -n kyuubi \
  -f charts/kyuubi/values-test-local.yaml \
  -f charts/kyuubi/values-ldap-dev.yaml \
  -f charts/kyuubi/values-jdbc-service-account.yaml \
  > /tmp/task2-gateway-rendered.yaml
```

Render này dùng chart defaults + file trong Git, không tự chứa mọi override của release thật.
Phải đối chiếu cấu hình release hiện tại, nhất là tag image, trước khi upgrade. Không áp dụng
`values-test-local.yaml` với tag cũ mặc định lên một release đang dùng image mới hơn.

**Không upgrade riêng Gateway JDBC rồi kỳ vọng Notebook cũ tiếp tục dùng LDAP SA.**
Task 3 phải chuẩn bị credential Notebook tương ứng trước; cutover cần cửa sổ bảo trì.

Khi đã được duyệt cutover cả hai phía, với Helm hiện tại hỗ trợ `--reset-then-reuse-values`:

```bash
export KUBECONFIG=/etc/rancher/k3s/k3s.yaml
helm upgrade kyuubi charts/kyuubi -n kyuubi \
  --reset-then-reuse-values \
  -f charts/kyuubi/values-jdbc-service-account.yaml \
  --wait --timeout 10m

kubectl rollout status statefulset/kyuubi -n kyuubi --timeout=10m
```

Lệnh upgrade này lấy defaults mới, giữ values release hiện tại rồi áp overlay JDBC; không
nạp lại file local có image tag cũ. Không trộn thêm `--reuse-values` hoặc `--reset-values`.
Nếu Helm khác không hỗ trợ, dừng và chuẩn bị bộ values đã reconcile tường minh trước.

Overlay tắt managed helper cho pilot interactive. Nếu release đã có managed settings trực
tiếp trong string config, phải kiểm tra riêng; không coi cờ Helm là tự xóa mọi key managed.
Trusted runner/binding và dbt chưa được nghiệm thu trong Task 2.

## 7. Kiểm tra và khôi phục

- Cả hai pod phải Ready với cùng provider, URL, query, Secret reference và hosts ACL.
- Chỉ đọc metadata của Secret/config công khai để kiểm tra; không in password/config private.
- Kiểm thử JDBC/REST/Thrift thật, wrong secret, NetworkPolicy và Ranger thuộc các gate tiếp theo.
  Với `hosts=*` không kỳ vọng Hadoop proxy ACL từ chối chỉ vì khác source IP.
- Rà soát cấu hình OIDC/bearer/BFF cũ nếu chuyển từ deployment khác; overlay này dành cho baseline
  LDAP/dev đã khảo sát, không tự giải quyết cutover OIDC production.
- Tắt helper không tự khôi phục mọi cấu hình cũ. Khôi phục cả Gateway và Notebook theo
  revision/Secret đã ghi nhận trước cutover; không rollback riêng một phía.
- Không xóa auth table, role, PVC, Profile hoặc Secret cũ khi thử rollback.
- Task 2 không sửa Kyuubi/Notebook runtime code, nên không yêu cầu rebuild hai image chỉ vì
  thay đổi chart này. Gateway image phải đã có JDBC driver như preflight đã kiểm tra.
