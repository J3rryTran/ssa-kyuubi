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
import java.util.UUID
import javax.ws.rs.ForbiddenException

import com.fasterxml.jackson.databind.ObjectMapper
import org.eclipse.jetty.server.{Server => JettyServer, ServerConnector}
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.when
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.{KyuubiRestFrontendService, KyuubiServer}
import org.apache.kyuubi.server.compute._

/** Real HTTP/Jersey/error projection; FE identities are a fixture, not an LDAP E2E test. */
class ManagedComputeResourceSuite extends ComputeTestBase {
  private var jetty: JettyServer = _
  private var root: String = _
  private var caller = "dbt-runner"
  private val mapper = new ObjectMapper
  private val client = HttpClient.newHttpClient()

  override protected def configureTest(settings: KyuubiConf): Unit = {
    settings.set(KyuubiConf.AUTHENTICATION_METHOD, Seq("LDAP"))
      .set(ComputeConf.COMPUTE_MANAGED_ENABLED, true)
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    caller = "dbt-runner"
    val fe = mock[KyuubiRestFrontendService]
    val server = mock[KyuubiServer]
    when(server.computeManager).thenReturn(Some(manager))
    when(fe.serverable).thenReturn(server)
    when(fe.getConf).thenReturn(conf)
    when(fe.securityEnabled).thenReturn(true)
    when(fe.getRealUser()).thenAnswer(new Answer[String] {
      override def answer(invocation: InvocationOnMock): String = caller
    })
    when(fe.getSessionUser(any[String]())).thenAnswer(new Answer[String] {
      override def answer(invocation: InvocationOnMock): String = {
        val proxy = invocation.getArgument[String](0)
        if (Set("alice", "bob").contains(proxy)) proxy
        else throw new ForbiddenException("proxy user is not allowed")
      }
    })
    jetty = new JettyServer(0)
    jetty.setHandler(ApiRootResource.getServletHandler(fe))
    jetty.start()
    val port = jetty.getConnectors.head.asInstanceOf[ServerConnector].getLocalPort
    root = s"http://127.0.0.1:$port/api/v1/compute/jobs"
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
      suffix: String,
      body: String = "",
      proxy: String = "alice"): HttpResponse[String] = {
    val builder = HttpRequest.newBuilder(URI.create(root + suffix))
      .header("Content-Type", "application/json")
      .header("X-Kyuubi-Proxy-User", proxy)
      .method(method, HttpRequest.BodyPublishers.ofString(body))
    client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
  }

  private def reserveBody(profile: String, attempt: String = UUID.randomUUID().toString): String =
    s"""{"profileId":"$profile","runId":"11111111-1111-1111-1111-111111111111",
       |"attemptId":"$attempt","workloadType":"DBT","triggerType":"SCHEDULE"}""".stripMargin

  test("HTTP reserve is idempotent, binding is secret-only-on-issuance and status is no-store") {
    val body = reserveBody(createProfile("http").profileId)
    val created = call("POST", "", body)
    assert(created.statusCode() === 201, created.body())
    val id = mapper.readTree(created.body()).get("allocationId").asText()
    assert(call("POST", "", body).body() === created.body())
    assert(!created.body().contains("token"))
    val issued = call("POST", s"/$id/bindings", "{}")
    assert(issued.statusCode() === 201, issued.body())
    val token = mapper.readTree(issued.body()).get("token").asText()
    val status = call("GET", s"/$id")
    assert(status.statusCode() === 200)
    assert(status.headers().firstValue("Cache-Control").get() === "no-store")
    assert(!status.body().contains(token))
    assert(call("POST", s"/$id:heartbeat", "{}").statusCode() === 200)
    val done = call("POST", s"/$id:complete", """{"outcome":"SUCCEEDED"}""")
    assert(done.statusCode() === 202, done.body())
    assert(mapper.readTree(done.body()).get("cleanupState").asText() === "PENDING")
    val conflict = call("POST", s"/$id:cancel", "{}")
    assert(conflict.statusCode() === 409)
    assert(mapper.readTree(conflict.body()).get("code").asText() === "MANAGED_JOB_CONFLICT")
  }

  test("body identity, raw launch settings and wrong effective user cannot bypass authorization") {
    val body = reserveBody(createProfile("private-http").profileId)
    assert(call("POST", "", body.dropRight(1) + ""","owner":"bob"}""").statusCode() === 400)
    assert(call(
      "POST",
      "",
      body.dropRight(1) +
        ""","sparkConfig":{"spark.driver.memory":"99g"}}""").statusCode() === 400)
    val created = call("POST", "", body)
    val id = mapper.readTree(created.body()).get("allocationId").asText()
    assert(call("GET", s"/$id", proxy = "bob").statusCode() === 404)
    assert(call("GET", s"/$id", proxy = "mallory").statusCode() === 403)
    caller = "notebook-runner"
    assert(call("POST", s"/$id/bindings", "{}").statusCode() === 404)
    caller = "alice"
    assert(call("GET", s"/$id").statusCode() === 403)
  }

  test("disabled feature rejects new work and does not create an allocation") {
    conf.set(ComputeConf.COMPUTE_MANAGED_ENABLED, false)
    val response = call("POST", "", reserveBody(createProfile("disabled-http").profileId))
    assert(response.statusCode() === 400)
    assert(mapper.readTree(response.body()).get("code").asText() === "UNSUPPORTED_CAPABILITY")
    assert(manager.computeStore.countOpenJobAllocations(None) === 0)
  }
}
