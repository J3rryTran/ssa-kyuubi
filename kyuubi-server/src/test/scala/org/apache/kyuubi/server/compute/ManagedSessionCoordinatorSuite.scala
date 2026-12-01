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

import scala.collection.mutable.ArrayBuffer

import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{verify, verifyNoInteractions, when}
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.{KyuubiConf, KyuubiReservedKeys}
import org.apache.kyuubi.server.engineprofile.EngineProfileSessionConfigResolver
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

class ManagedSessionCoordinatorSuite extends ComputeTestBase {
  import EngineProfileSessionConfigResolver._

  override protected def configureTest(settings: KyuubiConf): Unit = {
    settings.set(KyuubiConf.AUTHENTICATION_METHOD, Seq("LDAP"))
      .set(ComputeConf.COMPUTE_MANAGED_ENABLED, true)
  }

  private def binding(): (ManagedJobView, IssuedComputeBinding, Map[String, String]) = {
    val profile = createProfile("managed-session")
    val job = manager.managedCompute.reserve(
      "dbt-runner",
      alice,
      ReserveManagedCompute(
        profile.profileId,
        UUID.randomUUID().toString,
        UUID.randomUUID().toString,
        ComputeWorkloadType.DBT,
        ComputeTriggerType.SCHEDULE))
    val issued = manager.managedCompute.issueBinding("dbt-runner", alice, job.allocationId)
    val config = Map(
      ProfileIdKey -> job.profileId,
      RunIdKey -> job.runId,
      AttemptIdKey -> job.attemptId,
      AllocationIdKey -> job.allocationId,
      BindingIdKey -> issued.bindingId,
      BindingTokenKey -> issued.token,
      "hive.server2.proxy.user" -> alice.user,
      "spark.sql.ansi.enabled" -> "false")
    (job, issued, config)
  }

  private def fixture(
      onOpen: Map[String, String] => Unit = (_: Map[String, String]) => ()) = {
    val backend = mock[BackendService]
    val captured = ArrayBuffer.empty[Map[String, String]]
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer(new Answer[SessionHandle] {
      override def answer(invocation: InvocationOnMock): SessionHandle = {
        val config = invocation.getArgument[Map[String, String]](4)
        captured += config
        onOpen(config)
        SessionHandle()
      }
    })
    val coordinator = new ProfileAwareSessionCoordinator(conf, () => Some(manager), () => backend)
    (coordinator, backend, captured)
  }

  private def open(
      coordinator: ProfileAwareSessionCoordinator,
      config: Map[String, String],
      user: String = "alice"): SessionHandle =
    coordinator.open(
      TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11,
      "dbt-runner",
      user,
      "",
      "127.0.0.1",
      config)

  test("all physical sessions use the JOB snapshot and never forward binding secrets") {
    val (job, issued, config) = binding()
    val (coordinator, _, captured) = fixture()
    assert(open(coordinator, config) != open(coordinator, config))
    assert(captured.map(_("kyuubi.internal.compute.allocation.id")).distinct ===
      Seq(job.allocationId))
    assert(captured.forall(_("kyuubi.engine.share.level.subdomain").startsWith("job-")))
    assert(captured.forall(_("spark.sql.ansi.enabled") == "false"))
    assert(captured.forall(_(KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY) == "dbt-runner"))
    assert(captured.forall(config => !ManagedKeys.exists(config.contains)))
    assert(!captured.toString.contains(issued.token))
    assert(manager.computeStore.countOpenJobAllocations(None) === 1)
  }

  test("malformed and forged managed identities fail before backend OpenSession") {
    val (_, _, config) = binding()
    val (coordinator, backend, _) = fixture()
    interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
      open(coordinator, config - BindingTokenKey)
    }
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      open(coordinator, config.updated(BindingTokenKey, "wrong-token"))
    }
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      open(coordinator, config.updated("hive.server2.proxy.user", "bob"), "bob")
    }
    Seq(
      "spark.driver.memory",
      "kyuubi.engine.share.level.subdomain",
      "set:hiveconf:kyuubi.compute.binding.token",
      "KYUUBI.COMPUTE.BINDING.TOKEN").foreach { key =>
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        open(coordinator, config + (key -> "forged"))
      }
    }
    verifyNoInteractions(backend)
  }

  test("revocation during OpenSession prevents confirmation and closes the partial session") {
    val (job, issued, config) = binding()
    val (coordinator, backend, _) = fixture { _ =>
      manager.computeBindings.revoke(issued.bindingId)
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      open(coordinator, config)
    }
    verify(backend).closeSession(any[SessionHandle]())
    assert(manager.computeAllocations.isAttachable(job.allocationId))
  }

  test("completion racing OpenSession fences JOB attach without releasing interactive compute") {
    val (job, _, config) = binding()
    val interactive = manager.computeAllocations.acquireInteractive(
      alice,
      job.profileId,
      ComputeWorkloadType.SQL)
    val (coordinator, backend, _) = fixture { _ =>
      manager.managedCompute.complete("dbt-runner", alice, job.allocationId, "CANCELED")
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      open(coordinator, config)
    }
    verify(backend).closeSession(any[SessionHandle]())
    assert(manager.computeAllocations.isAttachable(interactive.id))
    assert(manager.computeStore.getAllocation(job.allocationId).get.workloadOutcome
      .contains("CANCELED"))
  }

  test("a late session requeues cleanup even after the JOB was considered released") {
    val (job, _, config) = binding()
    val (coordinator, backend, _) = fixture { _ =>
      manager.managedCompute.complete("dbt-runner", alice, job.allocationId, "CANCELED")
      manager.computeAllocations.completeRelease(job.allocationId)
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      open(coordinator, config)
    }
    verify(backend).closeSession(any[SessionHandle]())
    val after = manager.computeStore.getAllocation(job.allocationId).get
    assert(after.state === ComputeAllocationState.RELEASING)
    assert(after.workloadOutcome.contains("CANCELED"))
    assert(after.releasedAt.isEmpty)
    assert(!manager.computeAllocations.isAttachable(job.allocationId))
  }

  test("managed clients cannot request asynchronous engine launch") {
    val (_, _, config) = binding()
    val (coordinator, backend, _) = fixture()
    interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
      open(coordinator, config + ("kyuubi.session.engine.launch.async" -> "true"))
    }
    verifyNoInteractions(backend)
  }

  test("an OpenSession failure releases its attach reservation but not the whole JOB") {
    val (job, _, config) = binding()
    val (coordinator, _, _) = fixture { _ =>
      throw new IllegalStateException("backend unavailable")
    }
    interceptCompute(ComputeErrorCode.DEPENDENCY_UNAVAILABLE) {
      open(coordinator, config)
    }
    assert(manager.computeAllocations.isAttachable(job.allocationId))
    val (retry, _, _) = fixture()
    open(retry, config)
    assert(manager.computeStore.countOpenJobAllocations(None) === 1)
  }

  test("atomic confirm rejects an expired JOB even before reconciliation") {
    conf.set(ComputeConf.COMPUTE_JOB_TIMEOUT, 30000L)
      .set(ComputeConf.COMPUTE_JOB_HEARTBEAT_TIMEOUT, 10000L)
    val (job, issued, _) = binding()
    val attach = manager.computeBindings.reserveAttach(
      issued.bindingId,
      issued.token,
      job.allocationId,
      "dbt-runner",
      "alice",
      job.profileId,
      job.runId,
      job.attemptId)
    assert(job.workloadDeadlineAt.get + 1 < attach.reservation.expiresAt)
    assert(!manager.computeStore.confirmAttachReservation(
      attach.reservation.id,
      job.workloadDeadlineAt.get + 1))
    val future = job.workloadDeadlineAt.get + 1
    val bindings = new ComputeBindingService(
      conf,
      manager.computeStore,
      manager.computeAllocations,
      () => future)
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      bindings.reserveAttach(
        issued.bindingId,
        issued.token,
        job.allocationId,
        "dbt-runner",
        "alice",
        job.profileId,
        job.runId,
        job.attemptId)
    }
  }
}
