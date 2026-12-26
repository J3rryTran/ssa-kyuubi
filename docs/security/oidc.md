<!--
- Licensed to the Apache Software Foundation (ASF) under one or more
- contributor license agreements.  See the NOTICE file distributed with
- this work for additional information regarding copyright ownership.
- The ASF licenses this file to You under the Apache License, Version 2.0
- (the "License"); you may not use this file except in compliance with
- the License.  You may obtain a copy of the License at
-
-   http://www.apache.org/licenses/LICENSE-2.0
-
- Unless required by applicable law or agreed to in writing, software
- distributed under the License is distributed on an "AS IS" BASIS,
- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
- See the License for the specific language governing permissions and
- limitations under the License.
-->

# OIDC / Keycloak Authentication

This fork adds an `OIDC` authentication mode. Clients obtain an OAuth 2.0 access token from an OIDC
provider (Keycloak in our deployments) and present it to Kyuubi. Kyuubi acts as a **resource server**:
it validates the token against the provider's JWKS and uses a claim from the token as the session user.
Ranger authorization and auditing in the Spark engine then apply to that user.

Kyuubi never redirects users to a login page, never exchanges authorization codes and never holds a
browser session. The Web UI and its backend-for-frontend (BFF) login flow have been removed from this
fork, and the `kyuubi.authentication.oidc.*` keys they used are no longer read.

## 1. How it works

### 1.1 Components

| Component | Location | Role |
|---|---|---|
| `JwtTokenAuthenticationProvider` | `extensions/server/kyuubi-oidc-auth` | Validates a JWT access token and returns the session user. Used for `Authorization: Bearer` |
| `JwtPasswordAuthenticationProvider` | `extensions/server/kyuubi-oidc-auth` | Accepts an access token in the password field (SASL PLAIN, HTTP Basic) and validates it with the same verifier |
| `DenyPasswordAuthenticationProvider` | `extensions/server/kyuubi-oidc-auth` | Rejects every username/password login. Used when token-as-password is disabled |
| `AuthMethods.OIDC` | `kyuubi-common` | Selects the providers above without any `custom.*.class` setting |
| OIDC client in the JDBC driver | `kyuubi-hive-jdbc` `auth/oidc` | Acquires tokens interactively (Authorization Code + PKCE, Device flow), caches and refreshes them |

The `kyuubi-oidc-auth` jar must be on the Kyuubi server classpath. The server Docker image includes it.

### 1.2 Where the token travels

OIDC is independent of the transport. Only the place that carries the token differs:

| Frontend | Token carried in | Server path |
|---|---|---|
| REST (`/api/v1`) | `Authorization: Bearer <token>` | `BearerAuthenticationHandler` → `JwtTokenAuthenticationProvider` |
| Thrift HTTP (`/cliservice`) | `Authorization: Bearer <token>`, or HTTP Basic with the token as password | Bearer as above, or `BasicAuthenticationHandler` → `JwtPasswordAuthenticationProvider` |
| Thrift binary (port `10009`) | Password field of SASL PLAIN | `PlainSASLServer` → `JwtPasswordAuthenticationProvider` |

With `kyuubi.authentication=OIDC`, Kyuubi wires these providers automatically:

- Bearer: `JwtTokenAuthenticationProvider`, unless `kyuubi.authentication.custom.bearer.class` is set.
- Password (Thrift binary): `JwtPasswordAuthenticationProvider`, or `DenyPasswordAuthenticationProvider`
  when `kyuubi.authentication.jwt.password.enabled=false`. `kyuubi.authentication.custom.class` overrides it.
- HTTP Basic: same choice as Thrift binary. `kyuubi.authentication.custom.basic.class` overrides it.

### 1.3 Token validation

Every token, whichever transport carried it, goes through the same checks:

1. **Signature** with a key from the provider's JWKS, selected by `kid`. Only algorithms in
   `kyuubi.authentication.jwt.allowed.algorithms` are accepted. `alg=none` is always rejected.
2. **Required claims**: `exp`, `iat` and `iss` must be present.
3. **Issuer**: `iss` must match one of the configured issuers (see 1.4).
4. **Audience**: `aud` must contain one of the values in `kyuubi.authentication.jwt.audience`.
5. **Time**: `exp` and `nbf` are checked with the configured clock skew. A token whose `iat` is in
   the future beyond that skew is rejected.
6. **Token type**: the JOSE `typ` header (see 1.5).
7. **Authorized party** (optional): when `kyuubi.authentication.jwt.allowed.azp` is set, the `azp`
   claim must be in that list.
8. **Username**: the claim named by `kyuubi.authentication.jwt.username.claim` (default
   `preferred_username`) must be present. Its value becomes the session user.

The JWKS URL is taken from `kyuubi.authentication.jwt.jwks.url`. When that key is unset, Kyuubi
reads `jwks_uri` from `<first issuer>/.well-known/openid-configuration` once at startup. Startup
fails if discovery fails. Keys are cached and refreshed on `kid` rotation. The verifier is created
once per server and shared, so Kyuubi does not call the provider on every request.

Token contents are never logged. Only the issuer is logged when it does not match.

### 1.4 Multiple issuers

Keycloak sets `iss` from the URL the client used to call the token endpoint. The same realm therefore
issues different `iss` values to clients inside the cluster (service URL), outside it (NodePort/IP) or
through a DNS name. `kyuubi.authentication.jwt.issuer` accepts a comma-separated list so all of these
clients can connect:

```properties
kyuubi.authentication.jwt.issuer  http://keycloak.<namespace>.svc.cluster.local:8080/realms/<realm>,https://<keycloak-ip>:<port>/realms/<realm>,https://<keycloak-dns>/realms/<realm>
```

- List only the URLs your clients actually use. A token obtained through an unlisted URL is rejected.
- Each entry is trimmed and a trailing `/` is removed. Matching is exact and case-sensitive.
- An empty list fails startup. Issuer checking cannot be disabled.
- All entries must be the same realm, because one JWKS is used. Point `jwks.url` at an address the
  Kyuubi pod can reach, usually the in-cluster one.
- Do not set the Keycloak realm *Frontend URL* to an in-cluster address. If you later want a single
  issuer, set the Frontend URL to the public DNS name and keep that name in the list.

### 1.5 Access tokens only

ID tokens must not be accepted as API credentials. The JOSE `typ` header is checked as follows:

| `kyuubi.authentication.jwt.expected.typ` | Accepted `typ` |
|---|---|
| unset, empty or whitespace | `JWT` or no `typ` header (Nimbus default). `at+jwt` is rejected |
| `at+jwt` | only `at+jwt` (RFC 9068 access tokens) |
| `JWT` | only `JWT` |

Keycloak access tokens use `typ=JWT` by default, and so do its ID tokens. `typ` alone therefore does not
separate them. Use a dedicated audience for Kyuubi (Keycloak adds the client to `aud` only through an
audience mapper) and, where needed, `allowed.azp` to restrict which clients may call Kyuubi.

### 1.6 Session user

- **Bearer**: the session user is the username claim.
- **Token as password** (Thrift binary, HTTP Basic): the client also sends a username. It must be
  either the same value as the username claim, or one of the aliases in
  `kyuubi.authentication.jwt.password.user.aliases` (default `token`). Any other username is
  rejected. In both accepted cases the session user is the **username claim**, never the alias.
- HTTP Basic also accepts an empty username. SASL PLAIN on Thrift binary requires a non-empty one,
  which is why clients send `token`.
- The password may be the raw token or `Bearer <token>`. A value that is not a three-part JWT is
  rejected without contacting the provider.

## 2. Keycloak setup

Create the clients in the realm that issues tokens for Kyuubi.

### 2.1 Interactive users (DBeaver, desktop JDBC)

| Setting | Value |
|---|---|
| Client type | OpenID Connect, **public** (Client authentication OFF) |
| Standard flow | ON (Authorization Code, for desktop SSO) |
| OAuth 2.0 Device Authorization Grant | ON (for headless clients) |
| PKCE code challenge method | `S256` |
| Valid redirect URIs | `http://127.0.0.1/*`. If the driver uses a fixed `oidcRedirectPort=NNNN`, `http://127.0.0.1:NNNN/callback` |
| Audience | Add an Audience mapper so `aud` contains the value configured in `kyuubi.authentication.jwt.audience` |

Never use the realm name as the audience. Do not add the Thrift binary address to the redirect URIs:
it is not an HTTP endpoint.

### 2.2 Service accounts (dbt, Airflow, backend services)

| Setting | Value |
|---|---|
| Client authentication | ON (confidential) |
| Service accounts roles | ON (client credentials grant) |
| Standard flow | OFF |
| Audience | Audience mapper adding the Kyuubi audience to `aud` |
| Access Token Lifespan (client → Advanced) | Longer than the longest job, if the job opens new connections while running (see 5) |

The session user of a service account is usually `service-account-<client-id>`. Grant it the Ranger
policies it needs.

## 3. Server configuration

### 3.1 Minimal configuration

```properties
kyuubi.frontend.protocols                         THRIFT_BINARY,THRIFT_HTTP,REST
kyuubi.authentication                             OIDC

kyuubi.authentication.jwt.issuer                  https://<keycloak-host>/realms/<realm>
kyuubi.authentication.jwt.audience                kyuubi
kyuubi.authentication.jwt.jwks.url                https://<keycloak-host>/realms/<realm>/protocol/openid-connect/certs

kyuubi.frontend.thrift.http.request.header.size   32768
```

No `kyuubi.authentication.custom.*` setting is needed. Raise the HTTP header size because Keycloak
tokens with many roles or groups can exceed the Jetty default.

### 3.2 All `kyuubi.authentication.jwt.*` keys

These keys are read directly from the configuration and are not listed in `settings.md`.

| Key | Required | Default | Description |
|---|---|---|---|
| `issuer` | yes | - | Accepted issuer(s), comma-separated (see 1.4) |
| `audience` | yes | - | Accepted audience(s), comma-separated. Usually the Kyuubi client id |
| `jwks.url` | no | discovered from the first issuer | JWKS endpoint. Set it to avoid discovery at startup |
| `username.claim` | no | `preferred_username` | Claim used as the session user |
| `allowed.algorithms` | no | `RS256` | Allowed signature algorithms, comma-separated |
| `expected.typ` | no | Nimbus default (`JWT` or absent) | Required JOSE `typ` header (see 1.5) |
| `allowed.azp` | no | any | Allowed authorized parties (`azp`), comma-separated |
| `clock.skew.seconds` | no | `30` | Tolerance for `exp`, `nbf` and `iat` |
| `connect.timeout.ms` | no | `5000` | Connect timeout for discovery and JWKS calls |
| `read.timeout.ms` | no | `5000` | Read timeout for discovery and JWKS calls |
| `password.enabled` | no | `true` | Accept a token in the password field (Thrift binary and HTTP Basic). `false` leaves only Bearer |
| `password.user.aliases` | no | `token` | Usernames that mean "take the user from the token", comma-separated |

Changing any of these keys requires a Kyuubi restart.

### 3.3 Helm

In the Helm chart, enable the frontends under `server.thriftBinary`, `server.thriftHttp` (disabled by
default) and `server.rest`, and put the keys above in `kyuubiConf.kyuubiDefaults`. Keep the Thrift
binary service as `ClusterIP` unless it is protected by TLS (see 6).

## 4. Clients

### 4.1 JDBC driver parameters

The fork's Kyuubi JDBC driver can obtain tokens itself. OIDC mode is enabled by `auth=oidc`,
`oidc=true`, or the presence of `oidcIssuer` or `oidcDiscoveryUri`.

| Parameter | Default | Description |
|---|---|---|
| `oidcIssuer` | - | Issuer URL. One of `oidcIssuer` or `oidcDiscoveryUri` is required |
| `oidcDiscoveryUri` | `<issuer>/.well-known/openid-configuration` | Explicit discovery document URL |
| `oidcClientId` | - | Client id. Required |
| `oidcClientSecret` | - | Only for confidential clients |
| `oidcScope` | `openid profile email` | Requested scopes |
| `oidcFlow` | `authcode` | `authcode`, `device`, or `auto` (browser if available, otherwise device flow) |
| `oidcRedirectPort` | `0` | Loopback port for the redirect. `0` picks a free port |
| `oidcBrowser` | `auto` | `none` prints the login URL instead of opening a browser |
| `oidcTokenCache` | `true` | Reuse tokens across connections in the same JVM |
| `oidcLogout` | `false` | Call the provider's end-session endpoint when the connection closes |
| `oidcInsecureTls` | `false` | Skip TLS verification for calls to the provider. Development only |

For a pre-issued token, use `auth=jwt` with `jwt=<token>` in the URL or the `JWT` environment variable.

### 4.2 JDBC URLs

Thrift binary:

```
jdbc:kyuubi://<host>:10009/default;auth=oidc;oidcIssuer=<issuer>;oidcClientId=<client-id>
jdbc:kyuubi://<host>:10009/default;auth=jwt;jwt=<access-token>
```

On binary, the driver sends the token as the SASL PLAIN password. The username is the `user`
parameter if set, otherwise `token`.

Thrift HTTP:

```
# Desktop SSO (Authorization Code + PKCE)
jdbc:kyuubi://<host>:10010/default;transportMode=http;httpPath=cliservice;ssl=true;auth=oidc;oidcIssuer=<issuer>;oidcClientId=<client-id>

# Headless (Device flow)
jdbc:kyuubi://<host>:10010/default;transportMode=http;httpPath=cliservice;ssl=true;auth=oidc;oidcIssuer=<issuer>;oidcClientId=<client-id>;oidcFlow=device

# Pre-issued token
jdbc:kyuubi://<host>:10010/default;transportMode=http;httpPath=cliservice;ssl=true;auth=jwt
```

### 4.3 Beeline, PyHive and other PLAIN clients

Clients without OIDC support connect to Thrift binary with username `token` (or the real username)
and the access token as password:

```bash
beeline -u "jdbc:kyuubi://<host>:10009/default" -n token -p "$TOKEN" -e "select current_user()"
```

`current_user()` returns the username claim from the token, not `token`.

### 4.4 dbt (service account)

Obtain a token with the client credentials grant before the run:

```bash
export KYUUBI_TOKEN=$(curl -s -X POST "https://<keycloak-host>/realms/<realm>/protocol/openid-connect/token" \
  -d grant_type=client_credentials -d client_id=<client-id> -d client_secret="$CLIENT_SECRET" \
  | jq -r .access_token)
```

Profile using Thrift binary:

```yaml
dev:
  type: spark
  method: thrift
  host: <kyuubi-thrift-binary-service>
  port: 10009
  schema: default
  auth: LDAP
  user: token
  password: "{{ env_var('KYUUBI_TOKEN') }}"
```

`auth: LDAP` makes PyHive use SASL PLAIN. Kyuubi does not contact LDAP: it validates the password as a
token.

### 4.5 REST

```bash
curl -H "Authorization: Bearer $TOKEN" https://<host>:10099/api/v1/sessions
```

## 5. Runtime behavior

- Kyuubi validates the token **only when the connection or session is opened**. An open session is not
  closed when the token expires.
- On Thrift HTTP, Kyuubi sets an authentication cookie after the first successful request
  (`kyuubi.frontend.thrift.http.cookie.auth.enabled`, lifetime
  `kyuubi.frontend.thrift.http.cookie.max.age`). Later requests use the cookie instead of the token.
- Every **new** connection needs a valid token. Connection pools, dbt threads and reconnects fail with
  an expired token. Fetch a fresh token per connection, or give the service-account client a longer
  access token lifespan.
- The JDBC driver in OIDC mode refreshes the access token with the refresh token when it needs a new
  one. If the refresh token has expired too, it runs the interactive flow again.

## 6. Security checklist

- **TLS outside the cluster.** On Thrift binary the token travels in the SASL password field, in clear
  text unless `kyuubi.frontend.thrift.binary.ssl.enabled=true`. Expose port 10009 only inside the
  cluster, or enable TLS. Use HTTPS for Thrift HTTP and REST. Treat tokens like passwords: never log
  JDBC URLs or passwords that contain them.
- **Aliases are not users.** No real user may be named like an entry in
  `kyuubi.authentication.jwt.password.user.aliases`, and no Ranger policy should be granted to an alias.
- **Dedicated audience.** Configure an audience that only Kyuubi accepts, so that a token issued for
  another service cannot be replayed against Kyuubi. Until that is possible, restrict callers with
  `allowed.azp`.
- **Administrators.** Members of `kyuubi.server.administrators` (and the OS user running Kyuubi) may
  impersonate any user through `kyuubi.session.proxy.user`. Do not add application service accounts to
  that list. Applications should call Kyuubi with each end user's own token.
- **Ranger is the enforcement point.** Authorization is enforced by the Ranger plugin in the Spark
  engine, using the session user from the token.
- **Secrets.** Keep client secrets in Kubernetes `Secret` objects, not in ConfigMaps or values files.
- **Remove stale configuration.** Delete any remaining `kyuubi.authentication.oidc.*` keys from
  deployments. They belong to the removed Web UI login flow.

## 7. Troubleshooting

| Error message | Cause |
|---|---|
| `JWT issuer '<iss>' not in accepted issuers` | The client got its token through a URL missing from `jwt.issuer` (see 1.4) |
| `JWT validation failed: ... audience ...` | `aud` lacks the configured audience. Add an Audience mapper in Keycloak |
| `JWT validation failed: ... type ...` | `typ` does not match `jwt.expected.typ`, for example an ID token or an `at+jwt` token with the default setting |
| `JWT validation failed: ... Expired JWT` | Token expired before the connection was opened |
| `JWT 'azp' '<azp>' is not an allowed authorized party` | The token was issued to a client not in `jwt.allowed.azp` |
| `JWT is missing the username claim '<claim>'` | Add the claim with a Keycloak mapper, or change `jwt.username.claim` |
| `Token subject '<user>' does not match user '<name>'` | The username sent with the token is neither the token's user nor an alias |
| `Password authentication is disabled; pass an OIDC access token as the password` | The password is empty or not a JWT |
| `Password authentication is disabled; use OIDC/JWT bearer authentication over HTTP transport` | `jwt.password.enabled=false`: only Bearer is accepted |
| `Failed OIDC discovery at <url>` (startup) | Kyuubi cannot reach the issuer. Set `jwt.jwks.url` to a reachable address |
| HTTP 413 or header errors on Thrift HTTP | Token too large. Raise `kyuubi.frontend.thrift.http.request.header.size` |
