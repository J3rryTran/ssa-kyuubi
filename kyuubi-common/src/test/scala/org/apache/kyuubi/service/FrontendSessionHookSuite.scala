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

package org.apache.kyuubi.service

import scala.collection.JavaConverters._

import org.mockito.Mockito.{verify, verifyNoInteractions, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiReservedKeys._
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift._

class FrontendSessionHookSuite extends KyuubiFunSuite {
  private val protocol = TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11

  private class TestServer(backend: AbstractBackendService) extends Serverable("session-hook") {
    override val backendService: AbstractBackendService = backend
    override val frontendServices: Seq[AbstractFrontendService] = Nil
    override protected def stopServer(): Unit = {}
  }

  private class TestFrontend(override val serverable: Serverable)
    extends TFrontendService("session-hook-frontend") {
    override val discoveryService: Option[Service] = None
    override protected def serverHost: Option[String] = Some("127.0.0.1")
    override protected def portNum: Int = 0
    override def connectionUrl: String = "127.0.0.1:10009"
    override protected def getRealUserAndSessionUser(req: TOpenSessionReq): (String, String) =
      "trusted-service" -> "alice"
    override protected def getIpAddress: String = "127.0.0.2"
    override protected def stopServer(): Unit = {}
    override def run(): Unit = {}

    def open(request: TOpenSessionReq): SessionHandle =
      getSessionHandle(request, new TOpenSessionResp)
  }

  test("the common Thrift entrypoint forwards authenticated identities through the server hook") {
    val backend = mock[AbstractBackendService]
    val expected = SessionHandle()
    var captured = Map.empty[String, String]
    var identities = "" -> ""
    val server = new TestServer(backend) {
      override def openFrontendSession(
          selectedProtocol: TProtocolVersion,
          authenticatedUser: String,
          sessionUser: String,
          password: String,
          ipAddress: String,
          configuration: Map[String, String]): SessionHandle = {
        identities = authenticatedUser -> sessionUser
        captured = configuration
        assert(ipAddress === "127.0.0.2")
        expected
      }
    }
    val request = new TOpenSessionReq(protocol)
    request.setUsername("untrusted-request-name")
    request.setPassword("")
    request.setConfiguration(Map(
      "kyuubi.engine.profile.id" -> "profile-one",
      KYUUBI_CLIENT_IP_KEY -> "forged-ip",
      KYUUBI_SESSION_REAL_USER_KEY -> "forged-user").asJava)
    assert(new TestFrontend(server).open(request) === expected)
    assert(identities === ("trusted-service" -> "alice"))
    assert(captured("kyuubi.engine.profile.id") === "profile-one")
    assert(captured(KYUUBI_CLIENT_IP_KEY) === "127.0.0.2")
    assert(captured(KYUUBI_SESSION_REAL_USER_KEY) === "trusted-service")
    verifyNoInteractions(backend)
  }

  test("engine and non-Kyuubi Serverable implementations retain the default backend path") {
    val backend = mock[AbstractBackendService]
    val expected = SessionHandle()
    val config = Map("spark.sql.shuffle.partitions" -> "4")
    when(backend.openSession(protocol, "alice", "", "127.0.0.2", config)).thenReturn(expected)
    val server = new TestServer(backend)
    assert(server.openFrontendSession(
      protocol,
      "trusted-service",
      "alice",
      "",
      "127.0.0.2",
      config) === expected)
    verify(backend).openSession(protocol, "alice", "", "127.0.0.2", config)
  }
}
