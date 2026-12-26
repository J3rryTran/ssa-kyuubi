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

# JDBC service account for the Gateway

Users log in to Notebook with LDAP. The Notebook backend then calls the Kyuubi Gateway with
**one** service account, `kyuubi-sa`, and passes the logged-in user as the proxy user. The Gateway
checks the service account against a PostgreSQL table, checks the proxy ACL, and runs the session
as the real user. Ranger authorizes that user, not the service account.

No new authentication provider is involved: this is the built-in
`JdbcAuthenticationProviderImpl` selected through `CUSTOM`, plus a Hadoop proxy ACL.

## 1. Identity flow

```text
alice -> Notebook (LDAP login) -> backend calls Gateway as kyuubi-sa, proxy user = alice
      -> Gateway: JDBC check of kyuubi-sa + proxy ACL -> session user = alice
      -> Spark engine -> Ranger checks alice
```

| Item | Identity |
|---|---|
| Notebook login | LDAP user |
| Gateway authenticated (real) user | `kyuubi-sa` |
| Gateway session (effective) user | the LDAP user |
| Profile and allocation owner | the LDAP user |
| Ranger access request | the LDAP user |
| PostgreSQL login used by the provider | `kyuubi_auth_reader`, read-only |

Rules:

- Notebook takes the proxy user from its own logged-in principal, never from browser input.
- A wrong secret or an invalid proxy user fails. It never falls back to anonymous or to running as
  `kyuubi-sa`.
- `kyuubi-sa` does not need to exist in LDAP or Keycloak.

## 2. Prepare the authentication database

Scripts are in [`deploy/jdbc-auth/`](../../deploy/jdbc-auth/README.md):

| File | Purpose |
|---|---|
| `schema.sql` | Installs `pgcrypto`, creates `kyuubi_auth.kyuubi_service_accounts` (bcrypt hash only, never plaintext) |
| `reader-role.sql` | Creates `kyuubi_auth_reader` with SELECT on that table only. It starts as `NOLOGIN` |
| `authentication-query.sql` | Returns `SELECT 1` only for an enabled account with a matching secret |
| `service_accounts.py` | `init`, `provision`, `status`, `verify`, `disable`, `enable`, `rotate` |

Steps:

1. Run `init`, then `provision` for `kyuubi-sa`. The secret is written to a private `0600` file;
   the database keeps only the bcrypt hash.
2. A DBA sets a password on `kyuubi_auth_reader` and enables `LOGIN`.
3. Create a Kubernetes Secret with the reader password:

   ```bash
   kubectl create secret generic kyuubi-jdbc-auth-db-v1 -n <namespace> \
     --from-file=password=<path-to-reader-password-file>
   ```

4. Give the `kyuubi-sa` secret to the Notebook backend through its own Secret.

Use a new Secret name (`-v2`, ...) to rotate. Editing the old Secret does not reach a running pod,
because the config is copied into memory at startup.

## 3. Enable it in Helm

```yaml
jdbcAuthentication:
  enabled: true
  url: jdbc:postgresql://<host>:5432/<database>
  passwordSecret:
    name: kyuubi-jdbc-auth-db-v1
    key: password
  proxyHosts: ["*"]        # or a list of IPv4 CIDRs
```

The chart then:

- writes the authentication block **last** in `kyuubi-defaults.conf`, so older LDAP/NONE lines are
  overridden:

  ```properties
  kyuubi.authentication=CUSTOM
  kyuubi.authentication.custom.class=org.apache.kyuubi.service.authentication.JdbcAuthenticationProviderImpl
  kyuubi.authentication.custom.basic.class=org.apache.kyuubi.service.authentication.JdbcAuthenticationProviderImpl
  kyuubi.authentication.jdbc.driver.class=org.postgresql.Driver
  kyuubi.authentication.jdbc.url=<url>
  kyuubi.authentication.jdbc.user=kyuubi_auth_reader
  kyuubi.authentication.jdbc.query=<from files/jdbc-authentication-query.sql>
  ```

- appends the proxy ACL to `core-site.xml`:

  ```xml
  <property><name>hadoop.proxyuser.kyuubi-sa.users</name><value>*</value></property>
  <property><name>hadoop.proxyuser.kyuubi-sa.hosts</name><value><proxyHosts></value></property>
  ```

- mounts the Secret and starts the server through `files/with-jdbc-auth.sh`.

Rendering fails if the URL is not PostgreSQL or contains credentials, the Secret name or key is
missing, `proxyHosts` is empty or mixes `*` with CIDRs, the JDBC password appears in public config,
authentication is overridden through `args`/`env`, or `ldapDemo.enabled` (the Notebook-only
NetworkPolicy) is off.

## 4. Three credentials, do not mix them

| Credential | Used by |
|---|---|
| `kyuubi_auth_reader` password | Gateway, to read the auth table |
| `kyuubi-sa` secret | Notebook backend, to call the Gateway |
| LDAP bind password | Notebook, to look up and recheck LDAP users |

Never give the `kyuubi-sa` secret to end users or to personal dbt/CLI setups. With
`users=*`, whoever holds it and can reach the Gateway can act as any user.

## 5. How the password reaches the server

1. The Secret is mounted read-only into the Gateway container only.
2. `with-jdbc-auth.sh` copies the config into a private directory under `/dev/shm`, appends
   `kyuubi.authentication.jdbc.password`, points `KYUUBI_CONF_DIR` there and starts the server.
3. The password never appears in the ConfigMap, JVM arguments or environment variables. Files are
   `0600`, the directory `0700`.

If the Secret is missing or the password is invalid (empty, whitespace, non-printable, over 4096
characters), the pod does not start. It never falls back to `NONE`. The image needs Bash and a
writable `/dev/shm`.

## 6. Ranger

The Spark engine passes the **session user** to the AuthZ plugin, so Ranger evaluates the LDAP user
even though every request comes in as `kyuubi-sa`.

- Grant policies to real users and groups. Do **not** grant data access to `kyuubi-sa`.
- Group-based policies need Ranger usersync from LDAP. JDBC authentication does not sync groups.
- `COUNT(*)` and `SELECT 1 FROM t` used to pass without any check, because Spark prunes all
  columns. They are now checked as a `select` on the table, and with a `WHERE` clause also on the
  filter columns. A user without access gets
  `Permission denied: user [<user>] does not have [select] privilege on [<db>/<table>/...]`.
- In StarRocks mode, `SHOW TABLES IN <catalog>.<db>` is filtered against the catalog named in the
  statement, not the session's current catalog.

Quick check with two users and one table that only the first one can read:

| Case | Expected |
|---|---|
| User A reads the table (SQL and PySpark) | Succeeds |
| User B reads it, including `COUNT(*)` | Ranger permission denied, not "table not found" |
| User B opens A's profile or session through Notebook | Rejected by the Notebook backend |
| Forged proxy user from the browser | Ignored, identity stays the logged-in user |
| Wrong `kyuubi-sa` secret | Rejected, no engine started |

`current_user()` alone is not enough evidence. Check the Ranger decision log, and only rely on
the Ranger audit UI if an audit sink is configured.

## 7. Rollout and rollback

- Gateway and Notebook must switch together. Upgrading only the Gateway breaks a Notebook that
  still uses its old credential. Use a maintenance window: scale Notebook to 0, upgrade the
  Gateway, wait until all replicas are Ready, then upgrade Notebook.
- Keep the order: full release values, then the LDAP/dev overlay, then the JDBC values last.
  `kyuubiDefaults`, `extraDefaults`, `sparkDefaults` and `coreSite` are strings and are not merged
  line by line.
- Rollback restores **both** sides to their previous pair (Gateway LDAP auth + old Notebook
  credential). Do not drop the auth table, the reader role, PVCs or old Secrets during rollback.
- Disabling `kyuubi-sa` does not close sessions or engines that are already open.

## 8. Before production

- TLS for LDAP and for Notebook to Gateway; protect the auth database connection (no `trust` in
  `pg_hba.conf`).
- Narrow `proxyHosts` to CIDRs and review `users=*`.
- Benchmark the bcrypt cost against real login load.
- Authentication depends on the database: losing it must fail closed, so plan its availability.
- Managed dbt and scheduled jobs through `kyuubi-sa` are not validated. Keep
  `managedCompute.enabled=false` unless `kyuubi-sa` is listed in `trustedRunnerUsers`.
