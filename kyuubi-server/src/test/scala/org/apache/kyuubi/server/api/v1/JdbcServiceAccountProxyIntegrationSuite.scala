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

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import java.util.{Base64, EnumSet}
import java.util.concurrent.ConcurrentHashMap
import javax.servlet.DispatcherType

import scala.collection.JavaConverters._

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.security.authorize.ProxyUsers
import org.eclipse.jetty.server.{Server => JettyServer, ServerConnector}
import org.eclipse.jetty.servlet.FilterHolder
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{doAnswer, when}
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.config.KyuubiConf._
import org.apache.kyuubi.config.KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY
import org.apache.kyuubi.ha.HighAvailabilityConf.HA_ADDRESSES
import org.apache.kyuubi.operation.{Operation, OperationHandle}
import org.apache.kyuubi.server.{KyuubiRestFrontendService, KyuubiServer, KyuubiTBinaryFrontendService}
import org.apache.kyuubi.server.compute.{ComputeTestBase, ProfileAwareSessionCoordinator}
import org.apache.kyuubi.server.http.authentication.AuthenticationFilter
import org.apache.kyuubi.service.AbstractBackendService
import org.apache.kyuubi.service.authentication.PlainSASLHelper
import org.apache.kyuubi.session.{KyuubiSessionImpl, Session, SessionHandle, SessionManager}
import org.apache.kyuubi.shaded.hive.service.rpc.thrift._
import org.apache.kyuubi.shaded.thrift.protocol.TBinaryProtocol
import org.apache.kyuubi.shaded.thrift.transport.{TSocket, TTransportException}

/**
 * Real Basic/SASL -> native JDBC provider -> disposable PostgreSQL -> proxy ACL -> compute APIs.
 * Only the engine backend is mocked: this is not a Spark/Ranger or full HA certification.
 */
class JdbcServiceAccountProxyIntegrationSuite extends ComputeTestBase {
  private val enabled = sys.env.get("KYUUBI_JDBC_PROXY_INTEGRATION").contains("1")
  private var database: JdbcServiceAccountPostgresFixture = _
  private var savedHadoop: Configuration = _
  private var backend: AbstractBackendService = _
  private var binary: KyuubiTBinaryFrontendService = _
  private var gateways = Vector.empty[JettyServer]
  private var frontends = Vector.empty[KyuubiRestFrontendService]
  private var roots = Vector.empty[String]
  private val sessions = new ConcurrentHashMap[SessionHandle, Session]()
  private val mapper = new ObjectMapper
  private val client = HttpClient.newBuilder()
    .version(HttpClient.Version.HTTP_1_1)
    .connectTimeout(Duration.ofSeconds(5)).build()
  private val firstUser = "hieunm29"
  private val secondUser = "khoanv26"

  override def beforeAll(): Unit = {
    if (enabled) {
      super.beforeAll()
      database = new JdbcServiceAccountPostgresFixture
      database.start()
    }
  }

  override protected def configureTest(settings: KyuubiConf): Unit = {
    database.configure(settings)
    settings
      .set(FRONTEND_REST_BIND_HOST, Some("127.0.0.1"))
      .set(FRONTEND_REST_BIND_PORT, 0)
      .set(FRONTEND_THRIFT_BINARY_BIND_HOST, Some("127.0.0.1"))
      .set(FRONTEND_THRIFT_BINARY_BIND_PORT, 0)
      .set(FRONTEND_PROXY_HTTP_CLIENT_IP_HEADER, "X-Forwarded-For")
      .set(SERVER_ADMINISTRATORS, Set.empty[String])
      .set(BATCH_SUBMITTER_ENABLED, false)
      .set(ENGINE_SECURITY_ENABLED, false)
  }

  override def beforeEach(): Unit = {
    if (enabled) {
      savedHadoop = KyuubiServer.hadoopConf
      super.beforeEach()
      database.reset()
      sessions.clear()
      KyuubiServer.hadoopConf = new Configuration(false)
      KyuubiServer.hadoopConf.set(s"hadoop.proxyuser.${database.serviceUser}.users", "*")
      KyuubiServer.hadoopConf.set(s"hadoop.proxyuser.${database.serviceUser}.hosts", "*")
      initializeBackend()
    }
  }

  private def initializeBackend(): Unit = {
    val server = mock[KyuubiServer]
    backend = mock[AbstractBackendService]
    val sessionManager = mock[SessionManager]
    when(server.backendService).thenReturn(backend)
    when(server.computeManager).thenReturn(Some(manager))
    when(backend.sessionManager).thenReturn(sessionManager)
    when(sessionManager.getSessionOption(any[SessionHandle]()))
      .thenAnswer(new Answer[Option[Session]] {
        override def answer(invocation: InvocationOnMock): Option[Session] =
          Option(sessions.get(invocation.getArgument[SessionHandle](0)))
      })
    when(sessionManager.getSession(any[SessionHandle]())).thenAnswer(new Answer[Session] {
      override def answer(invocation: InvocationOnMock): Session =
        sessions.get(invocation.getArgument[SessionHandle](0))
    })
    val coordinator = new ProfileAwareSessionCoordinator(conf, () => Some(manager), () => backend)
    when(server.openFrontendSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer(new Answer[SessionHandle] {
      override def answer(invocation: InvocationOnMock): SessionHandle =
        coordinator.open(
          invocation.getArgument[TProtocolVersion](0),
          invocation.getArgument[String](1),
          invocation.getArgument[String](2),
          invocation.getArgument[String](3),
          invocation.getArgument[String](4),
          invocation.getArgument[Map[String, String]](5))
    })
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer(new Answer[SessionHandle] {
      override def answer(invocation: InvocationOnMock): SessionHandle = {
        val handle = SessionHandle()
        val session = mock[KyuubiSessionImpl]
        val launch = mock[Operation]
        when(launch.getHandle).thenReturn(OperationHandle())
        when(session.launchEngineOp).thenReturn(launch)
        when(session.getSessionEvent).thenReturn(None)
        when(session.handle).thenReturn(handle)
        when(session.user).thenReturn(invocation.getArgument[String](1))
        when(session.conf).thenReturn(invocation.getArgument[Map[String, String]](4))
        sessions.put(handle, session)
        handle
      }
    })
    doAnswer(new Answer[Void] {
      override def answer(invocation: InvocationOnMock): Void = {
        sessions.remove(invocation.getArgument[SessionHandle](0))
        null
      }
    }).when(backend).closeSession(any[SessionHandle]())

    (0 until 2).foreach { _ =>
      var address = ""
      val frontend = new KyuubiRestFrontendService(server) {
        override def connectionUrl: String = address
      }
      frontends :+= frontend
      frontend.initialize(conf.clone)
      val jetty = new JettyServer
      val connector = new ServerConnector(jetty)
      connector.setHost("127.0.0.1")
      connector.setPort(0)
      jetty.addConnector(connector)
      val handler = ApiRootResource.getServletHandler(frontend)
      handler.addFilter(
        new FilterHolder(new AuthenticationFilter(frontend.getConf)),
        "/v1/*",
        EnumSet.allOf(classOf[DispatcherType]))
      jetty.setHandler(handler)
      gateways :+= jetty
      jetty.start()
      address = s"127.0.0.1:${connector.getLocalPort}"
      roots :+= s"http://$address/api/v1"
    }
    // The production Thrift frontend, but with a mocked engine operation.
    // No discovery registration is needed for this loopback transport fixture.
    binary = new KyuubiTBinaryFrontendService(server)
    binary.initialize(conf.clone.set(HA_ADDRESSES, ""))
    binary.start()
  }

  override def afterEach(): Unit = {
    if (enabled) {
      try {
        try {
          if (binary != null) binary.stop()
        } finally {
          try gateways.reverse.foreach(_.stop())
          finally frontends.reverse.foreach(_.stop())
        }
      } finally {
        binary = null
        gateways = Vector.empty
        frontends = Vector.empty
        roots = Vector.empty
        sessions.clear()
        KyuubiServer.hadoopConf = savedHadoop
        ProxyUsers.refreshSuperUserGroupsConfiguration(
          Option(savedHadoop).getOrElse(new Configuration(false)))
        super.afterEach()
      }
    }
  }

  override def afterAll(): Unit = {
    if (enabled) {
      try {
        if (database != null) database.close()
      } finally {
        super.afterAll()
      }
    }
  }

  private def integration(name: String)(body: => Unit): Unit = test(name) {
    assume(enabled, "Set KYUUBI_JDBC_PROXY_INTEGRATION=1 to run the disposable Docker fixture")
    body
  }

  private def basic(user: String, password: String): String =
    "Basic " + Base64.getEncoder.encodeToString(s"$user:$password".getBytes(UTF_8))

  private def call(
      method: String,
      path: String,
      proxy: Option[String] = None,
      body: String = "",
      credential: Option[String] = Some("fixture-current"),
      replica: Int = 0,
      headers: Map[String, String] = Map.empty): HttpResponse[String] = {
    val request = HttpRequest.newBuilder(URI.create(roots(replica) + path))
      .timeout(Duration.ofSeconds(15))
      .header("Content-Type", "application/json")
    credential.foreach { value =>
      val authorization = if (value == "fixture-current") {
        basic(database.serviceUser, database.servicePassword)
      } else value
      request.header("Authorization", authorization)
    }
    proxy.foreach(value => request.header("X-Kyuubi-Proxy-User", value))
    headers.foreach { case (key, value) => request.header(key, value) }
    val publisher = if (body.isEmpty) HttpRequest.BodyPublishers.noBody()
    else HttpRequest.BodyPublishers.ofString(body)
    client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
  }

  private def json(response: HttpResponse[String]): JsonNode = mapper.readTree(response.body())

  private def profile(user: String): String = {
    val response = call("POST", "/engine-profiles", Some(user), """{"name":"pilot"}""")
    assert(response.statusCode() === 201, response.body())
    assert(json(response).path("owner").asText() === user)
    json(response).path("profileId").asText()
  }

  private def open(user: String, id: String, replica: Int = 0): SessionHandle = {
    val body = s"""{"configs":{"hive.server2.proxy.user":"$user",
                  |"kyuubi.engine.profile.id":"$id"}}""".stripMargin
    val response = call("POST", "/sessions", body = body, replica = replica)
    assert(response.statusCode() === 200, response.body())
    SessionHandle.fromUUID(json(response).path("identifier").asText())
  }

  private def withThrift[A](password: String)(body: TCLIService.Iface => A): A = {
    val address = binary.connectionUrl.split(":")
    val socket = new TSocket(address(0), address(1).toInt, 15000)
    val transport = PlainSASLHelper.getPlainTransport(database.serviceUser, password, socket)
    try {
      transport.open()
      body(new TCLIService.Client(new TBinaryProtocol(transport)))
    } finally {
      transport.close()
      socket.close()
    }
  }

  integration("HTTP Basic reaches native JDBC and cannot authenticate a human or SQL injection") {
    assert(call("GET", "/engine-profiles", Some(firstUser)).statusCode() === 200)
    assert(call("GET", "/engine-profiles", credential = None).statusCode() === 401)
    Seq(
      database.serviceUser -> "incorrect-password-that-is-long-enough",
      firstUser -> database.servicePassword,
      "' OR TRUE --" -> database.servicePassword,
      database.serviceUser -> ("' OR TRUE --" + "x" * 40),
      "missing-sa" -> database.servicePassword).foreach { case (user, password) =>
      val response = call(
        "POST",
        "/sessions",
        body = s"""{"configs":{"hive.server2.proxy.user":"$firstUser"}}""",
        credential = Some(basic(user, password)))
      assert(response.statusCode() === 403)
      assert(!response.body().contains(password))
      assert(!response.headers().firstValue("Location").isPresent)
    }
    assert(sessions.isEmpty)
    assert(json(call("GET", "/engine-profiles", Some(firstUser))).size() === 0)
  }

  integration("disable and rotate are checked on both REST endpoints without auth caching") {
    roots.indices.foreach { replica =>
      assert(call("GET", "/engine-profiles", replica = replica).statusCode() === 200)
    }
    database.enabled(false)
    roots.indices.foreach { replica =>
      assert(call("GET", "/engine-profiles", replica = replica).statusCode() === 403)
    }
    database.enabled(true)
    database.rotate()
    roots.indices.foreach { replica =>
      assert(call("GET", "/engine-profiles", replica = replica).statusCode() === 403)
      val response = call(
        "GET",
        "/engine-profiles",
        Some(firstUser),
        credential = Some(basic(database.serviceUser, database.replacementPassword)),
        replica = replica)
      assert(response.statusCode() === 200)
    }
  }

  integration("shared SA scopes Profile CRUD and ETags to the effective user on both endpoints") {
    val id = profile(firstUser)
    val other = profile(secondUser)
    assert(id != other)
    val tag = call("GET", s"/engine-profiles/$id", Some(firstUser))
      .headers().firstValue("ETag").get()
    roots.indices.foreach { replica =>
      val listed = json(call("GET", "/engine-profiles", Some(secondUser), replica = replica))
      assert(listed.size() === 1)
      assert(listed.get(0).path("profileId").asText() === other)
      val denied = call("GET", s"/engine-profiles/$id", Some(secondUser), replica = replica)
      assert(denied.statusCode() === 403)
      assert(json(denied).path("code").asText() === "ACCESS_DENIED")
    }
    assert(json(call("GET", "/engine-profiles")).size() === 0)
    val updated = call(
      "PATCH",
      s"/engine-profiles/$id",
      Some(firstUser),
      """{"name":"updated"}""",
      replica = 1,
      headers = Map("If-Match" -> tag))
    assert(updated.statusCode() === 200, updated.body())
    assert(call(
      "DELETE",
      s"/engine-profiles/$id",
      Some(firstUser),
      headers = Map("If-Match" -> tag)).statusCode() === 412)
    val deleted = call(
      "DELETE",
      s"/engine-profiles/$id",
      Some(firstUser),
      headers = Map("If-Match" -> updated.headers().firstValue("ETag").get()))
    assert(deleted.statusCode() === 204)
    assert(manager.computeStore.listOpenAllocationsForProfile(id).isEmpty)
    assert(sessions.isEmpty)
  }

  integration("OpenSession pins real SA and separate effective users and allocations") {
    val firstProfile = profile(firstUser)
    val secondProfile = profile(secondUser)
    val first = open(firstUser, firstProfile)
    val again = open(firstUser, firstProfile, replica = 1)
    val second = open(secondUser, secondProfile, replica = 1)
    assert(sessions.get(first).user === firstUser)
    assert(sessions.get(second).user === secondUser)
    Seq(first, again, second).foreach { handle =>
      assert(sessions.get(handle).conf(KYUUBI_SESSION_REAL_USER_KEY) === database.serviceUser)
    }
    val allocationKey = "kyuubi.internal.compute.allocation.id"
    assert(sessions.get(first).conf(allocationKey) === sessions.get(again).conf(allocationKey))
    assert(sessions.get(first).conf(allocationKey) != sessions.get(second).conf(allocationKey))
    val denied = call(
      "POST",
      "/sessions",
      body = s"""{"configs":{"hive.server2.proxy.user":"$secondUser",
                |"kyuubi.engine.profile.id":"$firstProfile"}}""".stripMargin)
    assert(denied.statusCode() === 403)
    val count = sessions.size()
    // An operation overlay must not replace the Profile selected at OpenSession.
    val overlay = call(
      "POST",
      s"/sessions/${first.identifier}/operations/statement",
      body = s"""{"statement":"select 1",
                |"confOverlay":{"kyuubi.engine.profile.id":"$secondProfile"}}""".stripMargin)
    assert(overlay.statusCode() === 400)
    assert(sessions.size() === count)
    // The trusted SA is intentionally the authenticated creator of both users' sessions.
    Seq(first, again, second).foreach { handle =>
      assert(call("DELETE", s"/sessions/${handle.identifier}").statusCode() === 200)
    }
    assert(sessions.isEmpty)
  }

  integration(
    "wildcard proxy ACL permits other users but client launch identity remains forbidden") {
    val third = "other-pilot-user"
    assert(call("GET", "/engine-profiles", Some(third)).statusCode() === 200)
    val forgedOwner = call(
      "POST",
      "/engine-profiles",
      Some(firstUser),
      s"""{"name":"bad","owner":"$secondUser"}""")
    assert(forgedOwner.statusCode() === 400)
    Seq("kyuubi.engine.share.level", "kyuubi.engine.share.level.subdomain").foreach { key =>
      val response = call(
        "POST",
        "/sessions",
        body = s"""{"configs":{"hive.server2.proxy.user":"$firstUser",
                  |"kyuubi.engine.profile.id":"default","$key":"forged"}}""".stripMargin)
      assert(response.statusCode() === 400)
    }
    assert(sessions.isEmpty)
  }

  integration("proxy ACL uses the socket peer rather than a forged X-Forwarded-For") {
    val hosts = s"hadoop.proxyuser.${database.serviceUser}.hosts"
    KyuubiServer.hadoopConf.set(hosts, "192.0.2.44")
    val denied = call(
      "GET",
      "/engine-profiles",
      Some(firstUser),
      headers = Map("X-Forwarded-For" -> "192.0.2.44"))
    assert(denied.statusCode() === 403)
    KyuubiServer.hadoopConf.set(hosts, "*")
    assert(call("GET", "/engine-profiles", Some(firstUser)).statusCode() === 200)
  }

  integration(
    "database reader failure cannot fall back to NONE or use proxy without authentication") {
    frontends.head.getConf.set(AUTHENTICATION_JDBC_PASSWORD, "incorrect-fixture-reader")
    val response = call("GET", "/engine-profiles", Some(firstUser))
    assert(response.statusCode() === 403)
    assert(call("GET", "/engine-profiles", Some(firstUser), replica = 1).statusCode() === 200)
    assert(sessions.isEmpty)
  }

  integration("Thrift SASL authenticates JDBC SA and ignores a forged request username") {
    val id = profile(firstUser)
    withThrift(database.servicePassword) { cli =>
      val request = new TOpenSessionReq(TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V10)
      request.setUsername(secondUser)
      request.setPassword("")
      request.setConfiguration(Map(
        "hive.server2.proxy.user" -> firstUser,
        "kyuubi.engine.profile.id" -> id).asJava)
      val opened = cli.OpenSession(request)
      assert(opened.getStatus.getStatusCode === TStatusCode.SUCCESS_STATUS)
      val handle = SessionHandle(opened.getSessionHandle)
      assert(sessions.get(handle).user === firstUser)
      assert(sessions.get(handle).conf(KYUUBI_SESSION_REAL_USER_KEY) === database.serviceUser)
      val closed = cli.CloseSession(new TCloseSessionReq(opened.getSessionHandle))
      assert(closed.getStatus.getStatusCode === TStatusCode.SUCCESS_STATUS)
    }
    assert(sessions.isEmpty)
    intercept[TTransportException] {
      withThrift("incorrect-fixture-password") { _ => fail("Invalid SA must fail at SASL") }
    }
    database.enabled(false)
    intercept[TTransportException] {
      withThrift(database.servicePassword) { _ => fail("Disabled SA must fail at SASL") }
    }
  }

  integration("removed discovery and denied credentials do not disclose passwords or auth query") {
    val deniedPassword = "incorrect-fixture-discovery-password"
    val deniedCredential = basic(database.serviceUser, deniedPassword)
    val sensitiveValues = Seq(
      database.servicePassword,
      database.replacementPassword,
      deniedPassword,
      deniedCredential,
      "secret_hash",
      "authentication.jdbc") ++ conf.get(AUTHENTICATION_JDBC_PASSWORD).toSeq ++
      conf.get(AUTHENTICATION_JDBC_QUERY).toSeq
    roots.indices.foreach { replica =>
      // BFF discovery was removed. Authenticate first to distinguish a missing route
      // from the filter's rejection of an unauthenticated request.
      assert(call("GET", "/engine-profiles", replica = replica).statusCode() === 200)
      val anonymous = call("GET", "/authentication/config", credential = None, replica = replica)
      assert(anonymous.statusCode() === 401)
      val removed = call("GET", "/authentication/config", replica = replica)
      assert(removed.statusCode() === 404)
      val denied = call(
        "GET",
        "/engine-profiles",
        credential = Some(deniedCredential),
        replica = replica)
      assert(denied.statusCode() === 403)
      Seq(anonymous, removed, denied).foreach { response =>
        val exposed = response.body() + response.headers().map().toString
        sensitiveValues.foreach { value =>
          assert(!exposed.contains(value), "HTTP response must not disclose authentication secrets")
        }
        assert(!response.headers().firstValue("Location").isPresent)
      }
    }
    assert(sessions.isEmpty)
  }
}
