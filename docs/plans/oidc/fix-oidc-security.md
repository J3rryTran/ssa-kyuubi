# Plan: Tighten OIDC security on ssa-kyuubi

Status: **done** (A1, A2, A4, A5, A6 are in the code). A3 does not apply: by default `expected.typ` still follows Nimbus (`JWT` or no `typ`); to require `at+jwt`, set the config. Description document: `docs/security/oidc.md`.

## 0. Context — read before changing anything

### 0.1 The architecture actually running

```
SSA (portal) ──redirect──▶ Keycloak ──access_token──▶ App
                                                        │  Authorization: Bearer <access_token>
                                                        ▼
                                              Kyuubi (REST /api/v1, Thrift HTTP)
                                                        │
                                                        ▼
                                              Spark engine + Ranger plugin (enforces authorization)
```

- Users log in **at SSA**, not at Kyuubi.
- Kyuubi is a **pure resource server**: it receives the JWT, checks the signature/claims, and uses `preferred_username` as the session user. It does not manage sessions and does not issue cookies.
- **The Kyuubi Web UI has been removed** (`kyuubi-server/web-ui/` no longer exists; `installWebUI`, engine UI proxy, notebook, SQL editor are all removed from `KyuubiRestFrontendService.startInternal`).
- Data authorization lives **only** in the Ranger plugin inside the Spark engine. Anything the App asks Ranger on its own is only for drawing the UI.

### 0.2 The OIDC pieces in the repo

| Piece | Location | Status after the plan |
|---|---|---|
| JWT check (core) | `extensions/server/kyuubi-oidc-auth/.../JwtTokenAuthenticationProvider.scala` | **keep, fix** |
| Token over SASL PLAIN (Thrift binary) | `extensions/server/kyuubi-oidc-auth/.../JwtPasswordAuthenticationProvider.scala` | keep as is |
| HTTP Bearer handler | `kyuubi-server/.../http/authentication/BearerAuthenticationHandler.scala` | **keep, fix** |
| Provider factory | `kyuubi-common/.../service/authentication/AuthenticationProviderFactory.scala` | **keep, fix** |
| BFF for Web UI (cookie `KYUUBI_SESSION`) | `kyuubi-server/.../http/authentication/oidc/**` + 4 endpoints in `ApiRootResource` | **delete everything** |
| JDBC client | `kyuubi-hive-jdbc/.../auth/oidc/**` | keep, small cleanup |

### 0.3 Mandatory constraints for the agent

1. **Do not run any git command that changes state** (`add`, `commit`, `stash`, `checkout -- <file>`, `reset`, …). Only `git status`, `git diff`, `git log` are allowed. Committing is the reviewer's job.
2. **Do not run build/test/format** (`mvn`, `./build/mvn`, `./dev/reformat`, spotless). The reviewer will build and run the tests at the end, after the agent finishes the code and test cases. The agent only changes code, writes tests, and checks its own work by reading code + `grep`.
3. Write code in the repo's scalafmt/scalastyle style (look at the neighboring files and copy them: indent 2, lines ≤ 100 characters, imports grouped `java` → `scala` → third party → `org.apache.kyuubi`, ASF license header at the top of new files).
4. Do not register a new `ConfigEntry` in `KyuubiConf` for the `kyuubi.authentication.jwt.*` keys — keep the convention of reading raw values through `conf.getOption` so Kyuubi core is not touched (see `AGENTS.md`).
5. Each task below is an independent unit with its own acceptance criteria. Follow the order exactly.
6. Do not fix things outside the scope "while you are at it". If you find another problem, write it in section 5 (Extra findings) at the end of this file.

---

## 1. Task list

Order: **A1 → A2 → A3 → A4 → A5 → A6**. A1 and A2 are independent and can be done in parallel if the agent runs several worktrees.

---

### A1 — Cache `TokenAuthenticationProvider`: stop calling Keycloak on every request 🔴

#### Problem

`BearerAuthenticationHandler.authenticate` calls `AuthenticationProviderFactory.getHttpBearerAuthenticationProvider(providerClass, conf)` **on every request**. The factory uses `ClassUtils.createInstance` → reflection creates a new object, with no cache. The constructor of `JwtTokenAuthenticationProvider`:

- calls `discoverJwksUri()` = 1 HTTPS GET to `<issuer>/.well-known/openid-configuration` (when `kyuubi.authentication.jwt.jwks.url` is not set);
- builds a new `JWKSourceBuilder` → the JWKS cache lives on the instance → it dies with the request → the next time the JWKS is downloaded again.

Result: 1 REST call = 1–2 HTTPS calls to Keycloak. If Keycloak is slow/down → Kyuubi loses authentication. An attacker **without an account** can keep sending `Authorization: Bearer rac` and push load straight onto the IdP.

Compare: `JwtPasswordAuthenticationProvider` (the Thrift binary path) **has** a singleton `_verifier`; `OidcBffService` uses `lazy val`. Only the Bearer path forgot.

#### Change

**File:** `kyuubi-common/src/main/scala/org/apache/kyuubi/service/authentication/AuthenticationProviderFactory.scala`

Add a cache in `object AuthenticationProviderFactory`, key = `providerClass`:

```scala
import java.util.concurrent.ConcurrentHashMap
import java.util.function.{Function => JFunction}

// A provider is a heavy object (loads JWKS, holds a key cache), so it is reused
// for every request instead of being rebuilt each time.
private val bearerProviders =
  new ConcurrentHashMap[String, TokenAuthenticationProvider]()

def getHttpBearerAuthenticationProvider(
    providerClass: String,
    conf: KyuubiConf): TokenAuthenticationProvider = {
  require(
    !StringUtils.isBlank(providerClass),
    "kyuubi.authentication.custom.bearer.class must be set for http bearer authentication.")
  bearerProviders.computeIfAbsent(
    providerClass,
    new JFunction[String, TokenAuthenticationProvider] {
      override def apply(cls: String): TokenAuthenticationProvider =
        ClassUtils.createInstance(cls, classOf[TokenAuthenticationProvider], conf)
    })
}

/** Only used in tests to change conf between cases. */
private[kyuubi] def resetBearerProviderCache(): Unit = bearerProviders.clear()
```

Design notes, to put in code comments:
- The key is only `providerClass`, it does not include `conf`: a server JVM has only one `KyuubiConf`; any test that needs a different conf must call `resetBearerProviderCache()`.
- If the constructor throws an exception (for example discovery fails at startup), `computeIfAbsent` caches **nothing** → the next request will try again. This is the wanted behavior.
- `JwtTokenAuthenticationProvider` **may** be shared between threads: Nimbus `DefaultJWTProcessor` and `JWKSource` are thread-safe.

**Do not** change `getHttpBasicAuthenticationProvider`: the password provider for OIDC already has an internal singleton, and LDAP/JDBC is upstream behavior, out of scope.

**File:** `kyuubi-server/src/main/scala/org/apache/kyuubi/server/http/authentication/BearerAuthenticationHandler.scala`

No change needed — it still calls the factory, and the factory now returns the cached instance. But you **must** check that `authenticate` keeps no state on the handler between requests (there is none now, just confirm).

#### Test

Add a new suite `AuthenticationProviderFactorySuite` in `kyuubi-common/src/test/scala/org/apache/kyuubi/service/authentication/` (if a file with the same name does not exist yet — check first; if it exists, add the test cases to it):

```scala
test("bearer provider is created once per class and reused") {
  AuthenticationProviderFactory.resetBearerProviderCache()
  val conf = KyuubiConf()
  val cls = classOf[CountingTokenProvider].getName
  CountingTokenProvider.constructed.set(0)
  val a = AuthenticationProviderFactory.getHttpBearerAuthenticationProvider(cls, conf)
  val b = AuthenticationProviderFactory.getHttpBearerAuthenticationProvider(cls, conf)
  assert(a eq b)
  assert(CountingTokenProvider.constructed.get() === 1)
}

test("a failing constructor is not cached") {
  AuthenticationProviderFactory.resetBearerProviderCache()
  val cls = classOf[ThrowingTokenProvider].getName
  intercept[KyuubiException] {
    AuthenticationProviderFactory.getHttpBearerAuthenticationProvider(cls, KyuubiConf())
  }
  // the 2nd time must still try to build again, not return null/a broken instance
  intercept[KyuubiException] {
    AuthenticationProviderFactory.getHttpBearerAuthenticationProvider(cls, KyuubiConf())
  }
}
```

`CountingTokenProvider`/`ThrowingTokenProvider` are two simple test classes that implement `TokenAuthenticationProvider` with a constructor `(conf: KyuubiConf)`.

Check the existing tests in `kyuubi-server/src/test` and `extensions/server/kyuubi-oidc-auth/src/test` that call `getHttpBearerAuthenticationProvider` with a different conf between cases — if there are any, add `resetBearerProviderCache()` to `beforeEach`.

#### A1 acceptance

- [ ] The new suite is written with the 2 tests above and the 2 fake provider classes.
- [ ] `grep` done for every test that calls `getHttpBearerAuthenticationProvider`, and `resetBearerProviderCache()` added where needed.
- [ ] Read `JwtTokenAuthenticationProvider` again: confirm there is no mutable field other than the things Nimbus manages — write one line in the report.

---

### A2 — Delete the whole BFF (cookie session for the removed Web UI) 🔴

#### Problem

The Web UI is gone, but all the BFF code still compiles and **4 endpoints are still registered and still skip authentication**:

- `GET /api/v1/authentication/config` — **not** behind `withBff`, always answers, needs no token, and exposes: `authType`, thrift bind host + port, issuer URL, clientId, scope. Information disclosure with no benefit in return.
- `GET /api/v1/authentication/login` — if BFF is enabled: anyone can create a `PendingLogin` that lives 10 minutes, and the store has no limit → heap grows.
- `GET /api/v1/authentication/callback` — if BFF is enabled: `state` is not bound to the browser → login CSRF / session fixation.
- `POST /api/v1/authentication/logout`.

Deleting it all closes these bugs at once: session fixation, cookie without `Secure`, DoS by RAM growth, sessions with no absolute expiry, logout that does not revoke, `/config` leak.

#### Delete

**Folders (delete completely):**
```
kyuubi-server/src/main/scala/org/apache/kyuubi/server/http/authentication/oidc/
  BearerSessionRequest.scala
  OidcBffConf.scala
  OidcBffService.scala
  OidcBffUtils.scala
  OidcSessionStore.scala
  TokenEndpointClient.scala
kyuubi-server/src/test/scala/org/apache/kyuubi/server/http/authentication/oidc/
  OidcBffServiceSuite.scala
  OidcBffUtilsSuite.scala
  OidcSessionStoreSuite.scala
kyuubi-server/src/test/scala/org/apache/kyuubi/server/http/authentication/OidcCookieAuthenticationSuite.scala
```

**File:** `kyuubi-server/src/main/scala/org/apache/kyuubi/server/api/v1/ApiRootResource.scala`

- Delete 4 methods: `authenticationConfig`, `oidcLogin`, `oidcCallback`, `oidcLogout`.
- Delete the helpers used only by them: `currentSession`, `withBff`, `problem`, `noStore` (check with `grep` before deleting — if `problem`/`noStore` are still used elsewhere, keep them).
- Delete imports: `java.net.URI`, `javax.ws.rs.{POST, QueryParam}` (keep `GET, Path, Produces`), `org.apache.kyuubi.server.http.authentication.oidc.*`, `OidcBffConf.FLOW_PUBLIC`, `ApiRootResource.{JWT_ISSUER, OIDC_UI_CLIENT_ID, OIDC_UI_SCOPE}`, `org.apache.kyuubi.service.authentication.AuthTypes`, and `KyuubiConf._` if no longer used.
- In `object ApiRootResource`: delete the 3 `private[v1] val JWT_ISSUER / OIDC_UI_CLIENT_ID / OIDC_UI_SCOPE`.
- Keep `version`, `ping`, the sub-resources `sessions/operations/batches/admin`, `test()`, `getServletHandler` unchanged.

**File:** `kyuubi-server/src/main/scala/org/apache/kyuubi/server/http/authentication/AuthenticationFilter.scala`

- Delete the import `org.apache.kyuubi.server.http.authentication.oidc.{BearerSessionRequest, OidcAuthFailure, OidcBffService, OidcBffUtils}`.
- Delete `private[authentication] lazy val oidcBff`.
- Delete both overloads of `applyCookieSession` and `private def unauthorized`.
- In `doFilter`:
  - Delete the block `if (UNAUTHENTICATED_PATHS.contains(...)) { ...; return }`.
  - Replace
    ```scala
    val httpRequest = applyCookieSession(incomingRequest, httpResponse) match {
      case Some(req) => req
      case None =>
        AuthenticationAuditLogger.audit(incomingRequest, httpResponse)
        return
    }
    ```
    with `val httpRequest = incomingRequest`. Keep the rest unchanged (compared with upstream Kyuubi 1.10.3 `doFilter`, the result must be exactly the same — compare if needed).
- In `object AuthenticationFilter`: delete `final val UNAUTHENTICATED_PATHS`.
- Keep `initAuthHandlers` **unchanged** — the part that picks `OIDC_PASSWD_PROVIDER_CLASS` / `OIDC_BEARER_PROVIDER_CLASS` belongs to the Bearer/Basic path, not the BFF.

**Check after deleting:**
```bash
grep -rn "authentication\.oidc\.\|OidcBff\|BearerSessionRequest\|UNAUTHENTICATED_PATHS\|KYUUBI_SESSION" \
  --include=*.scala --include=*.java --include=*.xml kyuubi-server kyuubi-common extensions | grep -v /target/
```
The result must be **empty** (the `kyuubi.authentication.oidc.ui.*` keys only remain in docs).

`com.nimbusds` in `kyuubi-server/src/main` is only used by `OidcBffService` — after deleting, there is no need to touch `pom.xml` because the dependency comes through `kyuubi-oidc-auth`.

**Docs:** `docs/security/oidc.md`
- Delete the sections `### Web UI Client (public)`, `### Web UI Client (BFF - confidential)`, all of `## 3. Web UI SSO Config` (and renumber the sections after it).
- Add one line at the top: *"The Web UI and the BFF cookie flow have been removed from this fork; Kyuubi only accepts `Authorization: Bearer` (REST, Thrift HTTP) and the access token in the password field of SASL PLAIN (Thrift binary)."*

`docs/plans/oidc/OIDC_SSO_DEPLOYMENT.md`, `docs/plans/execution-order.md`, `docs/plans/sync-custom-remove-ui-s3.md`: **do not change** (they are plan history), but write in the report that they describe the old state.

#### A2 acceptance

- [ ] Visually check the 2 changed files: no unused imports left, no symbol pointing to the `oidc` package.
- [ ] The `grep` above returns nothing.
- [ ] Read `doFilter` again after the change and compare with upstream Kyuubi 1.10.3: the logic must be exactly the same.
- [ ] Read the code to confirm: `GET /api/v1/authentication/config` → **404** (resource no longer exists), `GET /api/v1/sessions` without header → **401** (handler still works). Write it in the report.
- [ ] Deleted lines ≈ 900 main + ≈ 800 test (`git diff --stat`). If the difference is large, check again for missed files.

---

### A3 — Default `expected.typ = at+jwt` 🟠

#### Problem

`kyuubi.authentication.jwt.expected.typ` is optional. If not set → `JwtTokenAuthenticationProvider` does not look at the JOSE header `typ` → an **id_token** (same `iss`, same `aud`, has `preferred_username`) is accepted as an access token. The App holds both tokens, and passing the wrong one is a common mistake; right now it silently works. Keycloak issues access tokens with `typ: "at+jwt"` and id_tokens with `typ: "JWT"`.

After A2, nothing in the server needs to verify an id_token anymore (only `OidcBffService` did that), so changing the default has no side effects.

#### Change

**File:** `extensions/server/kyuubi-oidc-auth/src/main/scala/org/apache/kyuubi/auth/oidc/JwtTokenAuthenticationProvider.scala`

```scala
// Before
private val expectedTyp: Option[String] =
  conf.getOption(EXPECTED_TYP).map(_.trim).filter(_.nonEmpty)

// After
/**
 * Required JOSE `typ`. Default `at+jwt` (RFC 9068) to accept only access tokens and reject
 * id_tokens. Set an explicit empty value (`kyuubi.authentication.jwt.expected.typ=`) to turn off
 * the check, for example with an IdP that does not write typ.
 */
private val expectedTyp: Option[String] = conf.getOption(EXPECTED_TYP) match {
  case None => Some(DEFAULT_EXPECTED_TYP)
  case Some(raw) => Option(raw.trim).filter(_.nonEmpty)
}
```

In `object JwtTokenAuthenticationProvider` add `val DEFAULT_EXPECTED_TYP = "at+jwt"`.

In the line `info(s"Initialized JWT authentication: ...")` add `expectedTyp=${expectedTyp.getOrElse("<disabled>")}`. If `expectedTyp.isEmpty` → add `warn("JOSE typ check is disabled; id_tokens will be accepted as access tokens")`.

Update the class scaladoc: the line `expected.typ (optional)` → `(default at+jwt; set to empty to disable)`.

**Check side effects:** `JwtPasswordAuthenticationProvider.verifier(conf)` uses the same class → the Thrift binary path also starts requiring `at+jwt`. This is wanted. Write it clearly in the report and docs.

**Docs:** `docs/security/oidc.md` section `### All JWT Config Keys`: fix the `expected.typ` description.

#### Test

`extensions/server/kyuubi-oidc-auth/src/test/.../JwtTokenAuthenticationProviderSuite.scala` — the suite already has the helper `signedToken(typ = ...)`. Check all current tests: tests that create a token **without** `typ` and expect it to pass will **fail** after the change. Fix them by this rule:

- Tests about default behavior → the token must have `typ = "at+jwt"`.
- Add a new test: `"default typ rejects an id_token (typ=JWT) and a token without typ"`.
- Add a new test: `"empty expected.typ disables the check"` — `baseConf(Map(EXPECTED_TYP -> ""))`, token without typ → accepted.
- The existing test `"configured expected typ rejects a mismatching (ID) token..."` stays unchanged.

Do the same for `JwtPasswordAuthenticationProviderSuite.scala` (it also has the `typ` helper).

#### A3 acceptance

- [ ] **Every** test in the 2 suites checked: any test that creates a token without `typ` and expects it accepted now has `typ = "at+jwt"` (list the names of the changed tests in the report).
- [ ] 2 new tests written.
- [ ] `grep -n "typ" docs/security/oidc.md` shows the new default.

---

### A4 — Optional `azp` (authorized party) check 🟠

#### Problem

If Kyuubi has to accept the `aud` of the SSA client (because a separate audience is not set up yet — see section 3, B2), then **any service that receives an SSA token** can replay it into Kyuubi (confused deputy). `azp` tells which client the token was issued to; checking it is a compensating layer until the audience is separated.

#### Change

**File:** `extensions/server/kyuubi-oidc-auth/src/main/scala/org/apache/kyuubi/auth/oidc/JwtTokenAuthenticationProvider.scala`

- Add key: `val ALLOWED_AZP: String = PREFIX + "allowed.azp"` (comma-separated, optional, empty = no check).
- Read: `private val allowedAzp: Set[String] = conf.getOption(ALLOWED_AZP).map(_.split(",").map(_.trim).filter(_.nonEmpty).toSet).getOrElse(Set.empty)`.
- In `authenticate`, **after** `jwtProcessor.process` and before the username check:
  ```scala
  if (allowedAzp.nonEmpty) {
    val azp = claims.getStringClaim("azp")
    if (azp == null || !allowedAzp.contains(azp)) {
      throw new AuthenticationException(
        s"JWT 'azp' '${Option(azp).getOrElse("<missing>")}' is not an allowed authorized party")
    }
  }
  ```
- Add to the log `info("Initialized JWT authentication: ...")`: `allowedAzp=${if (allowedAzp.isEmpty) "<any>" else allowedAzp.mkString(",")}`.
- Scaladoc: add a line describing the key.

**Do not** do this in `MultiIssuerJWTClaimsVerifier` (keep the verifier focused only on iss/aud).

**Docs:** add the key to `docs/security/oidc.md` section `All JWT Config Keys`, with 1 sentence explaining when to use it.

#### Test

`JwtTokenAuthenticationProviderSuite`: the helper `signedToken` needs an extra parameter `azp: String = null`. Add:
- `"allowed.azp accepts a listed azp and rejects others / missing"`.
- `"allowed.azp unset accepts any azp"`.

#### A4 acceptance

- [ ] 2 new tests written. Key not set → no new code branch runs (read `authenticate` again to confirm).

---

### A5 — Fix `authenticationSupported`, which is written backwards ⚪

**File:** `kyuubi-server/src/main/scala/org/apache/kyuubi/server/http/authentication/BearerAuthenticationHandler.scala`

```scala
// Before: the direction is reversed and the result is thrown away → always true when the class exists
Class.forName(providerClass).isAssignableFrom(classOf[TokenAuthenticationProvider])
true

// After
classOf[TokenAuthenticationProvider].isAssignableFrom(Class.forName(providerClass))
```

Keep the `try/catch` that returns `false` when the class does not exist. Effect: if a class that does not implement `TokenAuthenticationProvider` is configured by mistake → `addAuthHandler` skips the handler and logs a `warn` right at startup, instead of failing at runtime.

Check whether `BasicAuthenticationHandler.authenticationSupported` has the same bug; if so, fix it the same way and write it in the report.

#### A5 acceptance

- [ ] Add 2 tests to the existing handler suite (or `AuthenticationFilterSuite`): valid class → `true`; class exists but does not implement the interface (for example `java.lang.String`) → `false`.

---

### A6 — JDBC client cleanup ⚪

**File:** `kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/auth/oidc/HttpJsonClient.java`
- In the constructor, if `insecureTls == true`: `LOG.warn("OIDC insecure TLS is enabled: certificate and hostname verification are DISABLED for the token endpoint. Never use this outside development.")`. Logging once per instance is enough.

**File:** `kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/auth/oidc/LoopbackCallbackServer.java` (~line 105)
- `!expectedState.equals(params.get("state"))` → constant-time comparison:
  ```java
  String got = params.get("state");
  boolean stateOk = got != null && MessageDigest.isEqual(
      expectedState.getBytes(StandardCharsets.UTF_8), got.getBytes(StandardCharsets.UTF_8));
  ```
  Add imports `java.security.MessageDigest`, `java.nio.charset.StandardCharsets`.

#### A6 acceptance

- [ ] The diff only touches 2 files, with no logic change other than the 2 places above.

---

## 2. Final review (the agent does this before reporting done — no build)

```bash
git status --short                      # list only, no add/commit
git diff --stat
grep -rn "authentication\.oidc\.\|OidcBff\|BearerSessionRequest\|UNAUTHENTICATED_PATHS\|KYUUBI_SESSION" \
  --include=*.scala --include=*.java --include=*.xml kyuubi-server kyuubi-common extensions | grep -v /target/
```

Visually check each file in `git diff`:
- New imports are complete and not unused (especially after A2: `ApiRootResource`, `AuthenticationFilter`).
- Every deleted method/val has no remaining reference (`grep` its name in the whole repo, except `/target/`).
- New code matches the style of the surrounding file; new files have the ASF license header.
- New tests use the right base class (`KyuubiFunSuite`) and the helpers that already exist in that suite.

The reviewer will run the build + all tests after the handover. The agent does **not** run them.

The final report must include:
1. List of changed/deleted files, grouped by task.
2. List of new tests per task, and the old tests that had to be changed in A3, with the reason.
3. Results of the 3 review commands above.
4. Places where the agent is **not sure** about compile/behavior (for example: does a test helper exist, is an import in the right package) — list them clearly so the reviewer can look before building.
5. Everything the agent could **not** do, and why.
6. Section 5 below, if there are extra findings.

---

## 3. Operator tasks (outside the code — the agent does NOT do these, only repeats them in the report)

| # | Task | Why |
|---|---|---|
| B1 | Remove `kyuubi.authentication.oidc.ui.client.id` / `.secret` / `.scope` and all `kyuubi.authentication.oidc.*` from the deploy CR/ConfigMap | After A2 they mean nothing; remove them so the config does not cause confusion. Before A2 is deployed, check `curl -sk https://<kyuubi>:10099/api/v1/authentication/config \| jq .flow` — if `"bff"`, the BFF holes are open. |
| B2 | Separate the audience: create a `kyuubi` client in Keycloak; SSA requests a token whose `aud` contains `kyuubi` (audience mapper or token exchange); Kyuubi sets `kyuubi.authentication.jwt.audience=kyuubi` | Stops SSA tokens from being replayed into Kyuubi from other services. If this cannot be done yet, use A4: `kyuubi.authentication.jwt.allowed.azp=<client-id-SSA>`. |
| B3 | Pin `kyuubi.authentication.jwt.jwks.url=https://<keycloak>/realms/<realm>/protocol/openid-connect/certs` | Removes discovery completely; together with A1 it allows offline authentication while the JWKS is cached. |
| B4 | Check that `kyuubi.server.administrators` does **not** contain the App's service account. The App calls with each user's own token, and does **not** pass `kyuubi.session.proxy.user` / `hive.server2.proxy.user` | Admins skip `verifyProxyAccess` completely (`KyuubiRestFrontendService.getProxyUser`) → unlimited impersonation, and Ranger checks permissions against the fake name. The OS user running Kyuubi is also automatically an admin. |
| B6 | Every client secret (if any are left) → k8s `Secret`, not in the CR/ConfigMap | The RBAC set already has `secrets: [get, create, patch, delete]`. |
| B7 | State in the architecture document: the Ranger plugin in the Spark engine is the **only** enforcement layer; App → Ranger is only for drawing the UI | Prevents someone from letting the App call Kyuubi with a privileged identity based on the result of its own Ranger queries. |
| B8 | Fix the status of `docs/plans/thrift-binary-oidc.md` ("not done" → already in the code) | The document is outdated. |

**Removed from the plan** by the reviewer's decision: enabling TLS on the Thrift binary port (old B5).

---

## 4. What is NOT in the plan

- Do not touch `JwtPasswordAuthenticationProvider` / `DenyPasswordAuthenticationProvider` beyond the indirect effect of A3.
- Do not touch `KyuubiOpenApiResource`, `AdminResource`, `BatchesResource`, `SessionsResource`.
- Do not add HTTP rate limiting (after A2 there is no unauthenticated endpoint left that creates state).
- Do not fix `requestOrigin`/CSRF (deleted by A2).
- Do not change `getHttpBasicAuthenticationProvider` (LDAP/JDBC is upstream behavior).
- Do not change the JDBC client protocol (OIDC still only on the HTTP transport).

---

## 5. Extra findings during implementation

- `kyuubi-server/src/main/scala/org/apache/kyuubi/server/http/authentication/BearerAuthenticationHandler.scala:34`: `private val allowAnonymous = classOf[AnonymousAuthenticationProviderImpl].getName == providerClass`. However, `AnonymousAuthenticationProviderImpl` only implements `PasswdAuthenticationProvider`, not `TokenAuthenticationProvider`. So if `AnonymousAuthenticationProviderImpl` is configured as the bearer provider, `authenticationSupported` will return `false` (because it is not a `TokenAuthenticationProvider`). This does not affect the normal Bearer token/JWT flow.
