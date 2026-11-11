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

import org.apache.kyuubi.KyuubiException
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.HA_ADDRESSES
import org.apache.kyuubi.server.engineprofile.S3EngineProfileStore
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf.METADATA_STORE_JDBC_DATABASE_TYPE

/** Validate standalone compute without depending on Notebook/dbt feature flags. */
object ManagedComputeDeploymentValidator {
  import ComputeConf._

  def validate(conf: KyuubiConf): Unit = {
    def requireSetting(valid: Boolean, message: String): Unit = {
      if (!valid) {
        throw new KyuubiException(s"Invalid standalone compute configuration: $message")
      }
    }
    if (conf.get(ENGINE_PROFILE_STORE_CLASS).trim == classOf[S3EngineProfileStore].getName) {
      requireSetting(
        conf.get(ENGINE_PROFILE_STORE_FS_ROOT).exists(_.trim.nonEmpty),
        "Engine Profile store root is required when the S3 store is selected")
    }
    requireSetting(conf.get(HA_ADDRESSES).trim.nonEmpty, "ZooKeeper addresses are required")
    requireSetting(
      conf.get(COMPUTE_LIFECYCLE_RECONCILE_INTERVAL) <
        conf.get(COMPUTE_LIFECYCLE_CLAIM_TTL),
      "reconcile interval must be shorter than claim TTL")
    requireSetting(
      conf.get(COMPUTE_LIFECYCLE_CLEANUP_RETRY_INITIAL_BACKOFF) <=
        conf.get(COMPUTE_LIFECYCLE_CLEANUP_RETRY_MAX_BACKOFF),
      "cleanup backoff bounds are invalid")
    if (conf.get(COMPUTE_MANAGED_ENABLED)) {
      val auth = conf.get(KyuubiConf.AUTHENTICATION_METHOD)
      requireSetting(
        auth.nonEmpty && !auth.exists(value => Set("NONE", "NOSASL").contains(value)),
        "managed compute requires authenticated Gateway frontends, not NONE/NOSASL")
      requireSetting(
        conf.get(COMPUTE_BINDING_TRUSTED_RUNNER_USERS).nonEmpty &&
          conf.get(COMPUTE_BINDING_TRUSTED_RUNNER_USERS)
            .forall(user => user.trim.nonEmpty && user != "anonymous"),
        "managed compute requires explicit non-anonymous trusted runner identities")
      requireSetting(
        conf.get(COMPUTE_BINDING_TTL) > conf.get(COMPUTE_JOB_TIMEOUT),
        "binding TTL must exceed the managed JOB deadline")
      requireSetting(
        conf.get(COMPUTE_ATTACH_RESERVATION_TTL) < conf.get(COMPUTE_BINDING_TTL),
        "attach reservation TTL must be shorter than binding TTL")
      requireSetting(
        conf.get(COMPUTE_JOB_HEARTBEAT_TIMEOUT) < conf.get(COMPUTE_JOB_TIMEOUT),
        "JOB heartbeat timeout must be shorter than JOB deadline")
    }
    // Preserve an old stricter managed HA setting, but do not require a second HA flag.
    val legacyManagedHa = conf.getOption("kyuubi.compute.managed.ha.required")
      .map(COMPUTE_HA_REQUIRED.valueConverter).contains(true)
    if (conf.get(COMPUTE_HA_REQUIRED) ||
      (conf.get(COMPUTE_MANAGED_ENABLED) && legacyManagedHa)) {
      requireSetting(
        Set("MYSQL", "POSTGRESQL").contains(
          conf.get(METADATA_STORE_JDBC_DATABASE_TYPE)),
        "HA compute requires shared MySQL/PostgreSQL; SQLite is only for local tests")
    }
  }
}
