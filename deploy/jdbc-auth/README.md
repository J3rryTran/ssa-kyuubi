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

# Authentication storage for the Gateway service account

Admin scripts for the PostgreSQL table that the Gateway's JDBC authentication provider reads.
They target PostgreSQL 16 and the schema `kyuubi_auth`. They are run by hand: neither the Gateway
nor Notebook runs this DDL or creates accounts on its own.

How the Gateway uses this table is described in
[charts/kyuubi/JDBC_SERVICE_ACCOUNT.md](../../charts/kyuubi/JDBC_SERVICE_ACCOUNT.md).

## Two different credentials

- `kyuubi-sa`: a logical account in the auth table. The Notebook backend uses it to log in to the
  Gateway. Its random 256-bit secret is written to a private `0600` file; the database keeps only
  the bcrypt hash.
- `kyuubi_auth_reader`: the PostgreSQL login the JDBC provider uses to read that table. It has its
  own database password, not the `kyuubi-sa` secret. The role is created as `NOLOGIN`; a DBA sets a
  password and enables `LOGIN`.

Never give either credential to browsers or to regular CLI users.

## Files

- `schema.sql`: checks/installs `pgcrypto` in `public`, creates the auth schema and table, checks
  the hash format and version. It does not touch metadata or Profile tables.
- `reader-role.sql`: grants CONNECT, USAGE and SELECT on the auth table only, no DML/DDL and no
  access to metadata. Refuses a role that has extra privileges, memberships or grants on other
  application tables.
- `authentication-query.sql`: returns `SELECT 1` only for an enabled account with the right secret.
  A malformed hash, an empty or too long secret, or an unknown account returns no row.
- `service_accounts.py`: `init`, `provision`, `status`, `verify`, `disable`, `enable`, `rotate`,
  `query`. Uses parameter binding; never puts credentials into SQL or prints hashes or secrets.

`init` runs in one transaction. It refuses an existing schema, table or reader role that it did not
create (it checks for its own marker), and it does not change `PUBLIC` grants on a shared database.
If a privilege check fails, the DBA reviews the grants first; do not open wider access to get past it.

## 1. Install dependencies

Python 3.10+, in a separate admin virtualenv (not the dbt one):

```bash
python3 -m venv <venv-dir>
source <venv-dir>/bin/activate
python -m pip install -r deploy/jdbc-auth/requirements.txt
```

## 2. Admin connection

Use a libpq service file and passfile outside Git, mode `0600`, in a `0700` directory. Never pass
the password as a CLI argument or DSN, or leave it in shell history.

Example service file (no password in it):

```ini
[kyuubi-auth-admin]
host=<host>
port=5432
dbname=<database>
user=<admin-user>
```

```bash
export PGSERVICEFILE=<dir>/pg_service.conf
export PGPASSFILE=<dir>/pgpass
export PGSERVICE=kyuubi-auth-admin

python deploy/jdbc-auth/service_accounts.py status
```

Before `init`, `status` fails because the schema does not exist yet. You can check the connection
with `psql -X -c 'SELECT current_database(), current_user'`. The script refuses a database whose
name differs from `--expected-database`; that is only a name check, the DBA still confirms the
endpoint.

## 3. Init and provision (writes to the database)

The admin login needs rights to install the extension, create the schema, table and role, and grant
privileges. Do not put this SQL into Notebook's Flyway migrations.

```bash
python deploy/jdbc-auth/service_accounts.py --apply init

install -d -m 0700 <secret-dir>

python deploy/jdbc-auth/service_accounts.py --apply provision \
  --secret-file <secret-dir>/kyuubi-sa-v1.secret

python deploy/jdbc-auth/service_accounts.py status
python deploy/jdbc-auth/service_accounts.py verify \
  --secret-file <secret-dir>/kyuubi-sa-v1.secret
```

Every command that changes the database needs `--apply` before the subcommand. By default only
`kyuubi-sa` is provisioned. Output shows metadata only: enabled, version and timestamps. `verify`
exits 0 when accepted, 1 when rejected, 2 on a connection, query or file error.

An existing secret file must be private and valid. The script does not follow symlinks or
hardlinks, does not overwrite files, and does not generate a new secret for an existing account
whose file was lost. Running `provision` again with the same file keeps hash, version and enabled
state, even if the account is disabled.

**Keep the secret file if a command fails or you are not sure it committed.** Retry with the same
file. If the file is lost, use `rotate`.

Moving the secret into a Kubernetes Secret or secret manager is a deployment step. Never commit the
secret file or YAML that contains it.

### Enable the reader login

In `psql -X` with the admin connection:

```sql
SET password_encryption = 'scram-sha-256';
\password kyuubi_auth_reader
ALTER ROLE kyuubi_auth_reader LOGIN;
```

`\password` prompts in the terminal; never write the plaintext into `ALTER ROLE ... PASSWORD`.
Running `init` again does not clear the password or disable `LOGIN`. Check `verify` with a
separate service entry that logs in as `kyuubi_auth_reader`, not only as admin.

## 4. Disable, enable and rotate

`disable` blocks future logins only. It does not close sessions or engines already open:

```bash
python deploy/jdbc-auth/service_accounts.py --apply disable
```

`enable` is a separate step and needs the current secret:

```bash
python deploy/jdbc-auth/service_accounts.py --apply enable \
  --secret-file <secret-dir>/kyuubi-sa-v1.secret
```

`rotate` needs the version from `status` and a new secret file:

```bash
python deploy/jdbc-auth/service_accounts.py status

python deploy/jdbc-auth/service_accounts.py --apply rotate --expected-version 1 \
  --secret-file <secret-dir>/kyuubi-sa-v2.secret
```

There is one current hash: after the commit the old secret stops working. Running the same command
again with the v2 file returns `ROTATION_ALREADY_APPLIED` and does nothing. A wrong version is
rejected. Rotation keeps the enabled/disabled state.

Rotation is not zero-downtime. Plan a maintenance window, update the Secret for the backends and
trusted runners, then roll out and verify. Do not roll back by restoring an old secret file; do a
new controlled rotation instead.

## 5. Query and limits

Print the query as one line, without the license comment:

```bash
python deploy/jdbc-auth/service_accounts.py query
```

Keep the `${user}` and `${password}` placeholders; the JDBC provider binds them. The regex uses
`[$]` instead of a backslash so the Properties loader does not eat characters. The provider only
checks whether a row comes back, so never change the query to `SELECT secret_hash = ...`, which
returns a `false` row.

- bcrypt cost defaults to 12 (10–15 allowed); benchmark it against real login load before
  production. Secrets must be 32–72 bytes of ASCII without whitespace, to avoid bcrypt truncation.
- `pgcrypto` must be in `public`; the script refuses other schemas and does not move a shared
  extension.
- The reader gets no CREATE, DML or metadata access. PostgreSQL may still grant TEMP through
  `PUBLIC`; that is not write access to application tables. Audit any grants added later.
- Setting a role password does not prove passwords are checked if `pg_hba.conf` uses `trust`. Fix
  `pg_hba.conf` before production.
- Configure PostgreSQL statement and parameter logging so bound secrets are not stored.
- Use TLS for PostgreSQL, the Gateway and LDAP in production.
