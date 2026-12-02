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
import java.time.Duration

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import org.eclipse.jetty.server.{Server => JettyServer, ServerConnector}
import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{never, verify, when}
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.server.{KyuubiRestFrontendService, KyuubiServer}
import org.apache.kyuubi.server.compute._
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.service.AbstractBackendService
import org.apache.kyuubi.session.{Session, SessionHandle, SessionManager}
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

/** Real Jersey routing/JSON/error mapping; authentication identity is supplied by a test FE. */
class EngineProfilesResourceSuite extends ComputeTestBase {
  private var jetty: JettyServer = _
  private var root: String = _
  private var currentUser = "alice"
  private var backend: AbstractBackendService = _
  private var sessions = Map.empty[SessionHandle, Session]
  private var runtimes: EngineProfileRuntimeService = _
  private val mapper = new ObjectMapper
  private val client = HttpClient.newBuilder()
    .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()

  override def beforeEach(): Unit = {
    super.beforeEach()
    currentUser = "alice"
    sessions = Map.empty
    val fe = mock[KyuubiRestFrontendService]
    val server = mock[KyuubiServer]
    val services = mock[ComputeManager]
    backend = mock[AbstractBackendService]
    val sessionManager = mock[SessionManager]
    when(server.backendService).thenReturn(backend)
    when(backend.sessionManager).thenReturn(sessionManager)
    when(sessionManager.getSessionOption(any[SessionHandle]()))
      .thenAnswer(new Answer[Option[Session]] {
        override def answer(invocation: InvocationOnMock): Option[Session] =
          sessions.get(invocation.getArgument[SessionHandle](0))
      })
    runtimes = mock[EngineProfileRuntimeService]
    when(server.computeManager).thenReturn(Some(services))
    when(fe.serverable).thenReturn(server)
    when(fe.getConf).thenReturn(conf)
    when(fe.getRealUser()).thenAnswer(new Answer[String] {
      override def answer(invocation: InvocationOnMock): String = currentUser
    })
    when(fe.getSessionUser(null: String)).thenAnswer(new Answer[String] {
      override def answer(invocation: InvocationOnMock): String = currentUser
    })
    when(fe.securityEnabled).thenReturn(false)
    when(fe.getSessionUser(any[Map[String, String]]())).thenAnswer(new Answer[String] {
      override def answer(invocation: InvocationOnMock): String = currentUser
    })
    when(fe.getIpAddress).thenReturn("127.0.0.1")
    when(fe.host).thenReturn("127.0.0.1")
    when(fe.connectionUrl).thenReturn("127.0.0.1:10099")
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
        val session = mock[Session]
        when(session.user).thenReturn(invocation.getArgument[String](1))
        when(session.conf).thenReturn(invocation.getArgument[Map[String, String]](4))
        sessions += handle -> session
        handle
      }
    })
    when(services.engineProfiles).thenReturn(manager.engineProfiles)
    when(services.engineProfileRuntimes).thenReturn(runtimes)
    when(runtimes.status(any[EngineProfilePrincipal](), anyString()))
      .thenReturn(EngineProfileEngineStatusView("fixture", "STOPPED", 0))
    when(runtimes.start(any[EngineProfilePrincipal](), anyString()))
      .thenReturn(EngineProfileEngineStatusView(
        "fixture",
        "STARTING",
        0,
        allocationId = Some("allocation-one")))
    when(runtimes.stop(any[EngineProfilePrincipal](), anyString(), anyString()))
      .thenReturn(EngineProfileEngineStatusView(
        "fixture",
        "STOPPING",
        0,
        allocationId = Some("allocation-one")))
    jetty = new JettyServer(0)
    jetty.setHandler(ApiRootResource.getServletHandler(fe))
    jetty.start()
    val port = jetty.getConnectors.head.asInstanceOf[ServerConnector].getLocalPort
    root = s"http://127.0.0.1:$port/api/v1/engine-profiles"
  }

  override def afterEach(): Unit = {
    try {
      if (jetty != null) {
        jetty.stop()
        jetty = null
      }
    } finally {
      super.afterEach()
    }
  }

  private def call(
      method: String,
      path: String = "",
      body: String = "",
      etag: Option[String] = None,
      sessionApi: Boolean = false): HttpResponse[String] = {
    val base = if (sessionApi) root.stripSuffix("/engine-profiles") + "/sessions" else root
    val builder = HttpRequest.newBuilder(URI.create(base + path))
      .timeout(Duration.ofSeconds(15))
      .header("Content-Type", "application/json")
    etag.foreach(value => builder.header("If-Match", value))
    val publisher = if (body.isEmpty) {
      HttpRequest.BodyPublishers.noBody()
    } else {
      HttpRequest.BodyPublishers.ofString(body)
    }
    client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
  }

  private def json(response: HttpResponse[String]): JsonNode = mapper.readTree(response.body())

  test("CRUD requires concurrency tokens and does not allocate an engine") {
    val created = call(
      "POST",
      body =
        """{"name":"api-profile","sparkConfig":{"spark.driver.memory":"2g"}}""")
    assert(created.statusCode() === 201, created.body())
    val id = json(created).path("profileId").asText()
    val firstTag = created.headers().firstValue("ETag").get()
    assert(!json(created).has("version"))
    assert(!json(created).has("subdomain"))
    assert(json(created).path("available").asBoolean())
    assert(call("GET").statusCode() === 200)
    assert(json(call("GET")).size() === 1)
    currentUser = "bob"
    assert(json(call("GET")).size() === 0)
    currentUser = "alice"
    assert(call("GET", s"/$id").headers().firstValue("ETag").get() === firstTag)
    assert(call("PATCH", s"/$id", """{"name":"renamed"}""").statusCode() === 428)

    val updated = call("PATCH", s"/$id", """{"name":"renamed"}""", Some(firstTag))
    assert(updated.statusCode() === 200, updated.body())
    val nextTag = updated.headers().firstValue("ETag").get()
    assert(nextTag != firstTag)
    assert(json(updated).path("sparkConfig").path("spark.driver.memory").asText() === "2g")
    val stale = call("PATCH", s"/$id", """{"name":"stale"}""", Some(firstTag))
    assert(stale.statusCode() === 412, stale.body())
    assert(json(stale).path("code").asText() === "PROFILE_STALE")
    assert(call("DELETE", s"/$id", etag = Some(firstTag)).statusCode() === 412)
    assert(manager.computeStore.listOpenAllocationsForProfile(id).isEmpty)
    assert(call("DELETE", s"/$id", etag = Some(nextTag)).statusCode() === 204)
    val missing = call("GET", s"/$id")
    assert(missing.statusCode() === 404, missing.body())
    assert(json(missing).path("code").asText() === "PROFILE_NOT_FOUND")
  }

  test("cross-user access is a typed 403 without an authentication redirect") {
    val profile = createProfile("owner")
    currentUser = "bob"
    val denied = call("GET", s"/${profile.profileId}")
    assert(denied.statusCode() === 403, denied.body())
    assert(json(denied).path("code").asText() === "ACCESS_DENIED")
    assert(!denied.headers().firstValue("Location").isPresent)
    assert(json(call("GET")).size() === 0)
  }

  test("owner and launch identity fields cannot be forged through JSON") {
    Seq(
      """{"name":"bad-owner","owner":"bob"}""",
      """{"name":"bad-subdomain","subdomain":"other-user"}""",
      """{"name":"bad-resource","sparkConfig":{"spark.master":"local"}}""",
      """{"name":"bad-types","sparkConfig":{"spark.driver.cores":4}}""").foreach { body =>
      val response = call("POST", body = body)
      assert(response.statusCode() === 400, response.body())
    }
    assert(json(call("GET")).size() === 0)
  }

  test("default is read-only and status/start/stop delegate to the scoped runtime") {
    assert(call("GET", "/default/config").statusCode() === 200)
    assert(call("PATCH", "/default", """{"name":"no"}""").statusCode() === 400)
    assert(call("DELETE", "/default").statusCode() === 400)
    assert(call("GET", "/default/engine").statusCode() === 200)
    assert(call("POST", "/default:start").statusCode() === 202)
    assert(call("POST", "/default:stop", """{"allocationId":"allocation-one"}""")
      .statusCode() === 202)
    verify(runtimes).start(alice, "default")
    verify(runtimes).stop(alice, "default", "allocation-one")
    assert(call("POST", "/default:stop", """{}""").statusCode() === 400)
    assert(call(
      "POST",
      "/default:stop",
      """{"allocationId":"allocation-one","owner":"bob"}""").statusCode() === 400)
  }

  test("REST OpenSession uses profile routing and rejects access to another user's handle") {
    val profile = createProfile("rest-session")
    val body = s"""{"configs":{"kyuubi.engine.profile.id":"${profile.profileId}"}}"""
    val opened = call("POST", body = body, sessionApi = true)
    assert(opened.statusCode() === 200, opened.body())
    val identifier = json(opened).path("identifier").asText()
    assert(identifier.nonEmpty)
    assert(json(opened).path("kyuubiInstance").asText() === "127.0.0.1:10099")
    val handle = SessionHandle.fromUUID(identifier)
    val sessionConfig = sessions(handle).conf
    assert(sessionConfig("spark.driver.memory") === "2g")
    assert(sessionConfig.contains("kyuubi.internal.compute.allocation.id"))

    currentUser = "bob"
    val denied = call("DELETE", s"/$identifier", sessionApi = true)
    assert(denied.statusCode() === 403, denied.body())
    assert(json(denied).path("code").asText() === "ACCESS_DENIED")
    verify(backend, never()).closeSession(handle)
    val deniedOpen = call("POST", body = body, sessionApi = true)
    assert(deniedOpen.statusCode() === 403, deniedOpen.body())

    currentUser = "alice"
    assert(call("DELETE", s"/$identifier", sessionApi = true).statusCode() === 200)
    verify(backend).closeSession(handle)
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).size === 1)
  }

  test("statement overlays cannot reselect a Profile or override engine launch settings") {
    val profile = createProfile("overlay")
    val body = s"""{"configs":{"kyuubi.engine.profile.id":"${profile.profileId}"}}"""
    val opened = call("POST", body = body, sessionApi = true)
    assert(opened.statusCode() === 200, opened.body())
    val identifier = json(opened).path("identifier").asText()
    Seq("spark.driver.memory", "kyuubi.engine.profile.id").foreach { key =>
      val statement = s"""{"statement":"select 1","confOverlay":{"$key":"forged"}}"""
      val response = call(
        "POST",
        s"/$identifier/operations/statement",
        statement,
        sessionApi = true)
      assert(response.statusCode() === 400, response.body())
      assert(json(response).path("code").asText() === "INVALID_REQUEST")
    }
    val absent = call(
      "GET",
      s"/${SessionHandle().identifier}",
      sessionApi = true)
    assert(absent.statusCode() === 404, absent.body())
    assert(json(absent).path("code").asText() === "SESSION_NOT_FOUND")
  }

  test("Save and Delete remain blocked while an allocation is starting or stopping") {
    val profile = createProfile("busy")
    val id = profile.profileId
    val etag = call("GET", s"/$id").headers().firstValue("ETag").get()
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      id,
      ComputeWorkloadType.SQL)
    val busy = call("PATCH", s"/$id", """{"name":"cannot-save"}""", Some(etag))
    assert(busy.statusCode() === 409, busy.body())
    assert(json(busy).path("code").asText() === "COMPUTE_ACTIVE")
    manager.computeAllocations.requestRelease(allocation.id, "owner stopped engine")
    val stopping = call("DELETE", s"/$id", etag = Some(etag))
    assert(stopping.statusCode() === 409, stopping.body())
    assert(json(stopping).path("code").asText() === "COMPUTE_ACTIVE")
  }

  test("acceleration defaults remain OFF and native capability needs no deployment approval") {
    val defaults = json(call("GET", "/default/config"))
    assert(defaults.path("acceleration").asText() === "NONE")
    assert(defaults.path("nativeMemoryPerExecutor").isNull)
    val capabilities = defaults.path("accelerationCapabilities")
    assert(capabilities.path("supportedModes").size() === 2)
    assert(capabilities.path("supportedModes").get(0).asText() === "NONE")
    assert(capabilities.path("supportedModes").get(1).asText() === "GLUTEN_VELOX")
    assert(capabilities.path("nativeMemoryOptions").size() > 0)
    assert(capabilities.path("nativeMemoryCustomizable").asBoolean())
    assert(capabilities.path("unavailableReason").isNull)
    val created = call("POST", body = """{"name":"old-client"}""")
    assert(created.statusCode() === 201, created.body())
    assert(json(created).path("acceleration").asText() === "NONE")
    assert(json(created).path("nativeMemoryPerExecutor").isNull)
    assert(!json(created).path("resourceEstimate").path("complete").asBoolean())
    val native = call(
      "POST",
      body = """{
      "name":"native-api","acceleration":"GLUTEN_VELOX",
      "sparkConfig":{"spark.driver.memory":"1g","spark.executor.memory":"2g",
      "spark.executor.instances":"1"}
    }""")
    assert(native.statusCode() === 201, native.body())
    assert(json(native).path("acceleration").asText() === "GLUTEN_VELOX")
    assert(json(native).path("available").asBoolean())
    assert(json(native).path("resourceEstimate").path("complete").asBoolean())
    assert(manager.computeStore.listOpenAllocationsForProfile(
      json(native).path("profileId").asText()).isEmpty)
    assert(json(call("GET")).size() === 2)
  }

  test("native input rejects explicit null, wrong types, unknown modes and raw launch overrides") {
    Seq(
      """{"name":"bad","acceleration":null}""",
      """{"name":"bad","nativeMemoryPerExecutor":null}""",
      """{"name":"bad","acceleration":true}""",
      """{"name":"bad","acceleration":"VELOX"}""",
      """{"name":"bad","acceleration":"GLUTEN_VELOX","nativeMemoryPerExecutor":1024}""",
      """{"name":"bad","acceleration":"GLUTEN_VELOX","nativeMemoryPerExecutor":"0g"}""",
      """{"name":"bad","nativeMemoryPerExecutor":"1g"}""",
      """{"name":"bad","accelerationCapabilities":{}}""",
      """{"name":"bad","resourceEstimate":{}}""").foreach { body =>
      val result = call("POST", body = body)
      assert(result.statusCode() === 400, result.body())
      assert(json(result).path("code").asText() === "INVALID_REQUEST")
    }
    val profile = createProfile("raw-native")
    val tag = call("GET", s"/${profile.profileId}").headers().firstValue("ETag").get()
    Seq(
      "spark.memory.offHeap.enabled",
      "spark.memory.offHeap.size",
      "spark.gluten.memory.isolation",
      "spark.plugins",
      "spark.executor.extraClassPath",
      "spark.executor.memoryOverhead").foreach { key =>
      val body = s"""{"sparkConfig":{"$key":"1g"}}"""
      assert(call("PATCH", s"/${profile.profileId}", body, Some(tag)).statusCode() === 400)
      val session = s"""{"configs":{"kyuubi.engine.profile.id":"${profile.profileId}",
                       |"$key":"1g"}}""".stripMargin
      assert(call("POST", body = session, sessionApi = true).statusCode() === 400)
    }
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).isEmpty)
  }

  test("stored ON can be read and rolled back; old-client PATCH never silently clears it") {
    val profile = createProfile("stored-native")
    val store = new JDBCEngineProfileStore(conf)
    store.initialize()
    try {
      val stored = store.update(
        profile.copy(acceleration = "GLUTEN_VELOX", nativeMemoryPerExecutor = Some("2g")),
        profile.version).get
      val fetched = call("GET", s"/${profile.profileId}")
      assert(json(fetched).path("acceleration").asText() === "GLUTEN_VELOX")
      assert(json(fetched).path("available").asBoolean())
      val tag = fetched.headers().firstValue("ETag").get()
      currentUser = "bob"
      assert(call("GET", s"/${profile.profileId}").statusCode() === 403)
      currentUser = "alice"
      val renamed =
        call("PATCH", s"/${profile.profileId}", """{"name":"stored-native-renamed"}""", Some(tag))
      assert(renamed.statusCode() === 200, renamed.body())
      assert(json(renamed).path("nativeMemoryPerExecutor").asText() === "2g")
      assert(call(
        "PATCH",
        s"/${profile.profileId}",
        """{"acceleration":"NONE"}""",
        Some(tag)).statusCode() === 412)
      val off = call(
        "PATCH",
        s"/${profile.profileId}",
        """{"acceleration":"NONE"}""",
        Some(renamed.headers().firstValue("ETag").get()))
      assert(off.statusCode() === 200, off.body())
      assert(json(off).path("acceleration").asText() === "NONE")
      assert(json(off).path("nativeMemoryPerExecutor").isNull)
      assert(manager.engineProfiles.getOwned(stored.profileId, alice).version > stored.version)
    } finally store.close()
  }
}
