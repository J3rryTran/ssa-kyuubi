> **Discussion only. Do not implement.** This is a draft for team discussion. It has not been
> approved, and no phase of it is scheduled. AI agents must not start any task, write code, or
> change files based on this plan unless the project owner explicitly asks for that phase.

# Plan: move the Kyuubi server to Rust (engines stay on the JVM)

Status: draft for discussion, not started. Created: 2026-11-26.
Base: `ssa-kyuubi` (fork of Apache Kyuubi 1.10.3), branch `dev_redunce` (same code as
`dev_operator_oidc` at commit `da68ab4`).

**Git is handled by the project owner only.** Agents only edit files in the working tree and only
use read-only git commands (`status`, `diff`, `log`, `show`).

---

## 1. Goals and how to measure them

| # | Reason | Metric | Today | Target |
|---|---|---|---|---|
| G1 | Lower Kyuubi memory use | RSS of the server pod/process when idle and with N sessions | not measured (Phase 0) | set after Phase 0 |
| G2 | Smaller image | MB of the server image, per layer | not measured (Phase 0) | set after Phase 0 |
| G3 | Faster startup on k8s and bare metal | seconds from process start to readiness | not measured (Phase 0) | set after Phase 0 |
| G4 | Better management | not defined; operator + CRD postponed (§5, Phase 7), see question 4 in §10 | none | to be defined |
| G5 | Stronger security | surface layer (authentication) and core layer, see §4 | see §4 | per phase |

No target numbers before Phase 0 measurements exist. Every Rust vs JVM comparison must use the JVM
build **tuned in Phase 1** as the baseline, not the default build.

Decided (2026-11-26): **keep launching engines with `spark-submit`** on both k8s and bare metal. No
Spark Operator, no direct K8s API calls to create pods. Effect on the goals:

- G1: base memory drops with a Rust process, but every engine launch still starts a temporary
  `spark-submit` JVM. Measure both base RSS and peak RSS during launch.
- G2: the image still needs Spark and Java for `spark-submit` and `token-helper`, so the saving is
  limited. Measure the server layer and the Spark + Java layer separately to know the ceiling.
- G3: not affected.

Accepted: a Rust REST API only lowers the server's own cost (CPU per request, tail latency, result
to JSON conversion). It does not make Spark run queries faster.

## 2. Constraints checked in the code

1. **What must stay on the JVM** (about 80K of 139K main lines): Spark/Flink/Hive engines,
   `extensions/spark/*` (including `kyuubi-spark-authz` + Ranger), `kyuubi-hive-jdbc`, beeline.
   This plan does **not** touch those modules.
2. **Server and engine are already two processes talking Thrift.** Changing the server language
   adds no network hop. The contract must stay exactly the same: TCLIService, engine registration
   in ZooKeeper/etcd, the internal secret format (`InternalSecurityAccessor`), and the credentials
   format sent to engines (`KyuubiHadoopUtils.encodeCredentials`).
3. **Engines are launched with `spark-submit`** (`engine/ProcBuilder.scala:216`), a child JVM inside
   the server container. Kyuubi uses the K8s API only to watch and delete pods. The repo has no
   Spark Operator integration.
4. **Thrift binary + SASL exists and is in use.** `KyuubiAuthenticationFactory` builds a
   `TSaslServerTransport` for both PLAIN and Kerberos (GSSAPI). The fork also changed
   `PlainSASLHelper` / `PlainSASLServer` to accept an OIDC access token as the SASL password (step 6
   of `docs/plans/execution-order.md`). This path cannot be skipped.
5. **Delegation tokens are not a JDBC thing.** `HadoopCredentialsManager` (677 lines in
   `kyuubi-server/.../credentials/`) runs for every session when the server logs in with Kerberos:
   the server fetches HDFS and Hive Metastore tokens on behalf of the user (proxy user) and pushes
   them to the engine on each operation (`KyuubiOperation.sendCredentialsIfNeeded`). The Spark
   engine decodes them in `SparkTBinaryFrontendService.scala:120`. The target environment uses
   Kerberos, so this path is required.
6. **TLS exists** for Thrift binary and Thrift HTTP (Java keystore). There is no separate TLS
   config for the REST frontend in this 1.10.3 build.
7. **Engine scope: all of them** (Spark, Flink, Hive, Trino, JDBC, chat). On the server side each
   engine type is its own `ProcBuilder` that builds the launch command (`EngineRef.scala`), so
   `kyuubi-rs` must port all six command builders. The Thrift part after the engine is up is shared.
8. **Discovery** does not drive this plan. `kyuubi-rs` keeps the existing engine registration
   contract; ZooKeeper first (Kyuubi's default), etcd when needed.
9. **Target environments:** k8s and bare metal. On bare metal (YARN/local) `spark-submit` is still
   needed, so Java and Spark are still needed on that machine.

## 3. Target architecture

```
client (JDBC/beeline/dbt/REST/notebook)
        │  TLS
        ▼
┌──────────────────────────────┐
│ kyuubi-rs (Rust)             │  authentication, sessions, engine routing,
│  REST · Thrift HTTP · binary │  audit, rate limiting, metadata, HA
└───────┬──────────────┬───────┘
        │ Thrift       │ spark-submit (k8s and bare metal, as today)
        │              │ K8s API only to watch and delete pods
        ▼              ▼
   Spark engine (JVM, unchanged) ── Ranger authz in Catalyst
        ▲
        │ credentials (Hadoop tokens)
   token-helper (short-lived JVM) — see Phase 6
```

Rust code lives in `rust/` in this repo (Cargo workspace), built separately from Maven.

## 4. Security inventory

### 4.1 Surface layer (authentication and transport encryption)

**Rule (owner decision 2026-11-26): keep the Kyuubi logic as it is.** The Rust version is a port,
not a redesign. For each item below keep the same config key names and meaning, defaults, order of
checks, accept/reject conditions, and error codes and messages returned to clients. Any behavior
change (even "stricter") is a separate decision, written down, and not mixed into the port. How to
check: run the same test cases against the JVM server and `kyuubi-rs` and compare each result.

| Item | Current code | Rust approach | Difficulty |
|---|---|---|---|
| TLS/HTTPS for REST, Thrift HTTP, binary | Java keystore | `rustls`, PEM input; see §4.3 | low |
| OIDC (Bearer, BFF cookie, multi-issuer, `at+jwt`) | `extensions/server/kyuubi-oidc-auth`, `http/authentication/oidc` | JWT/OIDC library | low |
| LDAP | `service/authentication/ldap/*` (~1,300 lines of filters) | LDAP library, port the user/group filter logic | medium |
| JDBC (database-backed auth) | `JdbcAuthenticationProviderImpl` | SQL library | low |
| CUSTOM (Java plugin) | `AuthenticationProviderFactory` | keep the original flow: `kyuubi.authentication.custom.class` still points to a Java class implementing `PasswdAuthenticationProvider`/`TokenAuthenticationProvider`. Rust cannot load Java classes, so `kyuubi-rs` calls it through a helper JVM process (like `token-helper`). Nobody uses it yet, so it comes last in Phase 3, but the hook must exist from the start | medium |
| Kerberos over HTTP (SPNEGO) | `KerberosAuthenticationHandler`, `KerberosUtil` | system GSSAPI library (MIT Kerberos, C code) | medium |
| SASL PLAIN over Thrift binary (JWT as password) | `PlainSASLHelper`, `PlainSASLServer` | write the Thrift SASL transport framing | medium |
| SASL GSSAPI over Thrift binary (QOP auth/auth-int/auth-conf) | `HadoopThriftAuthBridgeServer` | write on top of the GSSAPI library | high |
| MySQL and Trino frontend protocols | `server/mysql`, `server/trino` | **out of scope.** The code is still in the fork as of 2026-11-26; removal is covered by `docs/plans/remove-ui/remove-mysql-trino-frontend.md` | — |

### 4.2 Core layer

| Item | Where | Approach |
|---|---|---|
| Proxy-user (impersonation) check | server | rewrite in Rust, with tests compared against the JVM |
| Internal server ↔ engine secret | both sides | Rust must implement the **exact byte format** the JVM engine uses |
| Issuing and renewing Hadoop tokens | server | Phase 6: JVM token-helper first, pure Rust is research |
| Banned/ignored config lists, `kyuubi.session.local.dir.allow.list` | server | rewrite; the CVEs in `docs/plans/security/cve-backport-plan.md` are required test cases |
| Engine isolation per user/group (share level) | server | rewrite in Phase 5 |
| Least privilege on k8s | server (`appendK8sLeastPrivilegeConf`) | same behavior: `kyuubi-rs` generates the same `spark-submit` configs |
| Table/column/row authorization, masking | engine (Ranger) | **unchanged, stays on the JVM** |
| Login and operation audit | server | rewrite, keep the current log format |

### 4.3 HTTPS

Mostly just a certificate and a private key. Things that come with it:

- accept PEM (today it is a JKS/PKCS12 keystore), and reload renewed certificates without a restart;
- JDBC clients must trust the signing CA (client truststore);
- set the `Secure` flag on OIDC session cookies, and switch redirect URIs to `https` at the OIDC
  provider;
- internal server ↔ server and engine → server calls must trust that CA too;
- on k8s: decide whether TLS ends at the ingress, at `kyuubi-rs`, or both.

### 4.4 Upstream security fixes to carry over

The CVE list, its status on the fork and the fix tasks are in a separate plan:
`docs/plans/security/cve-backport-plan.md`.

For this plan, remember: those CVEs are logic bugs (paths, allow lists, proxy), not memory bugs.
Rust does not prevent this kind of bug, so each CVE becomes a test case in `kyuubi-rs`.

## 5. Phases

A phase starts only when the previous phase's "Done when" is met.

| Phase | Work | Done when |
|---|---|---|
| 0 | **Measure today.** Measure G1–G3 on k8s and bare metal. CVE fixes on the JVM fork run in parallel per `docs/plans/security/cve-backport-plan.md` and do not block this phase. | Measurements recorded in `docs/plans/rust/baseline.md` |
| 1 | **Cheap JVM tuning as the baseline.** `kyuubi.session.engine.startup.waitCompletion=false` in cluster mode, JRE/`jlink` instead of JDK, drop unused engines and jars, heap limited by container, AppCDS. | G1–G3 measured again; decide whether to go to Phase 2 (gate G-A) |
| 2 | **Rust skeleton and contract tests.** Cargo workspace; read `kyuubi-defaults.conf`; generate TCLIService Thrift code; Thrift client that talks to an existing Spark engine; read engine registration from ZooKeeper (etcd when needed); implement the internal secret format. | A Rust program opens a session and runs `SELECT 1` on an engine launched by JVM Kyuubi, with `kyuubi.engine.security.enabled` on |
| 3 | **HTTP gateway.** REST and Thrift HTTP with TLS; OIDC, LDAP, JDBC, SPNEGO authentication; audit; rate limiting. Sessions forwarded to a JVM Kyuubi behind it. | The fork's existing auth tests pass through the gateway; added latency measured |
| 4 | **Thrift binary.** SASL PLAIN (with JWT as password) first, then GSSAPI. | `kyuubi-hive-jdbc` and beeline connect with PLAIN, OIDC token and Kerberos at all three QOP levels |
| 5 | **Sessions and engines in Rust.** Session/operation lifecycle, share level, engine launch queue, metadata store, HA, batch. Port all six engine command builders (Spark first, then JDBC, Trino, Hive, Flink, chat). Launch: `spark-submit` on both k8s and bare metal, keep its log to report engine startup errors; watch and delete pods through the K8s API as today. | `kyuubi-rs` runs without a JVM Kyuubi behind it in a non-Kerberos environment; each engine type opens a session and runs a query |
| 6 | **Hadoop credentials.** Step 1: short-lived JVM `token-helper` (reusing the current `credentials/` code), called by `kyuubi-rs` on each renewal cycle. Step 2 (research, gate G-C): fetch HDFS and HMS tokens in pure Rust. | The Spark engine reads Kerberized HDFS and HMS with tokens pushed by `kyuubi-rs`, across at least 2 renewal cycles |
| 7 | **Postponed, not in current scope.** Rust k8s operator (CRDs for the Kyuubi cluster and engines, replacing `spark-submit` on k8s). Reopen only if G2 or Kyuubi's k8s permissions become a problem after Phase 5. Phase 8 does not depend on it. | — |
| 8 | **Switch over.** Run both side by side, compare results, then turn off the JVM server. | G1–G3 meet the targets set after Phase 0; no session goes through the JVM server |

## 6. Decision gates

- **G-A (after Phase 1):** if the tuned JVM build meets G1–G3 well enough, stop at the gateway
  (Phases 3–4) and do not rewrite session management.
- **G-B (after Phase 4):** if SASL GSSAPI with all three QOP levels is not stable, keep the JVM
  server for Kerberos Thrift binary connections and route only the other paths through Rust.
- **G-C (in Phase 6):** if pure Rust tokens need deep changes to the HDFS library or a custom HMS
  client with SASL, keep the JVM `token-helper` for good.

## 7. Separate assessment: Hadoop tokens in pure Rust

Three pieces, in increasing difficulty:

1. **`Credentials` format** (write and base64-encode for the engine): simple, well specified.
   Doable.
2. **HDFS token:** call the NameNode's `getDelegationToken` over Hadoop RPC with SASL GSSAPI, as a
   proxy user. The `hdfs-native` library can already connect to a NameNode with Kerberos, but no
   public API for fetching delegation tokens was found, and proxy-user support is unclear. The
   library will likely need changes.
3. **Hive Metastore token:** call `get_delegation_token` over Thrift with SASL GSSAPI. No Rust HMS
   client with this support was found; it would be written on top of the Phase 4 SASL layer.

Conclusion: possible, but research work, and a mistake here breaks data access for every session.
So Phase 6 starts with the JVM `token-helper`. It only runs while issuing and renewing tokens, then
exits, so it holds no memory permanently.

## 8. Expected Rust libraries (check versions and maturity before deciding)

HTTP and async: `tokio`, `hyper`/`axum`. TLS: `rustls`. Thrift: Apache `thrift` crate. OIDC/JWT:
`openidconnect`, `jsonwebtoken`. LDAP: `ldap3`. Database: `sqlx`. K8s (watch and delete pods only):
`kube`. Discovery: a ZooKeeper client or `etcd-client`. Kerberos: bindings to `libgssapi_krb5`.
Policy: `casbin`.

## 9. Risks

| Risk | Mitigation |
|---|---|
| Rewriting security code introduces new bugs | Run the existing auth tests against the Rust build; the CVEs in §4.4 become test cases; independent review before each phase |
| Losing Apache security fixes for the server part | Follow upstream `cve_list.html` and release notes; assess every server fix for porting |
| Server ↔ engine contract drifts when engines are upgraded | Phase 2 contract tests run in CI against the deployed engine versions |
| Kerberos needs a C library | Accepted; isolate it in one crate and keep `unsafe` small |
| The image still carries Spark and Java for `spark-submit` | Accepted; measure the ceiling in Phase 0; use JRE/`jlink` (Phase 1) |
| The temporary `spark-submit` JVM raises the server pod's peak RSS | `kyuubi.session.engine.startup.waitCompletion=false` in cluster mode; limit concurrent launches |
| Small team, large scope | Gates G-A, G-B and G-C allow stopping at a point that already has value |

## 10. Open questions

1. ~~Are the MySQL and Trino frontends used?~~ Decided: out of scope; the code is still in the fork,
   removal per `docs/plans/remove-ui/remove-mysql-trino-frontend.md`.
2. ~~Does anyone use `CUSTOM` authentication with a Java plugin other than OIDC?~~ Decided: possibly in
   the future; keep Kyuubi's original flow (§4.1).
3. ~~Is discovery ZooKeeper or etcd in production?~~ Decided: not a concern for this plan (§2 item 8).
   *This is the plan author's reading of the answer "no need to care"; if that meant something
   else, fix §2 item 8.*
4. ~~On k8s, call the K8s API directly or use an existing Spark Operator?~~ Decided: keep
   `spark-submit`. Follow-up question: what does "better management" (G4) mean without an operator?
5. ~~Are the Flink, Hive, Trino, JDBC and chat engines in scope for `kyuubi-rs`?~~ Decided: yes, all
   of them (§2 item 7).
6. Is the "core protection layer" exactly the list in §4.2, or are there other items?
