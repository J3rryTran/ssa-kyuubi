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

package org.apache.kyuubi.server.compute

import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}

import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doAnswer, never, verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.{KyuubiSessionImpl, KyuubiSessionManager, SessionHandle}

class ComputeEngineFenceSuite extends KyuubiFunSuite {

  test("local fencing never waits for physical session cleanup") {
    val backend = mock[BackendService]
    val manager = mock[KyuubiSessionManager]
    val session = mock[KyuubiSessionImpl]
    val allocation = mock[ComputeAllocation]
    val handle = SessionHandle()
    val release = new CountDownLatch(1)
    when(allocation.id).thenReturn("allocation-test")
    when(session.handle).thenReturn(handle)
    when(session.conf).thenReturn(Map(
      ComputeAllocationService.InternalAllocationIdKey -> "allocation-test"))
    when(manager.allSessions()).thenReturn(Seq(session))
    when(backend.sessionManager).thenReturn(manager)
    doAnswer { _ => release.await(); null }.when(manager).closeSession(any[SessionHandle]())
    val controller = new KyuubiComputeEngineController(new KyuubiConf(false), () => backend)
    val fence = new FutureTask[Unit](() => controller.fenceLocalSessions(allocation))
    val caller = new Thread(fence, "compute-fence-test")
    caller.setDaemon(true)
    caller.start()
    try {
      fence.get(1, TimeUnit.SECONDS)
      verify(session).fenceForEngineStop()
      verify(manager).closeSessionAsync(handle)
      verify(manager, never()).closeSession(any[SessionHandle]())
    } finally {
      release.countDown()
      caller.join(3000)
    }
  }
}
