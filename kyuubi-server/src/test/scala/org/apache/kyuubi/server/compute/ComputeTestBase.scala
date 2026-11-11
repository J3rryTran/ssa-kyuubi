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

import java.nio.file.Files
import java.util.UUID

import scala.collection.JavaConverters._

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.{HA_ADDRESSES, HA_NAMESPACE}
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf._
import org.apache.kyuubi.zookeeper.{EmbeddedZookeeper, ZookeeperConf}

/** Real SQLite/ZooKeeper services without NotebookManager, documents, REST, or Spark. */
trait ComputeTestBase extends KyuubiFunSuite {
  protected var manager: ComputeManager = _
  protected var conf: KyuubiConf = _
  private var zkServer: EmbeddedZookeeper = _

  protected val alice = EngineProfilePrincipal("alice", admin = false)
  protected val bob = EngineProfilePrincipal("bob", admin = false)

  override def beforeAll(): Unit = {
    super.beforeAll()
    zkServer = new EmbeddedZookeeper()
    zkServer.initialize(new KyuubiConf(false).set(ZookeeperConf.ZK_CLIENT_PORT, 0))
    zkServer.start()
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    val database = Files.createTempDirectory("standalone-compute-db").resolve("compute.db")
    conf = new KyuubiConf(false)
      .set(METADATA_STORE_JDBC_DATABASE_TYPE, "SQLITE")
      .set(METADATA_STORE_JDBC_URL, s"jdbc:sqlite:${database.toAbsolutePath}")
      .set(METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT, false)
      .set(HA_ADDRESSES, zkServer.getConnectString)
      .set(HA_NAMESPACE, s"standalone-test-${UUID.randomUUID()}")
      .set(ComputeConf.COMPUTE_SCHEMA_INIT, true)
      .set(ComputeConf.COMPUTE_HA_REQUIRED, false)
      .set(ComputeConf.COMPUTE_BINDING_TRUSTED_RUNNER_USERS, Set("dbt-runner", "notebook-runner"))
    configureTest(conf)
    manager = new ComputeManager(() =>
      throw new IllegalStateException("A compute-only test must not launch Spark"))
    // Individual tests drive reconciliation; no background thread races their fake clock.
    manager.initialize(conf)
  }

  protected def configureTest(settings: KyuubiConf): Unit = {}

  override def afterEach(): Unit = {
    try {
      if (manager != null) {
        manager.stop()
        manager = null
      }
    } finally {
      super.afterEach()
    }
  }

  override def afterAll(): Unit = {
    try {
      if (zkServer != null) {
        zkServer.stop()
      }
    } finally {
      super.afterAll()
    }
  }

  protected def request(
      name: String,
      config: Map[String, String] = Map("spark.driver.memory" -> "2g"))
      : UpsertEngineProfileRequest = {
    val value = new UpsertEngineProfileRequest
    value.setName(name)
    value.setSparkConfig(config.asJava)
    value
  }

  protected def createProfile(
      prefix: String,
      owner: EngineProfilePrincipal = alice): EngineProfile =
    manager.engineProfiles.create(owner, request(s"$prefix-${UUID.randomUUID().toString.take(8)}"))

  protected def interceptCompute(code: ComputeErrorCode.Value)(body: => Any): ComputeException = {
    val error = intercept[ComputeException](body)
    assert(error.code === code)
    error
  }
}
