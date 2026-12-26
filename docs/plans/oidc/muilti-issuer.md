# Plan: Kyuubi OIDC/JWT accepts multiple issuers (IP + DNS + in-cluster) and user/password carrying a JWT on THRIFT_HTTP + THRIFT_BINARY

> Status: **done** (Part A and Part B are in the code). Description document: `docs/security/oidc.md`.
> B2.4 (Databricks-style HTTP path) is **dropped**, will not be implemented.

# Part A: multiple issuers

## 1. Context

- Kyuubi runs from the custom image `10.60.129.132:8890/j3rrytran/kyuubi-custom:v0.0-operator`, chart `kyuubi-helm`, release `kyuubi-operator-experiment` (values `values-operator.yaml`).
- This image has its own OIDC/JWT auth layer (not in upstream Apache Kyuubi), configured with these keys:
  - `kyuubi.authentication=OIDC`
  - `kyuubi.authentication.jwt.issuer` (currently **one** string, matched exactly against the `iss` claim)
  - `kyuubi.authentication.jwt.audience`
  - `kyuubi.authentication.jwt.jwks.url`
  - `kyuubi.authentication.jwt.username.claim`
  - `kyuubi.authentication.jwt.allowed.algorithms`
- This Kyuubi acts as **kyuubi-operation**: it manages Spark resources (users adjust their own resource limits) and manages libraries. The image **has removed all frontend/UI** to focus on operation. That only removes the part where Kyuubi **acts as an OIDC client itself** (opens the login page, redirects to Keycloak, exchanges the authorization code for a token, keeps a session cookie). The `kyuubi.authentication.oidc.*` keys (ui.client.id, ui.client.secret, ui.scope, authorization/token/end.session endpoint, redirect.uri, session.timeout) only served that flow; they are now leftovers, and no code reads them.
- Kyuubi **still talks to Keycloak and Ranger**:
  - Keycloak: Kyuubi is an OIDC **resource server**. The client gets a token from Keycloak itself and sends it when opening a session; Kyuubi downloads the JWKS from Keycloak (`jwt.jwks.url`) to check the signature, checks `iss`/`aud`/`exp`, and takes the username from a claim. This is still OIDC authentication; the only difference is that Kyuubi no longer requests tokens itself.
  - Ranger: not related to the UI. The Ranger plugin in the Spark engine still loads policies from Ranger Admin and applies them by the session user (the user taken from the token). Nothing changes.
- The image has `DenyPasswordAuthenticationProvider`: it blocks PLAIN/password on THRIFT_BINARY, so right now only THRIFT_HTTP + `Authorization: Bearer <token>` works. Part B restores the THRIFT_BINARY path.

### 1.1 Clients connecting to kyuubi-operation

| Client | Transport | How the token is carried | Where the token is obtained | Token `iss` |
|---|---|---|---|---|
| **SSA** (web app, configures connections to the applications) | 2 THRIFT_BINARY ports (to build environment variables) + REST API (dev) | binary: password = JWT (Part B); REST: `Authorization: Bearer` or Basic | in-cluster (the SSA pod calls Keycloak through the service) | in-cluster |
| **DBeaver** (Kyuubi JDBC driver, OIDC) | THRIFT_BINARY | the driver gets the token through the browser and puts it in the password (the way that worked before the image change) | the user's machine, via IP or DNS | IP or DNS |
| **dbt** (Airflow) | THRIFT_BINARY | password = JWT | in-cluster, client credentials | in-cluster |

OIDC is **not tied to any transport**. The only difference is where the token goes: on HTTP (THRIFT_HTTP, REST) it is the Bearer header; on THRIFT_BINARY it is the password field of SASL PLAIN. There is no requirement for SSA to move to THRIFT_HTTP.
- Keycloak realm `lakehouse` issues tokens whose `iss` **changes with the host the client calls**:
  - called through the external NodePort: `https://10.29.19.56:32004/realms/lakehouse`
  - called through DNS (coming soon): `https://<KEYCLOAK_DNS>/realms/lakehouse`
  - called in-cluster: `http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse`
- `iss` is decided by **the URL the client uses to call the token endpoint**, not by Kyuubi. Because `jwt.issuer` only accepts one value, right now only tokens requested through that exact URL can log in: if it is set to the IP, SSA/dbt (in-cluster) are rejected; if it is set to in-cluster, DBeaver (IP/DNS) is rejected.

## 2. Goals

1. `kyuubi.authentication.jwt.issuer` accepts a **list of issuers** separated by commas. A token whose `iss` is in the list is valid.
2. kyuubi-operation accepts tokens requested through **any of the three paths** IP, DNS, in-cluster that the operator lists, without setting a Frontend URL in Keycloak. The list can have 1, 2 or 3 values depending on the actual clients (see 4.1).
3. Keep backward compatibility: a single issuer value, as now, still works unchanged.
4. Keep the signature check (JWKS), `aud`, `exp`, and algorithm unchanged. **Do not** drop the issuer check, **do not** match by path.

## 3. Out of scope

- Issuing a cert for the Keycloak DNS name, configuring ingress/DNS. This is infrastructure work.
- Changing the JWKS URL: keep the in-cluster `http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse/protocol/openid-connect/certs`, because within the same realm the signing keys are the same no matter the issuer.
- Changing dbt/profiles.yml.
- Notebook service: a separate system with its own authentication, not part of this plan.

## 4. Design

### 4.1 Config format

The key accepts **one or more** issuers, separated by commas. **All three are not required.** Only list the URLs that clients actually use to call the Keycloak token endpoint; if a URL is missing, tokens requested through that URL are rejected.

```
# Only in-cluster clients (SSA, dbt)
kyuubi.authentication.jwt.issuer=http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse

# In-cluster + DBeaver via IP
kyuubi.authentication.jwt.issuer=https://10.29.19.56:32004/realms/lakehouse,http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse

# All three paths (maximum)
kyuubi.authentication.jwt.issuer=https://10.29.19.56:32004/realms/lakehouse,https://<KEYCLOAK_DNS>/realms/lakehouse,http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse
```

How to choose for the current system: SSA and dbt run in the cluster, so if they call Keycloak through the in-cluster service, the in-cluster issuer is **required**. Add the IP while there are still DBeaver/users outside the cluster. Add the DNS when the Keycloak DNS is ready. Adding/removing only needs a values change and a pod restart, no image rebuild.

Parse rules:

- Split by `,`, `trim()` each element, drop empty elements.
- Normalize: remove the trailing `/` if any (Keycloak issues `iss` without a trailing `/`, but people often add one in config).
- Matching: **exact, case-sensitive** between `iss` (normalized the same way) and each element in the list.
- Empty list after parsing → **fail fast at startup** with a clear message; never silently drop the issuer check.
- Do not add a new key. Keep exactly the key `kyuubi.authentication.jwt.issuer` so the current values do not need renaming.

### 4.2 Behavior on verify

- `iss` missing or not in the list → reject; HTTP/Thrift returns an auth error as now.
- Log one `WARN` line on mismatch: `JWT issuer '<iss>' not in accepted issuers [<list>]`. `iss` is not a secret, so it can be logged. **Do not** log the token.
- All other checks (signature via JWKS by `kid`, `aud`, `exp`/`nbf`, `alg` in `allowed.algorithms`, username claim) stay unchanged.

### 4.3 No UI flow

- Kyuubi does not redirect, does not keep a session cookie, and does not call the token endpoint. It only verifies the JWT the client sends (Bearer on HTTP, or password on PLAIN/Basic per Part B). So the verifier has only **one** place that compares the issuer, used for every transport.
- Any `ConfigEntry` or leftover code for `kyuubi.authentication.oidc.*` (if the grep in Step 1 still finds some) is dead code: delete it in this PR so values and code match. If the entry is deleted, Kyuubi still runs when old values still have that key (it only logs a warning about an unknown key), so there is no need to keep it for compatibility.

## 5. Steps for the custom Kyuubi repo

> The source of the image `j3rrytran/kyuubi-custom` is **not in** `D:\vtnet\applications`. The agent must be pointed to that repo before starting.

### Step 1. Locate the code

```bash
grep -rn "kyuubi.authentication.jwt.issuer" --include=*.scala --include=*.java --include=*.conf --include=*.md .
grep -rn "DenyPasswordAuthenticationProvider" --include=*.scala --include=*.java .
grep -rln "jwks\|JWKS\|JWTClaimsSet\|JWTVerifier\|Jwts\." --include=*.scala --include=*.java .
grep -rn "kyuubi.authentication.oidc" --include=*.scala --include=*.java .   # expected empty; anything left is dead code, delete it
```

Find:

- The file that declares the `ConfigEntry` of `kyuubi.authentication.jwt.issuer` (usually in `KyuubiConf.scala` or a separate conf object of the OIDC layer).
- The file that verifies the token (the provider class for THRIFT_HTTP bearer and, if any, the REST filter).
- The JWT library in use. The fix depends on the library:

| Library | Sign | Fix |
|---|---|---|
| nimbus-jose-jwt | `DefaultJWTClaimsVerifier`, `JWTClaimsSet` | `DefaultJWTClaimsVerifier` only accepts one `iss` through exact-match claims. Replace it with a custom verifier: subclass `DefaultJWTClaimsVerifier` (remove `iss` from exactMatch, keep `aud`), override `verify()` to call `super.verify()` and then check that `claims.getIssuer` is in the set. |
| auth0 java-jwt | `JWT.require(alg)` | `withIssuer(String...)` already accepts varargs; pass the issuer array directly. |
| jjwt | `Jwts.parser()...requireIssuer()` | `requireIssuer` only accepts one value. Drop `requireIssuer`, and after parsing check that `claims.getIssuer` is in the set. |

### Step 2. Change the config entry

- Change the description of `kyuubi.authentication.jwt.issuer` to "comma-separated list of accepted issuers".
- Add a utility function (for example `JwtIssuers.parse(raw: String): Set[String]`) that follows the rules in section 4.1 exactly, and a function `normalize(iss: String)` shared by both the config and the claim.
- If the current conf is declared as `stringConf`, keep the string type and parse it where it is used. Do not switch to `toSequence` if that changes the key name or how it is rendered in `kyuubi-defaults.conf`.

### Step 3. Change the verifier

- Replace the single-issuer match with a membership check on the parsed set.
- The issuer set is parsed **once** when the provider is created, not again on each request.
- Fail fast when the set is empty (throw an exception at provider init, so the Kyuubi server does not start).
- Add a WARN log on mismatch as in section 4.2.
- Add an INFO log at init that lists the loaded issuers (to compare when verifying after deploy).

### Step 4. Unit tests

At least these cases:

1. One issuer (old value) → correct token passes, token with wrong iss fails. Ensures backward compatibility.
2. Three issuers (IP, DNS, in-cluster) → tokens with each iss all pass.
3. Token iss not in the list → fails, with a WARN log.
4. Config with spaces, empty elements, trailing `/`: `" a/ , ,b"` → set `{a, b}`.
5. Empty config or only commas → provider init throws an exception.
6. Token without the `iss` claim → fails.
7. Token with correct iss but wrong `aud` or wrong signature → still fails (proves the other checks are not dropped).

Use an RSA key generated in the test to sign tokens, and mock the JWKS (or use nimbus `ImmutableJWKSet`) instead of calling a real Keycloak.

## 6. Keycloak

Nothing has to change for this goal. Recommended checks in the Admin Console, realm `lakehouse`:

- Client `kyuubi`: Valid redirect URIs must not contain the URL `thrift-binary:10009` (it is not HTTP).
- The client that issues tokens for dbt (service account) must have an audience mapper that adds `kyuubi` to `aud`.
- **Do not** set Realm Settings → Frontend URL to the in-cluster service. If later you want to fix the issuer to DNS, set Frontend URL = `https://<KEYCLOAK_DNS>`; the issuer list still works then because the DNS is already in the list.

## 7. Done criteria

- [ ] PR to the custom Kyuubi repo: config entry + verifier + unit tests pass, image `v0.1-operator` pushed.
- [ ] Kyuubi code no longer has `kyuubi.authentication.oidc.*` entries.
- [ ] Tokens requested through each path in the issuer list can all log in to Kyuubi (THRIFT_BINARY and THRIFT_HTTP); tokens with an issuer outside the list are rejected with a WARN log.
- [ ] Record: commit hash, image tag, build command, unit test results.

---

# Part B: THRIFT_HTTP accepts user/password carrying a JWT, same mechanism as THRIFT_BINARY

## B1. Problem

- On THRIFT_BINARY, clients (SSA, dbt-spark, PyHive, beeline, DBeaver's Kyuubi JDBC driver) send credentials with SASL PLAIN: **username + password**. The operator image currently blocks this path completely with `DenyPasswordAuthenticationProvider`.
- **Before the image change, DBeaver authenticated with OIDC over THRIFT_BINARY and it worked.** This means the old image (with UI) already had a provider that accepted the token in the SASL PLAIN password field. Part B **restores that path** for the operator image; it is not a new mechanism. The agent must look at the old image/driver to keep the exact credential format (see Step 5).
- SSA connects through 2 THRIFT_BINARY ports to build environment variables and through the REST API for dev. SSA **does not need to change transport**; only the password of the binary connection needs to be the JWT.
- On THRIFT_HTTP, the image only accepts `Authorization: Bearer <JWT>`. Many clients cannot send Bearer:
  - dbt-spark `method: thrift` only speaks THRIFT_BINARY + PLAIN (user/password).
  - dbt-spark `method: http` sends **HTTP Basic** with the fixed user `token` and password = token, to a Databricks-style path `/sql/protocolv1/o/<organization>/<cluster>`, and always forces `https://`.
  - Old BI/JDBC tools only have user/password fields.
- Goal: a **single "password carries JWT" mechanism** that works on both transports. Clients fill in user/password as in the LDAP days, but the password is a Keycloak access token. Kyuubi verifies the token with the same verifier as Part A (issuer list, JWKS, `aud`, `exp`, `alg`).

## B2. Design

### B2.1 New provider `JwtPasswordAuthenticationProvider`

Replaces `DenyPasswordAuthenticationProvider` at the **same plug-in point** (`PasswdAuthenticationProvider.authenticate(user, password)`), so it automatically covers these paths:

| Transport | How the credential reaches the provider | Client change |
|---|---|---|
| THRIFT_BINARY | SASL PLAIN → `authenticate(user, password)` | password = JWT |
| THRIFT_HTTP | HTTP `Authorization: Basic base64(user:password)` → `BasicAuthenticationHandler` → `authenticate(user, password)` | password = JWT |
| THRIFT_HTTP | HTTP `Authorization: Bearer <JWT>` | kept as is, no change |
| REST | HTTP Basic / Bearer | same as above |

Logic of `authenticate(user, password)`:

1. `password` empty → reject.
2. `password` is not in JWT form (not 3 parts `a.b.c`, or the header cannot be decoded) → reject with the current message `Password authentication is disabled; use OIDC/JWT ...`. **Do not** fall back to LDAP or any real password check.
3. Verify the JWT with the **same** verifier/function as Part A (issuer in the list, JWKS signature, `aud`, `exp`/`nbf`, `alg`). Fail → reject, log the reason at WARN (do not log the token).
4. Get `tokenUser` = claim `kyuubi.authentication.jwt.username.claim` (currently `preferred_username`).
5. Compare with the `user` the client sent:
   - `user` empty, or in `kyuubi.authentication.jwt.password.user.aliases` (default `token`) → accept, session identity = `tokenUser`.
   - `user == tokenUser` → accept.
   - Otherwise → reject with log `WARN client user '<user>' does not match token subject '<tokenUser>'`. Do not let the client pick a name different from the token, to avoid borrowing an identity.
6. The session identity returned to Kyuubi is **always `tokenUser`** (used for Ranger authz, engine share level, Kerberos proxy user…), not the `user` string the client sent.

### B2.2 New config

```
kyuubi.authentication.jwt.password.enabled=true          # enable the provider; false → keep the current Deny behavior
kyuubi.authentication.jwt.password.user.aliases=token    # users treated as placeholders, comma-separated
```

Both transports share these two keys. Do not add separate keys per transport.

### B2.3 Bearer path on HTTP

- Keep the existing `BearerAuthenticationHandler`. Refactor so that Bearer and Basic-with-JWT call **one** verify function + one username resolve function. Do not keep two copies of the logic.
- Processing order on HTTP: `Bearer` header present → go the bearer path; `Basic` present → decode and call `JwtPasswordAuthenticationProvider`; no header → return 401 with `WWW-Authenticate: Basic realm="kyuubi", Bearer`.

### B2.4 HTTP path for Databricks-style clients (optional)

- `kyuubi.frontend.thrift.http.path` is currently `cliservice`. Kyuubi only serves one path. To let dbt `method: http` work without changing dbt, there are two options; the agent picks one and writes it in the PR:
  - **(a)** Set `kyuubi.frontend.thrift.http.path=sql/protocolv1/o/0/kyuubi`. Other Beeline/JDBC clients must change `httpPath` to match. No code change.
  - **(b)** Change `ThriftHttpFrontendService` to accept an extra list of alias paths (`kyuubi.frontend.thrift.http.path.aliases`) mapped to the same servlet. Keep `cliservice` for old clients. More code.
- dbt `method: http` forces `https://`, so if you take this option you must enable TLS for THRIFT_HTTP (`kyuubi.frontend.thrift.http.use.SSL=true` + keystore) or put a TLS ingress in front of Kyuubi. Recommendation for dbt: **use `method: thrift` on in-cluster THRIFT_BINARY** (section B5), to avoid setting up TLS.

### B2.5 Security

- The token is in the password field, so it goes over the wire like a password. In-cluster through a ClusterIP Service: acceptable. Exposed outside the cluster (NodePort/ingress): **TLS is required** for that transport.
- A Keycloak token lives 5 minutes by default. Kyuubi only verifies at `OpenSession`; an open session is not cut when the token expires. But a client creating a new connection (dbt per thread, reconnect) will fail if the token has expired → see B5 about lifespan.

## B3. Steps for the custom Kyuubi repo (added after Step 4 of Part A)

### Step 5. Find the plug-in point

```bash
grep -rn "DenyPasswordAuthenticationProvider" --include=*.scala --include=*.java .
grep -rn "PasswdAuthenticationProvider\|AuthenticationProviderFactory" --include=*.scala .
grep -rn "BasicAuthenticationHandler\|BearerAuthenticationHandler\|AuthenticationFilter" --include=*.scala .
grep -rn "thrift.http.path\|THRIFT_HTTP_PATH" --include=*.scala .
# Old version with UI (tag before v0.0-operator, or tag tangerinee/kyuubi-custom:v4.1 of release values-oidc.yaml): which provider accepts the token over PLAIN?
git log --all --oneline -- '*AuthenticationProvider*' | head
grep -rn "oidcClientSecret\|oidc" --include=*.java --include=*.scala <Kyuubi JDBC driver dir> | head
```

Find: where `AuthenticationProviderFactory` picks the provider based on `kyuubi.authentication`, the Basic/Bearer handler classes on HTTP, and where the Bearer path verifies the JWT (to reuse it).

**Keep compatibility with the Kyuubi JDBC driver (DBeaver):** read the driver's OIDC code (`oidcClientSecret` and related parameters) to learn what the driver puts in `user` and `password` when opening a session (usually user = `preferred_username` or empty, password = raw access token; there may be a prefix). The new provider must accept exactly that format so DBeaver works again **without changing the driver**. If the driver sends something other than a raw JWT (for example `Bearer <token>`), add a step to strip the prefix before verifying, and write it clearly in the PR.

### Step 6. Extract a shared verifier

- Move JWT verify + username resolve into a shared class (for example `JwtTokenVerifier`), created once from `KyuubiConf`, caching the JWKS as now.
- `BearerAuthenticationHandler` and the new provider both call this class.

### Step 7. Write `JwtPasswordAuthenticationProvider`

- Follow B2.1. Register it in the factory: when `kyuubi.authentication=OIDC` and `jwt.password.enabled=true` → new provider; `false` → `DenyPasswordAuthenticationProvider` as before.
- Make sure the session identity uses `tokenUser`: check where Kyuubi takes `realUser`/`sessionUser` after SASL PLAIN. If the framework takes it from the SASL `user`, a hook is needed to return the username resolved from the token.

### Step 8. New config entries

- `kyuubi.authentication.jwt.password.enabled` (boolean, default `true`).
- `kyuubi.authentication.jwt.password.user.aliases` (string, default `token`, parsed like the issuer list).
- Option (b) in B2.4: `kyuubi.frontend.thrift.http.path.aliases`.

### Step 9. Additional unit tests

1. password is a valid JWT, user empty → pass, identity = `preferred_username`.
2. password valid JWT, user = `token` → pass, identity = `preferred_username`.
3. password valid JWT, user = the exact `preferred_username` → pass.
4. password valid JWT, different user → fail, WARN mismatch log.
5. password not a JWT (`abc`, empty, `a.b`) → fail with the Deny message, **without** calling JWKS.
6. password JWT with wrong signature / wrong `aud` / expired / `iss` outside the list → fail.
7. `jwt.password.enabled=false` → every password fails as now.
8. HTTP: request `Basic base64("token:<JWT>")` → 200 OpenSession; `Bearer <JWT>` still 200; no header → 401 with `WWW-Authenticate`.
9. If B2.4 (b) is done: requests to the alias path and the original path both reach the same servlet.

### Step 10. Build the image

Combined with Part A, tag `v0.1-operator`.

## B4. Additional Helm values

`kyuubi-helm/values-operator.yaml`:

- Re-enable THRIFT_BINARY so dbt `method: thrift` can be used:
  ```yaml
  server:
    thriftBinary:
      enabled: true
      port: 10009
      service:
        type: ClusterIP
    thriftHttp:
      enabled: true
      port: 10010
      service:
        type: ClusterIP
  ```
- Add to the `kyuubi-defaults.conf` block:
  ```
  kyuubi.authentication.jwt.password.enabled=true
  kyuubi.authentication.jwt.password.user.aliases=token
  ```
- If B2.4 (a) is chosen: `kyuubi.frontend.thrift.http.path=sql/protocolv1/o/0/kyuubi` and configure TLS for THRIFT_HTTP.
- Check the render:
  ```bash
  /d/Driver/windows-amd64/helm template kyuubi-operator-experiment D:/vtnet/applications/kyuubi-helm -f D:/vtnet/applications/kyuubi-helm/values-operator.yaml | grep -n "frontend.protocols\|jwt.password"
  ```
  Expected `kyuubi.frontend.protocols=REST,THRIFT_BINARY,THRIFT_HTTP`.

Do not commit on your own.

## B5. dbt and Keycloak side

### Recommended dbt profile (in-cluster THRIFT_BINARY, no TLS needed)

```yaml
dev:
  type: spark
  method: thrift
  host: kyuubi-operator-experiment-thrift-binary.kyuubi-operator-experiment.svc.cluster.local
  port: 10009
  schema: default
  auth: LDAP            # PyHive uses PLAIN for LDAP; Kyuubi accepts user/password
  user: token
  password: "{{ env_var('KYUUBI_TOKEN') }}"
  connect_retries: 3
  connect_timeout: 30
```

The job gets a token before running dbt (client credentials of the service-account client, for example `dbt-etl`):

```bash
export KYUUBI_TOKEN=$(curl -s -X POST http://keycloak-service.keycloak-prod.svc.cluster.local:8080/realms/lakehouse/protocol/openid-connect/token \
  -d grant_type=client_credentials -d client_id=dbt-etl -d client_secret="$DBT_CLIENT_SECRET" | jq -r .access_token)
dbt run --target dev
```

The issuer of this token is the in-cluster URL, which is valid thanks to the issuer list in Part A.

### Optional dbt profile (THRIFT_HTTP, only after B2.4 + TLS are done)

```yaml
dev:
  type: spark
  method: http
  host: <TLS host of kyuubi thrift http>
  port: 443
  schema: default
  organization: "0"
  cluster: kyuubi
  token: "{{ env_var('KYUUBI_TOKEN') }}"
```

### Keycloak (Admin Console, realm `lakehouse`)

- Client `dbt-etl`: Client authentication ON, Service accounts roles ON, Standard flow OFF. Add an **Audience** mapper → Included Client Audience = `kyuubi`.
- Client `dbt-etl` → Advanced → **Access Token Lifespan**: set it longer than the longest dbt run (for example 2h) so new connections in the middle do not fail. Only override it on this client, do not change the realm.
- Service account roles: assign the matching role/group so Ranger authz recognizes the user `service-account-dbt-etl`.

## B6. Additional verification

1. **Binary + JWT password**:
   ```bash
   beeline -u "jdbc:hive2://kyuubi-operator-experiment-thrift-binary.kyuubi-operator-experiment:10009/default" -n token -p "$(cat tok_incluster)" -e "select current_user()"
   ```
   Expected to return `service-account-dbt-etl` (or the token's `preferred_username`), not `token`.
2. **HTTP + Basic JWT**:
   ```bash
   beeline -u "jdbc:hive2://kyuubi-operator-experiment-thrift-http.kyuubi-operator-experiment:10010/default;transportMode=http;httpPath=cliservice" -n token -p "$(cat tok_ip)" -e "select current_user()"
   ```
3. **HTTP + Bearer** (keeps working):
   ```bash
   beeline -u "jdbc:hive2://kyuubi-operator-experiment-thrift-http.kyuubi-operator-experiment:10010/default;transportMode=http;httpPath=cliservice;http.header.Authorization=Bearer $(cat tok_ip)" -e "select 1"
   ```
4. **Negative**: binary with `-n token -p plainpassword` → rejected with the Deny message; a user different from the subject (`-n alice -p <bob's JWT>`) → rejected.
5. Repeat 1 and 2 with tokens obtained through each path in the issuer list.
6. Run the dbt job `TestSparkETL` with the `method: thrift` profile in B5 → pass.
7. **SSA**: the two THRIFT_BINARY connections can open sessions, and the environment variables are built correctly; the REST API returns 200 with Bearer.
8. **DBeaver**: the JDBC OIDC connection over THRIFT_BINARY works again as before the image change, without changing the driver.
9. Kyuubi logs: no stack traces; WARN lines for the negative cases.

## B7. Additional rollback

- `kyuubi.authentication.jwt.password.enabled=false` goes back to the Deny behavior without changing the image.
- If the image is rolled back to `v0.0-operator`, you must turn `thriftBinary.enabled` off again (the old image blocks PLAIN) and remove the two `jwt.password.*` keys.

## B8. Additional done criteria

- [ ] `JwtPasswordAuthenticationProvider` replaces `Deny...`, turned on/off with `jwt.password.enabled`, Step 9 unit tests pass.
- [ ] Bearer and Basic on HTTP share one verifier.
- [ ] The session identity is always the token's `preferred_username`; `current_user()` confirms it.
- [ ] Values enable both THRIFT_BINARY and THRIFT_HTTP, render correctly, not committed yet.
- [ ] The 9 verification steps in B6 pass with tokens from each path in the issuer list.
- [ ] dbt runs through with the `method: thrift` profile + password = JWT.
- [ ] SSA and DBeaver can reconnect over THRIFT_BINARY without changing client-side config other than password = JWT.

