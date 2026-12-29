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

import java.nio.charset.StandardCharsets

import scala.collection.mutable.ArrayBuffer

import org.apache.kyuubi.ha.client.DiscoveryClientProvider.withDiscoveryClient
import org.apache.kyuubi.server.engineprofile._

class EngineProfileRuntimeSuite extends ComputeTestBase {

  private class StubController extends ComputeEngineController {
    var state: ComputeEngineResourceState.Value = ComputeEngineResourceState.RUNNING
    override def observe(allocation: ComputeAllocation): ComputeEngineObservation =
      ComputeEngineObservation(state, allocation.engineReferenceId)
    override def terminate(
        allocation: ComputeAllocation,
        observation: ComputeEngineObservation): ComputeEngineObservation = {
      state = ComputeEngineResourceState.TERMINATED
      observe(allocation)
    }
  }

  private class StubLauncher extends EngineProfileEngineLauncher {
    val starts: ArrayBuffer[String] = ArrayBuffer.empty
    var fail = false
    override def start(allocation: ComputeAllocation): Unit = {
      if (fail) {
        throw new IllegalStateException("bootstrap dispatch rejected")
      }
      starts += allocation.id
    }
  }

  private def runtime(engine: StubController, launcher: StubLauncher): EngineProfileRuntimeService =
    new EngineProfileRuntimeService(
      conf,
      manager.engineProfiles,
      manager.computeAllocations,
      manager.computeStore,
      engine,
      launcher)

  test("Start and Run share an allocation and another replica observes pending bootstrap") {
    val profile = createProfile("warmup")
    val engine = new StubController
    val launcher = new StubLauncher
    val first = runtime(engine, launcher)
    val secondLauncher = new StubLauncher
    val second = runtime(engine, secondLauncher)

    val started = first.start(alice, profile.profileId)
    assert(started.state === EngineProfileRuntimeService.STARTING)
    assert(second.status(alice, profile.profileId).state === EngineProfileRuntimeService.STARTING)
    second.start(alice, profile.profileId)
    val run = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    assert(started.allocationId.contains(run.id))
    assert(launcher.starts.toSeq === Seq(run.id))
    assert(secondLauncher.starts.isEmpty)
  }

  test("Stop is idempotent for its allocation and cannot stop a replacement or JOB") {
    val profile = createProfile("stop")
    val engine = new StubController
    val runtimeService = runtime(engine, new StubLauncher)
    val first = runtimeService.start(alice, profile.profileId)
    val firstId = first.allocationId.get
    val stopping = runtimeService.stop(alice, profile.profileId, firstId)
    assert(stopping.state === EngineProfileRuntimeService.STOPPING)
    val reconciler = new ComputeLifecycleReconciler(
      conf,
      manager.computeStore,
      engine,
      "runtime-cleanup",
      () => System.currentTimeMillis() + 10000L)
    reconciler.reconcile()
    assert(manager.computeStore.getAllocation(firstId).exists(
      _.state == ComputeAllocationState.RELEASED))

    val replacement = runtimeService.start(alice, profile.profileId)
    assert(!replacement.allocationId.contains(firstId))
    runtimeService.stop(alice, profile.profileId, firstId)
    assert(manager.computeStore.getAllocation(replacement.allocationId.get).exists(
      _.state == ComputeAllocationState.STARTING))

    val job = manager.computeAllocations.reserveJob(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK,
      ComputeTriggerType.SCHEDULE,
      "job-run",
      "job-attempt")
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      runtimeService.stop(alice, profile.profileId, job.id)
    }
    assert(manager.computeStore.getAllocation(job.id).exists(
      _.state == ComputeAllocationState.RESERVED))
  }

  test("dispatch failure remains visible after successful cleanup") {
    val profile = createProfile("failed-start")
    val engine = new StubController
    engine.state = ComputeEngineResourceState.TERMINATED
    val launcher = new StubLauncher
    launcher.fail = true
    val runtimeService = runtime(engine, launcher)
    intercept[IllegalStateException] {
      runtimeService.start(alice, profile.profileId)
    }
    val reconciler = new ComputeLifecycleReconciler(
      conf,
      manager.computeStore,
      engine,
      "failed-launch-cleanup",
      () => System.currentTimeMillis() + 10000L)
    reconciler.reconcile()
    assert(runtimeService.status(alice, profile.profileId).state ===
      EngineProfileRuntimeService.FAILED)
  }

  test("residual discovery after release retains STOPPING and the old allocation identity") {
    val profile = createProfile("residual-discovery")
    val launcher = new StubLauncher
    val service = runtime(new StubController, launcher)
    val started = service.start(alice, profile.profileId)
    val allocation = manager.computeStore.getAllocation(started.allocationId.get).get
    service.stop(alice, profile.profileId, allocation.id)
    manager.computeAllocations.completeRelease(allocation.id)
    withDiscoveryClient(conf) { discovery =>
      val namespace = s"/${allocation.discoveryNamespace}/${allocation.effectiveUser}/" +
        allocation.subdomain
      val path = discovery.create(s"$namespace/version=1.10.3;refId=old-engine", "EPHEMERAL")
      discovery.setData(path, "127.0.0.1:19999".getBytes(StandardCharsets.UTF_8))
      val stopping = service.status(alice, profile.profileId)
      assert(stopping.state === EngineProfileRuntimeService.STOPPING)
      assert(stopping.allocationId.contains(allocation.id))
      assert(stopping.engineCount === 0)
      assert(launcher.starts.toSeq === Seq(allocation.id))
      discovery.delete(path)
      assert(service.status(alice, profile.profileId).state === EngineProfileRuntimeService.STOPPED)
    }
    val replacement = service.start(alice, profile.profileId)
    assert(replacement.state === EngineProfileRuntimeService.STARTING)
    assert(!replacement.allocationId.contains(allocation.id))
  }

  test("legacy discovery without managed allocation history remains visible") {
    val profile = createProfile("legacy-discovery")
    val snapshot = manager.engineProfiles.snapshotForUse(profile.profileId, alice)
    withDiscoveryClient(conf) { discovery =>
      val namespace = s"${conf.get(org.apache.kyuubi.ha.HighAvailabilityConf.HA_NAMESPACE)}_" +
        s"${org.apache.kyuubi.KYUUBI_VERSION}_USER_SPARK_SQL/${alice.user}/${snapshot.subdomain}"
      val path = discovery.createAndGetServiceNode(conf, namespace, "127.0.0.1:19999")
      val observed = runtime(new StubController, new StubLauncher).status(alice, profile.profileId)
      assert(observed.state === EngineProfileRuntimeService.RUNNING)
      assert(observed.engineCount === 1)
      assert(observed.allocationId.isEmpty)
      discovery.delete(path)
    }
  }

  test("manager validates and closes resources after partial initialization fails") {
    val failed = new ComputeManager(
      () => throw new IllegalStateException("backend must not be called"),
      (_, _) => throw new IllegalStateException("controller factory failed"))
    intercept[IllegalStateException] {
      failed.initialize(conf)
    }
    intercept[Exception] {
      failed.computeStore.healthCheck()
    }
  }
}
