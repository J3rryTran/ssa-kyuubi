# Plan: OIDC on Thrift binary (runs side by side with Thrift HTTP and REST)

Status: **done** (T1, T2, T3 are in the code). Description document: `docs/security/oidc.md`.

Replaces `docs/plans/thrift-binary-oidc.md` (old plan, now outdated: the "port `AuthMethods.OIDC`" part and
`JwtPasswordAuthenticationProvider` in it **already exist** in the code).

Depends on: do this **after** `docs/plans/oidc/fix-oidc-security.md` (A1–A6 done in commit `d589eef`).

Out of scope: the ETL/dbt "route A" flow in `docs/plans/test.md` (the reviewer postponed it, **do not** do it).

---

## 0. Context — read before changing anything

### 0.1 Three ports, one kind of key

Kyuubi enables all 3 frontends, and all of them check the **Keycloak access token** with `JwtTokenAuthenticationProvider`:

| Port | Where the token goes | Server-side code |
|---|---|---|
| REST `/api/v1` | `Authorization: Bearer <jwt>` | `BearerAuthenticationHandler` → `JwtTokenAuthenticationProvider` |
| Thrift HTTP `/cliservice` | `Authorization: Bearer <jwt>` (or Basic with password = jwt) | same as above / `BasicAuthenticationHandler` → `JwtPasswordAuthenticationProvider` |
| **Thrift binary `:10009`** | the **password** field of SASL PLAIN | `PlainSASLServer` → `PlainSASLHelper.PlainServerCallbackHandler` → `JwtPasswordAuthenticationProvider` |

### 0.2 Current binary path (code read, correct as of commit `d589eef`)

```
client ──SASL PLAIN: [authzid] \0 user \0 password(=jwt)──▶ PlainSASLServer.evaluateResponse
   PlainSASLServer:   user = authcid sent by client; creates AuthorizeCallback(user, authzid)
   └─ PlainServerCallbackHandler.handle
        provider = AuthenticationProviderFactory.getAuthenticationProvider(OIDC, conf)
                   → default JwtPasswordAuthenticationProvider (when jwt.password.enabled != false)
        effectiveUser = provider.authenticateAndResolve(user, password)   ← = username claim in token
        ac.setAuthorized(true); ac.setAuthorizedID(effectiveUser)
   PlainSASLServer.getAuthorizationID = user          ← !!! returns authcid sent by client, NOT effectiveUser
TSetIpAddressProcessor: userName = saslServer.getAuthorizationID
TFrontendService.getRealUserAndSessionUser: realUser = getShortName(authFactory.getRemoteUser)
```

Already in place and correct:
- `AuthMethods` has `OIDC`; `getAuthenticationProviderForServer` has `case AuthMethods.OIDC`.
- `kyuubi.authentication.custom.class` is not needed: when `kyuubi.authentication=OIDC`, binary uses
  `JwtPasswordAuthenticationProvider` by default.
- The JWT verifier is a singleton (`JwtPasswordAuthenticationProvider.verifier`): it does not call Keycloak on every
  SASL handshake.
- The token must match the user: if the client sends a `user` different from the claim → rejected. If `user` is in
  `kyuubi.authentication.jwt.password.user.aliases` (default `token`) → accepted, and the real user is taken
  from the token.

### 0.3 Security holes and gaps to fix

| # | Level | Problem |
|---|---|---|
| T1 | 🔴 | **Wrong session user when using an alias.** `PlainSASLServer.getAuthorizationID` returns the `user` the client sent, and ignores the `effectiveUser` the handler set. A client connects with `user=token` and password = token of `alice` → authentication **passes**, but the Kyuubi/Spark session runs as user **`token`**, not `alice`. Result: Ranger authorization and audit use `token`; all users who use the alias become **the same user**. The HTTP Basic path is not affected (it already uses `effectiveUser`). The provider unit test (`1b`) does not catch this because it does not go through `PlainSASLServer`. |
| T2 | 🟠 | **The fork's JDBC driver cannot use OIDC on binary.** `KyuubiConnection.createBinaryTransport` throws `"OIDC authentication requires HTTP transport"` when `auth=oidc`. With `auth=jwt` (static token) it is worse: it falls into the PLAIN branch and **silently sends the password `anonymous`** instead of the token. DBeaver/SSA users who want binary must put the token in the password field by hand. |
| T3 | ⚪ | The document `docs/security/oidc.md` has no Thrift binary section; the sample JDBC URL only has `transportMode=http`. |

### 0.4 Mandatory constraints for the agent

1. **Do not run git commands that change state** (`add`, `commit`, `stash`, `checkout -- <file>`, `reset`, …). Only `git status`, `git diff`, `git log`.
2. **Do not run build/test/format** (`mvn`, `./build/mvn`, `./dev/reformat`, spotless). The reviewer builds.
3. **Only ASCII characters in `.scala` files** — scalastyle (`nonascii.message`) will fail the build. Comments in code are written in **English**. Vietnamese is only used in `.md` files.
4. Style: indent 2, lines ≤ 100 characters (including scaladoc), imports grouped `java` → `scala` → third party → `org.apache.kyuubi`; Java follows google-java-format like the neighboring files. New files have the ASF license header.
5. Do not add a `ConfigEntry` to `KyuubiConf`; OIDC keys are read raw through `conf.getOption` (see `AGENTS.md`).
6. Work in the order **T1 → T2 → T3**. Do not change anything out of scope; write any extra findings in section 4.

---

## 1. Task

### T1 — Session user on binary must be the user authenticated from the token 🔴

#### Change

**File:** `kyuubi-common/src/main/scala/org/apache/kyuubi/service/authentication/PlainSASLServer.scala`
(in `evaluateResponse`)

```scala
      val acCallback: AuthorizeCallback = new AuthorizeCallback(user, authzId)
      // Default the authorized identity to the authenticated name (never the client-supplied
      // authzid). The callback handler may override it with the identity it resolved, e.g. the
      // username claim of an OIDC access token sent as the password.
      acCallback.setAuthorizedID(user)
      val cbList: Array[Callback] = Array(nameCallback, pcCallback, acCallback)
      handler.handle(cbList)
      if (!acCallback.isAuthorized) {
        throw new SaslException("Authentication failed")
      }
      user = Option(acCallback.getAuthorizedID).filter(_.nonEmpty).getOrElse(user)
```

Why `setAuthorizedID(user)` must come **before** `handle`: the JDK's `AuthorizeCallback.getAuthorizedID()`
returns `authorizationID` (= the `authzid` **sent by the client**) when nobody has called `setAuthorizedID`. If this
line is removed, a handler that does not set authorizedID (third-party LDAP/JDBC/CUSTOM) lets the client pick the user
through `authzid` → privilege escalation. Setting it to `user` in advance keeps the old behavior for every other handler.

**File:** `kyuubi-common/src/main/scala/org/apache/kyuubi/service/authentication/PlainSASLHelper.scala`

- Keep the `handle` logic as it is now (it already does `setAuthorizedID(effectiveUser)` when not empty).
- Change `private class PlainServerCallbackHandler private (...)` to
  `private[authentication] class PlainServerCallbackHandler private[authentication] (...)` so the test can call
  it. Change nothing else.

Do not touch the engine side (`isServer=false`): the engine provider uses the default `authenticateAndResolve`,
which returns `user` unchanged → behavior does not change.

Note: this is a change in `kyuubi-common` (core). The fork already changed core at exactly this place
(`authenticateAndResolve`), so this is accepted; write it in the report.

#### Test

**File:** `kyuubi-common/src/test/scala/org/apache/kyuubi/service/authentication/PlainSASLServerSuite.scala`
— add 3 tests (use `SaslPlainServerFactory` like the existing test, build the SASL message with
`s"$authzid\u0000$user\u0000$pw".getBytes(UTF_8)` — note `\u0000` is an ASCII escape, it is valid):

| Test | Handler | Message | Expected `getAuthorizationID` |
|---|---|---|---|
| handler resolves identity | `setAuthorized(true)` + `setAuthorizedID("alice")` | `"" / token / pw` | `"alice"` |
| client authzid is ignored | only `setAuthorized(true)` | `"admin" / bob / pw` | `"bob"` (not `admin`) |
| empty resolved id falls back | `setAuthorized(true)` + `setAuthorizedID("")` | `"" / bob / pw` | `"bob"` |

The existing test `assert(server.getAuthorizationID === "a")` must still pass — read it again to confirm.

**File:** `kyuubi-common/src/test/scala/org/apache/kyuubi/service/authentication/PlainSASLHelperSuite.scala`
— add 1 test that goes through the full real handler path:

- A new test provider (in the same test file or a separate test file, constructor `(conf: KyuubiConf)`)
  implements `PasswdAuthenticationProvider`; `authenticateAndResolve(user, pw)` returns `"alice"` when
  `pw == "good"`, and throws `AuthenticationException` otherwise.
- `conf`: `kyuubi.authentication=CUSTOM`, `kyuubi.authentication.custom.class=<test provider>`.
- Build `new PlainSASLHelper.PlainServerCallbackHandler("CUSTOM", conf, true)`, create the server with
  `new SaslPlainServerFactory().createSaslServer("PLAIN", "CUSTOM", "KYUUBI", emptyMap, handler)`.
- `evaluateResponse("\u0000token\u0000good")` → `getAuthorizationID === "alice"`.
- `evaluateResponse("\u0000token\u0000bad")` on a new server → `SaslException`.

#### T1 acceptance

- [ ] The `PlainSASLServer.scala` diff only has the 2 code lines + comment shown above.
- [ ] The `PlainSASLHelper.scala` diff only changes visibility.
- [ ] 4 new tests written; old tests not changed.
- [ ] Read `TSetIpAddressProcessor` + `TFrontendService.getRealUserAndSessionUser` again: confirm the session user now comes from authorizedID — write 1 line in the report.

---

### T2 — JDBC driver: `auth=oidc` and `auth=jwt` work on binary 🟠

#### Change

**File:** `kyuubi-hive-jdbc/src/main/java/org/apache/kyuubi/jdbc/hive/KyuubiConnection.java`,
function `createBinaryTransport` (around lines 736–760).

Replace the block:

```java
      // OIDC bearer tokens are only carried over the HTTP transport (Authorization header).
      if (isOidcAuthMode()) {
        throw new KyuubiSQLException(...);
      }
```

with:

```java
      // OIDC / JWT over binary: the access token travels as the SASL PLAIN password and the
      // server resolves the session user from the token's username claim.
      if (isOidcAuthMode() || isJwtAuthMode()) {
        String token = acquireBinaryToken();
        return PlainSaslHelper.getPlainTransport(getBinaryTokenUser(), token, socketTransport);
      }
```

Add 2 private functions:

```java
  /** Access token sent as the SASL PLAIN password; checked by the server only at open. */
  private String acquireBinaryToken() throws KyuubiSQLException {
    if (isOidcAuthMode()) {
      try {
        return getOrCreateOidcAuthenticator().acquireInitialToken();
      } catch (RuntimeException e) {
        throw new KyuubiSQLException("OIDC authentication failed: " + e.getMessage(), "08S01", e);
      }
    }
    String jwt = getJWT();
    if (jwt == null || jwt.isEmpty()) {
      throw new KyuubiSQLException("For jwt auth mode, a signed jwt must be provided", "08S01");
    }
    return jwt;
  }

  /**
   * SASL user for token auth: the explicit user if given, otherwise "token", a placeholder the
   * server accepts (kyuubi.authentication.jwt.password.user.aliases) and replaces with the
   * username claim of the verified token.
   */
  private String getBinaryTokenUser() {
    String user = sessConfMap.get(AUTH_USER);
    return user == null || user.isEmpty() ? "token" : user;
  }
```

Notes for the agent:
- Check that `acquireInitialToken()` returns a `String` token (read `OidcAuthenticator.java:59`). If it returns another type,
  use `currentAccessToken()` after calling `acquireInitialToken()`; write it in the report.
- Read the call order in `createBinaryTransport` again: the new branch must be **after** `if (!isSaslAuthMode())`
  and **before** `if (isPlainSaslAuthMode())`. Check that `isPlainSaslAuthMode()` does not exclude `auth=oidc`/
  `auth=jwt` in a way that stops the new branch from being reached.
- Do not log the token. If logging is needed, only log the last 7 characters, as `getJWTStringFromSession` does now.
- Do not change the HTTP path (`createHttpTransport`).
- Do not call the authenticator's `logout()` in the binary branch; the existing `close()` handles it for all cases — read it to confirm it does not assume the HTTP transport.

The token is only checked **when the connection opens**. An open connection keeps running after the token expires. Each new
connection calls `acquireInitialToken()`, and this function uses the `TokenStore` token cache/refresh, so it does not force
a new login each time.

#### Test

**File:** `kyuubi-hive-jdbc/src/test/java/org/apache/kyuubi/jdbc/hive/auth/oidc/OidcClientTest.java`
or a new test file in the same folder — if `KyuubiConnection` is hard to build without a server, split
`getBinaryTokenUser` into a package-private `static` function that takes a `Map<String, String>` and test:

| Input `sessConfMap` | Expected |
|---|---|
| no `user` | `"token"` |
| `user=""` | `"token"` |
| `user=alice` | `"alice"` |

Sending the token over SASL is checked by hand by the reviewer (section 2).

#### T2 acceptance

- [ ] The string `"OIDC authentication requires HTTP transport"` no longer exists in `kyuubi-hive-jdbc/src/main`.
- [ ] `grep -n "acquireBinaryToken\|getBinaryTokenUser" KyuubiConnection.java` shows the definitions + call sites.
- [ ] Test for `getBinaryTokenUser` written.
- [ ] Write in the report: what `isPlainSaslAuthMode()` returns for `auth=oidc`, `auth=jwt` (read the code).

---

### T3 — Documentation ⚪

**File:** `docs/security/oidc.md` — add a **"Thrift binary"** section after the server configuration section:

1. Configuration (`custom.class` not needed):
   ```properties
   kyuubi.frontend.protocols                         THRIFT_BINARY,THRIFT_HTTP,REST
   kyuubi.authentication                             OIDC
   # default true; setting false blocks BOTH binary and HTTP Basic, only Bearer is left
   kyuubi.authentication.jwt.password.enabled        true
   kyuubi.authentication.jwt.password.user.aliases   token
   ```
2. JDBC URL:
   ```
   jdbc:kyuubi://<host>:10009/default;auth=oidc;oidcIssuer=<issuer>;oidcClientId=<client>
   jdbc:kyuubi://<host>:10009/default;auth=jwt;jwt=<access-token>
   ```
   PyHive / beeline: `username=token` (or exactly `preferred_username`), `password=<access-token>`.
3. Rules:
   - `user` must equal the username claim in the token, or be an alias (`token`). An alias must **never**
     be the same as a real user name.
   - The token is only checked when the connection opens; a connection pool must get a valid token when it creates a new connection.
   - The token is sent in clear text in SASL PLAIN if `kyuubi.frontend.thrift.binary.ssl.enabled` is not enabled
     — treat the password like a password, do not log the URL/password.
   - Changing any `kyuubi.authentication.jwt.*` requires a Kyuubi restart.
4. Update the "Driver Parameters" table if it has a line saying OIDC only uses HTTP.

**File:** `docs/plans/thrift-binary-oidc.md` — only add 1 line right below the title:
`> Obsolete — see docs/plans/oidc/thrift-binary-oidc.md.` Change nothing else.

#### T3 acceptance

- [ ] `grep -n "10009\|binary" docs/security/oidc.md` shows the new section.
- [ ] No sentence in `docs/security/oidc.md` says OIDC runs "only" on HTTP.

---

## 2. Manual checks — the reviewer does these after the build (the agent does NOT)

On the test cluster, with a real token of `alice` (`$TOKEN`):

| # | Command | Expected |
|---|---|---|
| M1 | `beeline -u "jdbc:kyuubi://<host>:10009/default" -n alice -p "$TOKEN" -e "select current_user()"` | `alice` |
| M2 | same as M1 but `-n token` | **`alice`** (before T1 it gives `token`) |
| M3 | `-n bob -p "$TOKEN"` | rejected, "does not match" |
| M4 | `-n alice -p abc` | rejected, "pass an OIDC access token" |
| M5 | `-p` is an id_token | rejected (typ ≠ `at+jwt`) |
| M6 | DBeaver, URL `auth=oidc` without `transportMode=http` | opens the browser to log in, `current_user()` = logged-in user |
| M7 | Ranger audit of M2 | records user `alice`, not `token` |
| M8 | Regression: REST Bearer, Thrift HTTP Bearer, HTTP Basic (password = token) | unchanged |

---

## 3. Operator tasks (outside the code)

- Enable `THRIFT_BINARY` in the frontend protocols (operator/Helm `values-operator.yaml`).
- **Review Ranger:** before T1 goes to production, check whether any policy grants access to a user named `token` (or another
  alias); if so, remove it. Check old audit logs to see whether any query has run as user `token`.
- **Encrypt the connection (recommended, not required):** the reviewer dropped TLS for binary (old B5).
  Reminder of the risk: if a user's DBeaver connects to binary **from outside the cluster** (IP/DNS), the access token goes
  over the network in clear text. Enable `kyuubi.frontend.thrift.binary.ssl.enabled=true` + keystore, or only open
  10009 inside the cluster and let users outside the cluster use Thrift HTTPS.
- NetworkPolicy to limit which sources can reach 10009 (optional).

---

## 4. Extra findings during implementation

_(the agent writes here, with file:line, and does not fix them itself)_

---

## 5. Agent final report

1. `git status --short` and `git diff --stat`.
2. Each task: what was done, file:line, tests written (test names).
3. The "write in the report" items from each acceptance section.
4. Places where the agent is not sure about compile/behavior, for the reviewer to look at before the build.
5. Confirm: no non-ASCII characters in the changed `.scala` files
   (`grep -nP '[^\x00-\x7F]' <file>` returns nothing).
