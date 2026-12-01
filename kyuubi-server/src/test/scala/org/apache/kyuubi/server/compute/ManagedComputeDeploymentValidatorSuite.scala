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

import org.apache.kyuubi.{KyuubiException, KyuubiFunSuite}
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.HA_ADDRESSES
import org.apache.kyuubi.server.compute.ComputeConf._
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf.METADATA_STORE_JDBC_DATABASE_TYPE

/** Configuration-only tests: no database, ZooKeeper server, or Spark process is needed. */
class ManagedComputeDeploymentValidatorSuite extends KyuubiFunSuite {

  private val legacyHaKey = "kyuubi.compute.managed.ha.required"
  private val standaloneHaAlias = "kyuubi.compute.ha.required"

  private def settings(): KyuubiConf =
    new KyuubiConf(false).set(HA_ADDRESSES, "127.0.0.1:2181")

  private def managedSettings(): KyuubiConf = settings()
    .set(COMPUTE_MANAGED_ENABLED, true)
    .set(KyuubiConf.AUTHENTICATION_METHOD, Seq("LDAP"))
    .set(COMPUTE_BINDING_TRUSTED_RUNNER_USERS, Set("dbt-runner"))

  test("interactive SQLite starts without either HA configuration key") {
    val conf = settings()
    assert(conf.get(COMPUTE_HA_REQUIRED) === false)
    assert(conf.get(METADATA_STORE_JDBC_DATABASE_TYPE) === "SQLITE")
    assert(conf.getOption(legacyHaKey).isEmpty)
    assert(conf.getOption(standaloneHaAlias).isEmpty)
    ManagedComputeDeploymentValidator.validate(conf)
  }

  test("managed SQLite retains the legacy default with HA not requested") {
    ManagedComputeDeploymentValidator.validate(managedSettings())
  }

  Seq(legacyHaKey, standaloneHaAlias).foreach { key =>
    test(s"$key is scoped to managed JOBs and does not block interactive SQLite") {
      val conf = settings().set(key, "true")
      assert(conf.get(COMPUTE_HA_REQUIRED))
      ManagedComputeDeploymentValidator.validate(conf)
    }

    test(s"$key rejects SQLite when managed HA is explicitly requested") {
      val conf = managedSettings().set(key, "true")
      val error = intercept[KyuubiException] {
        ManagedComputeDeploymentValidator.validate(conf)
      }
      assert(error.getMessage.contains("managed HA jobs require shared MySQL/PostgreSQL"))
    }

    test(s"$key accepts shared database types for managed HA") {
      Seq("MYSQL", "POSTGRESQL").foreach { databaseType =>
        val conf = managedSettings()
          .set(key, "true")
          .set(METADATA_STORE_JDBC_DATABASE_TYPE, databaseType)
        ManagedComputeDeploymentValidator.validate(conf)
      }
    }

    test(s"$key accepts an explicit false value for single-Gateway managed tests") {
      val conf = managedSettings().set(key, "false")
      assert(!conf.get(COMPUTE_HA_REQUIRED))
      ManagedComputeDeploymentValidator.validate(conf)
    }
  }

  test("the legacy canonical key takes precedence over the standalone alias") {
    val conf = managedSettings()
      .set(legacyHaKey, "false")
      .set(standaloneHaAlias, "true")
    assert(!conf.get(COMPUTE_HA_REQUIRED))
    ManagedComputeDeploymentValidator.validate(conf)

    conf.set(legacyHaKey, "true").set(standaloneHaAlias, "false")
    assert(conf.get(COMPUTE_HA_REQUIRED))
    intercept[KyuubiException] {
      ManagedComputeDeploymentValidator.validate(conf)
    }
  }

  test("allowing SQLite never bypasses managed authentication or runner validation") {
    val anonymous = managedSettings()
      .set(KyuubiConf.AUTHENTICATION_METHOD, Seq("NONE"))
    intercept[KyuubiException] {
      ManagedComputeDeploymentValidator.validate(anonymous)
    }
    val noRunner = managedSettings()
      .set(COMPUTE_BINDING_TRUSTED_RUNNER_USERS, Set.empty[String])
    intercept[KyuubiException] {
      ManagedComputeDeploymentValidator.validate(noRunner)
    }
  }
}
