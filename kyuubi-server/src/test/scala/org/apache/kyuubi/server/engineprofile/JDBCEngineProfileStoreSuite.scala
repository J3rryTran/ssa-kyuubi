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

package org.apache.kyuubi.server.engineprofile

import java.sql.DriverManager
import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}

import org.apache.kyuubi.KyuubiException
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.{ComputeConf, ComputeTestBase, ManagedComputeDeploymentValidator}
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf._
import org.apache.kyuubi.util.JdbcUtils

class JDBCEngineProfileStoreSuite extends ComputeTestBase {
  import ComputeConf._

  private def peer(): JDBCEngineProfileStore = {
    val result = new JDBCEngineProfileStore(conf)
    try {
      result.initialize()
      result
    } catch {
      case error: Throwable =>
        result.close()
        throw error
    }
  }

  test("JDBC is the default without an S3 root and survives another store instance") {
    assert(conf.get(ENGINE_PROFILE_STORE_FS_ROOT).isEmpty)
    ManagedComputeDeploymentValidator.validate(conf)
    val created = createProfile("jdbc")
    val first = peer()
    try {
      assert(first.getOwned(created.profileId, "alice").contains(created))
      assert(first.getOwned(created.profileId, "bob").isEmpty)
      assert(first.list("bob").isEmpty)
      assert(first.list("Alice").isEmpty)
    } finally first.close()
    val reopened = peer()
    try assert(reopened.getById(created.profileId).contains(created))
    finally reopened.close()
  }

  test("store choice is explicit and errors never switch storage") {
    val settings = conf.clone.set(ENGINE_PROFILE_STORE_FS_ROOT, "s3a://unused/profiles")
    val jdbc = EngineProfileStore.create(settings)
    try assert(jdbc.isInstanceOf[JDBCEngineProfileStore])
    finally jdbc.close()

    settings.set(ENGINE_PROFILE_STORE_CLASS, classOf[S3EngineProfileStore].getName)
      .unset(ENGINE_PROFILE_STORE_FS_ROOT)
    intercept[KyuubiException] {
      EngineProfileStore.create(settings)
    }
    intercept[KyuubiException] {
      ManagedComputeDeploymentValidator.validate(settings)
    }
    settings.set(ENGINE_PROFILE_STORE_CLASS, "not-a-store")
    intercept[IllegalArgumentException] {
      EngineProfileStore.create(settings)
    }
  }

  test("owner name uniqueness, immutable identity and stale CAS are enforced") {
    val created = createProfile("cas")
    val store = peer()
    try {
      val renamed = store.update(created.copy(name = "renamed"), created.version).get
      assert(renamed.version === 2L)
      assert(renamed.subdomain === created.subdomain)
      assert(store.update(created, created.version).isEmpty)
      assert(!store.delete(created.profileId, "bob", renamed.version))
      assert(!store.delete(created.profileId, "alice", created.version))
      assert(store.update(renamed.copy(subdomain = "forged"), renamed.version).isEmpty)
      assert(store.update(renamed.copy(createdAt = 0L), renamed.version).isEmpty)
      intercept[java.sql.SQLException] {
        store.create(created.copy(
          profileId = "duplicate",
          subdomain = "ep-duplicate",
          name = renamed.name))
      }
      val bobProfile = store.create(created.copy(
        profileId = "bob-profile",
        subdomain = "ep-bob",
        owner = "bob",
        name = renamed.name))
      assert(bobProfile.owner === "bob")
      assert(store.delete(created.profileId, "alice", renamed.version))
      assert(store.getById(created.profileId).isEmpty)
      assert(store.getOwned(bobProfile.profileId, "bob").nonEmpty)
    } finally store.close()
  }

  test("owner mutex is reentrant for guards followed by a store mutation") {
    val created = createProfile("nested")
    val store = peer()
    try {
      store.withOwnerLock("alice") {
        val updated = store.update(created.copy(name = "nested-updated"), created.version).get
        assert(updated.version === 2L)
      }
    } finally store.close()
  }

  test("two clients racing one expected version commit exactly once") {
    val created = createProfile("race")
    val first = peer()
    val second = peer()
    val executor = Executors.newFixedThreadPool(2)
    val ready = new CountDownLatch(2)
    val start = new CountDownLatch(1)
    try {
      val calls = Seq(first -> "winner-a", second -> "winner-b").map { case (store, name) =>
        executor.submit(new Callable[Option[EngineProfile]] {
          override def call(): Option[EngineProfile] = {
            ready.countDown()
            assert(start.await(10, TimeUnit.SECONDS))
            store.update(created.copy(name = name), created.version)
          }
        })
      }
      assert(ready.await(10, TimeUnit.SECONDS))
      start.countDown()
      val results = calls.map(_.get(30, TimeUnit.SECONDS))
      assert(results.count(_.nonEmpty) === 1)
      assert(first.getById(created.profileId).get.version === 2L)
    } finally {
      start.countDown()
      executor.shutdownNow()
      executor.awaitTermination(5, TimeUnit.SECONDS)
      first.close()
      second.close()
    }
  }

  test("legacy v2 rows remain readable and revision history is never modified") {
    val connection = DriverManager.getConnection(conf.get(METADATA_STORE_JDBC_URL))
    JdbcUtils.withCloseable(connection) { conn =>
      JdbcUtils.withCloseable(conn.createStatement()) { statement =>
        statement.execute(
          "CREATE TABLE notebook_engine_profile_revision(profile_id VARCHAR(64), revision BIGINT)")
        statement.execute(
          "INSERT INTO notebook_engine_profile_revision VALUES('legacy-profile', 7)")
        statement.execute(
          """INSERT INTO notebook_engine_profile_v2(
            | profile_id, owner, name, subdomain, spark_config, revision, created_at, updated_at)
            | VALUES('legacy-profile', 'alice', 'legacy', 'ep-legacy-r7',
            | '{"spark.driver.memory":"2g"}', 7, 1, 1)""".stripMargin)
      }
    }
    val store = peer()
    try {
      val legacy = store.getOwned("legacy-profile", "alice").get
      assert(legacy.version === 7L)
      val updated = store.update(legacy.copy(name = "legacy-updated"), legacy.version).get
      assert(updated.version === 8L)
      assert(updated.subdomain === legacy.subdomain)
      assert(store.delete(updated.profileId, "alice", updated.version))
      JdbcUtils.withCloseable(DriverManager.getConnection(conf.get(METADATA_STORE_JDBC_URL))) {
        conn =>
          JdbcUtils.withCloseable(conn.createStatement()) { statement =>
            JdbcUtils.withCloseable(statement.executeQuery(
              "SELECT revision FROM notebook_engine_profile_revision")) { rows =>
              assert(rows.next())
              assert(rows.getLong(1) === 7L)
              assert(!rows.next())
            }
          }
      }
    } finally store.close()
  }

  test("schema init inherits metadata settings while retaining explicit legacy overrides") {
    val settings = new KyuubiConf(false).set(METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT, false)
    assert(!settings.get(COMPUTE_SCHEMA_INIT))
    settings.set(METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT, true)
    assert(settings.get(COMPUTE_SCHEMA_INIT))
    settings.set("kyuubi.notebook.store.schema.init", "false")
    assert(!settings.get(COMPUTE_SCHEMA_INIT))
    settings.set(COMPUTE_SCHEMA_INIT, true)
    assert(settings.get(COMPUTE_SCHEMA_INIT))
  }

  test("schema init adds optional columns to an existing v2 table without rewriting its row") {
    val database =
      java.nio.file.Files.createTempDirectory("jdbc-profile-upgrade").resolve("test.db")
    val settings = conf.clone
      .set(METADATA_STORE_JDBC_URL, s"jdbc:sqlite:${database.toAbsolutePath}")
    JdbcUtils.withCloseable(DriverManager.getConnection(settings.get(METADATA_STORE_JDBC_URL))) {
      conn =>
        JdbcUtils.withCloseable(conn.createStatement()) { statement =>
          statement.execute(
            """CREATE TABLE notebook_engine_profile_v2(
              | profile_id VARCHAR(64) PRIMARY KEY, owner VARCHAR(255), name VARCHAR(128),
              | subdomain VARCHAR(128), spark_config TEXT, revision BIGINT,
              | created_at BIGINT, updated_at BIGINT)""".stripMargin)
          statement.execute(
            """INSERT INTO notebook_engine_profile_v2 VALUES(
              | 'old-profile', 'alice', 'old', 'ep-old', '{}', 3, 1, 1)""".stripMargin)
        }
    }
    val store = new JDBCEngineProfileStore(settings)
    try {
      store.initialize()
      val existing = store.getOwned("old-profile", "alice").get
      assert(existing.version === 3L)
      assert(existing.subdomain === "ep-old")
      assert(existing.notebookRuntimeIdleTimeout.isEmpty)
      assert(existing.engineIdleTimeout.isEmpty)
      assert(existing.pythonEnvironmentRevisionId.isEmpty)
      assert(existing.acceleration === EngineProfileAcceleration.NONE)
      assert(existing.nativeMemoryPerExecutor.isEmpty)
      val updated = store.update(
        existing.copy(
          notebookRuntimeIdleTimeout = Some("PT10M"),
          engineIdleTimeout = Some("PT15M")),
        3L).get
      assert(store.getById(existing.profileId).contains(updated))
    } finally store.close()
  }

  test("schema-init false fails closed rather than creating missing Profile tables") {
    val database = java.nio.file.Files.createTempDirectory("jdbc-profile-no-init")
      .resolve("test.db")
    val settings = conf.clone
      .set(METADATA_STORE_JDBC_URL, s"jdbc:sqlite:${database.toAbsolutePath}")
      .set(COMPUTE_SCHEMA_INIT, false)
    val store = new JDBCEngineProfileStore(settings)
    try {
      intercept[java.sql.SQLException] {
        store.initialize()
      }
      JdbcUtils.withCloseable(DriverManager.getConnection(settings.get(METADATA_STORE_JDBC_URL))) {
        conn =>
          JdbcUtils.withCloseable(conn.createStatement()) { statement =>
            JdbcUtils.withCloseable(statement.executeQuery(
              "SELECT name FROM sqlite_master WHERE name = 'notebook_engine_profile_v2'")) { rows =>
              assert(!rows.next())
            }
          }
      }
    } finally store.close()
  }

  test("native fields survive JDBC reopen, stale CAS and transition back to NONE") {
    val first = createProfile("native-roundtrip")
    val store = peer()
    try {
      val native = store.update(
        first.copy(
          acceleration = EngineProfileAcceleration.GLUTEN_VELOX,
          nativeMemoryPerExecutor = Some("2g")),
        first.version).get
      val reopened = peer()
      try assert(reopened.getById(first.profileId).contains(native))
      finally reopened.close()
      assert(store.update(first, first.version).isEmpty)
      val off = store.update(
        native.copy(acceleration = EngineProfileAcceleration.NONE, nativeMemoryPerExecutor = None),
        native.version).get
      assert(store.getById(first.profileId).contains(off))
    } finally store.close()
  }

  test("legacy schema with init disabled supports OFF CRUD without silently dropping ON") {
    val database = java.nio.file.Files.createTempDirectory("profile-native-no-init")
      .resolve("test.db")
    val settings = conf.clone.set(METADATA_STORE_JDBC_URL, s"jdbc:sqlite:$database")
      .set(COMPUTE_SCHEMA_INIT, false)
    JdbcUtils.withCloseable(DriverManager.getConnection(settings.get(METADATA_STORE_JDBC_URL))) {
      connection =>
        JdbcUtils.withCloseable(connection.createStatement())(_.execute(
          """CREATE TABLE notebook_engine_profile_v2(
            |profile_id VARCHAR(64) PRIMARY KEY, owner VARCHAR(255), name VARCHAR(128),
            |subdomain VARCHAR(128), spark_config TEXT, revision BIGINT,
            |created_at BIGINT, updated_at BIGINT, notebook_runtime_idle_timeout VARCHAR(32),
            |engine_idle_timeout VARCHAR(32), python_environment_revision_id VARCHAR(64))"""
            .stripMargin))
    }
    val store = new JDBCEngineProfileStore(settings)
    try {
      store.initialize()
      store.healthCheck()
      val base =
        EngineProfile("legacy", "legacy", "ep-legacy", "alice", Map.empty, None, None, 1L, 1L)
      val created = store.create(base)
      assert(created.acceleration === EngineProfileAcceleration.NONE)
      assert(store.getById(created.profileId).contains(created))
      val updated = store.update(created.copy(name = "renamed"), created.version).get
      assert(store.getById(updated.profileId).contains(updated))
      interceptCompute(org.apache.kyuubi.server.compute.ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
        store.update(
          updated.copy(
            acceleration = EngineProfileAcceleration.GLUTEN_VELOX,
            nativeMemoryPerExecutor = Some("1g")),
          updated.version)
      }
      assert(store.delete(updated.profileId, updated.owner, updated.version))
      val retained = store.create(base.copy(profileId = "after-migration"))
      val migrating = new JDBCEngineProfileStore(settings.clone.set(COMPUTE_SCHEMA_INIT, true))
      try {
        migrating.initialize()
        migrating.update(
          retained.copy(
            acceleration = EngineProfileAcceleration.GLUTEN_VELOX,
            nativeMemoryPerExecutor = Some("1g")),
          retained.version).get
        val staleSchema = intercept[KyuubiException] {
          store.getById(retained.profileId)
        }
        assert(staleSchema.getMessage.contains("restart Gateway"))
      } finally migrating.close()
    } finally store.close()
    // Enabling initialization upgrades in place; another initialization is idempotent.
    settings.set(COMPUTE_SCHEMA_INIT, true)
    Seq(1, 2).foreach { _ =>
      val migrated = new JDBCEngineProfileStore(settings)
      try {
        migrated.initialize()
        migrated.healthCheck()
      } finally migrated.close()
    }
  }
}
