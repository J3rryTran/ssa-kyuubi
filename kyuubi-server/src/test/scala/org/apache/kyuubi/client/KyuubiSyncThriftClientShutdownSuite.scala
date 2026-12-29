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

package org.apache.kyuubi.client

import java.net.{InetAddress, ServerSocket}
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}

import scala.concurrent.duration._

import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{times, verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.{KyuubiFunSuite, KyuubiSQLException}
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.service.authentication.PlainSASLHelper
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift._
import org.apache.kyuubi.shaded.thrift.server.TThreadPoolServer
import org.apache.kyuubi.shaded.thrift.transport.{TSaslClientTransport, TServerSocket, TSocket, TTransportException}

class KyuubiSyncThriftClientShutdownSuite extends KyuubiFunSuite {

  private def withRemote(blocked: String, aliveProbe: Boolean = false)(
      test: (KyuubiSyncThriftClient, CountDownLatch, TCLIService.Iface) => Unit): Unit = {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val ok = new TStatus(TStatusCode.SUCCESS_STATUS)
    val service = mock[TCLIService.Iface]
    when(service.OpenSession(any[TOpenSessionReq]())).thenAnswer { _ =>
      val response = new TOpenSessionResp()
      response.setStatus(ok)
      response.setServerProtocolVersion(TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V10)
      response.setSessionHandle(SessionHandle().toTSessionHandle)
      response
    }
    when(service.CloseSession(any[TCloseSessionReq]())).thenAnswer { _ =>
      if (blocked == "close") {
        entered.countDown()
        release.await()
      }
      new TCloseSessionResp(ok)
    }
    when(service.GetInfo(any[TGetInfoReq]())).thenAnswer { _ =>
      entered.countDown()
      release.await()
      val response = new TGetInfoResp()
      response.setStatus(ok)
      response.setInfoValue(TGetInfoValue.stringValue("test"))
      response
    }
    val conf = new KyuubiConf(false)
      .set(KyuubiConf.ENGINE_SESSION_CLOSE_TIMEOUT, 200L)
      .set(KyuubiConf.ENGINE_ALIVE_PROBE_ENABLED, aliveProbe)
    val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val server = new TThreadPoolServer(new TThreadPoolServer.Args(new TServerSocket(listener))
      .processorFactory(PlainSASLHelper.getProcessFactory(service))
      .transportFactory(PlainSASLHelper.getTransportFactory("NONE", conf))
      .stopTimeoutVal(2))
    val serving = new Thread(() => server.serve(), "client-shutdown-test-server")
    serving.setDaemon(true)
    serving.start()
    val client = KyuubiSyncThriftClient.createClient(
      "test",
      "unused",
      "127.0.0.1",
      listener.getLocalPort,
      conf)
    try {
      client.openSession(
        TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V10,
        "test",
        "unused",
        Map.empty)
      test(client, entered, service)
    } finally {
      release.countDown()
      client.abort()
      server.stop()
      serving.join(5000)
      assert(!serving.isAlive)
    }
  }

  test("CloseSession has a bounded RPC deadline") {
    withRemote("close") { (client, entered, _) =>
      val started = System.nanoTime()
      intercept[KyuubiSQLException] { client.closeSession() }
      assert(entered.await(1, TimeUnit.SECONDS))
      assert(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000)
      assert(client.engineConnectionClosed)
    }
  }

  private def withBlockedRequest(client: KyuubiSyncThriftClient, entered: CountDownLatch)(
      close: => Unit): Unit = {
    val request = new FutureTask[Unit](() => {
      intercept[Exception] { client.getInfo(TGetInfoType.CLI_DBMS_VER) }
      ()
    })
    val caller = new Thread(request, "blocked-engine-client-test")
    caller.setDaemon(true)
    caller.start()
    try {
      assert(entered.await(2, TimeUnit.SECONDS))
      close
      request.get(2, TimeUnit.SECONDS)
      assert(client.engineConnectionClosed)
    } finally {
      client.abort()
      caller.join(3000)
    }
  }

  test("CloseSession cannot wait indefinitely for a client lock held by another RPC") {
    withRemote("info") { (client, entered, _) =>
      withBlockedRequest(client, entered) {
        intercept[KyuubiSQLException] { client.closeSession() }
      }
    }
  }

  test("abort releases blocked RPC callers without waiting for the remote service") {
    withRemote("info") { (client, entered, _) =>
      withBlockedRequest(client, entered) { client.abort() }
    }
  }

  test("normal close still sends CloseSession before aborting transports") {
    withRemote("") { (client, _, service) =>
      client.closeSession()
      verify(service).CloseSession(any[TCloseSessionReq]())
      assert(client.engineConnectionClosed)
    }
  }

  test("closing the client closes its probe connection and makes probe sessions disposable") {
    withRemote("", aliveProbe = true) { (client, _, service) =>
      val requests = ArgumentCaptor.forClass(classOf[TOpenSessionReq])
      verify(service, times(2)).OpenSession(requests.capture())
      val probe = requests.getAllValues.get(1).getConfiguration
      assert(probe.get(KyuubiConf.SESSION_CLOSE_ON_DISCONNECT.key) == "true")
      client.closeSession()
      val transport = client.getEngineAliveProbeProtocol.get.getTransport
      val socket = transport.asInstanceOf[TSaslClientTransport].getUnderlyingTransport
        .asInstanceOf[TSocket]
      assert(Option(socket.getSocket).forall(_.isClosed))
      eventually(timeout(2.seconds)) { assert(!transport.isOpen) }
    }
  }

  test("login timeout also bounds an incomplete SASL handshake") {
    val listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress)
    val conf = new KyuubiConf(false).set(KyuubiConf.ENGINE_LOGIN_TIMEOUT, 200L)
    try {
      val started = System.nanoTime()
      intercept[TTransportException] {
        KyuubiSyncThriftClient.createClient(
          "test",
          "unused",
          "127.0.0.1",
          listener.getLocalPort,
          conf)
      }
      assert(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 2000)
      listener.accept().close()
    } finally {
      listener.close()
    }
  }
}
