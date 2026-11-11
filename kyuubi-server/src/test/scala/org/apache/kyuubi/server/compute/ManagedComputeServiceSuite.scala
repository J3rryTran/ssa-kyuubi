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

import java.util.UUID
import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.ComputeConf._

class ManagedComputeServiceSuite extends ComputeTestBase {
  override protected def configureTest(settings: KyuubiConf): Unit = {
    settings.set(KyuubiConf.AUTHENTICATION_METHOD, Seq("LDAP"))
      .set(COMPUTE_MANAGED_ENABLED, true)
  }

  private def reserveRequest(profileId: String): ReserveManagedCompute = ReserveManagedCompute(
    profileId,
    UUID.randomUUID().toString,
    UUID.randomUUID().toString,
    ComputeWorkloadType.DBT,
    ComputeTriggerType.SCHEDULE)

  test("reserve is idempotent and a JOB snapshot is distinct from interactive compute") {
    val profile = createProfile("managed")
    val request = reserveRequest(profile.profileId)
    val interactive = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    val first = manager.managedCompute.reserve("dbt-runner", alice, request)
    val retry = manager.managedCompute.reserve("dbt-runner", alice, request)
    assert(first.allocationId === retry.allocationId)
    val job = manager.computeStore.getAllocation(first.allocationId).get
    assert(job.subdomain.startsWith("job-"))
    assert(job.subdomain !== interactive.subdomain)
    assert(job.launchSnapshot.sparkConfig === interactive.launchSnapshot.sparkConfig)
    assert(job.managedRunnerUser.contains("dbt-runner"))
    assert(manager.computeStore.countOpenJobAllocations(None) === 1)
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.managedCompute.reserve(
        "dbt-runner",
        alice,
        request.copy(runId =
          UUID.randomUUID().toString))
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.managedCompute.reserve("notebook-runner", alice, request)
    }
    interceptCompute(ComputeErrorCode.COMPUTE_ACTIVE) {
      manager.engineProfiles.update(profile.profileId, alice, this.request("changed"))
    }
    interceptCompute(ComputeErrorCode.COMPUTE_ACTIVE) {
      manager.engineProfiles.delete(profile.profileId, alice)
    }
  }

  test("parallel replicas reserve exactly one allocation for the same attempt") {
    val request = reserveRequest(createProfile("parallel").profileId)
    val peerStore = new JDBCComputeStore(conf)
    val peerAllocations = ComputeAllocationService.create(conf, peerStore, manager.engineProfiles)
    peerAllocations.initialize()
    val peerBindings = new ComputeBindingService(conf, peerStore, peerAllocations)
    val peer = new ManagedComputeService(conf, peerStore, peerAllocations, peerBindings)
    val executor = Executors.newFixedThreadPool(2)
    val ready = new CountDownLatch(2)
    val start = new CountDownLatch(1)
    try {
      val calls = Seq(manager.managedCompute, peer).map { service =>
        executor.submit(new Callable[String] {
          override def call(): String = {
            ready.countDown()
            assert(start.await(10, TimeUnit.SECONDS))
            service.reserve("dbt-runner", alice, request).allocationId
          }
        })
      }
      assert(ready.await(10, TimeUnit.SECONDS))
      start.countDown()
      assert(calls.head.get(20, TimeUnit.SECONDS) === calls(1).get(20, TimeUnit.SECONDS))
      assert(peerStore.countOpenJobAllocations(None) === 1)
    } finally {
      start.countDown()
      executor.shutdownNow()
      peerAllocations.close()
      peerStore.close()
    }
  }

  test("terminal outcome is durable and independent of physical cleanup") {
    val profile = createProfile("finish")
    val interactive = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.SQL)
    val request = reserveRequest(profile.profileId)
    val job = manager.managedCompute.reserve("dbt-runner", alice, request)
    val issued = manager.managedCompute.issueBinding("dbt-runner", alice, job.allocationId)
    val done = manager.managedCompute.complete("dbt-runner", alice, job.allocationId, "SUCCEEDED")
    assert(done.workloadState === "SUCCEEDED")
    assert(done.allocationState === "RELEASING")
    assert(done.cleanupState === "PENDING")
    assert(manager.computeStore.getBinding(issued.bindingId).get.revokedAt.nonEmpty)
    assert(manager.computeAllocations.isAttachable(interactive.id))
    assert(manager.managedCompute.complete(
      "dbt-runner",
      alice,
      job.allocationId,
      "SUCCEEDED").workloadState === "SUCCEEDED")
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.managedCompute.complete("dbt-runner", alice, job.allocationId, "FAILED")
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.managedCompute.heartbeat("dbt-runner", alice, job.allocationId)
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.managedCompute.issueBinding("dbt-runner", alice, job.allocationId)
    }
    val controller = new ComputeEngineController {
      override def observe(allocation: ComputeAllocation): ComputeEngineObservation = {
        assert(allocation.mode === ComputeMode.JOB)
        ComputeEngineObservation(ComputeEngineResourceState.TERMINATED)
      }
      override def terminate(
          allocation: ComputeAllocation,
          observation: ComputeEngineObservation): ComputeEngineObservation = {
        assert(allocation.id === job.allocationId)
        observation
      }
    }
    new ComputeLifecycleReconciler(
      conf,
      manager.computeStore,
      controller,
      "test-cleanup").reconcile()
    val released = manager.managedCompute.status("dbt-runner", alice, job.allocationId)
    assert(released.workloadState === "SUCCEEDED")
    assert(released.cleanupState === "RELEASED")
    val replay = manager.managedCompute.reserve("dbt-runner", alice, request)
    assert(replay.allocationId === job.allocationId)
    assert(replay.workloadState === "SUCCEEDED")
    val peer = new JDBCComputeStore(conf)
    try {
      assert(peer.getAllocation(job.allocationId).get.workloadOutcome.contains("SUCCEEDED"))
    } finally {
      peer.close()
    }
  }

  test("competing terminal requests elect exactly one durable outcome") {
    val job = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      reserveRequest(createProfile("competing").profileId))
    val executor = Executors.newFixedThreadPool(2)
    val ready = new CountDownLatch(2)
    val start = new CountDownLatch(1)
    try {
      val calls = Seq("SUCCEEDED", "FAILED").map { outcome =>
        executor.submit(new Callable[String] {
          override def call(): String = {
            ready.countDown()
            assert(start.await(10, TimeUnit.SECONDS))
            try {
              manager.managedCompute.complete("dbt-runner", alice, job.allocationId, outcome)
              outcome
            } catch {
              case error: ComputeException if error.code == ComputeErrorCode.VERSION_CONFLICT =>
                "CONFLICT"
            }
          }
        })
      }
      assert(ready.await(10, TimeUnit.SECONDS))
      start.countDown()
      val results = calls.map(_.get(20, TimeUnit.SECONDS))
      assert(results.count(_ == "CONFLICT") === 1)
      val stored = manager.computeStore.getAllocation(job.allocationId).get
      assert(stored.workloadOutcome === results.find(_ != "CONFLICT"))
      assert(stored.state === ComputeAllocationState.RELEASING)
    } finally {
      start.countDown()
      executor.shutdownNow()
    }
  }

  test("status does not renew liveness and cannot expose another user's or runner's JOB") {
    val job = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      reserveRequest(createProfile("private").profileId))
    val before = manager.computeStore.getAllocation(job.allocationId).get
    manager.managedCompute.status("dbt-runner", alice, job.allocationId)
    assert(manager.computeStore.getAllocation(job.allocationId).get === before)
    interceptCompute(ComputeErrorCode.ALLOCATION_NOT_FOUND) {
      manager.managedCompute.status("dbt-runner", bob, job.allocationId)
    }
    interceptCompute(ComputeErrorCode.ALLOCATION_NOT_FOUND) {
      manager.managedCompute.issueBinding("notebook-runner", alice, job.allocationId)
    }
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      manager.managedCompute.status("alice", alice, job.allocationId)
    }
  }

  test("failure and cancel each persist their exact first outcome") {
    Seq("FAILED", "CANCELED").foreach { outcome =>
      val job = manager.managedCompute.reserve(
        "dbt-runner",
        alice,
        reserveRequest(createProfile("terminal").profileId))
      assert(manager.managedCompute.complete(
        "dbt-runner",
        alice,
        job.allocationId,
        outcome).workloadState === outcome)
    }
  }

  test("a valid heartbeat renews only liveness, never the hard deadline") {
    val job = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      reserveRequest(createProfile("heartbeat").profileId))
    val before = manager.computeStore.getAllocation(job.allocationId).get
    val after = manager.managedCompute.heartbeat("dbt-runner", alice, job.allocationId)
    assert(after.workloadHeartbeatAt.get > before.workloadHeartbeatAt.get)
    assert(after.workloadDeadlineAt === before.workloadDeadlineAt)
    assert(after.allocationState === "RESERVED")
  }

  test("heartbeat loss cannot be resurrected and preserves the hard deadline") {
    val job = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      reserveRequest(createProfile("expired").profileId))
    val current = manager.computeStore.getAllocation(job.allocationId).get
    val expiredAt = current.workloadHeartbeatAt.get + conf.get(COMPUTE_JOB_HEARTBEAT_TIMEOUT) + 1
    assert(!manager.computeStore.heartbeatJobAllocation(
      job.allocationId,
      current.runId.get,
      current.attemptId.get,
      expiredAt))
    val service = new ManagedComputeService(
      conf,
      manager.computeStore,
      manager.computeAllocations,
      manager.computeBindings,
      () => expiredAt)
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      service.heartbeat("dbt-runner", alice, job.allocationId)
    }
    val after = manager.computeStore.getAllocation(job.allocationId).get
    assert(after.workloadOutcome.contains("ABORTED"))
    assert(after.workloadDeadlineAt === current.workloadDeadlineAt)
  }

  test("new attempt gets new compute and quotas count cleanup-pending allocations") {
    val request = reserveRequest(createProfile("attempts").profileId)
    val first = manager.managedCompute.reserve("dbt-runner", alice, request)
    manager.managedCompute.complete("dbt-runner", alice, first.allocationId, "FAILED")
    val second = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      request.copy(attemptId = UUID.randomUUID().toString))
    assert(second.allocationId !== first.allocationId)
    interceptCompute(ComputeErrorCode.RATE_LIMITED) {
      manager.managedCompute.reserve(
        "dbt-runner",
        alice,
        request.copy(attemptId = UUID.randomUUID().toString))
    }
  }

  test("managed deployment validates trusted runner, HA and lifetime boundaries") {
    ManagedComputeDeploymentValidator.validate(conf)
    Seq(
      conf.clone.set(COMPUTE_BINDING_TRUSTED_RUNNER_USERS, Set.empty[String]),
      conf.clone.set(COMPUTE_BINDING_TTL, conf.get(COMPUTE_JOB_TIMEOUT)),
      conf.clone.set(COMPUTE_ATTACH_RESERVATION_TTL, conf.get(COMPUTE_BINDING_TTL)),
      conf.clone.set(COMPUTE_JOB_HEARTBEAT_TIMEOUT, conf.get(COMPUTE_JOB_TIMEOUT)),
      conf.clone.set(COMPUTE_HA_REQUIRED, true),
      conf.clone.set("kyuubi.compute.managed.ha.required", "true")).foreach { invalid =>
      intercept[org.apache.kyuubi.KyuubiException] {
        ManagedComputeDeploymentValidator.validate(invalid)
      }
    }
  }

  test("managed feature is disabled by default and cannot use NONE authentication") {
    assert(!new KyuubiConf(false).get(COMPUTE_MANAGED_ENABLED))
    conf.set(COMPUTE_MANAGED_ENABLED, false)
    interceptCompute(ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
      manager.managedCompute.requireRunner("dbt-runner")
    }
    conf.set(COMPUTE_MANAGED_ENABLED, true).set(KyuubiConf.AUTHENTICATION_METHOD, Seq("NONE"))
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      manager.managedCompute.requireRunner("dbt-runner")
    }
    intercept[org.apache.kyuubi.KyuubiException] {
      ManagedComputeDeploymentValidator.validate(conf)
    }
  }
}
