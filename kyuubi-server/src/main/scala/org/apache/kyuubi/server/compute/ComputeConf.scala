/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.kyuubi.server.compute

import org.apache.kyuubi.config.{ConfigEntry, OptionalConfigEntry}
import org.apache.kyuubi.config.KyuubiConf.buildConf
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf.METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT

/** Configuration for standalone compute; independent of Notebook or REST enablement. */
object ComputeConf {

  val COMPUTE_MANAGED_ENABLED: ConfigEntry[Boolean] =
    buildConf("kyuubi.compute.managed.enabled")
      .doc("Enable authenticated managed JOB control APIs and binding-based session attach. " +
        "Requires a trusted runner allowlist; this does not enable a workload scheduler.")
      .version("1.10.3")
      .serverOnly
      .booleanConf
      .createWithDefault(false)

  val COMPUTE_PROFILE_REQUIRED: ConfigEntry[Boolean] =
    buildConf("kyuubi.compute.profile.required")
      .doc("Require an explicit Profile ID for frontend sessions. " +
        "False preserves the legacy no-Profile session path; selected Profiles never fall back.")
      .version("1.10.3")
      .serverOnly
      .booleanConf
      .createWithDefault(false)

  val COMPUTE_HA_REQUIRED: ConfigEntry[Boolean] =
    buildConf("kyuubi.compute.managed.ha.required")
      .withAlternative("kyuubi.compute.ha.required")
      .doc("Require shared MySQL/PostgreSQL metadata when managed JOBs are enabled. " +
        "Defaults to false for compatibility with the integrated Notebook deployment. " +
        "Enable for multi-replica managed deployments; SQLite is only supported with " +
        "a single Gateway. kyuubi.compute.ha.required is accepted as a compatibility alias.")
      .version("1.10.3")
      .serverOnly
      .booleanConf
      .createWithDefault(false)

  val COMPUTE_SCHEMA_INIT: ConfigEntry[Boolean] =
    buildConf("kyuubi.compute.store.schema.init")
      .withAlternative("kyuubi.notebook.store.schema.init")
      .doc("Compatibility override for compute/Profile schema initialization. New deployments " +
        "use kyuubi.metadata.store.jdbc.database.schema.init instead. The former Notebook " +
        "schema-init key is accepted when this override is absent.")
      .version("1.10.3")
      .serverOnly
      .fallbackConf(METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT)

  val ENGINE_PROFILE_STORE_FS_ROOT: OptionalConfigEntry[String] =
    buildConf("kyuubi.engine.profile.store.fs.root")
      .doc("Shared filesystem root for current owner Engine Profile JSON documents. This can be " +
        "an `s3a://` URI for SeaweedFS or another S3-compatible store. Runtime state, DBT run " +
        "pins and Python environment build state remain in the JDBC metadata store.")
      .version("1.10.3")
      .serverOnly
      .stringConf
      .createOptional

  val ENGINE_PROFILE_STORE_CLASS: ConfigEntry[String] =
    buildConf("kyuubi.engine.profile.store.class")
      .doc("Authoritative Engine Profile configuration store. Defaults to JDBC using " +
        "kyuubi.metadata.store.jdbc.*. Select S3EngineProfileStore explicitly to use owner " +
        "documents under kyuubi.engine.profile.store.fs.root. Storage errors never fall back.")
      .version("1.10.3")
      .serverOnly
      .stringConf
      .createWithDefault("org.apache.kyuubi.server.engineprofile.JDBCEngineProfileStore")

  val ENGINE_PROFILE_STORE_ZK_LOCK_TIMEOUT: ConfigEntry[Long] =
    buildConf("kyuubi.engine.profile.store.zk.lock.timeout")
      .doc("Maximum time to acquire the per-owner ZooKeeper mutex before an Engine Profile " +
        "mutation or allocation fails, for both JDBC and S3 stores.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(30))

  val ENGINE_PROFILE_STORE_FS_PROBE_ENABLED: ConfigEntry[Boolean] =
    buildConf("kyuubi.engine.profile.store.fs.probe.enabled")
      .doc("Whether startup verifies read, create, list and delete access to the Engine Profile " +
        "filesystem root. Enable this for S3A/SeaweedFS deployments so a missing Hadoop AWS " +
        "connector, credential or bucket permission fails before a profile is accepted.")
      .version("1.10.3")
      .serverOnly
      .booleanConf
      .createWithDefault(true)

  val COMPUTE_ALLOCATION_ZK_LOCK_TIMEOUT: ConfigEntry[Long] =
    buildConf("kyuubi.compute.allocation.zk.lock.timeout")
      .doc("Maximum time to acquire the global JOB allocation reservation lock in ZooKeeper. " +
        "The lock serializes quota checks and durable reservation across Kyuubi replicas.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(30))

  val COMPUTE_JOB_MAX_CONCURRENT_PER_USER: ConfigEntry[Int] =
    buildConf("kyuubi.compute.job.max.concurrent.per-user")
      .doc("Maximum number of open dedicated JOB allocations for one effective user.")
      .version("1.10.3")
      .serverOnly
      .intConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(2)

  val COMPUTE_JOB_MAX_CONCURRENT_GLOBAL: ConfigEntry[Int] =
    buildConf("kyuubi.compute.job.max.concurrent.global")
      .doc("Maximum number of open dedicated JOB allocations across the deployment.")
      .version("1.10.3")
      .serverOnly
      .intConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(10)

  val COMPUTE_BINDING_TRUSTED_RUNNER_USERS: ConfigEntry[Set[String]] =
    buildConf("kyuubi.compute.binding.trusted.runner.users")
      .doc("Authenticated service identities allowed to attach managed JOB sessions. " +
        "An empty set disables managed binding issuance and attach.")
      .version("1.10.3")
      .serverOnly
      .stringConf
      .toSet()
      .createWithDefault(Set.empty)

  val COMPUTE_BINDING_TTL: ConfigEntry[Long] =
    buildConf("kyuubi.compute.binding.ttl")
      .doc("Lifetime of a scoped managed-runner credential. It must exceed the configured " +
        "managed runner timeout; completion and cancellation revoke it immediately.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(65))

  val COMPUTE_ATTACH_RESERVATION_TTL: ConfigEntry[Long] =
    buildConf("kyuubi.compute.attach.reservation.ttl")
      .doc("Maximum time between authorizing a managed attach and confirming OpenSession.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(2))

  val COMPUTE_LIFECYCLE_RECONCILE_INTERVAL: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.reconcile.interval")
      .doc("Interval between durable compute lifecycle reconciliation passes.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(5))

  val COMPUTE_LIFECYCLE_CLAIM_TTL: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.claim.ttl")
      .doc("Lease held by one Kyuubi replica while reconciling a compute allocation. " +
        "An expired lease may be taken over by another replica.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(30))

  val COMPUTE_LIFECYCLE_BATCH_SIZE: ConfigEntry[Int] =
    buildConf("kyuubi.compute.lifecycle.batch.size")
      .doc("Maximum number of newly claimable compute allocations handled in one pass.")
      .version("1.10.3")
      .serverOnly
      .intConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(100)

  val COMPUTE_LIFECYCLE_LATE_LAUNCH_GRACE: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.late-launch.grace")
      .doc("Minimum time a releasing allocation without an engine reference remains visible. " +
        "This fences an OpenSession that was already in flight when cancellation won.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(2))

  val COMPUTE_LIFECYCLE_CLEANUP_RETRY_INITIAL_BACKOFF: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.cleanup.retry.initial-backoff")
      .doc("Initial delay before retrying a failed compute cleanup. Retry is idempotent and " +
        "never re-runs the workload.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(1))

  val COMPUTE_LIFECYCLE_CLEANUP_RETRY_MAX_BACKOFF: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.cleanup.retry.max-backoff")
      .doc("Maximum delay between failed compute cleanup attempts.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(1))

  val COMPUTE_LIFECYCLE_CLEANUP_DEADLINE: ConfigEntry[Long] =
    buildConf("kyuubi.compute.lifecycle.cleanup.deadline")
      .doc("Operational deadline after cleanup is requested. Passing this deadline does not " +
        "delete metadata or stop retries; status and logs mark the cleanup overdue.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(5))

  val COMPUTE_ENGINE_REGISTRATION_TIMEOUT: ConfigEntry[Long] =
    buildConf("kyuubi.compute.engine.registration.timeout")
      .doc("Maximum time a STARTING allocation may remain without a discoverable engine. " +
        "Expiration creates cleanup intent; it never marks the allocation released directly.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.SECONDS.toMillis(60))

  val COMPUTE_JOB_TIMEOUT: ConfigEntry[Long] =
    buildConf("kyuubi.compute.job.timeout")
      .doc("Server-owned wall-clock deadline for a managed JOB allocation.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.HOURS.toMillis(1))

  val COMPUTE_JOB_HEARTBEAT_TIMEOUT: ConfigEntry[Long] =
    buildConf("kyuubi.compute.job.heartbeat.timeout")
      .doc("Maximum silence from a managed JOB attempt before cleanup is requested. " +
        "This timeout is independent of client session and engine idle timeouts.")
      .version("1.10.3")
      .serverOnly
      .timeConf
      .checkValue(_ > 0, "must be positive")
      .createWithDefault(java.util.concurrent.TimeUnit.MINUTES.toMillis(2))

}
