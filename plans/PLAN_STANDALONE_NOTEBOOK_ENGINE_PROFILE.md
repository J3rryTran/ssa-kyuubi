# Implementation Plan — Standalone Notebook + Engine Profile JDBC/S3 + Gateway Compute Routing

> **Điều chỉnh 09/11/2026:** Compute là capability luôn có; xóa cờ `kyuubi.compute.enabled`
> và mọi nhánh bypass dựa trên nó. Key cũ false không vô hiệu hóa manager/ownership checks.
> Runtime prerequisites/schema vẫn bắt buộc; managed JOB không tự bật.
> Xem [native compute/config audit](NATIVE_COMPUTE_CONFIG_HANDOFF.md) và lệnh regression.
> Các mô tả enable flag ở phần lịch sử đã được thay thế; code mới chưa compile/test.

> **Điều chỉnh storage/config 06/11/2026:** Gateway mặc định JDBC qua metadata DB hiện có,
> S3 chỉ dùng khi chọn store class rõ ràng; không dựa vào S3 root để bật compute. Notebook
> catalog đọc authenticated Gateway APIs thay vì đọc trực tiếp S3, không cần Secret S3 reader.
> Lifecycle tự chạy cùng ComputeManager; schema-init dùng metadata key, giữ alias legacy.
> Chi tiết và lệnh test: [JDBC_ENGINE_PROFILE_HANDOFF.md](JDBC_ENGINE_PROFILE_HANDOFF.md).
> Điều chỉnh này thay các yêu cầu S3-only/direct-S3 catalog ở phần thiết kế lịch sử bên dưới.
> Code/test mới đã viết, chưa build/test hay đổi deployment; không tự migrate S3 ↔ JDBC.

> **Trạng thái:** Người dùng xác nhận test P2–P5 và đã deploy smoke; đang bắt đầu P6a LDAP dev + interactive E2E (test mới chưa chạy). P6b HA/OIDC/S3 fencing và P7 chưa nghiệm thu. Notebook đã merge OIDC vào main local; chưa nghiệm thu runtime OIDC.
>
> **Cập nhật:** 04/11/2026 — chi tiết hóa P7 thành managed compute chung, demo dbt CLI và scheduled Notebook; Persistent Python Environment tách riêng, không chặn demo. P7 mới cập nhật kế hoạch, chưa triển khai/nghiệm thu.
>
> **Ngôn ngữ:** Vietnamese; giữ nguyên tên class/API/config để dễ áp dụng vào source.
>
> **Mục tiêu:** Tách hoàn toàn Notebook backend khỏi Gateway (Kyuubi), đồng thời để **frontend Notebook tạo/sửa/xóa Engine Profile, chủ động Start/Stop/theo dõi engine, chọn Profile và chạy SQL/PySpark**. Gateway giữ quyền authorize, ghi Profile và cấp phát/thu hồi compute. **Tận dụng tối đa code đã có**, không mang Notebook UI/backend cũ trở lại Gateway.

## 0. Phạm vi, nguồn code và nguyên tắc

### 0.1. Ba repository / commit làm mốc

| Nguồn | Revision đã đối chiếu | Vai trò trong kiến trúc mới |
|---|---|---|
| [`J3rryTran/ssa-kyuubi` — `dev_redunce`](https://github.com/J3rryTran/ssa-kyuubi/tree/dev_redunce) | `d588d87380c10bfe3f5051bc60d2e8d4df50fac0` | **Base cho Gateway**: worktree `feat/standalone-compute` cùng SHA với ref local `new-origin/dev_redunce`; đã bỏ Notebook/Profile/Compute cũ |
| [`J3rryTran/ssa-kyuubi` — `dev_khoa_vdt`](https://github.com/J3rryTran/ssa-kyuubi/tree/dev_khoa_vdt) | `3f9298fa635f5617c4c875677871ad5d476041d6` | **Nguồn port** Engine Profile, S3 Store, Resolver, Compute Allocation, Binding, Lifecycle, Python Environment và tests |
| [`J3rryTran/notebook-api` — `main` local sau merge `notebook_with_oidc`](https://github.com/J3rryTran/notebook-api/tree/b38b26ebd71a40d5ff97043411f9655668eea81e) | `b38b26ebd71a40d5ff97043411f9655668eea81e` | **Notebook app độc lập và baseline OIDC cần giữ**: frontend, Notebook Service, Execution Service, HTTP/1.1 client và auth/error flow mới |

> Các SHA là **snapshot để lập kế hoạch**, không phải cam kết HEAD sẽ giữ nguyên khi thực hiện. Kiểm tra ref/working tree trước lúc code; fetch chỉ khi cần cập nhật nguồn. Phân biệt static review, merge code, test report và kiểm chứng deployment: không coi một bước là bằng chứng PASS của bước còn lại.

**Phạm vi xác minh ngày 02/11/2026:** đã đọc source Gateway tại
`/root/kyuubi-standalone-compute`, branch phát triển `feat/standalone-compute`, HEAD và ref
local `new-origin/dev_redunce` cùng `d588d87380c10bfe3f5051bc60d2e8d4df50fac0`.
SHA `15e74a5` của lần khảo sát trước là commit cha của base mới. Nguồn port vẫn là
`/root/kyuubi-custom`, `dev_khoa_vdt@3f9298fa635f5617c4c875677871ad5d476041d6`;
Notebook app ban đầu ở `153880902f411d4bc802f9928e46fe918e2d3e3d`; hiện main local đã
fast-forward qua `b0acbb6` đến `b38b26ebd71a40d5ff97043411f9655668eea81e`, trùng tree của
`origin/notebook_with_oidc` đã fetch. Tại lúc kiểm tra, main local ahead `origin/main` 2 commit,
working tree sạch; chưa push remote main. Xem baseline OIDC và các ràng buộc mới ở §0.1b.
Việc không có common ancestor là kết quả đối chiếu **hai branch Kyuubi**: two-tree diff và
`git merge-base` trả exit 1 trong repository local không shallow, nên vẫn selective port.
Không áp dụng kết luận đó cho Notebook: merge OIDC của Notebook là fast-forward an toàn.
Không fetch thêm trong lượt cập nhật tài liệu này; ref local không cam kết HEAD remote cố định.
Chưa chạy build/test OIDC mới; diff và tests có sẵn không đồng nghĩa runtime đã PASS.

### 0.1a. Hiện trạng branch đích và quyết định sau đối chiếu

| Hạng mục trên `dev_redunce@d588d87` | Hiện trạng source | Quyết định cho plan |
|---|---|---|
| `server/notebook`, `engineprofile`, `compute`, `dbt` và DDL `sql/notebook` | Không còn trong branch đích | Port core compute có chọn lọc; không coi là chỉ bật lại config |
| Notebook/SQL Web UI cũ | Không có `kyuubi-server/web-ui` trong tree đích | Không port UI cũ; không mặc định dùng `build/dist --web-ui` |
| `KyuubiRestFrontendService`, REST sessions/operations và DTO | Còn; OpenSession gọi backend trực tiếp; DTO dùng `kyuubiInstance` | Giữ API execution, thêm coordinator/authorization/error adapter |
| Thrift common hook và frontend compute hooks | Chưa có `resolveSessionConfiguration` trong `TFrontendService`; hai frontend chưa resolve/record/confirm/release compute | Port common hook trước concrete overrides, không chỉ sửa server module |
| `KyuubiApplicationManager.getKubernetesApplicationOperation` | Đã có; cùng source với bên port ở file này | Giữ nguyên; không cần restore file |
| Kubernetes lookup/delete theo allocation label | Chưa có `getApplicationByLabel`, `deleteApplicationByLabel`, `KubernetesLabeledApplication` | Port các methods/model này, giữ phần khác của branch đích |
| Arrow REST conversion | `ArrowRowSetConverter` và nhánh decode trong `OperationsResource` đã có; hai file không khác nguồn port | Reuse tại chỗ, không kéo converter từ Notebook runtime cũ |
| Python worker theo session và worker close | Đã có; `SparkSQLOperationManager`/`SparkSessionImpl` không khác nguồn port | Giữ; review patch riêng cho `ExecutePython`/Python resource, không rewrite runtime |
| Spark graceful force-exit | Flag/predicate/shutdown trong Spark engine đã có | Giữ và test regression, không triển khai lại idle shutdown fix |
| OIDC/proxy/Thrift HTTP aliases, least-privilege Spark defaults | Đã có các thay đổi riêng, một số không có trong `dev_khoa_vdt` | Base đích là authority; cấm overwrite các file core/auth bằng bản nguồn |
| S3 Helm integration | Có `envFrom`/extra volumes, chưa có `hadoopConf.coreSite` và template Hadoop riêng | Reuse knobs hiện có, thêm mount/env/checksum có điều kiện; không copy nguyên chart nguồn |
| Docker/runtime versions | Lúc khảo sát: Spark builder mặc định Python 3.11; ngày 2026-11-19 đã chuyển builder/Dockerfile sang Python 3.10. Server Dockerfile mặc định base Java 8 | Giữ Python 3.10 theo contract; deployment này dùng Java 17, không suy phiên bản runtime từ default server Dockerfile |

**Ý nghĩa:** việc tách Notebook đã hoàn thành về mặt loại bỏ source product; Engine Profile
không còn service/store/API để bật bằng ba dòng Helm cũ. ComputeManager và routing phải được
đưa trở lại như domain độc lập. SQL/PySpark execution nền đã tồn tại, nên không xây lại launcher,
Arrow decoder hay worker/session manager. Các tài liệu `plans/custom_engine_configuration_plan.md`
và `plans/strip_notebook_sql_plan.md` là lịch sử thiết kế, một số mục vẫn nói Notebook DB/UI hoặc
Arrow chưa hỗ trợ; source thực tế và bảng trên được ưu tiên cho công việc mới.

### 0.1b. Baseline Notebook sau merge OIDC — bắt buộc giữ khi làm P2–P6

Không thay đổi kiến trúc đích hoặc làm lại P1. Chỉ cập nhật điểm nối/auth contract trên nền
`notebook-api@b38b26e`, không restore các file Notebook từ bản trước merge.

| Thành phần đã có trong baseline mới | Ràng buộc cho phần tích hợp compute |
|---|---|
| `OidcLoginService`, `OidcStateHelper`, `AuthController` | Giữ server-side code exchange, PKCE/state/nonce, cookie trạng thái mã hóa `NB_OIDC_STATE` và session `NB_SESSION`; không tạo auth stack thứ hai |
| `JwtTokenVerifier`, `OidcTokenVerifiers` | Giữ verifier riêng cho access/ID token, issuer/audience/signature/expiration/typ checks; không dùng ID token để gọi Gateway |
| `AuthSessionService` | Reuse token storage mã hóa, refresh và khóa DB hiện có; không ghi raw JWT/refresh token vào Profile JSON, allocation snapshot hay Notebook execution row |
| `InternalSessionClient` | Giữ cache invalidation khi access token sắp hết hạn; xử lý riêng dependency unavailable, không xem mọi lỗi resolve là hết phiên |
| `KyuubiRestClient` | Giữ HTTP/1.1 request factory, timeouts, instance pin, direct user và approved service/proxy flow |
| `api.js`, `execution.js`, `notebook.js`, `render.js` | Reuse parser/error display/redirect guard mới; lỗi Profile không được kích hoạt logout hoặc vòng lặp OIDC |
| Notebook Helm auth config | Giữ `jwt.allowedTypes` và `tokenEndpointForwardedHeaders`; endpoint/secret/key phải nhất quán giữa services/replicas |

**Các khoảng trống phải xử lý có mục tiêu, không coi merge là đã giải quyết hết:**

1. Login hiện có thể fallback username từ ID token hoặc `sub`, còn access-token verifier và
   Gateway yêu cầu configured username claim (mặc định `preferred_username`). P3/P4 cần
   resolver/contract identity nhất quán: authenticated user dùng ACL/preference; effective user
   đã authorize dùng Profile owner/hash và engine routing. Nếu thiếu hoặc lệch identity thì
   reject rõ, không tự đổi owner/path S3 hoặc fallback service account.
2. `KyuubiRestClient.handleHttpStatusException` hiện gom phần lớn 401/403 thành
   `KYUUBI_AUTH_REJECTED`/502, 404 thành `RUNTIME_LOST`/409. P2 phải cung cấp typed compute
   errors; P3/P4 parse code + endpoint trước generic HTTP fallback, giữ riêng Profile errors.
3. `InternalSessionClient.resolve` hiện trả null khi internal HTTP non-200 hoặc exception;
   `SessionCookieFilter` có thể biến trường hợp đó thành `NB_SESSION_EXPIRED`/401.
   Khi tích hợp, dependency timeout/5xx/IdP unavailable phải được giữ là lỗi tạm thời
   (ví dụ `AUTH_BACKEND_UNAVAILABLE`/503), không xóa phiên hay redirect login sai.
4. Đọc `exp` trong client cache chỉ để quyết định refresh, không thay thế xác thực JWT.
   Không chuyển credential từ request ThreadLocal sang async/reaper một cách ngầm định;
   phải có authorized credential acquisition cho từng thao tác và identity cố định.
5. `OidcIssuerStartupProbe` chỉ ghi log self-check, không phải startup/health gate.
   Khi nghiệm thu phải kiểm token thực sự được cả Notebook và Gateway chấp nhận.

Các regression auth ở §8.2 (T30–T35) là gate của P3–P6. Đây là yêu cầu cần triển khai/test,
không phải cam kết runtime đã được xác minh sau merge. Không đổi scope: Persistent Python
Environment và managed scheduled jobs vẫn để sau; hai values Kyuubi đã copy chỉ xử lý khi
chuẩn bị deploy/test theo yêu cầu người dùng.

### 0.2. In scope (MVP)

1. Notebook Frontend hiển thị Engine Profiles mà user có quyền dùng **thông qua Notebook Backend đọc S3**, không đưa S3 credentials xuống browser.
2. Người dùng tạo/sửa/xóa Profile và Start/Stop/theo dõi engine từ frontend Notebook, qua
   Notebook Backend đến Gateway. Tạo Profile chỉ lưu cấu hình; **không tự start engine**.
3. Gateway dùng **server-owned Profile Resolver**: xác thực principal và quyền Profile, đọc cấu hình có hiệu lực từ S3, khóa các raw launch configs do client tự gửi, cấp/reuse allocation theo `(effectiveUser, profile/subdomain)`, launch hoặc attach Spark Engine.
4. SQL/Python cells chạy qua Gateway REST operation flow hiện có của `notebook-api`; session tiếp theo của cùng notebook tái sử dụng đúng **Gateway Session** nếu Profile không đổi.
5. Khi đổi Profile/Restart, tạo session mới đúng Profile, xử lý cleanup session cũ và không kill nhầm engine được session khác sử dụng.
6. Giữ nguyên OIDC, REST/Thrift và Spark engine runtime trên `dev_redunce`.
7. Giữ nguyên các khả năng compute quan trọng của `dev_khoa_vdt` về concurrency, policy, profile snapshot, lifecycle; khi chưa tích hợp đầy đủ, các phần managed JOB/dbt được **giữ cho giai đoạn sau**, không giả định đã hoạt động.
8. Run/Connect mở Notebook execution session on demand. Nút **Start Engine** là một đường
   chủ động khác để warm interactive engine; Run sau đó attach cùng allocation/engine theo
   policy. Không buộc phải bấm Start trước Run, không giữ bootstrap session sống vô hạn.
9. CRUD và engine lifecycle UI là **phạm vi bắt buộc MVP**, không còn là read-only selector
   hoặc warmup optional. Đã chốt Persistent Python Environment để sau; trước mắt dùng thư viện
   trong Spark image, Profile mang environment reference phải bị reject rõ. Managed jobs giữ
   cho giai đoạn sau; yêu cầu UI này không tự chốt các quyết định P0 còn lại.

### 0.3. Out of scope (không chặn MVP)

- Di chuyển toàn bộ Notebook document/cell/revision/scheduling cũ từ `dev_khoa_vdt` về Gateway.
- Tạo service thứ tư chỉ để quản lý Profiles; có thể tách sau khi API/data contract ổn định.
- Viết mới Spark Engine Launcher/Kubernetes scheduler khi Gateway đã có launch/discovery path.
- Thiết kế mới mọi tính năng dbt Runner, managed scheduled jobs, UI quản lý Python packages; **tái sử dụng sau khi core interactive ổn định**.
- Cho frontend gửi raw `spark.driver.*`, `spark.executor.*`, `kyuubi.engine.share.*` trong
  OpenSession để override compute. Form Create/Edit Profile chỉ được gửi cấu hình theo
  DTO/allowlist đến CRUD API; Gateway validate/lưu rồi tự dựng launch config.

### 0.4. Điều kiện bắt buộc (invariants)

- **Không khởi tạo Spark Application** chỉ vì mở Notebook, liệt kê hay chọn Engine Profile.
- Không start engine khi Create/Save Profile, mở trang quản lý hoặc refresh status. Chỉ thao
  tác Start Engine/Connect/Run mới có thể khởi tạo compute; Save không tự stop/restart engine.
- Khi engine đang hoạt động hoặc allocation chưa RELEASED, update/delete bị chặn server-side.
  User phải chủ động Stop và chờ dừng xong rồi Save/Delete; UI disable nút chỉ là hỗ trợ UX.
- **Gateway là authority** đối với Profile quyền truy cập, launch snapshot, engine identity, quota, lifecycle; S3 chỉ là cấu hình bền vững, **không phải nguồn trạng thái RUNNING**.
- **Không reuse Gateway Session khi `profileId` hoặc effective user thay đổi.** Reuse Spark Engine giữa *nhiều session* vẫn hợp lệ nếu policy cho phép.
- Engine isolation: **cùng user + cùng Profile** có thể reuse; **khác user hoặc Profile** phải tách đúng policy.
- Đổi Profile không mutate tài nguyên của Spark Engine đang chạy; cập nhật Profile cần tôn trọng policy `STOPPED` / active allocation của code cũ.
- Các key nội bộ như allocation ID/reservation/token/subdomain/engine share settings phải được **server generate hoặc validate**; không tin dữ liệu browser.
- OAuth/OIDC user, effective user, user ghi trong Profile và Spark identity phải thống nhất; proxy được phép mới có hiệu lực.

---

## 1. Kiến trúc đích

```mermaid
flowchart TB
    U[Notebook Frontend] -->|Manage Profile/engine, select, Run cell| NB[Notebook Backend: notebook-api]
    subgraph N[Notebook application — triển khai độc lập]
      NS[nb-notebook-service<br/>Document, ACL, preference, Catalog + Compute API facade]
      EX[nb-execution-service<br/>Session, execution, polling, cleanup]
      NB --> NS
      NB --> EX
    end
    NS -->|Read only; owner-scoped JSON| S3[(S3/SeaweedFS: Engine Profile docs)]
    NS -->|Profile CRUD + Start/Stop/Status; authenticated identity| G
    EX -->|OpenSession: profileId + validated identity| G[Gateway REST: dev_redunce + Compute Manager]
    G -->|Read current Profile| S3
    G --> CM[Engine Profile Service + Resolver]
    CM --> CA[Compute Allocation + Lifecycle]
    CA --> D[(Allocation metadata DB + ZooKeeper/discovery)]
    CA -->|Reuse or launch| SP[Spark Engine on Kubernetes]
    EX -->|Execute/poll/fetch/close existing session| G
    G --> SP
```

### 1.1. Ownership rõ ràng

| Dữ liệu / nghiệp vụ | Owner chính | Read access |
|---|---|---|
| Notebook document/cell/ACL | `nb-notebook-service` | Notebook UI + execution backend theo ACL |
| Profile lựa chọn của `(notebookId, userId)` | Notebook DB | Notebook UI + execution backend |
| **Engine Profile thật** (owner, config, version, Python env revision) | Gateway Compute Profile Manager; S3 storage | Notebook Catalog read-only và Gateway resolver |
| Tạo/sửa/xóa Profile, Start/Stop/status engine | Gateway compute services/API | Notebook Service là authenticated facade; UI không ghi S3 hay gọi Kubernetes |
| Gateway Session ID / Gateway instance pin | Gateway; Notebook lưu reference | Notebook Execution Service |
| Compute Allocation / binding / launch snapshot | Gateway DB (Compute Store) | Gateway & internal authorized APIs |
| Engine actual state / discovery | Gateway/Engine discovery/K8s | Notebook thông qua Gateway status API khi cần |

### 1.2. Hai đường xử lý riêng

**A — Browse/Select (no compute):**

```mermaid
sequenceDiagram
  actor User
  participant UI as Notebook Frontend
  participant NS as Notebook Service
  participant S3 as S3 Profile Store
  User->>UI: Open notebook
  UI->>NS: GET /api/v1/engine-profiles
  NS->>NS: Resolve authenticated user / owner
  NS->>S3: Read owner-scoped JSON
  S3-->>NS: Profiles + versions
  NS-->>UI: Safe DTO list
  User->>UI: Select Profile A
  UI->>NS: PUT preference (Profile A)
  Note over UI,S3: Không gọi OpenSession, không start Spark Engine
```

**B — First Run / Connect (allocate on demand):**

```mermaid
sequenceDiagram
  actor User
  participant UI as Notebook Frontend
  participant EX as Notebook Execution Service
  participant G as Gateway REST
  participant S3 as S3 Profile Store
  participant C as Compute/Discovery
  participant S as Kubernetes Spark Engine
  User->>UI: Run first cell (Profile A)
  UI->>EX: POST notebook session (engineProfileId)
  EX->>EX: Check ACL, identity & existing session/profile
  EX->>G: POST /api/v1/sessions {configs: {profile.id}}
  G->>G: Authenticate + authorize effective user
  G->>S3: Read current Profile A + version
  S3-->>G: Server-owned launch configuration
  G->>C: Acquire interactive allocation (user, Profile)
  alt Reusable engine exists
    C-->>G: Existing allocation / engine identity
  else No reusable engine
    G->>S: Launch Spark Driver/Executors
    S-->>C: Register engine
  end
  G-->>EX: Gateway session handle + owning instance
  EX->>G: Execute statement / Python operation (same session)
  G->>S: Dispatch operation
  S-->>EX: Result via Gateway polling/fetch
  EX-->>UI: Cell output
```

> `OpenSession` có thể trả về khi engine còn STARTING. Frontend/Execution Service phải xử lý readiness/operation polling thay vì coi session trả về đồng nghĩa Spark driver đã sẵn sàng. **Mỗi cell không mở session mới.**

### 1.2a. Quản lý Profile và engine độc lập với document Notebook

```text
Create/Save/Delete Profile trên UI
  → Notebook Service validate DTO + identity/CSRF
  → Gateway Compute API authorize + guard/owner lock
  → S3 owner document được cập nhật; không mở execution session

Start/Stop Engine trên UI
  → Notebook Service chuyển lệnh đến Gateway với identity hợp lệ
  → Gateway acquire/release INTERACTIVE allocation + lifecycle
  → UI poll status qua Notebook Backend; không suy ra RUNNING/STOPPED từ JSON S3

Run cell sau Start
  → Execution Service mở Notebook session riêng
  → Gateway reuse interactive allocation/engine đã warm; không tạo engine thứ hai
```

UI quản lý có thể mở từ navigation chung và từ Notebook toolbar. Profile/engine không thuộc
riêng một Notebook document: một engine có thể phục vụ nhiều Notebook sessions của cùng user.
Stop Engine phải cảnh báo sẽ ngắt tất cả sessions đang dùng interactive engine đó; Close/Restart
Session chỉ tác động phiên tương ứng, **không đồng nghĩa Stop Engine**.

### 1.3. Interactive vs managed JOB

- **Interactive Notebook:** từ Browser Run / Connect → `acquireInteractive`; reuse theo user + Profile khi policy tương thích.
- **Scheduled Notebook / dbt managed JOB:** trong `dev_khoa_vdt`, `reserveJob()` tạo allocation + subdomain riêng theo run/attempt, binding token và heartbeat; **không reuse nhầm Interactive Engine**. Duy trì các class và schema làm nền nhưng chưa chuyển mặc định mọi Notebook cell sang JOB mode.

---

## 2. Chiến lược tái sử dụng source (không full-merge mù)

### 2.1. Quyết định Git

**Chọn `dev_redunce@d588d87` làm base đã đối chiếu**. Worktree
`/root/kyuubi-standalone-compute` và branch `feat/standalone-compute` **đã được tạo**;
phát triển ở đây, không tạo lại hoặc switch workspace nguồn. Port chọn lọc từ `dev_khoa_vdt`.
`git merge-base` hiện không có kết quả; không full merge hoặc cherry-pick một commit quá lớn
chứa Notebook/UI/auth thay đổi không thuộc scope.

Workspace nguồn hiện có thay đổi chưa commit; không switch/restore trên workspace này.
Remote theo dõi là `new-origin`; không dùng nhầm `origin`. Các lệnh đọc để kiểm tra lại khi
bắt đầu task (không tự tạo/ghi đè file bằng đoạn này):

```bash
cd /root/kyuubi-standalone-compute
git rev-parse HEAD new-origin/dev_redunce
git diff --name-status HEAD 3f9298fa635f5617c4c875677871ad5d476041d6 -- \
  kyuubi-common/src/main/scala/org/apache/kyuubi/service/TFrontendService.scala \
  kyuubi-server/src/main/scala/org/apache/kyuubi/server/ \
  kyuubi-server/src/main/scala/org/apache/kyuubi/engine/ \
  externals/kyuubi-spark-sql-engine/
```

Khi cập nhật ref từ mentor bằng `git fetch new-origin` ở giai đoạn thực hiện, ghi lại SHA mới
và review delta so với baseline này trước khi đồng bộ feature branch. Dùng **SHA đã chốt** để
đọc/port từng nhóm trong §2.4;
không restore nguyên hai package rồi copy cả Notebook để chữa lỗi compile. Nếu cần mang
thay đổi chưa commit từ workspace nguồn, phải review chúng riêng thay vì mặc định thuộc SHA.

**Không chạy** `git merge --allow-unrelated-histories` trên feature branch chính. Nếu cần thử để đo conflict, dùng branch `experiment/full-merge` và hủy sau khi khảo sát; không dùng `git checkout --theirs .` / `--ours .` hàng loạt.

### 2.2. Ma trận reuse — Gateway

**Base của các file ở bảng dưới:**
`kyuubi-server/src/main/scala/org/apache/kyuubi/server/`

| Module / file | Nguồn | Hành động | Phụ thuộc phải xử lý |
|---|---|---|---|
| `engineprofile/S3EngineProfileStore.scala` | `dev_khoa_vdt` | **Port gần nguyên** S3A read/write, owner document, optimistic version + ZooKeeper lock | `NotebookConf.*` → `ComputeConf`; model `EngineProfile` → compute-domain model |
| `engineprofile/EngineProfileOwnerLock.scala` | `dev_khoa_vdt` | **Reuse nguyên tắc locking** | Chuẩn hóa config / class init |
| `engineprofile/EngineProfileStore.scala` | `dev_khoa_vdt` | **Reuse interface + factory** | `ENGINE_PROFILE_STORE_CLASS` và model Notebook |
| `engineprofile/EngineProfileService.scala` | `dev_khoa_vdt` | **Reuse policy, snapshots, validation, CRUD**; refactor dependency | `NotebookStore` → `ComputeMetadataStore` / chuyên biệt state repo; request/view/model/exception |
| `engineprofile/EngineProfileSessionConfigResolver.scala` | `dev_khoa_vdt` | **Reuse resolution + raw-config denylist + attach authorization** | Thay `NotebookException`; đồng bộ REST/Thrift, xử lý rollback |
| `engineprofile/EngineProfileRuntimeService.scala` | `dev_khoa_vdt` | **Bắt buộc port/refactor** status/start/stop/warmup/`requireStopped` cho UI mới | Nối durable allocation/reconciler, không chỉ copy transitions map local; giữ mutation guards |
| `api/v1/NotebookEngineProfilesResource.scala` | `dev_khoa_vdt` tham khảo contract | Trích CRUD/default-config/start/stop/status thành compute resource độc lập | Không copy `NotebookApiSupport`, NotebookManager, Tag Notebook hoặc comment profile revision; Python package endpoints theo capability riêng |
| `engineprofile/PythonEnvironmentService.scala` | `dev_khoa_vdt` | **Reuse business logic**, refactor persistence | `NotebookStore` hiện giữ revisions/change requests; tách store, schema & builder state |
| `engineprofile/EngineProfileRunSnapshotService.scala` | `dev_khoa_vdt` | Reuse cho dbt/managed runs (phased) | `NotebookStore` → compute run-snapshot store |
| `compute/ComputeModels.scala` | `dev_khoa_vdt` | **Port gần nguyên** | Tách models công khai, hạn chế API lộ token |
| `compute/ComputeStore.scala` + `compute/JDBCComputeStore.scala` | `dev_khoa_vdt` | **Reuse DB persistence** và schema/migration | Xác nhận schema deployment, Flyway/JDBC init, pool/transactions |
| `compute/ComputeAllocationService.scala` | `dev_khoa_vdt` | **Reuse interactive allocation và routing**; giữ JOB API | `NotebookConf`, exception, Profile Service, shared ZooKeeper locks |
| `compute/ComputeBindingService.scala` | `dev_khoa_vdt` | Reuse cho managed JOB (giữ nền) | Config, trusted-runner, token handling |
| `compute/ComputeLifecycleReconciler.scala` | `dev_khoa_vdt` | Reuse cleanup/concurrency/claim | Config, DB schema, K8s cleanup/discovery integration |
| `compute/ManagedComputeDeploymentValidator.scala` | `dev_khoa_vdt` | Reuse validate HA/DB/discovery trước bật managed lifecycle | Config |
| `kyuubi-server/.../KyuubiServer.scala` | **`dev_redunce` base**, tham khảo `dev_khoa_vdt` | Add manager init + profile-resolution/attach lifecycle hooks | **Không** lấy nguyên file cũ vì chứa `NotebookManager` |
| `kyuubi-common/.../service/TFrontendService.scala` | `dev_khoa_vdt` patch nhỏ trên base đích | Thêm protected `resolveSessionConfiguration(realUser, sessionUser, configuration)` và gọi sau auth/proxy resolution, trước backend open | **Chưa có ở đích**; phải có trước khi thêm override trong hai server Thrift frontend; default identity/no-op giữ compatibility cho engine/common callers |
| `kyuubi-server/.../KyuubiTBinaryFrontendService.scala` | **`dev_redunce` base**, port phần hooks | Hook resolve → open → confirm/rollback | Giữ OIDC/SASL logic mới |
| `kyuubi-server/.../KyuubiTHttpFrontendService.scala` | **`dev_redunce` base**, port phần hooks | Như Thrift Binary | Giữ proxy/JWT/HTTP path logic mới |
| `kyuubi-server/.../api/v1/SessionsResource.scala` | **`dev_redunce` base** | **Mới phải sửa**: REST session đi qua chính sách Profile/Allocation giống Thrift | Không gọi `be.openSession()` bypass resolver |
| `engine/KyuubiApplicationManager.scala` | Base đích, đã có accessor | **Giữ nguyên** | `getKubernetesApplicationOperation` đã tồn tại; không cần port lại |
| `engine/KubernetesApplicationOperation.scala` | `dev_khoa_vdt` patch nhỏ trên base đích | Port lookup/delete theo allocation label và model | `getApplicationByLabel`, `deleteApplicationByLabel`, `KubernetesLabeledApplication` chưa có; giữ kiểm soát context/namespace và RBAC |
| `api/v1/OperationsResource.scala`, `ArrowRowSetConverter.scala`, REST DTO | Base đích, đã có | **Giữ**, thêm auth/error guard có phạm vi khi cần | Arrow decode đã tách khỏi Notebook; không mang runtime adapter cũ sang |
| `engine/spark/SparkProcessBuilder.scala` | Base đích | **Giữ least-privilege defaults**, review PVC policy nếu bật env | Bản nguồn không có `appendK8sLeastPrivilegeConf`; restore nguyên file sẽ làm mất hardening của mentor |
| Helm + Docker/build scripts | Base đích + patch chọn lọc | Thêm S3 Hadoop ConfigMap/mount/checksum, pin runtime và builder nếu cần | `envFrom` đã có; không copy source Dockerfile/script làm mất local-JDK/Hadoop-native handling |
| `resources/sql/notebook/{mysql,postgresql,sqlite}/compute-schema-1.0.0.*.sql` | `dev_khoa_vdt` | Reuse DDL allocation/binding/reservation và additive upgrades | `JDBCComputeStore.initSchema()` đang load đúng path này; đổi path thì phải sửa loader/tests cùng lúc |
| Test suites compute/profile | `dev_khoa_vdt` | Port case/invariant, tách fixture | Nhiều suite extends `NotebookTestBase`, nên không copy nguyên test base/NotebookManager |
| SQL/Python Spark Engine runtime, REST Operation API, OIDC/JWT/Thrift | `dev_redunce` | **Giữ nguyên càng nhiều càng tốt** | Chỉ sửa khi integration tests chỉ ra cần thiết |

**Không port các phần Notebook product:** `server/notebook/NotebookManager`, document/cell/revision/ACL/routing, Notebook REST resources, `kyuubi-server/web-ui`, `NotebookStore` nguyên khối. Chúng thuộc `notebook-api` hoặc không còn cần thiết.

**Lưu ý:** 15 file trong hai package chỉ là điểm xuất phát, **không phải dependency closure**.
Phải port model, config, schema, application-manager hooks, guards và tests có chủ đích.
Không copy nguyên package `server/notebook` để chữa lỗi compile.

### 2.3. Ma trận reuse — Notebook API

| Code hiện có trong `notebook-api` | Giữ nguyên | Chỉ sửa/bổ sung |
|---|---|---|
| `nb-notebook-service` document/cell/permissions/OIDC | Có | S3 Catalog read-only, per-user preference và facade CRUD/start/stop/status đến Gateway |
| Notebook Service compute HTTP client (mới) | Reuse auth/HTTP contract hiện có | Typed client gọi Gateway, không tạo dependency ngược vào module Execution Service; factor phần chung nhỏ vào nb-common nếu cần |
| `nb-execution-service/.../KyuubiRestClient.java` | HTTP/1.1, timeouts, REST execution, instance pin và auth-rejection diagnostics của `b38b26e` | Thêm selector server-side và typed error adapter; không bỏ request factory hoặc ghi đè toàn client bằng bản cũ |
| `nb-execution-service/.../ExecutionService.java` | ACL/submit/poll/result hiện có | Profile-aware session reuse, switch, restart, cleanup/reconcile |
| `NotebookExecutionController.java` | Endpoint session hiện có | DTO `engineProfileId`; validate body; không nhận raw launch keys từ UI |
| `NotebookKyuubiSession.java` & repository | Entity + CRUD hiện có | Persist profile ID/version; query hoặc lock để chống double-open |
| `frontend/public/app/execution.js` | Run/cancel/restart/poll | Gắn Profile selector vào flow mở session, invalidate session khi đổi Profile |
| `frontend/public/app/api.js` | Same-origin cookie/CSRF, `parseErrorResponse`, `NB_SESSION_EXPIRED` redirect và anti-loop guard | Dùng helper cho Profile/Catalog/engine; lỗi quyền/cấu hình compute không được redirect OIDC |
| `frontend/public/index.html` và JS quản lý mới | App shell/toolbar hiện tại | Trang/dialog Profile CRUD, engine status/Start/Stop và selector; không restore Vue UI cũ |
| Helm/nginx/networkpolicy | Nền deployment | S3 read-only credentials ở backend; route/catalog; Gateway reachability |

### 2.4. Kết quả audit source và các gói port có thứ tự

**Gói A — Persistence và policy, tái sử dụng cao:**

- `EngineProfileStore`, `S3EngineProfileStore`, `EngineProfileOwnerLock`: giữ owner JSON,
  CRUD, version check, UTF-8 SHA-256 owner hash chữ thường và owner lock reentrant.
  Đổi import config/model có kiểm soát; không viết lại một S3 writer bằng Java trong Notebook.
- Trong `EngineProfileService.scala` còn có `EngineProfilePrincipal`, `EngineProfileSnapshot`,
  `EngineProfileTimeoutPolicy`, `EngineProfilePolicy`: giữ allowlist, dynamic-allocation
  validation, hai idle timeout, stable subdomain và cấu hình `default` từ server/Spark defaults.
- Model `EngineProfile` đang nằm trong `notebook/api/NotebookModels.scala`; giữ serialization:
  `version` có `@JsonIgnore`, token được lưu riêng trong owner document `profileVersions`.
  Đây là concurrency token nội bộ, **không khôi phục Engine Profile revision**.
- `getById()` scan các owner document và phát hiện ID trùng giữa owners; user path phải ưu
  tiên `getOwned()`. Hiện `EngineProfileService.getOwned()` còn fallback global lookup để
  phân biệt forbidden/not-found: phải giữ hoặc thay bằng error policy được chốt, không tùy
  tiện đổi quyền S3 thành read-only một object cho Gateway rồi làm hỏng lookup background.
- Giới hạn an toàn cần kiểm chứng: owner lock hiện dùng Curator acquire/release; S3 ghi bằng
  `fs.create(path, true)` rồi read-back. **Chưa thấy fencing cho writer mất ZooKeeper session
  khi PUT đang chạy**. Read-back/version field không tương đương S3 conditional PUT/CAS.
  Port được cơ chế hiện tại, nhưng không tuyên bố chống stale writer hoàn chỉnh; thêm test
  mất lock/session và ADR về fencing/conditional write phù hợp SeaweedFS trước production.

**Gói B — Allocation, routing và lifecycle, giữ thuật toán nhưng thay wiring:**

- `ComputeModels`, `ComputeStore`, `JDBCComputeStore`: giữ unique open-engine key/attempt,
  immutable launch snapshot, version CAS và controller-generation claim. JDBC implementation
  không import `NotebookStore`; vẫn load DDL dưới `sql/notebook/` và dùng
  `kyuubi.metadata.store.jdbc.*` của **Gateway**, không tự dùng MariaDB của Notebook app.
- `ComputeAllocationService.acquireInteractive()` dùng engine identity gồm discovery namespace,
  effective user, `USER`, `SPARK_SQL`, subdomain. Reuse engine phải giữ các thành phần này.
  Reserve allocation **chưa launch engine**; backend OpenSession mới khởi động/attach.
- `routingConfiguration()` phải được giữ: resources/Python mount từ snapshot, timeout cleanup,
  allocation labels cho driver/executor và server-owned share keys. Không chỉ port đoạn tạo
  subdomain. Hai idle timeout khác vai trò; hiện routing chung dùng
  `clientSessionCleanupConfig`, còn `notebookSessionConfig` là helper riêng. P2 phải quyết định
  cách áp dụng Notebook timeout cho REST mà không cho client tự nâng timeout/giả workload.
  **Đã chốt trong P2:** mọi Profile interactive session REST/Thrift đều nhận
  `notebookRuntimeIdleTimeout` làm `kyuubi.session.idle.timeout` nếu được cấu hình;
  engine idle/operation cleanup vẫn theo policy riêng. Không nhận clientType từ browser để
  đổi quyền/timeout. Khi thiếu Notebook timeout, giữ client-session cleanup fallback của P1.
- `ComputeLifecycleReconciler` cùng `KyuubiComputeEngineController` giữ claim/takeover, retry,
  UNKNOWN không thành RELEASED, registration timeout và late-launch grace. Phải port thêm
  Kubernetes label methods/model ở §2.2; accessor application-manager đã có, không port lại.
  Không tìm/kill pod bằng tên Profile.
- `reserveJob()`/binding có thể port theo capability sau MVP; quota hiện tại giới hạn **JOB**,
  không phải quota interactive. Không quảng bá global interactive quota từ code này.

**Gói C — Các điểm nối dễ bị mất khi bỏ NotebookManager:**

- `KyuubiServer.resolveEngineProfileSessionConfiguration`, `recordComputeEngineReference`,
  `confirmComputeAttach`, `releaseComputeAttach` hiện tìm manager qua REST frontend.
  Chuyển sang ComputeManager độc lập; không còn yêu cầu `kyuubi.notebook.enabled=true`.
- Port common `TFrontendService` hook trước: branch đích chưa có extension point này. Hai
  Thrift frontend giữ vòng resolve → open → record reference → confirm hoặc release
  reservation; hiện mang pending context bằng ThreadLocal. Reuse thứ tự và policy, không
  copy ThreadLocal sang REST async. REST `SessionsResource` hiện chưa đi qua resolver.
- `NotebookManager.initialize()` đang cài `onBeforeUpdate`, `onBeforeDelete`,
  `onBeforePublishPythonEnvironment`, `onHasOpenComputeAllocation`. Callbacks mặc định của
  Profile Service là no-op: quên wiring thì compile vẫn được nhưng mất guard. ComputeManager
  phải gắn lại kiểm tra open allocation + discovery, rồi cleanup Python state/PVC nếu bật.
  Nếu dbt chưa port, không instantiate `DbtWorkspaceService` chỉ để giữ callback; tách active-run
  guard nhỏ, hoặc tắt hẳn entrypoint dbt chưa hỗ trợ. Không bỏ guard cho workload còn được bật.
- Reuse lịch chạy reconciler/reaper và shutdown tài nguyên trong `NotebookManager.start/stop`,
  nhưng chỉ lấy phần compute/Python/run lease; không mang theo document/runtime Notebook cũ.

**Gói D — Python Environment và dbt, phụ thuộc cần cắt rõ:**

- `ComputeAllocationService` đã nhận `Option[PythonEnvironmentService]`, nhưng
  `EngineProfileSessionConfigResolver` hiện bắt buộc nhận Python service, run snapshot service
  và binding service. Không thể gọi tất cả là optional mà giữ nguyên constructor/resolve.
  Trích capability interfaces và reject rõ request thuộc capability chưa bật; không fallback
  sang interactive khi có managed binding không hợp lệ.
- `EngineProfileService` chỉ gọi một nhóm state-store cho delete guard:
  `listPendingPythonEnvironmentChangeRequests()`. Trích interface nhỏ; không kéo toàn bộ
  `JDBCNotebookStore` vào Gateway chỉ vì method này.
- Python service dùng create/get/list/update environment revisions và change requests,
  `claimCollectingPythonEnvironmentChangeRequests`, `listBuildingPythonEnvironmentProfileIds`,
  `deletePythonEnvironmentState`. Trích repository giữ nguyên atomic claim và SQL transaction;
  reuse builder Job, COMPLETE marker, no-op build, mount config và PVC ownership checks.
- Run lease service dùng đúng bốn methods: `createEngineProfileRunSnapshot`,
  `getEngineProfileRunSnapshot`, `touchEngineProfileRunSnapshot`,
  `deleteExpiredEngineProfileRunSnapshots`. Hiện row là identity/version lease; service đọc lại
  current Profile, **không phải kho immutable full config snapshot**. Immutable launch material
  nằm ở `ComputeAllocation.launchSnapshot`. Không đánh đồng hai cơ chế khi port dbt.
- Nếu chưa hỗ trợ persistent env, từ chối Profile có `pythonEnvironmentRevisionId`; không
  âm thầm bỏ mount. Nếu cần giữ env production, nâng repo/builder integration vào MVP và port
  đúng metadata tables; JSON S3 một mình không đủ khôi phục trạng thái env/PVC.
- Spark-side Python support đã đối chiếu: `SparkSQLOperationManager` giữ worker theo
  session handle, `ExecutePython`/Python resources thực thi code, `SparkSessionImpl` đóng worker
  khi đóng session; hai file này đã có và không khác bên nguồn, **giữ tại chỗ**. Đừng nhầm
  chúng với Notebook product chỉ vì có config/comment mang tên notebook. Delta thực sự ở
  `ExecutePython.scala` gồm sửa PYTHONPATH append chuỗi thành một path entry (`.:+`), còn
  Python resource có shared pip path refresh, plot capture, pip list/uninstall semantics.
  Không copy nguyên resource: nhánh uninstall bên nguồn báo đã queue persistent rebuild,
  nhưng backend mới chưa queue thì thông báo đó là sai. Port theo capability và regression test.

**Gói E — Regression tests, tái sử dụng case thay vì cả Notebook fixture:**

- Port `S3EngineProfileStoreSuite`, `EngineProfileServiceSuite`,
  `EngineProfileSessionConfigResolverSuite`, `ComputeStoreSuite`,
  `ComputeAllocationServiceSuite`, `ComputeBindingServiceSuite`,
  `ComputeLifecycleReconcilerSuite`, `ManagedComputeDeploymentValidatorSuite` và Python suite
  nếu bật capability tương ứng.
- Tạo fixture compute-only (`ComputeTestBase` đề xuất) dùng JDBC test DB và embedded ZooKeeper;
  không port `NotebookTestBase` nguyên khối vì nó khởi tạo NotebookManager.
- Các case đã có gồm owner isolation, concurrent reservation/attach, profile mutation guard,
  claim takeover, binding expiry/revoke, immutable allocation snapshot và cleanup retry.
  Cần thêm REST integration, session-generation/recovery bên Notebook và lock-loss S3; tests
  hiện có không tự chứng minh behavior trên branch đích hoặc SeaweedFS production.

---

## 3. Refactor Compute Domain: tách khỏi Notebook backend cũ

### 3.1. Tạo composition root mới trong Gateway

Đề xuất `ComputeManager` (hoặc `ManagedComputeManager`) — **class mới**, chỉ làm nhiệm vụ wiring và lifecycle, không triển khai lại các thuật toán có sẵn:

```text
ComputeManager (new)
  ├── EngineProfileStore -> S3EngineProfileStore (reuse)
  ├── ComputeMetadataStore / ProfileStateStore (new extracted interface)
  ├── EngineProfileService (refactor existing)
  ├── PythonEnvironment capability (refactor existing; enabled theo scope)
  ├── ComputeStore -> JDBCComputeStore (reuse)
  ├── ComputeAllocationService (reuse)
  ├── ComputeBindingService (reuse; managed capability)
  ├── EngineProfileRunSnapshotService (reuse; optional MVP)
  ├── EngineProfileSessionConfigResolver (reuse)
  ├── EngineProfileRuntimeService (required: status/start/stop/warmup + guards)
  └── ComputeLifecycleReconciler (reuse)
```

**Không giữ** `KyuubiRestFrontendService.notebookManager` làm cách lấy compute services. `KyuubiServer` và các frontend phải nhận một `ComputeManager` độc lập với REST frontend/Notebook UI và có lifecycle `initialize/start/stop` rõ ràng. Cẩn thận thứ tự init (store/schema/ZK → service → reconciler → REST/Thrift endpoints).

Manager mới cần compute enable/schema-init policy riêng, không phụ thuộc
`NOTEBOOK_ENABLED`/`NOTEBOOK_SCHEMA_INIT`. Có thể giữ nguyên các key Profile/Compute hiện
có và FQCN `S3EngineProfileStore` để giảm thay đổi Helm. Đăng ký guards trước khi expose
API; lỗi initialize phải đóng pool/ZK client đã mở, shutdown phải dừng scheduler trước
khi đóng store. Việc tách manager **không phải** mang nguyên NotebookManager rồi đổi tên.

### 3.2. Tách domain types và exceptions

Các file `engineprofile/*`, `compute/*` đang import từ `org.apache.kyuubi.server.notebook.api` hoặc `NotebookConf`:

- `EngineProfile`, `EngineProfileView`, `UpsertEngineProfileRequest`, `EngineProfileRunSnapshot`, `PythonEnvironmentRevision`, `PythonEnvironmentChangeRequest`, status/enum cần thiết → **compute domain DTO/model**; giữ shape/serialization tương thích S3 JSON đang có.
- `NotebookException`, `NotebookErrorCode` → **ComputeException/ComputeErrorCode** hoặc adapter trả Kyuubi-compatible errors. Chỉ thay lớp ngoại lệ; không nới quyền truy cập.
- `NotebookConf.ENGINE_PROFILE_*`, `COMPUTE_*` và Python environment settings → **`ComputeConf`** (cùng config keys nếu có deployment đang dùng); không copy toàn bộ 704 dòng `NotebookConf`.
- Các API REST Profile CRUD và engine lifecycle **bắt buộc cho MVP mới** → resource compute
  riêng (`/api/v1/engine-profiles`), không kế thừa `NotebookApiSupport`. Notebook Backend
  chuyển lệnh, Gateway authorize và là single writer đối với S3.

### 3.3. Tách persistence có kiểm soát

`S3EngineProfileStore` quản lý document Profile; **không chứa toàn bộ state của Python environment / run snapshots**. `EngineProfileService`, `PythonEnvironmentService`, `EngineProfileRunSnapshotService` hiện phụ thuộc `NotebookStore` cho một số metadata bền vững.

- Trích interface nhỏ (`ComputeMetadataStore`) với đúng methods thực sự được gọi; dùng JDBC implementation/migration mới hoặc adapter tới các bảng đã có, tùy triển khai.
- Giữ chính sách optimistic version/locks, uniqueness, transactional updates/heartbeats có sẵn.
- Không dùng S3 làm mutex/transaction log hoặc trạng thái engine đang chạy.
- **Không thay đổi format JSON S3 trong MVP**. Nếu đổi schema, phải có versioned migration và backward-compat test, tránh làm mất Profile đã có.
- S3 read-only catalog nên **dùng DTO và parser tối thiểu** hoặc shared versioned schema module; không clone toàn bộ server Scala into Java.
- Gateway Compute DB và Notebook application DB là hai ownership boundary; có thể cùng hạ
  tầng nếu deployment chọn nhưng không tự động dùng chung schema/migration owner. Gateway
  JDBC loader hiện không phải Flyway của Notebook app. Quyết định giữ/đổi resource path,
  table names, schema-init flag và compatibility trước khi viết migration.

### 3.4. Kiểm tra trước khi bật lifecycle

- Metadata DB dùng chung giữa Gateway replicas; schema Compute Store đã khởi tạo đúng.
- Discovery/ZooKeeper, distributed locking, engine registration, Kubernetes labels/cleanup và permissions sẵn sàng.
- `COMPUTE_LIFECYCLE_ENABLED` ở code cũ mặc định disabled: **không tự bật production** khi chưa có test stop/timeout/orphan/restart.
- Khi MVP đã ghi interactive allocations, phải chọn rõ cơ chế quan sát/retire chúng. PoC cần
  bật reconciler có kiểm soát hoặc cung cấp đường retirement tương đương rồi kiểm tra
  RESERVED → STARTING → ACTIVE → RELEASING → RELEASED; không để row RESERVED/open tồn tại
  mãi sau khi engine chết rồi chặn vĩnh viễn update/delete Profile.
- `S3AFileSystem`, Hadoop AWS JARs, S3 endpoint credentials và Spark binary thực sự có trong runtime image/volume; **`SPARK_HOME` env một mình không đủ**.

### 3.5. Những thay đổi riêng của base đích phải giữ

- `FRONTEND_THRIFT_HTTP_PATH_ALIASES` và đăng ký servlet aliases trong Thrift HTTP đã có ở
  đích nhưng không có ở nguồn port. Thêm compute hook trên file đích, không restore nguyên
  frontend hoặc `KyuubiConf` từ `dev_khoa_vdt` làm mất endpoint alias đang dùng.
- OIDC ở đích còn có `JwtPasswordAuthenticationProvider` và các thay đổi riêng trong token
  provider/BFF/JDBC client. Không lấy file auth từ branch nguồn để giải quyết conflict. Common
  routing hook phải chạy **sau** auth/proxy resolution hiện có, không tự lấy username từ body.
- REST `getRealUser()` chuẩn hóa short name; `getSessionUser()` kiểm tra proxy theo policy
  hiện có, gồm administrator behavior. Catalog mapping phải khớp identity thực tế này; không
  thay đổi ngầm admin/proxy semantics trong task port. Test approved/denied proxy với auth thật.
- `SparkProcessBuilder.appendK8sLeastPrivilegeConf` cấp mặc định namespace/service account,
  executor-delete và driver PVC ownership/reuse. Giữ mặc định đích; nếu bật Python PVC mount,
  phân biệt **mount PVC đã tạo** với Spark tự quản lý PVC. Chỉ cấp builder/PVC RBAC khi bật
  builder capability, không mở quyền jobs/PVC rộng để interactive PoC chạy được.
- `bin/build-spark-image.sh` của đích có xử lý local Hadoop home/native-dir và tạo build
  context còn thiếu ở nguồn. Đã chuyển về Python 3.10 ngày 2026-11-19, dùng
  `Dockerfile.spark-py310` và tag `3.5.5-py310-bookworm-r1`, giữ các sửa lỗi build context.
  Script và Dockerfile cùng chọn base Python 3.10 Bookworm pin digest, có build guard Debian 12/Python/pip. Cài scientific
  packages vẫn đang tắt, không coi dependency pins lịch sử là đã kiểm chứng cho Python 3.10.
- Pin JDK 17 cho build/runtime được dùng trong deployment này; không tưởng Dockerfile server
  hiện mặc định Java 17 (nó đang mặc định Java 8). Java class version tối đa 61; không reuse
  target/classes/JAR từ build JDK 21. Không sửa `SignalRegister` để né toolchain mismatch.
- Không bật Web UI/`--web-ui` theo thói quen từ branch nguồn: tree đích đã bỏ UI product.
  Chọn build headless phù hợp base; cấu hình image production có thể khác Dockerfile defaults,
  cần kiểm tra image thực tế ở lúc rollout, không suy ra từ source.

### 3.6. Deployment patch cần bổ sung cụ thể

1. Port Hadoop ConfigMap/mount có điều kiện cho `core-site.xml` và `HADOOP_CONF_DIR`;
   thêm checksum Hadoop config để đổi endpoint làm rollout. Dùng `envFrom` đã có để lấy
   credential từ Secret; không đưa keys vào ConfigMap hoặc copy test-local production values.
2. Kiểm tra `hadoop-aws`/AWS SDK trong **server image** sau assembly; dependencyManagement hoặc
   JAR có trong Spark distribution không chứng minh server classpath đã có S3A. Giữ version
   tương thích Hadoop hiện dùng; không chạy dependency download/build ở lượt review này.
3. Tạo values overlay riêng cho standalone compute: Profile root/store, compute enable/schema
   init, shared JDBC, ZK, Spark defaults và image. Branch đích không có các values demo cũ;
   không copy nguyên chart/overlay kéo DBT runner hoặc Notebook flags trở lại.
4. S3 owner docs giữ schema hiện tại. Compute tables là migration/schema riêng; không tạo
   Notebook document/cell tables để khởi động manager mới. Startup phải fail rõ khi thiếu DB/ZK.

---

## 4. Gateway REST/Thrift session integration — điểm khó nhất

### 4.1. Hiện trạng cần sửa

Đã xác nhận trên **cả hai branch**: `SessionsResource.openSession()` gọi trực tiếp
`fe.be.openSession(...)` với client configs. Riêng `dev_redunce` không còn Resolver/Compute
Manager, còn `dev_khoa_vdt` chỉ gọi Resolver từ **Thrift frontend hooks**. Chỉ thêm Profile ID
vào request của Notebook API không tạo ra authorization, resource policy hay allocation.

Ở base `d588d87`, common `TFrontendService.getSessionHandle()` mở backend trực tiếp.
**Implementation P2:** thêm hook trung lập `Serverable.openFrontendSession(...)`, để
`TFrontendService` và REST cùng gọi sau auth/proxy. `KyuubiServer` override hook qua
`ProfileAwareSessionCoordinator`; các engine Serverable khác mặc định pass-through.
Không tạo dependency ngược từ common sang server, không sửa riêng auth/HTTP alias của
hai concrete Thrift frontend. Không cần port lại hook `resolveSessionConfiguration`
hay ThreadLocal từ source cũ.

### 4.2. Thiết kế chung cho mọi frontend

P2 đã trích `ProfileAwareSessionCoordinator` dùng chung; trình tự interactive hiện tại:

```text
Input: authenticatedUser, effectiveUser, clientConfigs (đã qua frontend auth/proxy)
  1. reject server-owned allocation/binding và selector aliases trái phép
  2. không có Profile: legacy pass-through hoặc reject theo server strict flag
  3. có Profile: authorize owner, load snapshot, reject raw launch/unsupported capability
  4. optional expected.token check dưới owner lock
  5. acquireInteractive(effectiveUser, profile) với immutable launch snapshot
  6. produce server-owned launch/routing config, kiểm tra allocation attachable
  7. backend OpenSession
  8. kiểm tra attachable, ghi engine-reference hint, kiểm tra lại sau Stop race
  9. return sessionHandle + owning Gateway instance
Failure: đóng riêng partial session đã mở, KHÔNG release allocation dùng chung
Lifecycle: reconciler xử lý launch timeout/resource absence; engine idle policy vẫn có hiệu lực
Managed binding/reserveAttach: entrypoint chưa bật trong P2, thuộc P7
```

- Cố gắng **gọi lại** `EngineProfileSessionConfigResolver.prepare()`, `ComputeAllocationService.routingConfiguration()` và lifecycle methods thay vì nhân đôi thuật toán ở `SessionsResource`.
- Dùng cấu trúc **prepared context / reservation ID** explicit; không chia sẻ `ThreadLocal` giữa REST request thread, async start và cleanup khác thread một cách không kiểm soát.
- Cho client cũ không gửi `profileId` đi đường legacy **chỉ khi business policy cho phép**; nếu bắt buộc dùng Profile thì reject hoặc gán Default Profile server-side. Tài liệu hóa rõ.
- Tránh double-reservation khi nhiều request mở session đồng thời (reuse locks/persistence của `ComputeAllocationService`).
- P2 phân loại generic frontend consumption là `SQL`, chỉ dùng cho quan sát, không cấp
  managed/runner privilege. Nút Start của runtime P1 có thể tạo allocation `NOTEBOOK`;
  Run sau đó vẫn reuse cùng identity, không tạo engine khác do nhãn workload.
  `kyuubi.compute.profile.required=false` mặc định giữ legacy compatibility; nếu bật true,
  frontend OpenSession phải chọn Profile rõ ràng. Profile đã chọn nhưng lỗi luôn fail closed.

### 4.3. Request contract MVP

**Notebook → Gateway** (API hiện có, *behavior mới sau tích hợp*):

```http
POST /api/v1/sessions
Authorization: Bearer <access-token>
Content-Type: application/json
```

```json
{
  "configs": {
    "kyuubi.engine.profile.id": "ep-123",
    "kyuubi.session.engine.launch.async": "true"
  }
}
```

- `kyuubi.engine.profile.id` là selector, **không gửi** `spark.executor.memory`, `spark.kubernetes.*`, raw `share.level`, allocation ID, binding token hoặc `profileOwner` từ UI.
- Giữ response `identifier` + **`kyuubiInstance`** theo DTO REST hiện tại;
  `fe.connectionUrl` là giá trị truyền vào DTO, **không phải tên JSON field**.
  Notebook `KyuubiRestClient` đã đọc đúng `kyuubiInstance` để pin operations tiếp theo.
- P2 hỗ trợ optional `kyuubi.engine.profile.expected.token`, so sánh opaque token với
  current snapshot dưới owner lock trước reserve; stale trả `PROFILE_STALE`/409.
  Token lấy từ authoritative Profile GET; không đưa private generation thành public revision.
- Gateway không nhận một `userId` do browser tự khai báo để làm security principal.

### 4.4. Idempotency, error handling, HA

- `OpenSession` retry do timeout có thể tạo 2 session dù chỉ một engine; Notebook Backend cần
  **claim theo `(notebookId, userId)` + generation + recovery**. Chỉ khóa riêng từng Profile
  không ngăn hai request A/B đồng thời mở hai session cho cùng slot. Gateway unique engine key
  giải quyết allocation, **không** giải quyết unique Notebook session.
- Từ `OPENING` đến `READY`, lưu session reference; nếu failure sau allocation trước response, phải có reconciler/TTL giải phóng.
- Phân biệt `SESSION_NOT_FOUND`, `PROFILE_NOT_FOUND`, `PROFILE_FORBIDDEN`, `PROFILE_STALE`, `ENGINE_STARTING`, `ENGINE_FAILED`, `GATEWAY_UNAVAILABLE`, `QUOTA_EXCEEDED`; map 400/403/404/409/412/428/429/503 thống nhất.
- Kyuubi instance pin theo response, tránh gửi operation của session tới pod khác nếu routing chưa thực sự hỗ trợ sharing; kiểm thử failover/affinity.
- **Bảo vệ principal:** `authenticatedUser`, `sessionUser/effectiveUser` và Spark/Ranger principal phải nhất quán. Test SASL placeholder/JWT alias và REST proxy khi áp dụng.
- Tách task error adapter theo baseline `b38b26e`: Notebook client hiện gom phần lớn 401/403
  từ Kyuubi thành `KYUUBI_AUTH_REJECTED`/502 (không còn `KYUUBI_AUTH_FAILED`/401), vẫn đổi
  404 thành `RUNTIME_LOST`/409. P2 cấp typed compute errors; P3/P4 parse envelope theo code và
  endpoint **trước** generic fallback. Giữ diagnostics và auth flow mới, chỉ refine mapping;
  Profile forbidden không được thành auth rejection hoặc lý do logout. Danh sách external
  compute codes ở trên là contract đề xuất, chưa phải endpoint/code đã triển khai.
- Base Gateway hiện có `RestExceptionMapper` trả `{message: ...}`; exception thường thành 500,
  một số REST session/operation methods còn bọc mọi lỗi thành 404. Cần compute-aware mapper/
  adapter được đăng ký trong Jersey cho lỗi mới, không để bare ComputeException rơi về 500.
  Không restore NotebookExceptionMapper/NotebookApiSupport chỉ để có error envelope.
- Profile authorization ở OpenSession không tự bảo vệ handle của các request sau. Các resource
  đang đọc/close/cancel session/operation theo handle; chưa thấy owner check ngay trong methods.
  P2/P6 phải xác minh end-to-end: user A không đọc/cancel/close handle của B, list không lộ handle
  user khác. Nếu Gateway chỉ phục vụ backend tin cậy thì chốt network/auth boundary rõ; nếu expose
  trực tiếp nhiều user thì thêm ownership/admin policy ở shared guard, không dựa vào UUID khó đoán.

### 4.5. Contract lỗi auth/compute sau merge OIDC

| Nguồn lỗi | Contract cần giữ hoặc bổ sung | Hành vi phía Notebook |
|---|---|---|
| Phiên BFF thực sự thiếu/hết hạn/invalid | `NB_SESSION_EXPIRED`/401 hiện có | Đăng nhập lại theo helper OIDC, có chống redirect loop |
| Gateway từ chối credential, không có typed compute error | Giữ fallback `KYUUBI_AUTH_REJECTED`/502 hiện có | Báo lỗi kết nối/xác thực Kyuubi; không tự logout Notebook |
| Profile không thuộc caller | P2 trả `ACCESS_DENIED`/403; facade phải parse code trước generic auth fallback | Hiện thiếu quyền; không đổi user, không fallback default, không redirect OIDC |
| Profile không tồn tại | Typed `PROFILE_NOT_FOUND`/404 | Yêu cầu chọn lại Profile; không map thành runtime/session LOST |
| Profile stale hoặc compute còn active | `PROFILE_STALE`/412 khi If-Match cũ, /409 khi CAS/open race; `PRECONDITION_REQUIRED`/428 khi thiếu If-Match; `COMPUTE_ACTIVE`/409 | Reload cấu hình hoặc yêu cầu Stop; không auto-stop/restart |
| Notebook/IdP/Gateway dependency timeout hoặc 5xx | Lỗi unavailable có retry policy; giữ 503 khi phù hợp | Không đổi thành phiên hết hạn, không xóa session vì lỗi tạm thời |

P2 đã chốt public REST envelope top-level `{code, message, retryable}` trong
`ComputeExceptionMapper`, có contract tests nhưng chưa chạy. `VERSION_CONFLICT` domain
được render `PROFILE_STALE`; xem đầy đủ HTTP/code trong P2 handoff.
P3/P4 phải parse envelope trước HTTP fallback, không chỉ text để UI đoán. Không trả credential/token trong
body/log mới. Không đổi mọi Gateway 403 thành 401, hoặc mọi 404 thành `RUNTIME_LOST`.

P2 làm phần Gateway và contract tests; P3/P4 cập nhật Notebook facade/execution adapter;
P5 kiểm tra hành vi frontend. Không thay toàn bộ OIDC filter/flow để xử lý lỗi Profile.

---

## 5. S3 Profile Catalog trong Notebook Backend

### 5.1. Dữ liệu hiện có cần giữ nguyên

`S3EngineProfileStore.scala` của `dev_khoa_vdt` lưu **một document JSON cho mỗi owner** tại đường dẫn dạng `<configured-s3-root>/<sha256(owner)>.json`, với `formatVersion`, `owner`, `generation`, `profiles`, `profileVersions`. Có `list(owner)`, `getOwned(profileId, owner)`, `getById(profileId)`, create/update/delete và ZK owner lock. Đây là **schema đang có**, không giả định mỗi Profile là một object riêng.

### 5.2. Notebook Service — read-only adapter

Tạo `EngineProfileCatalogService` trong `nb-notebook-service`:

1. Xác định owner/effective user bằng authenticated principal và policy (chú ý mapping OIDC username sang Ranger/effective user).
2. Tính đúng object key `SHA-256(owner)` theo implementation hiện tại; đọc bằng IAM/S3 credentials chỉ có `GetObject` (chỉ `ListBucket` nếu thật sự cần).
3. Validate schema/version, `owner` trong document và định dạng Profile; trả về **safe projection**:

```json
[
  {
    "profileId": "ep-123",
    "name": "Development",
    "owner": "alice",
    "sparkConfig": {
      "spark.driver.memory": "2g",
      "spark.executor.memory": "4g",
      "spark.executor.cores": "2"
    },
    "available": true
  }
]
```

> DTO không chứa public `version`/revision. Detail và mutation dùng opaque `profileToken` cùng ETag/If-Match của P2; Catalog list không tự tạo token từ private generation.
>
> DTO mẫu minh họa **safe projection P3**, không phải shape gốc của S3. Chỉ expose các thông số được allowlist; không trả image path, secrets, JVM args hoặc internal routing keys. Code Java đã đối chiếu owner key với Gateway: SHA-256 trên UTF-8 của exact effective owner, lowercase hex + `.json`; chưa kiểm chứng với SeaweedFS deployment thật.

4. Xử lý các trường hợp document không tồn tại, S3 403/timeout, `formatVersion` lạ và dữ liệu không hợp lệ. **Không âm thầm thêm một Default Profile được phép chạy** nếu Gateway không thực sự công nhận.
5. MVP ưu tiên đọc owner JSON không cache để list sau CRUD phản ánh đúng dữ liệu. Nếu thêm
   cache sau này phải có read-your-writes/invalidation giữa replicas; cache chỉ phục vụ display,
   Gateway luôn resolve authoritative Profile khi mở session hoặc thực hiện mutation.
6. Catalog vẫn read-only đối với S3, nhưng Notebook application **không còn read-only UI**:
   CRUD và lifecycle được chuyển đến Gateway Compute API (§5.4). Gateway là single writer,
   Notebook Backend không dùng credential S3 của Catalog để tự ghi hoặc tự xây writer khác.

Reuse mapping hiện có qua `DocumentServiceClient.getRangerUsername`/user metadata và auth
BFF, không tạo một bộ quy tắc owner khác trong Catalog. Chốt một identity resolver dùng
chung hoặc trusted internal contract: Catalog và Execution phải tính cùng effective owner.
Giữ user đăng nhập để kiểm tra Notebook ACL/preference; owner Profile phải theo identity mà
Gateway thực sự authorize. Dùng cùng configured username claim ở BFF/access verifier/Gateway,
áp dụng mapping Ranger qua approved proxy như hiện có. Login fallback từ ID token/sub không
được tự trở thành một owner S3 khác với identity access token. Không nhận owner/user từ body;
không đưa service credential/token xuống browser.

Không còn dùng pre-seeded/read-only UI làm Definition of Done cho MVP. Profile mẫu chỉ là
fixture PoC; người dùng phải tạo/sửa/xóa được từ frontend qua Gateway. Không sửa owner JSON
thủ công khi replicas đang ghi, không mặc định backend Notebook cũ còn làm writer.
Sau mutation thành công, dùng response làm dữ liệu hiện hành và đọc lại Catalog; MVP không
cache danh mục. Nếu bổ sung cache, invalidate ở mọi replica hoặc dùng version/ETag watermark
và cơ chế refresh đảm bảo read-your-writes; TTL đơn thuần không đủ cho yêu cầu này. Refresh sau
Save/Delete không làm Profile cũ xuất hiện lại; Gateway authoritative detail/guard quyết định cuối.

### 5.3. API Notebook (đề xuất)

| Method + path | Owner | Ý nghĩa |
|---|---|---|
| `GET /api/v1/engine-profiles` | `nb-notebook-service` | Danh sách Profile theo authenticated/effective user; **không gọi Gateway** |
| `GET /api/v1/engine-profiles/default/config` | `nb-notebook-service` facade | Lấy default resources thực từ Gateway nếu bật built-in default; không hardcode frontend |
| `GET /api/v1/engine-profiles/{profileId}` | `nb-notebook-service` facade | Chi tiết authoritative từ Gateway để xem/sửa Profile, safe DTO |
| `POST /api/v1/engine-profiles` | `nb-notebook-service` facade | Create tại Gateway; không start engine |
| `PATCH /api/v1/engine-profiles/{profileId}` | `nb-notebook-service` facade | Update tại Gateway sau kiểm tra STOPPED/no open allocation; không tự Stop |
| `DELETE /api/v1/engine-profiles/{profileId}` | `nb-notebook-service` facade | Delete tại Gateway sau guards; không xóa bằng direct S3 client |
| `GET /api/v1/engine-profiles/{profileId}/engine` | `nb-notebook-service` facade | Live interactive engine status; không launch |
| `POST /api/v1/engine-profiles/{profileId}:start` | `nb-notebook-service` facade | Start/warm engine qua Gateway, không tạo Notebook execution session |
| `POST /api/v1/engine-profiles/{profileId}:stop` | `nb-notebook-service` facade | Explicit Stop interactive engine sau confirm; có thể ngắt nhiều sessions |
| `GET /api/v1/notebooks/{id}/compute-selection` | `nb-notebook-service` | Đọc lựa chọn riêng của user |
| `PUT /api/v1/notebooks/{id}/compute-selection` | `nb-notebook-service` | Lưu `engineProfileId` (không thực thi engine) |
| `POST /api/v1/notebooks/{id}/sessions` | `nb-execution-service` (**đang có**) | Nhận `{engineProfileId}`; validate ACL, mở/reuse session đúng Profile |
| `GET /api/v1/notebook-sessions/{id}/runtimes` | `nb-execution-service` (**đang có**) | Mở rộng trả selected Profile và session status; engine live status chỉ từ Gateway |

**Identity/pref storage:** đề xuất bảng `notebook_compute_preferences(notebook_id, user_id, profile_id, updated_at)`, unique `(notebook_id,user_id)`. Vì notebook được share, **không gắn Profile mặc định duy nhất vào toàn bộ `document_json`** trừ khi sản phẩm cố tình muốn mọi người cùng lựa chọn.

**Schema migration:** các migration hiện có nằm trong `backend/nb-notebook-service/src/main/resources/db/migration/`; kiểm tra DB topology và Flyway ownership trước khi sửa schema của `nb-execution-service` để tránh chạy hai Flyway manager cùng tạo bảng. Thêm migration version mới sau `V7` nếu dùng cùng DB/migration owner hiện tại.

Hiện Notebook Service bật Flyway; Execution Service tắt Flyway và chạy Hibernate schema
validation. P3 thêm V8 chỉ cho preference, không đổi bảng session đang chạy. Session
fields/claim storage sẽ nằm trong migration kế tiếp của P4; phải chạy migration đó
**trước** khi Execution Service P4 mới validate schema. Nếu lưu OPENING trước khi
có Gateway handle, phải xử lý `kyuubi_session_id NOT NULL` hiện tại bằng migration hoặc bảng
claim riêng; chỉ thêm enum trạng thái là chưa đủ.

**Routing HTTP đã bổ sung trong code P3:** `frontend/nginx.conf` chuyển
`/api/v1/engine-profiles` đến `nb-notebook-service`; nếu dùng Nginx image cũ không có route
này thì API Profile sẽ rơi vào static SPA fallback. Cần rebuild image proxy khi deploy.
Đây là cấu hình proxy phục vụ API, không phải xây UI P5. Chưa sửa Helm khi chưa deploy.

### 5.4. Gateway Compute Management API (người dùng xác nhận test P2 PASS ngày 03/11/2026)

- Expose CRUD/default-config/engine-status/`:start`/`:stop` theo các path ở §5.3 trên Gateway;
  list của Gateway nếu có phải owner-scoped. Notebook list vẫn đọc Catalog S3 theo thiết kế,
  detail/mutations/live status đi Gateway. Tham khảo các method tương ứng trong resource cũ,
  không khôi phục nguyên Notebook REST resource.
- Notebook Service là facade có BFF auth/CSRF, DTO allowlist và effective-user mapping;
  reuse SessionCookieFilter/KyuubiCredentialHolder và credential refresh hiện có ở `b38b26e`.
  Dùng token user hoặc service + approved proxy đúng cơ chế hiện có; Gateway authorize độc lập.
  Không tạo login/token cache thứ hai, không nâng mọi request thành admin/service identity.
  Parse lỗi theo §4.5 trước generic HTTP mapping; internal session lookup unavailable phải
  được phân biệt với session expired, không làm UI logout khi CRUD/Start/Stop lỗi.
- Create nhận name/resources/hai idle timeout được allowlist. Gateway sinh immutable ID,
  owner và stable subdomain. Browser không được ghi `owner`, subdomain, allocation IDs,
  image/credential/Kubernetes config tùy ý. Form resources là **request cấu hình Profile**,
  không phải cho client override launch settings lúc OpenSession.
- Update/Delete bị chặn với `COMPUTE_ACTIVE` khi engine STARTING/RUNNING/STOPPING hoặc
  allocation chưa RELEASED; discovery/resource state UNKNOWN thì fail closed. Hai-tab Save
  cần expected concurrency token/ETag hoặc guard tương đương; token không phải public Profile
  revision. P2 GET/POST/PATCH trả strong ETag; PATCH/DELETE bắt buộc If-Match exact
  từ GET gần nhất (thiếu 428, stale 412). Không auto-stop, auto-restart hay âm thầm ghi đè.
  Stop nhận đúng `{"allocationId":"..."}`, lấy allocationId từ GET engine status.
- Start/Stop asynchronous: command trả trạng thái/identity phù hợp, UI poll GET engine.
  Retry/double-click Start và Run đồng thời phải reuse cùng interactive allocation; không giữ
  warmup session quá thời gian bootstrap. Start quá lâu/failure phải reconcile và cho phép retry.
- Stop chỉ nhắm **interactive allocation đã xác định cho user + Profile**, không kill mọi engine
  có chung Profile hay tác động JOB allocations. Chốt request idempotency và expected allocation/
  generation để retry lệnh Stop cũ không giết engine mới được start sau đó. Chỉ báo STOPPED khi
  đã có bằng chứng tài nguyên dừng; không lấy discovery node biến mất làm proof duy nhất.
- Runtime service nguồn có transitions map trong JVM; status/command progress mới phải dựa vào
  durable Compute Store + discovery/resource observation để hai Gateway replicas/restart không
  báo mâu thuẫn. Không trả STOPPED trong lúc engine bootstrap chưa register.
- Đề xuất nếu giữ built-in default: read-only cấu hình, không Create/PATCH/DELETE default trên
  UI; Start/Stop/status vẫn scoped theo user. Policy default cuối cùng vẫn thuộc P0.
- Profile delete thành công xóa entry/owner object theo S3 store, không xóa notebook document.
  Notebook đang chọn Profile đã xóa phải hiện unavailable và yêu cầu chọn lại; không fallback
  sang default. Nếu bật Python Environment, nối cleanup Job/state/PVC an toàn hiện có; nếu chưa
  bật thì reject thao tác cần env cleanup thay vì để orphan hoặc báo xóa sạch sai sự thật.

---

## 6. Notebook Execution Service — profile-aware session

### 6.1. Điểm reuse đã có

`notebook-api` đã có đầy đủ:

- `NotebookExecutionController.java`: `POST /api/v1/notebooks/{id}/sessions` và các API executions/restart/close.
- `ExecutionService.java`: document ACL, open/reuse session, submit cell, polling/fetch results, restart/close, proxy-user handling.
- `KyuubiRestClient.java`: `POST /api/v1/sessions`, operations/statement, event/rowset/metadata/log, `DELETE /api/v1/sessions/{id}` và Gateway instance pin.
- `NotebookKyuubiSession.java`: DB session entity, `proxied`, `effectiveUser`, instance ref.
- `frontend/public/app/execution.js`: `getOrCreateSession()`, run cell, poll, cancel và restart.

**Không viết lại các chức năng này.** Chỉ thêm Profile contract và cập nhật quyết định reuse.

### 6.2. Thay đổi chi tiết

1. `NotebookExecutionController`: thay map `configs` tùy ý từ browser bằng typed request `NotebookSessionRequest { engineProfileId }` (giữ backward-compatible parsing có thời hạn nếu cần); kiểm tra ID hợp lệ.
2. `ExecutionService.getOrCreateSession()`:
   - Check quyền `canExecute(notebookId,user)` như hiện tại.
   - Xác định effective user hợp lệ (OIDC/approved proxy), không nhận từ request body.
   - Resolve requested Profile từ request hoặc per-user preference; kiểm tra sơ bộ catalog (Gateway vẫn check cuối).
   - **Reuse session nếu `notebookId`, authenticated user, effective user, `engineProfileId`, trạng thái hợp lệ đều trùng**.
   - Nếu Profile khác: atomically mark old session `CLOSING`/`STALE`, close đúng Gateway instance rồi open session mới; không reuse old handle.
   - Durable claim/generation theo `(notebookId,userId)`, bảo vệ cả switch A/B và double-open;
     không chỉ khóa existing row hoặc dùng JVM-local synchronized. Không giữ DB transaction
     qua toàn bộ thời gian chờ Spark launch. CAS confirm generation sau network call.
3. `NotebookKyuubiSession`: thêm `engine_profile_id` (mandatory cho profile-mode; nullable tạm thời cho legacy) và tùy chọn `profile_version`/launch generation, `OPENING/READY/FAILED` status. Tạo DB migration tương ứng.
4. `KyuubiRestClient`: tạo `extraConfigs` server-side: `kyuubi.engine.profile.id` + các session flags cho phép. Hiện `allowedSessionConfigKeys` filter; phải add Profile key hoặc dùng **dedicated trusted insertion** cho selector, tuyệt đối không mở allowlist cho toàn bộ raw Spark settings.
   Giữ HTTP/1.1 request factory, connect/read timeout, `kyuubiInstance` pin và auth diagnostics
   của baseline mới. Thêm typed compute error mapping trước fallback 401/403/404 ở §4.5;
   không dùng bản client trước merge để thay thế toàn file.
5. `restartRuntime()`: hiện `configs = new HashMap<>()` và overwrite Gateway handle trên cùng
   row. **Giữ Profile đang kết nối**; đổi Profile là switch riêng, không âm thầm lấy preference
   vừa đổi cho restart. Dùng session row mới hoặc generation được execution tham chiếu cố
   định; không để poll/cancel của execution cũ dùng Gateway instance/credential của phiên mới.
   Chốt reject/drain/cancel khi còn execution chạy. Reset state nhưng có thể reuse Spark Engine.
6. `IdleSessionReaper` và `closeSession`: hiện reaper chỉ close Gateway cho phiên proxied,
   client còn nuốt lỗi close. Phải đóng cả direct/proxied, lưu CLOSING + retry/reconcile khi
   chưa xác nhận được kết quả, xử lý already-closed idempotently. Chốt cách background lấy
   credential hợp lệ qua cơ chế BFF/service-proxy đã được phép; không lưu raw token vào row.
7. Sau `OpenSession`, submit/poll bằng instance và auth context đúng như code cũ; không mở thêm Gateway session cho từng cell.
   Giữ InternalSessionClient invalidation khi bearer sắp hết hạn và refresh qua AuthSessionService;
   không giữ raw Authorization header lúc mở session để dùng vô thời hạn cho poll/cancel/close.
   Credential mới phải giữ cùng authenticated/effective user và session generation; token refresh
   không phải lý do đổi Profile, reopen engine hoặc replay statement. Reaper dùng flow credential
   được authorize riêng, không dựa vào request ThreadLocal đã clear.
8. Reuse chỉ sau khi resolve effective identity và kiểm tra liveness phù hợp. Crash sau Gateway
   open trước DB confirm phải có recovery; timeout mơ hồ không được retry open vô hạn. Khi
   engine/session mất, fence phiên cũ trước khi tạo lại; không tự replay statement có side effect.

### 6.3. Contract đề xuất — browser đến Notebook Execution

```http
POST /api/v1/notebooks/{notebookId}/sessions
Content-Type: application/json
```

```json
{
  "engineProfileId": "ep-123"
}
```

- Backend lấy identity từ session/cookie/OIDC và chạy permission checks.
- Khi user chuyển Profile, frontend invalidate `currentSessionId`, hiển thị thông báo reset session state và thực hiện close/replace theo policy backend.
- Nếu mở Notebook chỉ để đọc hoặc chỉnh nội dung, **không** gọi `POST .../sessions`.

---

## 7. Frontend — quản lý Engine Profile/engine và tích hợp Notebook

1. `frontend/public/index.html`: thêm điểm vào màn hình/dialog **Engine Profiles**, selector
   trong Notebook và hai trạng thái riêng: engine STOPPED/STARTING/RUNNING/STOPPING/FAILED/
   UNKNOWN; Notebook session Not connected/Connecting/Connected/Failed. Engine RUNNING không
   có nghĩa Notebook hiện tại đã có execution session.
2. `frontend/public/app/api.js`: dùng helper hiện có và same-origin cookie/CSRF, **không** đưa S3 key hoặc Gateway service token xuống browser.
   Reuse `parseErrorResponse`, OIDC auth-error map và redirect guard của `b38b26e`. Profile
   errors hiển thị ở form/toolbar; chỉ phiên BFF thực sự hết hạn mới đi flow đăng nhập lại.
   Giữ error detail/log modal và trạng thái `KYUUBI_AUTH_REJECTED`; không gom lại mọi lỗi thành
   thông báo session lỗi hoặc tự đổi sang default.
3. `frontend/public/app/notebook.js` (hoặc nơi load notebook): sau load document gọi Catalog API và preference API; khôi phục lựa chọn theo user.
4. `frontend/public/app/execution.js`:
   - `getOrCreateSession(notebookId)` gửi `{engineProfileId: selectedProfileId}` thay `body: {}` hiện tại.
   - Giữ `currentSessionId` chỉ khi profile cùng với `connectedProfileId` và user hiện tại.
   - Đổi selection khi có session: hiển thị confirm reset biến Python/temp views, gọi close/switch; **chưa tạo Engine** cho đến Connect/Run.
   - `restartSession()` giữ nguyên profile và hiển thị trạng thái STARTING đến khi ready.
5. Trạng thái engine trên trang quản lý và Notebook toolbar lấy qua backend → Gateway kể cả
   trước Connect. GET status tuyệt đối không start engine; JSON S3 chỉ là configuration.

### 7.1. Các task UI quản lý bắt buộc

1. **Danh sách/chi tiết:** liệt kê Profile của user, cấu hình driver/executor, instances hoặc
   dynamic allocation và hai idle timeout. Không có cột/lifecycle Engine Profile revision;
   concurrency token chỉ dùng chống lost update, không hiển thị như revision r1/r2.
2. **Create:** form name/resources/timeouts, validation theo Gateway allowlist. Save gọi CRUD
   facade, nhận immutable Profile ID, refresh danh mục; không tự Start hoặc Connect.
3. **Edit/Delete:** disabled khi state không cho phép; UNKNOWN cũng không được xem là STOPPED.
   Gateway vẫn enforce độc lập. Edit giữ các giá trị không được thay đổi; conflict yêu cầu load
   lại, không tự overwrite. Delete có confirm, nói rõ xóa cấu hình, không xóa Notebook source.
4. **Start:** warm interactive engine theo Profile, hiển thị STARTING và poll đến kết quả;
   double-click/retry hoặc Run đồng thời không tạo thêm engine. Có giới hạn polling và hiển thị
   lỗi/retry khi launch fail; không ghi RUNNING ngay khi HTTP command thành công.
5. **Stop:** confirm rằng tất cả Notebook sessions đang dùng interactive engine này có thể bị
   ngắt; gửi lệnh đến đúng allocation/generation, poll STOPPING → STOPPED. Không tự dừng khi
   Save, không dừng JOB cùng Profile. UI không mở lại engine chỉ vì status refresh.
6. **Nối execution lifecycle:** khi engine bị Stop từ tab khác/idle, các session gắn engine đó
   phải được đánh dấu stale/lost; Run tiếp theo mở lại session đúng Profile. Không tự replay
   cell đã chạy dở hoặc giữ UI báo Connected với handle đã mất.
7. **Nhất quán quyền/dữ liệu:** share Notebook không cấp quyền quản lý Profile người khác;
   không nhận owner từ form. Sau create/edit/delete refresh list và selection; Profile đã xóa
   hiện unavailable, không tự chọn default. Nếu hỗ trợ default, hiện resource từ server,
   không cho sửa/xóa cấu hình default trên UI theo policy đề xuất.
8. **Tận dụng frontend hiện có:** dùng `api.js` same-origin/CSRF và component/style của app;
   thêm JS/controller quản lý nhỏ (tên file chốt lúc triển khai). Chỉ tham khảo field/UX của
   Vue EngineProfileDialog/LifecycleDialog cũ, không copy Vue component vào frontend plain JS
   hoặc restore Web UI vào Kyuubi Gateway. Test form, API errors, polling và stale responses.

### 7.2. Deployment gate trước khi nối UI

- Helm hiện dùng một image chứa hai JVM và nginx (`docker/entrypoint.sh`); Dockerfile riêng
  dưới `backend/nb-execution-service` chỉ đóng gói Execution Service. Chọn giữ app container
  tổng hợp cho MVP hoặc sửa chart thành nhiều Deployments; không tráo hai kiểu image.
- Nếu build Dockerfile service riêng, context là `backend/`, không phải root repository hay
  riêng module: `docker build -f backend/nb-execution-service/Dockerfile backend`.
- Cập nhật đúng nginx topology (`docker/nginx.conf` hoặc `frontend/nginx.conf`): Catalog route
  `/api/v1/engine-profiles` và mọi nested/action route (`default/config`, `/{id}/engine`,
  `/{id}:start`, `/{id}:stop`) phải tới Notebook Service facade; compute-selection tới service sở hữu.
  Không để API mới rơi về SPA HTML. Giữ `/internal/` không được public.
- Cấu hình S3 read-only credentials chỉ ở service đọc Catalog; Gateway giữ quyền writer theo
  policy. Chốt service URLs, internal auth, network policy, Gateway-instance reachability/TLS
  và thứ tự rollout migration trước application; không thêm auth stack mới ngoài BFF đang có.
- Giữ encryption key ổn định và dùng chung giữa các Notebook replicas để đọc state cookie và
  session token mã hóa; giữ đường dẫn/cờ Secure/HttpOnly/SameSite của `NB_OIDC_STATE`/`NB_SESSION`
  và CSRF. Không đưa client secret/encryption key vào ConfigMap hay frontend.
- Đối chiếu `jwt.allowedTypes`, issuer/audience/username claim giữa Notebook và Gateway, không
  tự tắt verification khi token bị reject. `tokenEndpointForwardedHeaders` là setting server
  cho token endpoint nội bộ so với issuer public; giữ trusted reverse-proxy boundary, không lấy
  hostname/identity tùy ý từ browser. Issuer startup self-check chỉ là log, không thay E2E login.

---

## 8. Các pha triển khai, PR và Definition of Done

| Pha | Repo/PR gợi ý | Nội dung ưu tiên | Điều kiện đạt (DoD) |
|---|---|---|---|
| **P0: Baseline & ADR** | docs | Source/SHA/diff đã đối chiếu; scope mới bắt buộc management UI/API qua Gateway writer; còn chốt capability, identity/default/legacy, command concurrency, topology và DB/toolchain | Không tạo lại worktree; có ADR và build baseline do người triển khai chạy, không coi static review là build xanh |
| **P1: Port Compute Domain** | `ssa-kyuubi` PR #1 | Profile CRUD + bắt buộc runtime start/stop/status/guards, allocation/lifecycle, models/config/schema, ComputeManager và fixture compute-only | Domain sẵn sàng phục vụ UI management, không phụ thuộc NotebookManager/UI; state HA không chỉ là transitions map local |
| **P2: Gateway Routing & Management API** | `ssa-kyuubi` PR #2 | Common hook/coordinator REST/Thrift; Profile CRUD/default-config và engine lifecycle API; typed errors theo §4.5, ownership guards | CRUD không launch; Start/Run reuse; Stop đúng allocation; Profile errors khác auth/session errors; giữ auth/HTTP aliases của base |
| **P3: Notebook Compute Facade + Catalog** | `notebook-api` PR #1 | Reuse BFF/refresh từ `b38b26e`; Gateway client, Catalog read-only/no cache, canonical identity/CSRF, error adapter và migration | API quản lý đủ; owner Catalog/Gateway khớp; lỗi dependency khác hết phiên; không viết S3 trực tiếp hoặc logout do Profile error |
| **P4: Execution Integration** | `notebook-api` PR #2 | Typed request, durable session generation, liveness/reaper; giữ HTTP/1.1, instance pin, direct/proxy và credential refresh | Không double-open/switch race; poll/cancel/close đúng phiên và credential; không đổi engine/identity do token refresh |
| **P5: Management UI + Notebook Selector** | `notebook-api` PR #3 | Toàn bộ §7.1; reuse auth/error helper, log modal và redirect guard mới | CRUD/Start/Stop/status đúng; Save không auto-stop/start; Profile forbidden/conflict không logout hoặc redirect loop |
| **P6: E2E & hardening** | cả hai | P6a: LDAP dev + interactive/identity/errors/HTTP regression; P6b: HA/OIDC/refresh T30–T35, S3 lock-loss, scope quota và rollout/rollback | P6a chỉ nghiệm thu demo đúng capability; P6b vẫn là gate production, không claim S3 write safety nếu chưa kiểm chứng fencing |
| **P7: Managed workloads (sau MVP)** | cả hai | P7a: managed compute chung; P7b: dbt CLI; P7c: scheduled Notebook ghim source; P7d: Persistent Python Environment để sau | Demo CLI/API không cần scheduler UI/Airflow; JOB riêng theo attempt, binding fail closed, source/snapshot/lease tách biệt và cleanup có bằng chứng |

**Checklist port cho P1/P2 (làm tuần tự, không copy trọn Notebook):**

1. Dùng SHA/inventory §0.1a/§2.2/§2.4 đã review; trước code kiểm tra delta của base mentor
   nếu ref thay đổi. Giữ nguyên các hạng mục `đích đã có`, chỉ port/refactor phần thực sự thiếu.
2. Trích model/config/error và `EngineProfilePolicy`/timeout helpers; khóa serialization bằng
   owner JSON fixture từ source, không đổi S3 schema hoặc public revision semantics.
3. Port Profile Store + owner lock + CRUD service authorization; tách pending-environment guard
   khỏi NotebookStore. Gateway là writer phục vụ frontend qua facade; không kết thúc ở pre-seeded
   read-only selector.
4. Port Compute Store/DDL, allocation/routing và Kubernetes label hooks; không coi
   ZooKeeper là nơi thay thế shared JDBC allocation state. Không tạo bảng document/cell/ACL.
5. Tạo ComputeManager, runtime start/stop/status/warmup, guards và lifecycle scheduler. Không
   defer runtime management; transitions map local phải có durable state/recovery hỗ trợ.
   Không để mutation callback mặc định no-op; Save/Delete không tự Stop engine.
6. Thêm common `Serverable.openFrontendSession` hook và coordinator để REST/Thrift
   đều prepare/open/record/confirm/close-partial đúng thứ tự; giữ HTTP aliases/identity hardening;
   capability chưa bật phải trả unsupported rõ ràng, không dùng fake success/no-op service.
7. Port tests sang compute-only fixture; thêm REST PoC rồi mới nối Notebook backend/UI.
   Đối chiếu Spark-side session Python worker trước khi cam kết chạy PySpark.

### Trạng thái P1 (2026-11-02)

Đã bổ sung code port domain/config/error, S3 owner store, JDBC allocation/schema, lifecycle,
runtime Start/Stop/status/guards, ComputeManager và fixture compute-only tại worktree
`/root/kyuubi-standalone-compute` (`feat/standalone-compute`). Người dùng đã chạy test; sau khi
sửa hai failure, report hiện có của `ComputeDomainSuite` và `S3EngineProfileStoreSuite` là
12/12 PASS. Các suite còn lại đã PASS ở lượt trước; chưa có report full 6-suite chạy lại sau
bản sửa mới để chốt DoD. Agent chưa chạy build/test. REST/Thrift routing và management API
vẫn thuộc P2, UI thuộc P3–P5; merge OIDC Notebook không yêu cầu làm lại P1.
Persistent Python Environment được defer theo xác nhận của người dùng.

Chi tiết thay đổi, config và lệnh Docker/JDK 17 để tự kiểm tra:
[P1 handoff](P1_STANDALONE_COMPUTE_HANDOFF.md).

### Trạng thái P2 (cập nhật 2026-11-03)

Đã thêm Gateway Engine Profile CRUD/default-config/Start/Stop/status, strong ETag/If-Match,
shared REST/Thrift session hook/coordinator, typed error mapper và REST handle ownership guards.
Không sửa OIDC/concrete frontend transport, Helm hoặc repo Notebook; chưa build/test/format.
Đã bổ sung 4 suite, 26 test cases mới (HTTP thực với Jersey và backend mock; domain thật với
SQLite/file URI + embedded ZooKeeper; common hook test). Đây không phải E2E Spark/OIDC.
Người dùng đã xác nhận test P2 thành công ngày 03/11/2026. Đây là report của người dùng,
không phải agent đã chạy test; integration Notebook/Spark/OIDC vẫn cần nghiệm thu sau P3/P4.
Lệnh kiểm tra được giữ trong [P2 handoff](P2_STANDALONE_COMPUTE_HANDOFF.md).
Late-launch/Stop race ở nhiều replica và S3 lock-loss fencing vẫn là gate P6.

### Trạng thái P3 (2026-11-03)

Đã ghi code tại `/root/notebook-api` trên working tree main local `b38b26e`; không commit,
switch branch, push hoặc deploy. Có S3 Catalog read-only/no cache, identity/direct-proxy resolver,
Gateway management facade với HTTP/1.1/ETag/typed errors, preference theo user/notebook và V8,
Nginx route. ServiceAccountTokenProvider được chuyển sang nb-common để dùng lại, không tạo
token store thứ hai. Lỗi dependency của session lookup không bị coi là NB_SESSION_EXPIRED.
Agent chưa chạy formatter/build/test. Xem
[P3 handoff](/root/notebook-api/docs/compute/P3_STANDALONE_COMPUTE_HANDOFF.md) để tự kiểm tra.
P3 chưa làm profile-aware Run/restart/switch session (P4) hoặc management UI (P5).

Cập nhật: người dùng đã xác nhận test P3 thành công, report 53 test không failure/error.
Đây không phải bằng chứng E2E Spark/OIDC đã nghiệm thu.

### Trạng thái P4 (2026-11-03)

Đã ghi code trong Notebook backend: typed session request, resolve preference theo user,
trusted Profile token/ID insertion, identity policy P3 không dùng cache Ranger legacy,
V9 + durable slot/generation, liveness, immutable session row khi switch/restart,
poll/cancel credential và Gateway instance cũ, CLOSING retry, OPEN_UNKNOWN quarantine/correlation
recovery. JS chỉ nhận session ID mới và bỏ handle đã mất; chưa làm UI quản lý P5.

Agent chưa chạy build/test/formatter P4; không sửa Helm/Gateway/Spark, branch hoặc commit.
Lệnh unit/HTTP/MariaDB IT và rollout order nằm trong
[P4 handoff](/root/notebook-api/docs/compute/P4_STANDALONE_COMPUTE_HANDOFF.md).
Notebook Service phải chạy V9 trước Execution mới validate schema.

Recovery không dùng scan rỗng làm bằng chứng an toàn để clear unknown claim.
HA cần recovery-instance-urls đến từng REST instance; nếu session đã hết hạn trước lúc tìm,
hoặc thiếu authorized credential, vẫn giữ pending để operator đối soát. Full negative-proof
recovery/idempotent OpenSession và OIDC/HA/Spark E2E vẫn là gate P6, không coi P4 đã production-ready.

Cập nhật: người dùng đã xác nhận test P4 thành công trước khi yêu cầu triển khai P5.
Đây là report của người dùng, không phải agent chạy test hoặc bằng chứng E2E.

### Trạng thái P5 (2026-11-03)

Đã ghi code tại /root/notebook-api: dialog quản lý Profile/default thực tế, CRUD/ETag,
Start/Stop/status với allocation chính xác, selector/preference, Connect/Restart/Close Session.
Tách selected Profile / connected session / engine state; Save không auto-stop/start,
switch đóng phiên cũ trước và không launch mới, không fallback default hoặc replay cell.
Thêm API feature hint và current-session scope theo authenticated user; chỉ đọc DB,
không OpenSession/probe/refresh lastUsed khi hiển thị. Sửa route cả hai topology Nginx.
Giữ api.js cookie/CSRF/OIDC redirect guard và backend authorization P3/P4.

Đã thêm frontend node:test + DOM harness và backend unit/HTTP/MariaDB cases.
Người dùng đã báo chạy xong test P5 trước khi chuẩn bị deploy. Agent chưa chạy
build/test/formatter/deploy; chưa có bằng chứng smoke Notebook/Gateway/Spark/OIDC thật.
Lệnh tự kiểm tra, rollout prerequisites và browser smoke nằm trong
[P5 handoff](/root/notebook-api/docs/compute/P5_STANDALONE_COMPUTE_HANDOFF.md).
P5 không sửa Gateway/Spark/Helm; không mở rộng sang env persistence hoặc scheduler.

### Trạng thái P6 (2026-11-04)

Đã bắt đầu theo phạm vi chốt với người dùng: LDAP dev và Notebook interactive trước,
không mở rộng P7/scheduler/Python Environment. Đã thêm HTTP E2E opt-in tại repo Notebook,
client cookie/CSRF không redirect/retry mutation và offline test cho chính tooling.
Gateway thêm test hai store client ghi cùng owner document/CAS dưới embedded ZooKeeper.
Agent chưa chạy build/test hoặc rollout; các case mới là NOT_RUN, không phải PASS.

P6a kiểm tra Profile ownership/ETag/forbidden launch payload, Alice/Bob identity và session/engine
isolation, outputs SQL/PySpark thật, Restart/Cancel/Stop. Test chỉ dùng tài nguyên riêng,
cleanup bằng ID chính xác; kết quả OpenSession mơ hồ không được tự retry hoặc clear slot.
Chi tiết và lệnh tự chạy: [P6 handoff](P6_STANDALONE_COMPUTE_HANDOFF.md).

P6b vẫn chưa nghiệm thu: OIDC/refresh thật, Notebook HA/failover, idle/network soak,
Start-vs-Run/late launch, stale Stop khi engine thay thế, S3 fault/lock-loss/fencing,
network policy enforcement và rollout/rollback có dữ liệu. Regression/mock/local FS không
thay E2E cho các gate này; không chạy chaos trên dependency dùng chung.
P6a PASS chỉ đủ nghiệm thu demo LDAP interactive trong phạm vi đã test, không đóng P6 production.

### P7 — Kế hoạch mô phỏng scheduled dbt và Notebook (2026-11-04)

**Trạng thái (05/11/2026):** P7a CODE_WRITTEN / NOT_TESTED / NOT_DEPLOYED: đã nối API compute,
managed attach và durable outcome/cleanup; chưa compile/test/rollout.
P7b CODE_WRITTEN / NOT_TESTED / NOT_DEPLOYED: workload facade/journal tại Notebook Service,
adapter 0.2.0, wrapper CLI, V10, Helm opt-in và regression/E2E fixtures; P7c/P7d chưa triển khai.
Không suy ra P7 PASS từ demo của `dev_khoa_vdt` hoặc từ code mới chưa chạy.
Chi tiết contract, migration và lệnh tự test: [P7a handoff](P7A_STANDALONE_COMPUTE_HANDOFF.md).

#### Phạm vi và contract chung

- Mục tiêu trước mắt là mô phỏng scheduled run qua CLI gọi API, cho cả dbt và Notebook.
  Không xây UI scheduler, cron service hoặc tích hợp Airflow trong đợt này. API được thiết kế
  để orchestrator có thể gọi về sau, không phụ thuộc wrapper là scheduler thật.
- Cùng effective user và Profile A: interactive tiếp tục reuse engine interactive theo identity
  hiện có; mỗi JOB attempt có allocation/subdomain riêng, không dùng chung engine interactive.
  Các connection/cell trong cùng attempt dùng chung allocation, không tạo engine theo model/thread.
- Profile cấu hình compute được capture tại lúc dispatch/reserve từng attempt vào
  `ComputeAllocation.launchSnapshot`, rồi giữ bất biến trong attempt đó. Không thêm lại Engine
  Profile revision. Policy Profile Save/Delete tiếp tục chặn khi có allocation/run đang giữ quyền
  sử dụng, kể cả giai đoạn chuẩn bị chưa mở engine; Save không tự Stop.
- Source Notebook được ghim khi tạo/cập nhật schedule, không đọc lại source live khi dispatch.
  Mỗi run giữ source snapshot/checksum đã chọn; retry mặc định giữ source của run đó nhưng có
  attempt/allocation/binding mới và capture cấu hình Profile tại lần reserve mới.
- Run lease chỉ xác nhận identity/liveness; không phải immutable full configuration snapshot.
  `dbt invocation_id`, backend run ID, attempt ID và allocation ID phải được phân biệt trong API/audit.
- Dùng package trong Spark image. Persistent Python Environment thuộc P7d, không phải điều kiện
  hoàn thành P7a–P7c; Profile cần env chưa hỗ trợ vẫn phải bị từ chối rõ ràng.
- Ghi cấu trúc run/attempt/source snapshot vào DB của service sở hữu workload; Gateway giữ
  allocation/binding/launch snapshot/compute lifecycle trong shared compute DB. Chốt API boundary,
  service sở hữu từng record và migration trước code P7a; không mang NotebookManager hoặc toàn bộ
  document/ACL/schedule store cũ trở lại Gateway để reuse các class Scala.

#### Gate chuẩn bị trước P7a

- [ ] Ghi nhận test P6a thực tế: owner Alice/Bob, SQL/Python, session isolation, Restart/Cancel/Stop.
  Phân biệt PASS, FAIL, NOT_RUN và SKIP; không đánh dấu P6b production hoàn tất.
- [ ] Xác nhận image/command khởi chạy trên môi trường test, xử lý hoặc xác định rõ lỗi
  `Permission denied` đang được báo; lưu image tag/digest và log đúng file bị từ chối.
- [ ] Ghi baseline/ref và delta working tree của hai repo; bảo toàn P1–P6/OIDC/LDAP đã có.
- [ ] Chốt service identity cho runner và proxy allowlist: ai được dispatch, chạy thay user nào,
  quyền Profile/source được kiểm tra tại đâu. Không dùng NONE làm bằng chứng multi-user security.
- [ ] Chốt API request/response/error và nơi lưu run/attempt/idempotency/source snapshot;
  feature flag tắt mặc định, migration additive, credential Secret và phương án rollback.
- [ ] Chuẩn bị tài nguyên test riêng và đủ CPU/RAM cho interactive + JOB chạy đồng thời;
  không chạy fault injection trên LDAP/ZooKeeper/S3 dùng chung.

P6b (OIDC refresh/HA/failover/S3 fencing/soak) có thể tiếp tục theo dõi riêng khi P7 chỉ là demo.
Không vì vậy bỏ kiểm tra auth, ownership, binding hoặc cleanup của chính các API mới.

#### P7a — Managed compute chung cho hai workload

**Thay đổi:** Gateway là compute authority; workload backend gọi API điều phối có xác thực.

Code ngày 05/11/2026 thêm `ManagedComputeService`, `/api/v1/compute/jobs`, runner-bound
allocation, terminal outcome CAS, attach confirmation và cleanup-only requeue cho late open.
Run/attempt/source product records vẫn thuộc workload backend; Gateway không giữ Notebook source.
Managed flag mặc định tắt; schema cần ba cột additive trước khi chạy JAR mới, kể cả khi flag tắt.
Checklist bên dưới chỉ đóng sau khi người dùng chạy test/acceptance, không coi code là bằng chứng PASS.

- [ ] Reuse `reserveJob()`, `ComputeBindingService`, quota lock, CAS/claim và lifecycle hiện có;
  bổ sung contract reserve/status/heartbeat/complete/cancel cần thiết, không tạo domain thứ hai.
- [ ] Reserve cùng idempotency scope trả cùng run/attempt/allocation; body khác với cùng key
  phải conflict. Retry chủ động tạo attempt mới; hai request đồng thời không tạo hai engine.
- [ ] Nối resolver/coordinator và common frontend hooks cho REST, Thrift binary/HTTP:
  authorize binding → reserve attach → open session → record reference → confirm attach;
  lỗi phải release reservation/close partial session, không nhầm với release JOB hoàn chỉnh.
- [ ] Kiểm tra binding theo authenticated runner, effective user, Profile, run, attempt,
  allocation, expiry/revocation; thiếu/sai/partial binding bị từ chối, không fallback interactive.
  Không chỉ bỏ validation đang chặn `kyuubi.compute.*`; giữ canonical-key/raw-launch protection.
- [ ] Service account là runner identity, không phải owner dữ liệu; effective user lấy từ
  workload đã authorize. Không dùng cookie phiên browser để duy trì background run, không tin
  `owner` do client tự khai, không dùng ID token làm access token.
- [ ] Heartbeat không gia hạn hard deadline. Complete/cancel/timeout thu hồi binding, chặn
  attach mới và yêu cầu cleanup đúng allocation; xử lý race attach-vs-complete/late launch.
- [ ] Status phải tách workload terminal state với cleanup state; ACK không đồng nghĩa RELEASED.
  Engine UNKNOWN không được coi đã dọn; retry cleanup không đụng engine thay thế/interactive.
- [ ] Thêm schema/validator/feature flags và guard active-run khi update/delete Profile;
  redaction binding token/password, không đưa secret vào snapshot hoặc log/artifact.

**Nghiệm thu:** hai user không sử dụng binding của nhau; token hết hạn/revoke bị reject;
multi-connection cùng attempt đúng một allocation; success/failure/cancel/heartbeat timeout
đều tiến tới cleanup có quan sát, interactive còn hoạt động. Unit/HTTP/concurrency trước,
E2E Spark riêng; chỉ người dùng chạy build/test theo lệnh bàn giao.

#### P7b — Scheduled dbt mô phỏng bằng CLI

Bàn giao code ngày 05/11/2026: [P7b handoff](P7B_STANDALONE_COMPUTE_HANDOFF.md).
Phạm vi managed hiện tại là LDAP + Thrift cho operator tin cậy; managed OIDC/Thrift chưa port.
Không phát service credential cho end user. API workload ở Notebook Service, không Gateway.
CLI direct không gửi unbound run.id; managed dùng prepare idempotent và launch claim một lần.
Checklist chỉ đóng sau khi người dùng chạy test; fixture port không tự được coi là PASS.

- [ ] Selective port adapter `connections.py`/`python_submissions.py`, capability/macro và wrapper
  `kyuubi-managed-dbt` từ repo cũ; review dependency/package version thay vì copy toàn bộ product.
- [ ] Thêm workload API chuẩn bị run/binding, heartbeat, completion, cancel và status; wrapper
  gọi API rồi chạy project dbt local, không cần Kubernetes runner Job/ConfigMap chứa project.
- [ ] SQL và Python session giữ cùng managed identity cho mọi thread; default/direct CLI vẫn
  chạy interactive. Selector/command/threads lấy từ job contract đã validate phía server.
- [ ] Phân biệt run lease với allocation snapshot; giữ cấu hình compute trong attempt dù các
  connection mở ở các thời điểm/replica khác nhau. Không đọc current Profile để launch lại khác config.
- [ ] Xử lý exit code, Ctrl+C/SIGTERM, mất wrapper/heartbeat và API result unknown; retry POST
  phải qua idempotency, không tự tạo run mới khi chưa biết kết quả request trước.
- [ ] Lưu kết quả tối thiểu/run ID/invocation ID để đối chiếu; credential/binding không ghi vào
  source project, `profiles.yml` được commit, artifact hoặc console log.

**Nghiệm thu:** cùng project SQL/Python chạy CLI thường và managed CLI dùng hai engine khác
nhau với cùng Profile; threads 2 dùng chung JOB allocation. Run success, model failure và cancel
có exit/state đúng, JOB được dọn, interactive không bị ảnh hưởng; retry là attempt mới.

#### P7c — Scheduled Notebook ghim source và session riêng

- [ ] Tạo API lưu/cập nhật schedule definition và dispatch/status/cancel; wrapper
  `kyuubi-managed-notebook` chỉ gọi API/theo dõi, backend thực thi cell tuần tự.
- [ ] Ghim source document đầy đủ, thứ tự/language/source cell, source identity và checksum trong
  transaction nhất quán. Không gọi cell API live từng bước sau khi đã dispatch.
- [ ] Bảo vệ snapshot đã ghim khỏi retention AUTO revision hiện có: dùng immutable snapshot
  riêng hoặc explicit retained reference; không để schedule trỏ tới revision đã bị dọn.
- [ ] Tại dispatch kiểm tra lại caller/service delegation, quyền source/Profile và trạng thái
  schedule; ghim source không đóng băng quyền truy cập mãi mãi. Pin lại phải là thao tác rõ ràng.
- [ ] Reserve JOB allocation và mở session managed riêng; giữ Python state giữa cell trong run,
  không dùng current interactive session/slot hoặc thay connected Profile trên UI.
- [ ] Lưu outputs/errors/audit theo run/cell riêng, không ghi đè source/output đang tương tác.
  Kết thúc lưu terminal result, đóng session và yêu cầu cleanup; instance pin/recovery không mất.
- [ ] Dispatch trùng key trả run cũ; key mới là run mới. Thêm migration/restart recovery và
  fail/cancel/deadline giữa các cell, không replay cell có side effect một cách mù quáng.

**Nghiệm thu:** pin SOURCE_A → sửa UI thành SOURCE_B → scheduled vẫn chạy A, interactive chạy B;
hai run không lẫn Python state/output. Source đã pin tồn tại qua revision retention và restart;
success/failure/cancel dọn đúng JOB và không đóng session interactive.

#### P7d — Persistent Python Environment (để sau, không chặn demo)

Khi có yêu cầu riêng mới port environment repository/migration, builder Job, COMPLETE marker,
no-op build, Driver/Executor mount, PVC ownership và cleanup. Không bật flag để giả hỗ trợ hoặc
copy message “đã queue rebuild” khi backend chưa có queue. Chưa nghiệm thu thì contract chỉ
cam kết thư viện trong Spark image; giữ test reject Profile tham chiếu env chưa được hỗ trợ.

#### Thứ tự và bằng chứng bàn giao

Thực hiện tuần tự **gate chuẩn bị → P7a → P7b → P7c**; P7d là đợt riêng. Sau mỗi phần bàn giao
file thay đổi, migration/config mới, lệnh unit/integration/E2E và expected result để người dùng
tự chạy; không mặc định test xanh chỉ vì code đã được viết. Không build/test/deploy trong lượt
cập nhật plan này và không chuyển feature flag trên môi trường đang chạy.

Bộ demo cuối cần lưu run/attempt/allocation/application ID và state trước/trong/sau run:
interactive + JOB đồng thời, binding invalid, duplicate dispatch, failure/cancel/heartbeat loss,
Notebook A/B pinning và JOB RELEASED trong khi interactive vẫn thực thi được. Pod Completed
có thể còn tồn tại; không dùng riêng việc pod biến mất để kết luận cleanup thành công.

### 8.1. PoC tối thiểu nên làm trước UI

Cập nhật chuẩn bị deploy sau P5 (03/11/2026): đã dọn hai values Kyuubi test,
render extraDefaults, mount Hadoop core-site và thêm config checksum cho rollout.
Smoke dùng NONE theo lựa chọn của người dùng. Hướng deploy hiện tại upgrade tại chỗ release
kyuubi, giữ kyuubi-0/1 và dependency pods/PVC/Secret hiện có; database logic, S3 prefix và
ZK namespace tách state standalone khỏi legacy. Kiểm ownership/backup/manifest trước khi
upgrade; init schema một lần rồi rollout hai replica với schemaInit=false. Không bật
Notebook/dbt scheduler hoặc Persistent Python Environment trong Gateway.
Chưa build/test/render/deploy; dependency services, DB test mới, Spark/PVC/Secret và auth
Notebook phù hợp vẫn là prerequisites, không coi chỉnh Helm là đã PASS tích hợp.
Xem [hướng dẫn smoke](../charts/kyuubi/STANDALONE_SMOKE.md).

Cập nhật thao tác setup thực tế: đã backup revision 49, xác nhận dependency ngoài release,
tạo database logic/schema compute trong PostgreSQL hiện có, kiểm tra S3 API và JAR/PVC,
chốt values hai replica/schemaInit=false; Helm lint/template/upgrade dry-run thành công.
Chưa build distribution/image hoặc rollout, chưa nghiệm thu Spark/Notebook E2E.
Xem [biên bản đã chuẩn bị](../charts/kyuubi/PREPARED_STANDALONE_DEPLOY.md).

- Trên Gateway integration branch, port/refactor đủ `S3EngineProfileStore` + `EngineProfileSessionConfigResolver` + `ComputeAllocationService` + REST hook.
- Có S3 object Profile A hợp lệ; chủ sở hữu `alice` có quyền dùng.
- `curl`/REST client mở Session A1 với Profile A, query `SELECT 1`, lấy Spark Application ID.
- Mở Session A2 khác với cùng user/Profile A → **Session IDs khác nhau, Spark Application ID có thể giống nhau** theo reuse policy.
- Mở Profile B hoặc user Bob → application khác.
- Tạo Profile qua Gateway API → có entry S3 nhưng 0 application mới; Start → có interactive
  engine, Run/Connect sau đó attach cùng engine. Stop → tài nguyên dừng/RELEASED, không kill
  engine user khác hoặc JOB. Update/Delete chỉ thành công sau khi guard xác nhận dừng.
- Chỉ sau khi PoC chạy mới nối UI/Notebook Service.

### 8.2. Test matrix bắt buộc

| ID | Test | Kết quả mong đợi |
|---|---|---|
| T01 | Open Notebook/list Profiles, select A, không Run | 0 session mới; 0 Spark App mới |
| T02 | First Run A | Gateway đọc S3; đúng driver/executor config; session & operation chạy |
| T03 | Alice Notebook 1 + Notebook 2 cùng A | Hai Gateway sessions, cùng engine theo policy; session state độc lập |
| T04 | Alice A → B | Không reuse session A; engine B riêng |
| T05 | Alice A vs Bob A (hoặc Bob Profile riêng) | Không có cross-user engine sharing |
| T06 | Truyền Profile của Bob từ Alice | Gateway reject; không tạo allocation mới |
| T07 | Truyền raw `spark.executor.memory`, `kyuubi.compute.*`, share subdomain | Gateway reject hoặc sanitize theo policy, không override launch |
| T08 | Restart Notebook đang chọn B | New Gateway Session vẫn Profile B; biến session reset |
| T09 | Close one session khi engine vẫn có session khác | Không kill engine còn dùng |
| T10 | Concurrent first-Run / retries qua hai Notebook replicas | Một session slot/generation thắng; không duplicate allocation hoặc để Gateway session thừa không được reconcile |
| T11 | S3 JSON format invalid / object missing / 403 / timeout | Lỗi rõ, không fallback âm thầm tới wrong Profile |
| T12 | Profile changed giữa select và Run | Gateway dùng snapshot mới hoặc reject version mismatch (nếu bật version guard) |
| T13 | JWT user / approved proxy user khác nhau | Routing theo effective user hợp lệ, auth boundary được enforce |
| T14 | Pod Gateway restart / engine registration timeout | Session LOST/retry đúng; orphan allocation được dọn |
| T15a | SQL/Python cells cùng session; hai sessions cùng engine | Python state giữ giữa cells, tách giữa sessions; close/restart dọn đúng worker |
| T15b | Persistent env/mount, READY publication, package no-op và PVC cleanup | Chỉ bắt buộc khi bật env capability; nếu chưa bật thì Profile tham chiếu env bị reject rõ |
| T15c | `display()`, `%pip` và Notebook-specific preprocessing | Chỉ cam kết sau khi port/test đường xử lý tương ứng; không suy ra từ Python operation chạy được |
| T16 | SQL Editor / Thrift clients cũ | Legacy behavior được giữ theo quyết định ADR |
| T17 | JOB quota/global concurrency, release, heartbeat khi bật managed jobs | Không bypass JOB quota, cleanup idempotent; không suy ra có interactive quota |
| T18 | Concurrent switch A/B, restart lúc poll, crash sau OpenSession trước DB confirm | Generation fence request cũ; execution giữ đúng handle/instance; orphan có recovery |
| T19 | Hai writer, ZooKeeper SUSPENDED/LOST khi S3 PUT đang chạy | Kiểm chứng hoặc bổ sung fencing/conditional-write; read-back không được coi là proof CAS |
| T20 | Sau tách manager, update/delete/publish khi allocation STARTING/ACTIVE/RELEASING | Giữ nguyên guards; không cần NotebookManager hoặc DBT service nguyên khối để enforce |
| T21 | Direct/proxied idle close, token hết hạn, Gateway close lỗi, hai timeout khác nhau | Không CLOSED giả; retry/reconcile an toàn; timeout đúng policy và không kill shared engine còn dùng |
| T22 | Thrift HTTP canonical/alias paths, OIDC/proxy và least-privilege Spark defaults của base | Port compute không làm mất behavior/security hiện có; không restore nguyên file nguồn |
| T23 | User A đọc/cancel/close/list session/operation của B qua REST | Không lộ/điều khiển handle trái quyền; admin/service-only policy được chốt và enforce |
| T24 | Python worker PYTHONPATH, stdout/table/rich output theo capability, Arrow REST, graceful idle exit | Không regress các phần đã có ở base; không báo đã queue persistent pip khi backend chưa thực hiện |
| T25 | Profile CRUD trên UI qua facade → Gateway → S3; reload qua replica khác | Đúng owner, giữ schema; Create/Save không launch, list không hiện lại entry cũ; conflict không lost update |
| T26 | Start double-click, Start ở tab A và Run ở tab B, hai Gateway replicas | Một interactive allocation/engine; Notebook session riêng; không leak warmup session |
| T27 | Explicit Stop engine có nhiều Notebook sessions; Stop retry sau khi engine mới start | Confirm tác động shared sessions; chỉ dừng allocation đích, không kill JOB/engine mới; sessions cũ LOST và không replay cell |
| T28 | UI edit/delete khi STARTING/RUNNING/STOPPING/UNKNOWN hoặc đang có JOB | UI + Gateway chặn; không auto-stop khi Save; chỉ mutate khi guard cho phép |
| T29 | Status poll trước Connect, lỗi Gateway/discovery, restart replica, default resources | Không launch; không hiển thị STOPPED/RUNNING giả; default lấy server config; không fallback engine sai |
| T30 | Profile forbidden/not-found/stale/active qua Gateway → facade/execution → UI | Giữ typed code/403/404/409/412/428; không bị đổi thành auth rejection, runtime LOST, logout hoặc OIDC redirect |
| T31 | Notebook cookie thực sự hết hạn; Kyuubi 401/403 credential reject; IdP/internal session lookup timeout/5xx | Ba nhóm lỗi khác nhau theo §4.5: expired mới login lại; auth reject báo lỗi Gateway; unavailable giữ phiên và retry phù hợp |
| T32 | Access token gần hết hạn trong run dài, cache invalidation, refresh rồi poll/cancel/close; refresh đồng thời từ hai replicas | Cùng user/Profile/session generation và Gateway instance; không dùng token stale vô hạn, không auto-reopen engine hoặc replay cell |
| T33 | Login bắt đầu ở replica A, callback qua B; state missing/expired/mismatch, nonce sai, encryption key không khớp | Flow cookie/state/PKCE không regress; shared key hợp lệ hoạt động, dữ liệu sai bị reject rõ; không coi cookie clear là bằng chứng server-side replay fencing |
| T34 | Access/ID token typ, issuer/audience/username claim; BFF fallback username khác identity access token; direct và approved proxy | Không dùng ID token gọi Gateway; canonical owner/hash/routing nhất quán; identity lệch hoặc proxy trái phép không cấp compute |
| T35 | HTTP/1.1 + timeouts/instance pin, token-endpoint forwarded headers, cookie/CSRF và frontend auth error modal sau thêm Profile UI | Giữ behavior của `b38b26e`; không thêm browser token storage/auth stack, không mất error detail, không redirect loop |

**Lưu ý:** T15b/T15c/T17 phụ thuộc capability đã bật. T19 là gate cho tuyên bố an toàn
concurrent S3 writes production, không phải invariant đã được source cũ chứng minh.
Ghi `deferred/not supported` cho scope chưa port, không ghi PASS từ việc copy source.

### 8.3. Build/test commands (điều chỉnh theo môi trường)

```bash
# Gateway: sau mỗi đợt port/refactor
build/mvn -pl kyuubi-server -am -DskipTests compile
build/mvn -pl kyuubi-server -am test

# Notebook API: multi-module Maven
cd /root/notebook-api/backend
bash ./mvnw -pl nb-notebook-service,nb-execution-service -am test

# Rà file diff trước commit
# git diff --check && git status --short
```

Notebook wrapper hiện chưa có executable bit nên ví dụ dùng `bash ./mvnw`.
Các lệnh build/test là hướng dẫn cho giai đoạn thực hiện, **không được chạy trong lần review này**.
Khi chạy integration, xác minh bằng Kubernetes (`kubectl get pods`/labels), Engine Discovery
và logs/allocation DB. **Không sử dụng kết quả chỉ có HTTP 200 làm bằng chứng engine đúng Profile.**

---

## 9. Rủi ro và quyết định kỹ thuật cần chốt với mentor

| Rủi ro / câu hỏi | Đề xuất xử lý |
|---|---|
| Hai branch không có merge-base trong Git local | Đã xác nhận exit 1/non-shallow; selective port, không full merge |
| `NotebookStore` còn nằm sâu trong PythonEnv/RunSnapshot | Trích interface và JDBC metadata repo, không khôi phục Notebook backend |
| Browser có thể giả raw Spark Config / Profile owner | Backend chỉ gửi selector; Gateway validate server-side |
| S3 config hiển thị khác lúc launch | Gateway re-read authoritative; sau MVP thêm version guard |
| Multiple Gateway replicas cùng tạo engine | Reuse ZK/ComputeStore locks, verify idempotency và discovery |
| REST path không chạy Resolver | Bắt buộc làm P2 trước UI |
| Chia sẻ Notebook nhưng Profile thuộc user khác | Preference theo `(notebookId,userId)`; user-specific ACL |
| Identity OIDC khác Ranger / effective user | Thống nhất mapping, kiểm tra proxy authorization; không tin browser |
| S3A/SeaweedFS dependencies và Spark image | Test runtime JARs, S3 credentials/endpoint, Spark home & K8s permissions |
| Reaper đóng DB session nhưng không đóng Gateway | Reconcile cả proxied/non-proxied; credential strategy bảo mật |
| PythonEnv builder/revision hoặc DB schema chưa port | Giữ cờ tính năng & đánh dấu scope; không quảng bá persistence khi chưa test |
| Managed scheduled dbt cần engine riêng | Dùng lại JOB allocation/binding, không chuyển tùy tiện sang interactive |
| Copy service nhưng quên callback guards | Port wiring từ NotebookManager vào ComputeManager; test STARTING/RELEASING chặn mutate |
| ZooKeeper lock mất khi S3 write chưa xong | ADR write fencing và SeaweedFS conditional capability; không gọi read-back là CAS |
| Restart overwrite row và poll dùng instance mới | Session generation/row mới; execution tham chiếu cố định, fence stale request |
| Helm tổng hợp nhưng deploy image service riêng | Chốt topology trước; không thay đổi image mà bỏ JVM/nginx còn lại |
| Restore nguồn làm mất HTTP aliases/auth/least-privilege của mentor | Patch nhỏ trên base; giữ regression T22 và không copy toàn bộ KyuubiConf/frontend/build scripts |
| Chỉ guard Profile, bỏ sót REST handle authorization | Xác minh/chốt service-only boundary hoặc enforce owner/admin cho session/operation |
| Start/Stop UI chỉ dùng transitions map local hoặc kill theo Profile | Durable allocation/generation + reconciler; Stop scoped interactive, không ảnh hưởng JOB/engine mới |
| Catalog cache làm Profile đã xóa xuất hiện lại sau refresh | MVP không cache; nếu bật cache cần read-your-writes giữa replicas, TTL đơn thuần chưa đủ |
| Restore client/helper Notebook trước merge làm mất fix OIDC | Baseline `b38b26e`; patch nhỏ và giữ HTTP/1.1, credential refresh, typed auth errors, redirect guard |
| Login fallback username/sub khác access-token/Gateway identity | Chốt canonical identity trước owner hash; không đổi owner âm thầm; test direct/proxy và token refresh |
| Internal session/IdP lỗi tạm thời bị đổi thành NB_SESSION_EXPIRED | Phân biệt unavailable/expired trong resolver + error adapter; không invalidate phiên hoặc logout sai |

### ADR phải chốt trước P1/P2

1. **Default Profile policy:** yêu cầu chọn Profile bắt buộc hay cho phép legacy no-profile?
2. **Shared-engine boundary:** `(effectiveUser, stableProfileSubdomain)` hay `(effectiveUser, profileId, version)`; quy định update khi RUNNING.
3. **Management contract theo yêu cầu mới:** frontend Notebook có CRUD/Start/Stop/status;
   Gateway là writer/compute authority, Notebook Catalog read-only với S3. Chốt quyền owner/admin,
   DTO/concurrency token, command idempotency/generation và default profile controls trước P2.
4. **Metadata Store migration:** JDBC engine profile run/Python environment đang dùng bảng nào, có data production cần migrate không?
5. **Session identity:** canonical username claim giữa BFF/access token/Gateway; tách authenticated user và effective Spark/Ranger user qua approved proxy. Xử lý rõ fallback ID-token/sub của baseline mới trước owner hash; không coi login thành công là đủ chứng minh identity đã khớp.
6. **HTTP contract:** REST session response/instance pin, HTTP/1.1, readiness, retry idempotency và error codes theo §4.5; lỗi Profile/dependency khác Notebook expired và Kyuubi credential rejected.
7. **Priorities:** MVP Interactive trước hay phải hỗ trợ scheduled Notebook/dbt ngay đợt đầu?
8. **Capabilities:** persistent env có bắt buộc MVP không; nếu chưa có phải reject Profile
   mang env reference. Không để constructor resolver ngầm buộc khôi phục NotebookStore.
9. **S3 write safety:** điều kiện triển khai khi ZooKeeper session mất, fencing/conditional
   write và versioning/backup có thực sự được SeaweedFS deployment hỗ trợ hay không?
10. **Notebook session recovery/deployment:** session slot/generation, credential cleanup,
    topology tổng hợp hay split services, migration owner và rollout order.

---

## 10. Danh sách tài liệu và source tham chiếu

**Gateway (base — `dev_redunce`):**

- [`SessionsResource.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_redunce/kyuubi-server/src/main/scala/org/apache/kyuubi/server/api/v1/SessionsResource.scala) — REST open session hiện có; phải gắn Profile Resolution.
- [`KyuubiServer.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_redunce/kyuubi-server/src/main/scala/org/apache/kyuubi/server/KyuubiServer.scala) — wiring/lifecycle server.

**Compute source (port — `dev_khoa_vdt`):**

- [`engineprofile/`](https://github.com/J3rryTran/ssa-kyuubi/tree/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/engineprofile) — S3 Store, Profile Service, Resolver, Python env, snapshots.
- [`compute/`](https://github.com/J3rryTran/ssa-kyuubi/tree/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/compute) — allocation, binding, store, lifecycle.
- [`EngineProfileSessionConfigResolver.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/engineprofile/EngineProfileSessionConfigResolver.scala) — server-owned config + auth boundary.
- [`S3EngineProfileStore.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/engineprofile/S3EngineProfileStore.scala) — owner JSON + locking.
- [`KyuubiTBinaryFrontendService.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/KyuubiTBinaryFrontendService.scala) — existing resolution/attach hooks.
- [`KyuubiServer.scala`](https://github.com/J3rryTran/ssa-kyuubi/blob/dev_khoa_vdt/kyuubi-server/src/main/scala/org/apache/kyuubi/server/KyuubiServer.scala) — existing hooks, **không** copy nguyên `NotebookManager`.

**Notebook app (preserve — `notebook-api@b38b26e`, main local sau merge OIDC):**

- [`KyuubiRestClient.java`](https://github.com/J3rryTran/notebook-api/blob/main/backend/nb-execution-service/src/main/java/com/vtnexus/notebook/execution/client/KyuubiRestClient.java)
- [`ExecutionService.java`](https://github.com/J3rryTran/notebook-api/blob/main/backend/nb-execution-service/src/main/java/com/vtnexus/notebook/execution/service/ExecutionService.java)
- [`NotebookExecutionController.java`](https://github.com/J3rryTran/notebook-api/blob/main/backend/nb-execution-service/src/main/java/com/vtnexus/notebook/execution/controller/NotebookExecutionController.java)
- [`NotebookKyuubiSession.java`](https://github.com/J3rryTran/notebook-api/blob/main/backend/nb-execution-service/src/main/java/com/vtnexus/notebook/execution/model/NotebookKyuubiSession.java)
- [`frontend/public/app/execution.js`](https://github.com/J3rryTran/notebook-api/blob/main/frontend/public/app/execution.js)

Các file/auth contract cần giữ ngoài execution flow:

- `nb-common/.../auth/{JwtTokenVerifier,OidcTokenVerifiers,SessionCookieFilter}.java`.
- `nb-notebook-service/.../service/{OidcLoginService,OidcStateHelper,OidcTokenClient,AuthSessionService,OidcIssuerStartupProbe}.java`.
- `nb-execution-service/.../client/{InternalSessionClient,KyuubiRestClient}.java`.
- `frontend/public/app/{api,execution,notebook,render}.js`.
- `notebook-helm/{values.yaml,values.schema.json,templates/configmap.yaml}`.

`plan/Notebook OIDC.md` và `plan/oidc-deploy-and-verify.md` trong Notebook repo chứa bối cảnh
và hướng dẫn deployment; một số đoạn vẫn mô tả `1538809`/DB pending-login trước merge.
Với state cookie, token types và auth errors, source/tests tại `b38b26e` là baseline ưu tiên,
không copy lại flow cũ chỉ vì tài liệu lịch sử nói đã PASS.

### Định nghĩa thành công cuối cùng

- User tạo Profile A từ frontend Notebook; Gateway lưu owner JSON trên S3, **chưa tạo engine**.
- User có thể Start Engine trước hoặc Run cell trực tiếp. Start rồi Run phải dùng chung
  interactive engine; mỗi Notebook vẫn có execution session riêng và state được cô lập.
- User xem status thực, chủ động Stop sau confirm; Gateway dừng đúng interactive allocation,
  session bị ảnh hưởng được xử lý LOST/stale, không kill JOB hoặc engine của người khác.
- Save/Delete chỉ được phép sau khi guards xác nhận không còn compute hoạt động; không tự
  Stop/Start khi Save. Thay đổi được phản ánh đúng sau refresh/qua replica khác, không có cột
  Profile revision, không fallback sang default khi Profile đã bị xóa.
- Mở Notebook/list/select/refresh status không start compute. Đổi Profile tạo session mới đúng
  compute khi Run/Connect; quyền owner/effective user được Gateway kiểm tra cho cả management
  và execution. **Gateway không chứa Notebook product backend hay Web UI tích hợp.**
- OIDC BFF/refresh/direct-proxy flow của `b38b26e` không regress. Profile errors không làm
  logout; dependency outage không giả thành session expired. Owner S3, Catalog và engine identity
  khớp authenticated/effective-user policy cả trước và sau token refresh.
