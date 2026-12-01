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

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.sql.{Connection, PreparedStatement, ResultSet, SQLException}
import java.util.concurrent.TimeUnit

import scala.collection.JavaConverters._

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.scala.DefaultScalaModule
import com.zaxxer.hikari.{HikariConfig, HikariDataSource}

import org.apache.kyuubi.KyuubiException
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.{HA_ADDRESSES, HA_NAMESPACE}
import org.apache.kyuubi.ha.client.zookeeper.ZookeeperClientProvider
import org.apache.kyuubi.server.compute.ComputeConf._
import org.apache.kyuubi.server.compute.ComputeException
import org.apache.kyuubi.server.metadata.jdbc.DatabaseType
import org.apache.kyuubi.server.metadata.jdbc.DatabaseType._
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf._
import org.apache.kyuubi.util.JdbcUtils
import org.apache.kyuubi.util.reflect.ReflectUtils

/**
 * Current profiles in the existing metadata database. The legacy revision column is only an
 * internal CAS token: this store never appends, deletes or reads public revision history.
 * Owner locks also cover workload guards/reservations; SQL predicates fence stale writes.
 */
class JDBCEngineProfileStore(conf: KyuubiConf) extends EngineProfileStore {
  private val database = DatabaseType.withName(conf.get(METADATA_STORE_JDBC_DATABASE_TYPE))
  private val driver = conf.get(METADATA_STORE_JDBC_DRIVER).getOrElse {
    database match {
      case SQLITE => "org.sqlite.JDBC"
      case POSTGRESQL => "org.postgresql.Driver"
      case MYSQL =>
        if (ReflectUtils.isClassLoadable("com.mysql.cj.jdbc.Driver")) {
          "com.mysql.cj.jdbc.Driver"
        } else {
          "com.mysql.jdbc.Driver"
        }
      case CUSTOM => throw new IllegalArgumentException("No JDBC driver configured")
    }
  }
  private val pool = {
    val settings = new HikariConfig(getMetadataStoreJDBCDataSourceProperties(conf))
    settings.setDriverClassName(driver)
    settings.setJdbcUrl(getMetadataStoreJdbcUrl(conf))
    settings.setUsername(conf.get(METADATA_STORE_JDBC_USER))
    settings.setPassword(conf.get(METADATA_STORE_JDBC_PASSWORD))
    settings.setPoolName("jdbc-engine-profile-store-pool")
    new HikariDataSource(settings)
  }
  implicit private val dataSource: HikariDataSource = pool
  private val mapper = new ObjectMapper().registerModule(DefaultScalaModule)
  private val client = ZookeeperClientProvider.buildZookeeperClient(conf)
  private val timeout = conf.get(ENGINE_PROFILE_STORE_ZK_LOCK_TIMEOUT)
  private val locks = new EngineProfileOwnerLock(client, conf.get(HA_NAMESPACE), timeout)
  @volatile private var accelerationColumnsAvailable = false

  override def initialize(): Unit = {
    if (conf.get(HA_ADDRESSES).trim.isEmpty) {
      throw new KyuubiException("ZooKeeper addresses are required for Engine Profile owner locks")
    }
    client.start()
    if (!client.blockUntilConnected(Math.toIntExact(timeout), TimeUnit.MILLISECONDS)) {
      throw new KyuubiException("Could not connect to ZooKeeper for the JDBC Engine Profile store")
    }
    if (conf.get(COMPUTE_SCHEMA_INIT)) {
      JdbcUtils.execute(
        """CREATE TABLE IF NOT EXISTS notebook_engine_profile_v2(
          | profile_id VARCHAR(64) PRIMARY KEY NOT NULL,
          | owner VARCHAR(255) NOT NULL,
          | name VARCHAR(128) NOT NULL,
          | subdomain VARCHAR(128) NOT NULL UNIQUE,
          | spark_config TEXT NOT NULL,
          | notebook_runtime_idle_timeout VARCHAR(32),
          | engine_idle_timeout VARCHAR(32),
          | python_environment_revision_id VARCHAR(64),
          | acceleration VARCHAR(32) NOT NULL DEFAULT 'NONE',
          | native_memory_per_executor VARCHAR(32),
          | revision BIGINT NOT NULL,
          | created_at BIGINT NOT NULL,
          | updated_at BIGINT NOT NULL,
          | UNIQUE(owner, name))""".stripMargin)()
      JdbcUtils.withConnection { connection =>
        Seq(
          "notebook_runtime_idle_timeout" -> "VARCHAR(32)",
          "engine_idle_timeout" -> "VARCHAR(32)",
          "python_environment_revision_id" -> "VARCHAR(64)",
          "acceleration" -> "VARCHAR(32) NOT NULL DEFAULT 'NONE'",
          "native_memory_per_executor" -> "VARCHAR(32)").foreach { case (column, definition) =>
          if (!hasColumn(connection, column)) {
            try {
              val ddl = s"ALTER TABLE notebook_engine_profile_v2 ADD COLUMN $column $definition"
              JdbcUtils.withCloseable(connection.prepareStatement(ddl))(_.execute())
            } catch {
              case _: SQLException if hasColumn(connection, column) => ()
            }
          }
        }
      }
    }
    JdbcUtils.withConnection { connection =>
      val modeColumn = hasColumn(connection, "acceleration")
      val memoryColumn = hasColumn(connection, "native_memory_per_executor")
      if (modeColumn != memoryColumn) {
        throw new KyuubiException(
          "Incomplete Engine Profile migration: " +
            "add both acceleration and native_memory_per_executor")
      }
      accelerationColumnsAvailable = modeColumn && memoryColumn
    }
    healthCheck()
  }

  override def healthCheck(): Unit = {
    JdbcUtils.executeQuery(
      """SELECT profile_id, owner, name, subdomain, spark_config, revision, created_at,
        | updated_at, notebook_runtime_idle_timeout, engine_idle_timeout,
        | python_environment_revision_id FROM notebook_engine_profile_v2 WHERE 1 = 0"""
        .stripMargin)()(_ => ())
    if (accelerationColumnsAvailable) {
      JdbcUtils.executeQuery(
        """SELECT acceleration, native_memory_per_executor
          | FROM notebook_engine_profile_v2 WHERE 1 = 0""".stripMargin)()(_ => ())
    }
    if (!client.getZookeeperClient.isConnected) {
      throw new KyuubiException("ZooKeeper is disconnected for the JDBC Engine Profile store")
    }
  }

  private def hasColumn(connection: Connection, column: String): Boolean =
    try {
      JdbcUtils.withCloseable(connection.prepareStatement(
        s"SELECT $column FROM notebook_engine_profile_v2 WHERE 1 = 0"))(_.execute())
      true
    } catch {
      case _: SQLException => false
    }

  override def withOwnerLock[T](owner: String)(body: => T): T = {
    val hash = MessageDigest.getInstance("SHA-256")
      .digest(owner.getBytes(StandardCharsets.UTF_8))
      .map(byte => f"${byte & 0xFF}%02x").mkString
    locks.withLock(hash)(body)
  }

  override def list(owner: String): Seq[EngineProfile] =
    JdbcUtils.executeQueryWithRowMapper(
      "SELECT * FROM notebook_engine_profile_v2 WHERE owner = ? ORDER BY name")(
      _.setString(1, owner))(readProfile).filter(_.owner == owner)

  override def getOwned(profileId: String, owner: String): Option[EngineProfile] =
    JdbcUtils.executeQueryWithRowMapper(
      "SELECT * FROM notebook_engine_profile_v2 WHERE profile_id = ? AND owner = ?") { statement =>
      statement.setString(1, profileId)
      statement.setString(2, owner)
    }(readProfile).find(_.owner == owner)

  override def getById(profileId: String): Option[EngineProfile] =
    JdbcUtils.executeQueryWithRowMapper(
      "SELECT * FROM notebook_engine_profile_v2 WHERE profile_id = ?")(
      _.setString(1, profileId))(readProfile).headOption

  override def create(profile: EngineProfile): EngineProfile = withOwnerLock(profile.owner) {
    requireAccelerationColumns(profile)
    val stored = profile.copy(version = 1L)
    val extraColumns = if (accelerationColumnsAvailable) {
      ", acceleration, native_memory_per_executor"
    } else ""
    val extraValues = if (accelerationColumnsAvailable) ", ?, ?" else ""
    JdbcUtils.executeUpdate(
      s"""INSERT INTO notebook_engine_profile_v2(
         | profile_id, owner, name, subdomain, spark_config, notebook_runtime_idle_timeout,
         | engine_idle_timeout, python_environment_revision_id, revision, created_at, updated_at
         | $extraColumns)
         | VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?$extraValues)""".stripMargin) { statement =>
      statement.setString(1, stored.profileId)
      statement.setString(2, stored.owner)
      statement.setString(3, stored.name)
      statement.setString(4, stored.subdomain)
      statement.setString(5, mapper.writeValueAsString(stored.sparkConfig))
      timeouts(statement, 6, stored)
      statement.setLong(9, stored.version)
      statement.setLong(10, stored.createdAt)
      statement.setLong(11, stored.updatedAt)
      acceleration(statement, 12, stored)
    }
    stored
  }

  override def update(profile: EngineProfile, expectedVersion: Long): Option[EngineProfile] =
    withOwnerLock(profile.owner) {
      requireAccelerationColumns(profile)
      val stored = profile.copy(version = Math.addExact(expectedVersion, 1L))
      val extraSet = if (accelerationColumnsAvailable) {
        ", acceleration = ?, native_memory_per_executor = ?"
      } else ""
      val changed = if (getOwned(profile.profileId, profile.owner).isEmpty) {
        0
      } else JdbcUtils.executeUpdate(
        s"""UPDATE notebook_engine_profile_v2 SET name = ?, spark_config = ?,
           | notebook_runtime_idle_timeout = ?, engine_idle_timeout = ?,
           | python_environment_revision_id = ?, revision = ?, updated_at = ?$extraSet
           | WHERE profile_id = ? AND owner = ? AND revision = ? AND subdomain = ?
           | AND created_at = ?""".stripMargin) { statement =>
        statement.setString(1, stored.name)
        statement.setString(2, mapper.writeValueAsString(stored.sparkConfig))
        timeouts(statement, 3, stored)
        statement.setLong(6, stored.version)
        statement.setLong(7, stored.updatedAt)
        acceleration(statement, 8, stored)
        val offset = if (accelerationColumnsAvailable) 2 else 0
        statement.setString(8 + offset, stored.profileId)
        statement.setString(9 + offset, stored.owner)
        statement.setLong(10 + offset, expectedVersion)
        statement.setString(11 + offset, stored.subdomain)
        statement.setLong(12 + offset, stored.createdAt)
      }
      if (changed == 1) Some(stored) else None
    }

  override def delete(profileId: String, owner: String, expectedVersion: Long): Boolean =
    withOwnerLock(owner) {
      getOwned(profileId, owner).nonEmpty && JdbcUtils.executeUpdate(
        """DELETE FROM notebook_engine_profile_v2
          | WHERE profile_id = ? AND owner = ? AND revision = ?""".stripMargin) { statement =>
        statement.setString(1, profileId)
        statement.setString(2, owner)
        statement.setLong(3, expectedVersion)
      } == 1
    }

  private def timeouts(statement: PreparedStatement, start: Int, profile: EngineProfile): Unit = {
    statement.setString(start, profile.notebookRuntimeIdleTimeout.orNull)
    statement.setString(start + 1, profile.engineIdleTimeout.orNull)
    statement.setString(start + 2, profile.pythonEnvironmentRevisionId.orNull)
  }

  private def requireAccelerationColumns(profile: EngineProfile): Unit = {
    if (!accelerationColumnsAvailable &&
      (profile.acceleration != EngineProfileAcceleration.NONE ||
        profile.nativeMemoryPerExecutor.nonEmpty)) {
      throw ComputeException.unsupported(
        "Upgrade Engine Profile schema before storing acceleration; " +
          "enable schema-init or use DBA DDL")
    }
  }

  private def acceleration(
      statement: PreparedStatement,
      start: Int,
      profile: EngineProfile): Unit = {
    if (accelerationColumnsAvailable) {
      statement.setString(start, profile.acceleration)
      statement.setString(start + 1, profile.nativeMemoryPerExecutor.orNull)
    }
  }

  private def readProfile(row: ResultSet): EngineProfile = {
    if (!accelerationColumnsAvailable) {
      // A DBA/another replica may migrate the table after this client initialized. An old
      // schema capability must never make an ON row appear to be an ordinary Spark Profile.
      val metadata = row.getMetaData
      val columns = (1 to metadata.getColumnCount).map { index =>
        metadata.getColumnLabel(index).toLowerCase(java.util.Locale.ROOT)
      }.toSet
      val nativeMode = columns.contains("acceleration") &&
        Option(row.getString("acceleration")).exists(_ != EngineProfileAcceleration.NONE)
      val nativeMemory = columns.contains("native_memory_per_executor") &&
        row.getString("native_memory_per_executor") != null
      if (nativeMode || nativeMemory) {
        throw new KyuubiException(
          "Engine Profile schema changed; restart Gateway before using native Profiles")
      }
    }
    val config = mapper.readValue(
      row.getString("spark_config"),
      classOf[java.util.Map[String, String]]).asScala.toMap
    EngineProfile(
      profileId = row.getString("profile_id"),
      name = row.getString("name"),
      subdomain = row.getString("subdomain"),
      owner = row.getString("owner"),
      sparkConfig = config,
      notebookRuntimeIdleTimeout = Option(row.getString("notebook_runtime_idle_timeout")),
      engineIdleTimeout = Option(row.getString("engine_idle_timeout")),
      createdAt = row.getLong("created_at"),
      updatedAt = row.getLong("updated_at"),
      pythonEnvironmentRevisionId = Option(row.getString("python_environment_revision_id")),
      version = row.getLong("revision"),
      acceleration = if (accelerationColumnsAvailable) {
        Option(row.getString("acceleration")).getOrElse(EngineProfileAcceleration.NONE)
      } else EngineProfileAcceleration.NONE,
      nativeMemoryPerExecutor = if (accelerationColumnsAvailable) {
        Option(row.getString("native_memory_per_executor"))
      } else None)
  }

  override def close(): Unit = {
    try client.close()
    finally pool.close()
  }
}
