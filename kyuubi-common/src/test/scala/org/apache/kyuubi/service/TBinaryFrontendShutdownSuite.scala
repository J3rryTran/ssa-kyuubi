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

import java.net.{ServerSocket, Socket}
import java.util.concurrent.{CountDownLatch, ExecutionException, FutureTask, TimeUnit}
import javax.net.ssl.SSLContext

import scala.collection.JavaConverters._
import scala.concurrent.duration._

import org.apache.kyuubi.{KyuubiFunSuite, Utils}
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.service.authentication.PlainSASLHelper
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift._
import org.apache.kyuubi.shaded.thrift.protocol.TBinaryProtocol
import org.apache.kyuubi.shaded.thrift.transport.{TSocket, TTransportException}

class TBinaryFrontendShutdownSuite extends KyuubiFunSuite {

  private def withServer(f: NoopTBinaryFrontendServer => Unit): Unit = {
    val server = new NoopTBinaryFrontendServer()
    server.initialize(KyuubiConf()
      .set(KyuubiConf.FRONTEND_THRIFT_BINARY_BIND_HOST.key, "127.0.0.1")
      .set(KyuubiConf.FRONTEND_THRIFT_BINARY_BIND_PORT, 0)
      .set(KyuubiConf.AUTHENTICATION_METHOD, Seq("NONE")))
    server.start()
    try {
      f(server)
    } finally {
      server.stop()
    }
  }

  private def handlerThread: Thread = {
    var handler: Option[Thread] = None
    eventually(timeout(5.seconds)) {
      handler = Thread.getAllStackTraces.keySet().asScala.find {
        _.getName.startsWith("NoopThriftBinaryFrontendHandler-Pool")
      }
      assert(handler.nonEmpty)
    }
    handler.get
  }

  private def checkAuthenticatedClient(expireSession: Boolean): Unit = withServer { server =>
    val frontend = server.frontendServices.head
    val Array(host, port) = frontend.connectionUrl.split(":")
    val transport = PlainSASLHelper.getPlainTransport(
      Utils.currentUser,
      "anonymous",
      new TSocket(host, port.toInt))
    var handler: Thread = null
    try {
      transport.open()
      val client = new TCLIService.Client(new TBinaryProtocol(transport))
      val request = new TOpenSessionReq(TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V10)
      request.setUsername(Utils.currentUser)
      request.setPassword("anonymous")
      val response = client.OpenSession(request)
      assert(response.getStatus.getStatusCode == TStatusCode.SUCCESS_STATUS)
      assert(server.backendService.sessionManager.getActiveUserSessionCount == 1)
      if (expireSession) {
        server.backendService.sessionManager.closeSession(SessionHandle(response.getSessionHandle))
      }
      handler = handlerThread
      frontend.stop()
      handler.join(3000)
      assert(!handler.isAlive, "Thrift handler is still waiting on the retained client connection")
      assert(server.backendService.sessionManager.getActiveUserSessionCount == 0)
    } finally {
      transport.close()
      if (handler != null) handler.join(3000)
    }
  }

  test("shutdown closes a retained transport after its session has expired") {
    checkAuthenticatedClient(expireSession = true)
  }

  test("shutdown disconnects clients and preserves session cleanup") {
    checkAuthenticatedClient(expireSession = false)
  }

  test("shutdown closes a connection that has not completed SASL negotiation") {
    withServer { server =>
      val frontend = server.frontendServices.head
      val Array(host, port) = frontend.connectionUrl.split(":")
      val socket = new Socket(host, port.toInt)
      var handler: Thread = null
      try {
        handler = handlerThread
        frontend.stop()
        handler.join(3000)
        assert(!handler.isAlive, "Thrift handler is still waiting for the SASL handshake")
      } finally {
        socket.close()
        if (handler != null) handler.join(3000)
      }
    }
  }

  test("shutdown closes a socket still waiting for the TLS handshake") {
    val listener = SSLContext.getDefault.getServerSocketFactory.createServerSocket(0)
    val server = new FrontendTServerSocket(listener)
    val socket = new Socket("127.0.0.1", listener.getLocalPort)
    val accepted = server.accept()
    val reading = new CountDownLatch(1)
    val read = new FutureTask[Unit](() => {
      reading.countDown()
      intercept[TTransportException] { accepted.read(new Array[Byte](1), 0, 1) }
      ()
    })
    val worker = new Thread(read, "thrift-tls-handshake")
    worker.setDaemon(true)
    worker.start()
    try {
      assert(reading.await(5, TimeUnit.SECONDS))
      server.close()
      read.get(5, TimeUnit.SECONDS)
    } finally {
      socket.close()
      server.close()
      worker.join(3000)
    }
  }

  test("a connection accepted concurrently with shutdown is closed instead of registered") {
    val accepted = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val listener = new ServerSocket(0) {
      override def accept(): Socket = {
        val socket = super.accept()
        accepted.countDown()
        assert(release.await(5, TimeUnit.SECONDS))
        socket
      }
    }
    val server = new FrontendTServerSocket(listener)
    val socket = new Socket("127.0.0.1", listener.getLocalPort)
    socket.setSoTimeout(5000)
    val accept = new FutureTask[TSocket](() => server.accept())
    val worker = new Thread(accept, "thrift-accept-during-shutdown")
    worker.setDaemon(true)
    worker.start()
    try {
      assert(accepted.await(5, TimeUnit.SECONDS))
      server.close()
      release.countDown()
      val error = intercept[ExecutionException] { accept.get(5, TimeUnit.SECONDS) }
      assert(error.getCause.isInstanceOf[TTransportException])
      assert(socket.getInputStream.read() == -1)
    } finally {
      release.countDown()
      socket.close()
      server.close()
      worker.join(3000)
    }
  }
}
