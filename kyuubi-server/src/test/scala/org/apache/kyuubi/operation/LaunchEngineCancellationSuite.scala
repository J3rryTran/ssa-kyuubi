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

package org.apache.kyuubi.operation

import java.util.concurrent.{CancellationException, CountDownLatch, FutureTask, TimeUnit}

import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito.{doAnswer, never, verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.session.{KyuubiSessionImpl, KyuubiSessionManager, SessionHandle}
import org.apache.kyuubi.util.ThreadUtils

class LaunchEngineCancellationSuite extends KyuubiFunSuite {

  private class TestLaunch(session: KyuubiSessionImpl) extends LaunchEngine(session, false) {
    def startForTest(): Unit = {
      beforeRun()
      runInternal()
    }
  }

  private def session(manager: KyuubiSessionManager): KyuubiSessionImpl = {
    val session = mock[KyuubiSessionImpl]
    when(manager.getConf).thenReturn(new KyuubiConf(false))
    when(session.sessionManager).thenReturn(manager)
    when(session.user).thenReturn("test")
    when(session.handle).thenReturn(SessionHandle())
    session
  }

  test("closing LaunchEngine cancels and interrupts startup already in progress") {
    val manager = mock[KyuubiSessionManager]
    val current = session(manager)
    val executor = ThreadUtils.newDaemonFixedThreadPool(1, "cancel-launch-test")
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    val exited = new CountDownLatch(1)
    when(manager.submitBackgroundOperation(any[Runnable]())).thenAnswer { invocation =>
      executor.submit(invocation.getArgument[Runnable](0))
    }
    doAnswer { _ =>
      entered.countDown()
      try release.await()
      finally exited.countDown()
      null
    }.when(current).openEngineSession(any())
    val operation = new TestLaunch(current)
    val caller = new FutureTask[Unit](() => {
      intercept[CancellationException] { operation.startForTest() }
      ()
    })
    val thread = new Thread(caller, "cancel-launch-caller")
    thread.setDaemon(true)
    thread.start()
    try {
      assert(entered.await(3, TimeUnit.SECONDS))
      operation.close()
      assert(operation.getBackgroundHandle.isCancelled)
      assert(exited.await(1, TimeUnit.SECONDS))
      caller.get(2, TimeUnit.SECONDS)
      verify(current).cancelPendingEngineLaunch()
    } finally {
      release.countDown()
      executor.shutdownNow()
      thread.join(3000)
    }
  }

  test("closing before the startup future is published cancels that future too") {
    val manager = mock[KyuubiSessionManager]
    val current = session(manager)
    val submitting = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    when(manager.submitBackgroundOperation(any[Runnable]())).thenAnswer { invocation =>
      val future = new FutureTask[Unit](invocation.getArgument[Runnable](0), ())
      submitting.countDown()
      assert(release.await(5, TimeUnit.SECONDS))
      future
    }
    val operation = new TestLaunch(current)
    val caller = new FutureTask[Unit](() => {
      intercept[CancellationException] { operation.startForTest() }
      ()
    })
    val thread = new Thread(caller, "cancel-before-publish-caller")
    thread.setDaemon(true)
    thread.start()
    try {
      assert(submitting.await(3, TimeUnit.SECONDS))
      operation.close()
      release.countDown()
      caller.get(2, TimeUnit.SECONDS)
      assert(operation.getBackgroundHandle.isCancelled)
      verify(current, never()).openEngineSession(any())
    } finally {
      release.countDown()
      thread.join(3000)
    }
  }
}
