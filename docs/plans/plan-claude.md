# Review of `plan-codex.md` & Proposed plan (plan-claude)

> Status: **done.** Implemented in `RangerServiceProfile` / `StarRocksRangerServiceProfile`. User docs: `docs/security/authorization/spark/install.md` (Using a StarRocks Ranger Service) and `overview.rst`.

> Review of `plans/plan-codex.md` based on the idea in `plans/ideal.md` and the actual source code
> of `extensions/spark/kyuubi-spark-authz`, with a proposed complete implementation plan.

---

## 1. Context

From `ideal.md`: Kyuubi Spark AuthZ currently calls the **`hive`/`sparkSql` service** on Ranger for
authorization. The Hive service only authorizes down to **database/table/column** level. It has **no
catalog level**. The system uses **StarRocks** as the query engine and already has a **`starrocks`
service** on Ranger with authorization **down to catalog level**. Goal: customize Spark AuthZ to
**evaluate permissions with the `starrocks` service** instead of the Hive service, so that
**policies are unified** between StarRocks and Spark on the same Lakehouse data.

Decisions agreed with the user:
- **Goal: contribute upstream to `apache/kyuubi`** → must stay generic (default `spark` mode
  + optional `starrocks` mode), stay backward compatible, and **get maintainer agreement**
  for the new config/feature (per `AGENTS.md` section "Ask first").
- **The data is Lakehouse (Iceberg/Hudi/Paimon)** → Spark catalog names **do not match**
  StarRocks catalog names ⇒ **a Spark → StarRocks catalog mapping is required**.
- **Scope: full, right away** (authz + row-filter + data-masking + show-filtering + audit + docs +
  tests). The proposal still splits work into phases to reduce risk, but all of it is in the same delivery scope.

---

## 2. Summary of the `plan-codex.md` review

**Conclusion: the direction is right and the coverage is good, but it underestimates the hardest part** — the
difference in *privilege model* between Hive and StarRocks, and **some design points need to be
simplified / clarified** before coding.

### Strengths (keep as is)
- **Correctly identifies the architectural bottleneck**: `SparkRangerAdminPlugin` is a Scala `object`
  that extends `RangerBasePlugin("spark", "sparkSql")` — appId/serviceType are **hard-coded at class-load**
  (`SparkRangerAdminPlugin.scala:30`), and it is initialized eagerly in the constructor of
  `RangerSparkExtension` (`RangerSparkExtension.scala:44`). To change the service, this
  constraint must be removed.
- **The proposal for lazy initialization** instead of eager is **correct and is the key** (see §4.1) — it
  solves reading config at the right time, and it keeps one correct delegate for the whole JVM.
- **Notices that `AccessResource` does not emit a `catalog` key yet** and that **row-filter/data-masking/show
  do not pass catalog yet** — this matches the actual code (see §4.3, §4.4).
- **Keeps `spark` as default + adds `starrocks`**: backward compatible, fits upstream criteria.
- **URI handling**: blocked explicitly in StarRocks mode (the StarRocks servicedef has no `url`
  resource) — reasonable.
- **Good test plan**: requires old suites to stay green + adds tests that assert the exact resource-map and
  access-string.

### Weaknesses / risks / gaps (need to be added)
1. **Underestimates the hardest part — the mapping is TWO-WAY, not just a change of access string.** In
   StarRocks, privileges are tied to a **specific resource level**: `create table` is granted on **DATABASE**
   (resource = catalog+database, *no* table), `create database` is granted on **CATALOG**.
   The current code for `CREATETABLE` (output) builds a resource at **TABLE level** + access `CREATE`
   (`AccessType.scala:42-44`, `AccessResource.scala:64-66`). So the StarRocks mapper must change
   **BOTH the access string AND the resource level** — this is a basic difference from the current design
   (`ObjectType` decides the resource, `AccessType` is separate). Plan-codex mentions "on database
   resource / on catalog resource" but does not say clearly that this is a structural change, not an enum
   swap. **Most of the effort and risk is here.**
2. **"one delegate per service type per JVM" is over-engineering.** One Spark application only
   runs **one** mode. Proposal: **a single delegate** chosen by config, with lazy idempotent init
   (simpler, less room for errors).
3. **Security risk: silent bypass.** If a **resource key name** or an **access-type string** differs
   by even one character from `ranger-servicedef-starrocks.json`, Ranger **matches no policy** →
   the result depends on the policy engine default (usually deny-all, but it can be allow if
   misconfigured). Resource and access names must be taken **verbatim** from the servicedef, and **tests must assert
   real allow/deny** when loading the real StarRocks servicedef + policy, not just check the
   shape of the resource-map.
4. **Does not say clearly where and when the `service.type` config is read.** An `object` is initialized at class-load,
   and `RangerBasePlugin(appId, serviceType)` also decides which `ranger-<serviceType>-security.xml` is loaded
   ⇒ there is a chicken-and-egg loop if it is read from the Ranger conf. Lazy init on first use (when the rule already has a
   `SparkSession`) solves this — this must be stated clearly (see §4.1), and **thread-safety** must be handled.
5. **Missing catalog mapping for Lakehouse — this is the user's core requirement.**
   The Spark catalog (iceberg/hudi/paimon) has a different name from the StarRocks catalog. The
   `...starrocks.catalog.mapping` config in plan-codex is the right direction, but it needs a spec: format,
   `default_catalog` fallback, and **consistent** use at every place that builds a resource (authz, row-filter,
   masking, show).
6. **Does not clarify where the servicedef comes from at runtime.** The servicedef comes with the policies loaded from Ranger admin;
   `AccessResource` already calls `setServiceDef(SparkRangerAdminPlugin.getServiceDef)` (`AccessResource.scala:78`),
   so when the delegate loads StarRocks policies, `getServiceDef` returns the StarRocks servicedef — **it is
   correct automatically**. The `ranger-servicedef-starrocks.json` copy in the repo is only needed for **tests/reference**,
   and does not have to be bundled into main (a decision is needed, to avoid a bigger runtime).
7. **Misses `serverOnly`/config registration & the docs process.** A new config must have `version()`, and
   `dev/gen/gen_all_config_docs.sh` must be run if it is added to `KyuubiConf` (note: these configs are **Spark
   conf on the engine side** `spark.kyuubi.authz.*`, read through `spark.conf`, and **not** in the server
   `KyuubiConf` — the right place to register them must be confirmed).

---

## 3. Key findings from the source code (verified)

| Issue | Evidence |
|---|---|
| Singleton hard-codes appId/serviceType | `SparkRangerAdminPlugin.scala:30` `object ... extends RangerBasePlugin("spark","sparkSql")` |
| Eager initialization | `RangerSparkExtension.scala:44` calls `SparkRangerAdminPlugin.initialize()` in the class body |
| Config prefix tied to serviceType | `SparkRangerAdminPlugin.scala:42,60` `s"ranger.plugin.${getServiceType}..."` |
| Many call-sites use the singleton directly | `RuleAuthorization`, `RuleFunctionAuthorization`, `AccessResource.scala:78`, `RuleApplyRowFilter.scala:47`, `RuleApplyDataMaskingStage0.scala:66`, `FilteredShowObjectsExec`, `RuleReplaceShowObjectCommands` |
| `AccessResource` has no `catalog` key | `AccessResource.scala:55-77` only sets `database/table/column/udf/url`; `catalog` is only stored as a property (line 31) |
| `AccessType` is Hive-style, separate from resource level | `AccessType.scala:24-85` (enum `SELECT/CREATE/DROP/ALTER/USE/UPDATE...`) |
| Row-filter does not pass catalog | `RuleApplyRowFilter.scala:45` `AccessResource(TABLE, db, table, null)` |
| Data-mask does not pass catalog | `RuleApplyDataMaskingStage0.scala:64` `AccessResource(COLUMN, db, table, col)` |
| SHOW filter does not pass catalog | `RuleReplaceShowObjectCommands.scala:52,57,92,113`, `FilteredShowObjectsExec` |
| Catalog IS ALREADY extracted & stored | `Table.scala`/`Database.scala`/`PrivilegeObject.scala` have `catalog: Option[String]`; `tableExtractors.scala`/`catalogExtractors.scala` already fill it |
| The main authz path ALREADY passes catalog | `AccessResource.scala:90-100` `apply(obj, opType)` passes `obj.catalog` |
| Test infrastructure | `RangerLocalClient.scala` loads `sparkSql_hive_jenkins.json`; `ranger-spark-security.xml` declares `ranger.plugin.spark.*`; base suites: `SparkRangerAdminPluginSuite`, `AccessResourceSuite`, `RangerSparkExtensionSuite` |
| Ranger version | `pom.xml`: `ranger.version=2.6.0`, deps `ranger-plugins-common/-audit/-cred`, `ranger-plugin-classloader` |

**Good news:** catalog is **already available** in `Table`/`Database`/`PrivilegeObject`, and the main authz
path already passes it. The remaining work is focused on: (a) making `catalog` a **resource key**,
(b) a **two-way mapper** for StarRocks, (c) **passing catalog** into row-filter/masking/show,
(d) **choosing the delegate by config**.

---

## 4. Proposed implementation plan

Scope: only in `extensions/spark/kyuubi-spark-authz` + docs + test resources. Keep `spark` mode
as the default; add `starrocks` mode. All phases below are in the same delivery
scope (the user chose "full, right away"); phases are only for risk control and review.

### Phase 0 — Pre-flight (per `AGENTS.md`)
- `git remote -v` to confirm the remote `apache` → `apache/kyuubi`; `git fetch apache master` if it is old.
- The working tree is dirty (`.gitignore`, `plans/`): do **not** change branch/run RAT-check before
  stashing; new branch from `apache/master` (e.g. `kyuubi-NNNN-starrocks-authz`).
- **Create an issue + discuss with maintainers** before opening a PR (feature + new config = "Ask first").

### Phase 1 — Abstraction & choosing the delegate by config (foundation)
**Files:** `SparkRangerAdminPlugin.scala`, `RangerSparkExtension.scala`, + 1 new profile file.

- **Remove eager initialization** in `RangerSparkExtension.scala:44`. Initialize **lazily, idempotently,
  thread-safely** (e.g. `lazy val` or a `synchronized` block) on first use — at that point the rule already has a
  `SparkSession` to read the Spark conf. This solves the when-to-read-config problem.
- Read **one** config `spark.kyuubi.authz.ranger.service.type ∈ {spark, starrocks}` (default
  `spark`). **A single delegate for the whole JVM** (no map by type needed).
- Turn `SparkRangerAdminPlugin` into a **facade**: keep the public signatures that call-sites
  use now (`isAccessAllowed`, `evalRowFilterPolicies`, `evalDataMaskPolicies`, `getServiceDef`,
  `getRangerConf`, `getFilterExpr`, `getMaskingExpr`, `verify`, `authorizeInSingleCall`,
  `useUserGroupsFromUserStoreEnabled`), and delegate to a `RangerBasePlugin` delegate initialized
  with the right `(appId, serviceType)` (`("starrocks","starrocks")` for StarRocks mode). This way
  **call-sites do not need mass changes**.
- Keep the shutdown hook mechanism (`SparkRangerAdminPlugin.scala:75-85`), registered **once** for
  the chosen delegate.

### Phase 2 — Profile-aware resource + access mapping (the hardest part)
**New file:** an `AuthzProfile`/`RangerServiceProfile` (sealed trait `SparkProfile` /
`StarRocksProfile`). **Edit:** `AccessResource.scala`, `AccessType.scala` (or a separate mapper
for StarRocks).

- **Resource key (`AccessResource.apply`)**: split the "set key by ObjectType" part by profile.
  - `spark` mode: keep `database/table/column/udf/url` as is (NO change → ensures compatibility).
  - `starrocks` mode: emit `catalog` (top-level, required), `database`, `table`, `column`,
    `view`, `function`. **Take resource names verbatim from `ranger-servicedef-starrocks.json`.**
- **Access mapping (TWO-WAY) for StarRocks** — each operation returns a **pair (resource level, access
  string)**, not just an access string:
  - `QUERY/DESCTABLE/SHOWCOLUMNS/table-scan` → resource **table/column**, access `select`.
  - `CREATEDATABASE` → resource **catalog**, access `create database`.
  - `CREATETABLE/CTAS` (output) → resource **database**, access `create table`; CTAS input is still
    `select` on the source table (the input→SELECT path already exists in `AccessType.scala:42-44`).
  - `CREATEVIEW` → resource **database**, access `create view`.
  - `CREATEFUNCTION` → resource **database**, access `create function`.
  - `LOAD/INSERT` → resource **table**, access `insert`.
  - `UPDATE/TRUNCATETABLE` → resource **table**, access `update`.
  - `DELETE` → resource **table**, access `delete`.
  - `DROP*` → access `drop` at the matching level.
  - `ALTER*` → access `alter` at the matching level.
  - `SHOWDATABASES`/catalog visibility check → resource **catalog**, access `usage`.
  - UDF execution → resource **function**, access `usage`.
  - URI (DFS/local) → **throw a clear unsupported error** in StarRocks mode.
  - **All access strings & level-binding rules are taken verbatim from the StarRocks servicedef.**
- **Lakehouse → StarRocks catalog mapping** (core requirement):
  - `spark.kyuubi.authz.ranger.starrocks.default.catalog` (default `default_catalog`) — fallback
    when no catalog can be extracted.
  - `spark.kyuubi.authz.ranger.starrocks.catalog.mapping` — a list of `sparkCatalog=srCatalog`
    (e.g. `iceberg_prod=lakehouse`, `spark_catalog=default_catalog`). Applied at **one point**
    (a catalog normalization function) shared by every place that builds a resource.

### Phase 3 — Pass catalog into row-filter / data-masking / show-filtering
**Files:** `RuleApplyRowFilter.scala:45`, `RuleApplyDataMaskingStage0.scala:64`,
`RuleReplaceShowObjectCommands.scala`, `FilteredShowObjectsExec.scala`.

- Pass `catalog = table.catalog` (normalized through the mapping from Phase 2) into the
  `AccessResource(...)` calls that currently skip catalog.
- In `spark` mode: catalog is still ignored when building the resource key (the Hive servicedef has no
  `catalog`) → old behavior **does not change**.

### Phase 4 — Test resources for StarRocks
**New files under `src/test/resources/`:** `ranger-starrocks-security.xml`,
`starrocks_<service>.json` (policy + servicedef based on the official `ranger-servicedef-starrocks.json`),
and a reference copy of `ranger-servicedef-starrocks.json`.
- Make `RangerLocalClient` profile-aware so it loads the right policy file for the service type (add a
  variant/config object instead of hard-coding `sparkSql_hive_jenkins.json`).

### Phase 5 — Documentation
**Files:** `docs/security/authorization/spark/install.md` (+ `overview.rst` if needed).
- How to enable StarRocks mode: `spark.kyuubi.authz.ranger.service.type=starrocks`,
  `ranger.plugin.starrocks.service.name`, `...policy.rest.url`, `...policy.cache.dir`.
- Explain `catalog.mapping`, the `default_catalog` fallback, and that **URI is not supported** in
  StarRocks mode.

---

## 5. Main risks & how to control them

| Risk | Control |
|---|---|
| **Silent bypass** from mismatched resource/access names | Take them verbatim from the servicedef; tests assert **real allow/deny** with the real StarRocks servicedef+policy |
| Complex two-way mapper (resource level changes by op) | A separate `StarRocksAccessMapper`, an explicit mapping table + unit tests for each op |
| Regression in `spark` mode | Do not change the `spark` branch in `AccessResource`/`AccessType`; rerun all old suites (Iceberg/Hudi/Paimon/JDBC V2) |
| Multi-threaded lazy init | `lazy val`/`synchronized`, register the shutdown hook exactly once |
| Lakehouse ↔ StarRocks catalog name mismatch | `catalog.mapping` + fallback, applied at a single normalization point |
| Classpath conflict when loading 2 servicedefs | Only load the delegate for the chosen service type; the StarRocks servicedef stays in test only unless maintainers ask to bundle it |
| PR scope | Split the facade refactor (Phase 1) into a **separate PR** if maintainers want — "One concern per PR" |

---

## 6. Test plan (extended from plan-codex)

- **Unit**: the old `AccessResourceSuite` stays as is; add StarRocks tests that assert the **exact resource
  map** (catalog/database/table/column/view/function) and the **exact access strings**
  (`create database`, `create table`, `insert`, `select`, `usage`, `drop`, `alter`, `update`,
  `delete`) **with the right resource level**. Test the fallback + `catalog.mapping`.
- **Integration** (a new suite that extends `RangerSparkExtensionSuite`, following the pattern of the existing catalog
  suites): SELECT by catalog/db/table/column policy; deny one column while allowing another; CREATE
  DATABASE needs `create database` at catalog level; CREATE TABLE/CTAS needs `create table` at database level
  (CTAS also needs `select` on the source); INSERT/UPDATE/DELETE/ALTER/DROP use StarRocks access; row-filter &
  masking only apply when the policy matches the catalog; SHOW DATABASES/TABLES/COLUMNS are filtered through StarRocks
  resources; **`spark` mode stays unchanged** to prove backward compatibility.
- **Commands** (per `AGENTS.md`):
  ```
  build/mvn test -pl :kyuubi-spark-authz_2.12 -am -DwildcardSuites=org.apache.kyuubi.plugin.spark.authz.ranger.SparkRangerAdminPluginSuite
  build/mvn test -pl :kyuubi-spark-authz_2.12 -am -DwildcardSuites=org.apache.kyuubi.plugin.spark.authz.ranger.AccessResourceSuite
  build/mvn test -pl :kyuubi-spark-authz_2.12 -am -DwildcardSuites=org.apache.kyuubi.plugin.spark.authz.ranger.RangerSparkExtensionSuite
  dev/reformat   # before commit
  ```
- **Required**: revert the change → the new tests must **fail** (meaningful tests, per `AGENTS.md`).

---

## 7. Maintainer agreement needed before opening a PR (because the target is upstream)

1. Will they accept adding a **multi-service authz mode (profile)** to `kyuubi-spark-authz`, or do
   maintainers want a separate module/extension?
2. Config names & namespace: `spark.kyuubi.authz.ranger.service.type`,
   `...starrocks.default.catalog`, `...starrocks.catalog.mapping` — and which release
   **`version()`** is set to; where they are registered (Spark engine conf, not the server `KyuubiConf`).
3. Should **`ranger-servicedef-starrocks.json` be bundled** into main resources (with updates to
   `LICENSE-binary`/`NOTICE` if it is a third-party asset), or kept in test only?
4. Split the **facade refactor PR** (Phase 1) from the **StarRocks feature PR** (Phases 2–5)?

---

## 8. Conclusion

`plan-codex.md` is **on the right track and has broad coverage**; most of it should be applied. The main differences in
this proposal: (1) **highlight the two-way mapping** (resource level + access string) as the central
risk/effort; (2) **simplify** to one delegate per JVM; (3) **specify the Lakehouse→StarRocks catalog
mapping** because it is the core requirement; (4) stress **real allow/deny tests** to block silent
bypass; (5) add the **maintainer agreement process** because the target is upstream.
