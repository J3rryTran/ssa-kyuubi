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

package org.apache.kyuubi.engine

import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}

import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito.{verifyNoInteractions, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.client.DiscoveryClient
import org.apache.kyuubi.plugin.GroupProvider

class EngineRefCancellationSuite extends KyuubiFunSuite {

  private def reference: EngineRef = new EngineRef(
    new KyuubiConf(false).set(KyuubiConf.ENGINE_SHARE_LEVEL, "CONNECTION"),
    "test",
    false,
    mock[GroupProvider],
    "cancelled-engine-reference",
    null)

  test("cancelled launch never accesses discovery or starts a submit process") {
    val engine = reference
    val discovery = mock[DiscoveryClient]
    engine.cancelPendingLaunch()
    intercept[InterruptedException] { engine.getOrCreate(discovery) }
    verifyNoInteractions(discovery)
  }

  test("cancellation during discovery is checked again before engine creation") {
    val engine = reference
    val discovery = mock[DiscoveryClient]
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    when(discovery.getServerHost(anyString())).thenAnswer { _ =>
      entered.countDown()
      assert(release.await(5, TimeUnit.SECONDS))
      None
    }
    val task = new FutureTask[Unit](() => {
      intercept[InterruptedException] { engine.getOrCreate(discovery) }
      ()
    })
    val thread = new Thread(task, "cancel-discovery-test")
    thread.setDaemon(true)
    thread.start()
    try {
      assert(entered.await(2, TimeUnit.SECONDS))
      engine.cancelPendingLaunch()
      release.countDown()
      task.get(2, TimeUnit.SECONDS)
    } finally {
      release.countDown()
      thread.join(3000)
    }
  }
}
