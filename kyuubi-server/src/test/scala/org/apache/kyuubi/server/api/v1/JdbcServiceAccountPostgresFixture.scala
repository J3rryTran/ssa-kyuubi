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

package org.apache.kyuubi.server.api.v1

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import java.sql.{Connection, DriverManager}
import java.util.UUID

import com.dimafeng.testcontainers.GenericContainer
import com.github.dockerjava.api.command.CreateContainerCmd
import com.github.dockerjava.api.model.{ExposedPort, PortBinding, Ports}
import org.testcontainers.containers.wait.strategy.Wait

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.config.KyuubiConf._
import org.apache.kyuubi.service.authentication.JdbcAuthenticationProviderImpl

/** Owns one disposable local PostgreSQL; never accepts an external URL or password. */
private[v1] class JdbcServiceAccountPostgresFixture extends AutoCloseable {
  val serviceUser = "kyuubi-sa"
  val servicePassword: String = randomSecret()
  val replacementPassword: String = randomSecret()
  private val adminPassword = randomSecret()
  private val readerPassword = randomSecret()
  private val previousDockerApi = Option(System.getProperty("api.version"))
  private var dockerApiOverridden = false
  private var postgres: GenericContainer = _
  private var admin: Connection = _
  private var jdbcUrl: String = _

  private def randomSecret(): String =
    UUID.randomUUID().toString.replace("-", "") + UUID.randomUUID().toString.replace("-", "")

  // Read the deployment SQL itself, not a permissive duplicate query in a test resource.
  private lazy val sqlRoot = Iterator.iterate(Paths.get("").toAbsolutePath)(_.getParent)
    .takeWhile(_ != null)
    .map(_.resolve("deploy/jdbc-auth"))
    .find(path => Files.isRegularFile(path.resolve("authentication-query.sql")))
    .getOrElse(throw new IllegalStateException("Run this fixture from the Kyuubi checkout"))

  private def sqlFile(name: String): String =
    new String(Files.readAllBytes(sqlRoot.resolve(name)), UTF_8)

  def start(): Unit = {
    // docker-java in this branch predates Docker 29; opt-in tests can select an accepted API.
    sys.env.get("DOCKER_API_VERSION").foreach { version =>
      require(version.matches("[0-9]+\\.[0-9]+"), "DOCKER_API_VERSION must be numeric")
      System.setProperty("api.version", version)
      dockerApiOverridden = true
    }
    postgres = GenericContainer(
      dockerImage = "postgres:16-alpine",
      exposedPorts = Seq(5432),
      env = Map(
        "POSTGRES_DB" -> "kyuubi_standalone_test",
        "POSTGRES_PASSWORD" -> adminPassword,
        "POSTGRES_HOST_AUTH_METHOD" -> "scram-sha-256"),
      waitStrategy = Wait.forLogMessage(".*database system is ready to accept connections.*\\s", 2))
    postgres.container.withCreateContainerCmdModifier((command: CreateContainerCmd) => {
      command.getHostConfig.withPortBindings(
        new PortBinding(Ports.Binding.bindIpAndPort("127.0.0.1", 0), ExposedPort.tcp(5432)))
      ()
    })
    postgres.start()
    require(
      Set("localhost", "127.0.0.1").contains(postgres.host),
      "This fixture requires a local Docker daemon")
    jdbcUrl = s"jdbc:postgresql://127.0.0.1:${postgres.mappedPort(5432)}/kyuubi_standalone_test"
    Class.forName("org.postgresql.Driver")
    admin = DriverManager.getConnection(jdbcUrl, "postgres", adminPassword)
    execute(sqlFile("schema.sql"))
    execute(sqlFile("reader-role.sql"))
    // Generated hex only, no operator input; this role exists only inside our container.
    execute(s"ALTER ROLE kyuubi_auth_reader LOGIN PASSWORD '$readerPassword'")
  }

  def configure(settings: KyuubiConf): Unit = {
    val query = sqlFile("authentication-query.sql").split("\n")
      .filterNot(_.trim.startsWith("--")).mkString("\n").trim
    settings
      .set(AUTHENTICATION_METHOD, Seq("CUSTOM"))
      .set(AUTHENTICATION_CUSTOM_CLASS, classOf[JdbcAuthenticationProviderImpl].getName)
      .set(AUTHENTICATION_CUSTOM_BASIC_CLASS, Some(classOf[JdbcAuthenticationProviderImpl].getName))
      .set(AUTHENTICATION_JDBC_DRIVER, "org.postgresql.Driver")
      .set(AUTHENTICATION_JDBC_URL, jdbcUrl)
      .set(AUTHENTICATION_JDBC_USER, "kyuubi_auth_reader")
      .set(AUTHENTICATION_JDBC_PASSWORD, readerPassword)
      .set(AUTHENTICATION_JDBC_QUERY, query)
  }

  def reset(): Unit = {
    execute("TRUNCATE kyuubi_auth.kyuubi_service_accounts")
    val statement = admin.prepareStatement(
      "INSERT INTO kyuubi_auth.kyuubi_service_accounts(service_user, secret_hash) " +
        "VALUES (?, public.crypt(?, public.gen_salt('bf', 10)))")
    try {
      statement.setString(1, serviceUser)
      statement.setString(2, servicePassword)
      statement.executeUpdate()
    } finally {
      statement.close()
    }
  }

  def enabled(value: Boolean): Unit = {
    val statement = admin.prepareStatement(
      "UPDATE kyuubi_auth.kyuubi_service_accounts SET enabled = ? WHERE service_user = ?")
    try {
      statement.setBoolean(1, value)
      statement.setString(2, serviceUser)
      statement.executeUpdate()
    } finally {
      statement.close()
    }
  }

  def rotate(): Unit = {
    val statement = admin.prepareStatement(
      "UPDATE kyuubi_auth.kyuubi_service_accounts " +
        "SET secret_hash = public.crypt(?, public.gen_salt('bf', 10)), " +
        "secret_version = secret_version + 1 WHERE service_user = ?")
    try {
      statement.setString(1, replacementPassword)
      statement.setString(2, serviceUser)
      statement.executeUpdate()
    } finally {
      statement.close()
    }
  }

  private def execute(sql: String): Unit = {
    val statement = admin.createStatement()
    try {
      statement.execute(sql)
    } finally {
      statement.close()
    }
  }

  override def close(): Unit = {
    try {
      if (admin != null) admin.close()
    } finally {
      try {
        if (postgres != null) postgres.stop()
      } finally {
        if (dockerApiOverridden) {
          previousDockerApi match {
            case Some(version) => System.setProperty("api.version", version)
            case None => System.clearProperty("api.version")
          }
          dockerApiOverridden = false
        }
      }
    }
  }
}
