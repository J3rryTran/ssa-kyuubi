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

# Engine Profiles and Managed Compute

This fork adds two REST APIs that let an external client (the standalone Notebook backend, dbt, a
scheduler) choose and control Spark engines:

- **Engine profiles** (`/api/v1/engine-profiles`): a user saves named Spark resource settings and
  opens sessions on an engine started from them. Interactive use.
- **Managed compute** (`/api/v1/compute/jobs`): a trusted service account reserves a dedicated
  engine for one job run, attaches sessions to it with a short-lived binding, and reports the
  outcome. Off by default.

Code: `kyuubi-server/.../server/engineprofile` and `kyuubi-server/.../server/compute`.
Notebook and the SQL Editor no longer run inside the Kyuubi server; they call these APIs.

## 1. How a profile maps to an engine

Each profile gets its own `USER` share-level subdomain, so every profile is a separate Spark engine:

| Kind | Subdomain | Engine identity |
|---|---|---|
| Profile | `ep-<first 24 chars of profileId without dashes>` | `<namespace>\|<user>\|USER\|SPARK_SQL\|<subdomain>` |
| Managed job | `job-<first 24 chars of allocationId without dashes>` | same form |

Two users with profiles of the same name still get two engines, because the user is part of the
identity. The server sets `kyuubi.engine.share.level.subdomain` itself; clients cannot set it.

The built-in profile `default` is read-only. It uses the server's Spark defaults.

## 2. Engine profile API

All calls need an authenticated user. A user sees and changes only their own profiles; an
administrator can read or operate on a known profile ID. Responses carry `Cache-Control: no-store`.

| Method and path | Purpose |
|---|---|
| `GET /api/v1/engine-profiles` | List the caller's profiles |
| `GET /api/v1/engine-profiles/default/config` | Read the built-in default profile and the acceleration options |
| `GET /api/v1/engine-profiles/{profileId}` | Read one profile. The `ETag` header is its token |
| `POST /api/v1/engine-profiles` | Create a profile (`201`) |
| `PATCH /api/v1/engine-profiles/{profileId}` | Update. Needs `If-Match: "<token>"` |
| `DELETE /api/v1/engine-profiles/{profileId}` | Delete (`204`). Needs `If-Match: "<token>"` |
| `GET /api/v1/engine-profiles/{profileId}/engine` | Status of the profile's engine |
| `POST /api/v1/engine-profiles/{profileId}:start` | Start the engine (`202`) |
| `POST /api/v1/engine-profiles/{profileId}:stop` | Stop it (`202`). Body: `{"allocationId": "<current id>"}` |

`If-Match` is the optimistic lock. A missing header returns `428`; a token that no longer matches
returns `412`, and the client must `GET` the profile again before saving.

### Request body

Only these fields are accepted. Any other field is rejected.

```json
{
  "name": "heavy-etl",
  "sparkConfig": {
    "spark.driver.memory": "4g",
    "spark.executor.memory": "8g",
    "spark.executor.cores": "2",
    "spark.dynamicAllocation.enabled": "true",
    "spark.dynamicAllocation.maxExecutors": "6"
  },
  "notebookRuntimeIdleTimeout": "PT30M",
  "engineIdleTimeout": "PT1H",
  "acceleration": "NONE",
  "nativeMemoryPerExecutor": "<size>"
}
```

On `PATCH`, an omitted field keeps its value.

### Validation rules

| Field | Rule |
|---|---|
| `name` | Kubernetes DNS label: `^[a-z0-9]([a-z0-9-]*[a-z0-9])?$`, at most 63 characters, unique per owner |
| `sparkConfig` keys | Only `spark.driver.memory`, `spark.executor.memory`, `spark.driver.cores`, `spark.executor.cores`, `spark.executor.instances`, `spark.dynamicAllocation.enabled`, `spark.dynamicAllocation.{min,initial,max}Executors` |
| Memory values | Spark size string: digits followed by `k`, `m`, `g`, `t`, `p` or `kb`…`pb`, for example `512m`, `4g` |
| Core and executor counts | Positive integer |
| `spark.dynamicAllocation.enabled` | `true` or `false` |
| Dynamic allocation bounds | `minExecutors <= initialExecutors <= maxExecutors` |
| Timeouts | ISO-8601 duration between `PT5M` and `PT24H`. Empty or `inherit` uses the server value |
| `acceleration` | `NONE` or `GLUTEN_VELOX`. Must not be `null`; omit it to keep the value |

`GLUTEN_VELOX` launches the engine with the Gluten plugin and columnar shuffle; the Spark image must
contain the Gluten bundle (see [Spark image](../spark-image-python.md)).

## 3. Opening a session on a profile

Pass the profile in the session configuration, through Thrift or REST:

| Key | Meaning |
|---|---|
| `kyuubi.engine.profile.id` | Profile to use |
| `kyuubi.engine.profile.expected.token` | Optional. Rejects the session if the profile changed since the client read it |

A selected profile never falls back to the default engine: if the profile is unavailable, the
session fails. With `kyuubi.compute.profile.required=true`, sessions without a profile are
rejected.

Clients cannot override what the profile or the server owns. In a profile session these keys are
rejected (after the JDBC `set:system:` style prefixes are stripped):

- `spark.*` except `spark.sql.*`, and static SQL keys;
- `kyuubi.engine.*` (including the subdomain), `kyuubi.engineenv.*`, `kyuubi.session.engine.*`;
- `kyuubi.compute.*`, `kyuubi.internal.*`, `kyuubi.authentication.*`, `kyuubi.backend.*`,
  `kyuubi.frontend.*`;
- `kyuubi.session.idle.timeout`, `kyuubi.operation.idle.timeout`, `env:*`.

Exceptions: the two keys above and `kyuubi.session.engine.launch.async` (`true`/`false`).

## 4. Managed compute API

For job runs started by a trusted service, not by an end user. Requirements:

- `kyuubi.compute.managed.enabled=true`.
- Authentication is enabled on the Gateway.
- The caller's real (authenticated) user is in `kyuubi.compute.binding.trusted.runner.users`.
- The job runs as the end user given in `X-Kyuubi-Proxy-User`, checked against the Hadoop proxy-user
  rules. See [JDBC service account](../../charts/kyuubi/JDBC_SERVICE_ACCOUNT.md).

| Method and path | Purpose |
|---|---|
| `POST /api/v1/compute/jobs` | Reserve a dedicated engine (`201`) |
| `GET /api/v1/compute/jobs/{allocationId}` | Allocation status |
| `POST /api/v1/compute/jobs/{allocationId}/bindings` | Issue a binding to attach sessions (`201`) |
| `POST /api/v1/compute/jobs/{allocationId}:heartbeat` | Keep the job alive |
| `POST /api/v1/compute/jobs/{allocationId}:complete` | Finish. Body: `{"outcome": "SUCCEEDED"}`; outcome is `SUCCEEDED`, `FAILED` or `CANCELED` (`202`) |
| `POST /api/v1/compute/jobs/{allocationId}:cancel` | Cancel (`202`) |

Reserve body (all fields required, each a non-empty string of at most 128 characters):

```json
{
  "profileId": "<profile id>",
  "runId": "<run id>",
  "attemptId": "<attempt id>",
  "workloadType": "NOTEBOOK",
  "triggerType": "SCHEDULE"
}
```

`workloadType` is `NOTEBOOK`, `DBT` or `SQL`; `triggerType` is `MANUAL`, `SCHEDULE` or `API`.
The other POST calls take an empty body.

To attach, the runner opens a session with `kyuubi.compute.binding.id` and
`kyuubi.compute.binding.token` from the binding response. The token is a secret: keep it out of
logs. Completion and cancellation revoke it immediately; otherwise it expires after
`kyuubi.compute.binding.ttl`.

Allocation states: `RESERVED` → `STARTING` → `ACTIVE` → `RELEASING` → `RELEASED`. `RESERVED` may
go straight to `ACTIVE`, and any open state may go to `RELEASING`. Every allocation ends in
`RELEASED`. Once a job has an outcome, no new session can attach to it. A background
reconciler on each replica moves allocations forward, cleans up engines and retries failed cleanup.

## 5. Storage

| Data | Where |
|---|---|
| Profiles | Default: table `notebook_engine_profile_v2` in the JDBC metadata store, created by the server. Or JSON documents under `kyuubi.engine.profile.store.fs.root` with `S3EngineProfileStore` |
| Allocations, bindings, attach reservations | Tables `compute_allocation`, `compute_binding`, `compute_attach_reservation` in the JDBC metadata store. DDL in `kyuubi-server/src/main/resources/sql/compute/{sqlite,mysql,postgresql}` |

Schemas are created when `kyuubi.metadata.store.jdbc.database.schema.init` is true (override:
`kyuubi.compute.store.schema.init`). SQLite only works with a single Gateway; use MySQL or
PostgreSQL with several replicas and set `kyuubi.compute.managed.ha.required=true`.

Profile changes and job reservations take ZooKeeper locks, so `kyuubi.ha.addresses` must be set.

## 6. Configuration

All keys are server-only and live in `ComputeConf.scala`. They are not listed in
`docs/configuration/settings.md`.

### Profiles

| Key | Default | Meaning |
|---|---|---|
| `kyuubi.compute.profile.required` | `false` | Reject sessions without `kyuubi.engine.profile.id` |
| `kyuubi.engine.profile.store.class` | `org.apache.kyuubi.server.engineprofile.JDBCEngineProfileStore` | Profile store. Use `org.apache.kyuubi.server.engineprofile.S3EngineProfileStore` for S3 |
| `kyuubi.engine.profile.store.fs.root` | none | Root for the S3 store, for example `s3a://<bucket>/<path>` |
| `kyuubi.engine.profile.store.fs.probe.enabled` | `true` | Check read/create/list/delete access to the S3 root at startup |
| `kyuubi.engine.profile.store.zk.lock.timeout` | `PT30S` | Wait for the per-owner ZooKeeper lock |
| `kyuubi.compute.store.schema.init` | falls back to `kyuubi.metadata.store.jdbc.database.schema.init` | Create compute and profile tables |

### Managed jobs

| Key | Default | Meaning |
|---|---|---|
| `kyuubi.compute.managed.enabled` | `false` | Enable `/api/v1/compute/jobs` and binding attach |
| `kyuubi.compute.binding.trusted.runner.users` | empty | Service users allowed to run jobs. Empty disables bindings |
| `kyuubi.compute.managed.ha.required` | `false` | Require MySQL/PostgreSQL metadata |
| `kyuubi.compute.job.max.concurrent.per-user` | `2` | Open job allocations per user |
| `kyuubi.compute.job.max.concurrent.global` | `10` | Open job allocations in total |
| `kyuubi.compute.job.timeout` | `PT1H` | Wall-clock limit of a job |
| `kyuubi.compute.job.heartbeat.timeout` | `PT2M` | Cleanup starts after this long without a heartbeat |
| `kyuubi.compute.binding.ttl` | `PT65M` | Binding lifetime. Must exceed the runner's own timeout |
| `kyuubi.compute.attach.reservation.ttl` | `PT2M` | Time between authorizing an attach and opening the session |
| `kyuubi.compute.allocation.zk.lock.timeout` | `PT30S` | Wait for the global reservation lock |
| `kyuubi.compute.engine.registration.timeout` | `PT60S` | A starting engine that does not register in time is cleaned up |

### Lifecycle reconciler

| Key | Default |
|---|---|
| `kyuubi.compute.lifecycle.reconcile.interval` | `PT5S` |
| `kyuubi.compute.lifecycle.claim.ttl` | `PT30S` |
| `kyuubi.compute.lifecycle.batch.size` | `100` |
| `kyuubi.compute.lifecycle.late-launch.grace` | `PT2M` |
| `kyuubi.compute.lifecycle.cleanup.retry.initial-backoff` | `PT1S` |
| `kyuubi.compute.lifecycle.cleanup.retry.max-backoff` | `PT1M` |
| `kyuubi.compute.lifecycle.cleanup.deadline` | `PT5M` (marks cleanup overdue; does not stop retries) |

### Native memory policy (`engine-profile-runtime.json`)

Optional. The server reads `engine-profile-runtime.json` from the Kyuubi conf directory (at most
16 KiB). Without it, built-in defaults apply. Only the `resourcePolicy` object is read:

```json
{
  "resourcePolicy": {
    "nativeMemoryDefault": "<size>",
    "nativeMemoryOptions": ["<size>", "<size>"],
    "driverOverheadMiB": 1024,
    "executorOverheadMiB": 1024
  }
}
```

`nativeMemoryOptions` holds at most 32 entries. The older `maxDriverMiB`, `maxExecutorMiB` and
`maxEngineMiB` are accepted but ignored; Kubernetes quotas limit resources.

## 7. Helm

```yaml
managedCompute:
  enabled: true
  trustedRunnerUsers: [kyuubi-sa]
  jobTimeout: PT1H
  jobHeartbeatTimeout: PT2M
  bindingTtl: PT65M
  attachReservationTtl: PT3M
```

With `enabled: true` the chart renders `kyuubi.compute.managed.enabled=true`,
`kyuubi.compute.managed.ha.required=true` and the values above. The chart refuses to render if
`trustedRunnerUsers` does not contain `kyuubi-sa`. Profile store keys go in
`kyuubiConf.kyuubiDefaults`.
