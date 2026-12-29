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

package org.apache.kyuubi.server.engineprofile

import java.util.concurrent.{CountDownLatch, TimeUnit}
import java.util.concurrent.atomic.AtomicBoolean

import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{doAnswer, never, verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.{ComputeAllocation, ComputeAllocationService, ComputeStore}
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

class ProfileEngineBootstrapShutdownSuite extends KyuubiFunSuite {

  test("warmup does not close its session merely because the driver pod is already running") {
    val backend = mock[BackendService]
    val allocations = mock[ComputeAllocationService]
    val store = mock[ComputeStore]
    val allocation = mock[ComputeAllocation]
    when(allocation.id).thenReturn("warmup-test")
    when(allocation.profileId).thenReturn("profile-test")
    when(allocation.effectiveUser).thenReturn("test")
    when(allocations.isAttachable("warmup-test")).thenReturn(true)
    when(allocations.routingConfiguration(allocation)).thenReturn(Map.empty[String, String])
    val entered = new CountDownLatch(1)
    val ready = new CountDownLatch(1)
    val closed = new CountDownLatch(1)
    val handle = SessionHandle()
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer { invocation =>
      entered.countDown()
      val configuration = invocation.getArgument[Map[String, String]](4)
      if (configuration.get(KyuubiConf.SESSION_ENGINE_LAUNCH_ASYNC.key).contains("false")) {
        assert(ready.await(5, TimeUnit.SECONDS))
      }
      handle
    }
    doAnswer { _ => closed.countDown(); null }.when(backend).closeSession(handle)
    val launcher = new KyuubiProfileEngineLauncher(
      new KyuubiConf(false),
      () => backend,
      allocations,
      store,
      _ => true)
    try {
      launcher.start(allocation)
      assert(entered.await(3, TimeUnit.SECONDS))
      assert(!closed.await(150, TimeUnit.MILLISECONDS), "warmup closed before engine RPC was ready")
      ready.countDown()
      assert(closed.await(3, TimeUnit.SECONDS))
    } finally {
      ready.countDown()
      launcher.close()
    }
  }

  test("an owner stop during warmup is not reported as a new launch failure") {
    val backend = mock[BackendService]
    val allocations = mock[ComputeAllocationService]
    val store = mock[ComputeStore]
    val allocation = mock[ComputeAllocation]
    when(allocation.id).thenReturn("cancel-warmup")
    when(allocation.profileId).thenReturn("profile-test")
    when(allocation.effectiveUser).thenReturn("test")
    val active = new AtomicBoolean(true)
    when(allocations.isAttachable("cancel-warmup")).thenAnswer(_ => active.get())
    when(allocations.routingConfiguration(allocation)).thenReturn(Map.empty[String, String])
    val entered = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer { _ =>
      entered.countDown()
      assert(release.await(5, TimeUnit.SECONDS))
      throw new InterruptedException("warmup stopped by owner")
    }
    val launcher = new KyuubiProfileEngineLauncher(
      new KyuubiConf(false),
      () => backend,
      allocations,
      store,
      _ => true)
    try {
      launcher.start(allocation)
      assert(entered.await(3, TimeUnit.SECONDS))
      active.set(false)
    } finally {
      release.countDown()
      launcher.close()
    }
    verify(store, never()).recordLaunchFailure(anyString(), anyString())
    verify(allocations, never()).requestRelease(anyString(), anyString())
  }
}
