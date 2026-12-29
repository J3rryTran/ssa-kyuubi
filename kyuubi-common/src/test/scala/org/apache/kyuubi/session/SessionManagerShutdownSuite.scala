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

package org.apache.kyuubi.session

import java.util.concurrent.{CountDownLatch, TimeUnit}

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

class SessionManagerShutdownSuite extends KyuubiFunSuite {

  test("blocked session cleanup cannot starve the engine idle checker") {
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val stopped = new CountDownLatch(1)
    val manager = new NoopSessionManager {
      override protected def isServer: Boolean = false
      override protected def createSession(
          protocol: TProtocolVersion,
          user: String,
          password: String,
          ip: String,
          settings: Map[String, String]): Session =
        new NoopSessionImpl(protocol, user, password, ip, settings, this) {
          override def close(): Unit = {
            entered.countDown()
            release.await()
            super.close()
          }
        }
    }
    manager.initialize(new KyuubiConf(false)
      .set(KyuubiConf.SESSION_CHECK_INTERVAL, 4000L)
      .set(KyuubiConf.SESSION_IDLE_TIMEOUT, 3000L)
      .set(KyuubiConf.ENGINE_CHECK_INTERVAL, 1000L)
      .set(KyuubiConf.ENGINE_IDLE_TIMEOUT, 500L)
      .set(KyuubiConf.ENGINE_EXEC_POOL_SHUTDOWN_TIMEOUT, 100L))
    manager.start()
    try {
      manager.openSession(
        TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V10,
        "test",
        "unused",
        "127.0.0.1",
        Map.empty)
      manager.startTerminatingChecker(() => {
        manager.stop()
        stopped.countDown()
      })
      assert(entered.await(8, TimeUnit.SECONDS))
      assert(manager.getActiveUserSessionCount == 0)
      assert(stopped.await(3, TimeUnit.SECONDS), "idle checker was blocked by session.close")
    } finally {
      release.countDown()
      manager.stop()
    }
  }
}
