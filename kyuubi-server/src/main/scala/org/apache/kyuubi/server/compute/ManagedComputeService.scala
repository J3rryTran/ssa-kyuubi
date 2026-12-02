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

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.engineprofile.EngineProfilePrincipal

/** Workload run/source records belong to their product, not to this compute control API. */
case class ReserveManagedCompute(
    profileId: String,
    runId: String,
    attemptId: String,
    workloadType: ComputeWorkloadType.Value,
    triggerType: ComputeTriggerType.Value)

/** No token, raw exception, launch configuration or credential is returned in status. */
case class ManagedJobView(
    allocationId: String,
    profileId: String,
    effectiveUser: String,
    runId: String,
    attemptId: String,
    workloadType: String,
    triggerType: String,
    workloadState: String,
    allocationState: String,
    cleanupState: String,
    workloadDeadlineAt: Option[Long],
    workloadHeartbeatAt: Option[Long],
    workloadCompletedAt: Option[Long],
    errorMessage: Option[String])

class ManagedComputeService(
    conf: KyuubiConf,
    store: ComputeStore,
    allocations: ComputeAllocationService,
    bindings: ComputeBindingService,
    clock: () => Long = () => System.currentTimeMillis()) {

  import ComputeConf._

  def requireRunner(runner: String): Unit = {
    if (!conf.get(COMPUTE_MANAGED_ENABLED)) {
      throw ComputeException.unsupported("Managed compute is disabled")
    }
    val auth = conf.get(KyuubiConf.AUTHENTICATION_METHOD)
    if (auth.isEmpty || auth.exists(Set("NONE", "NOSASL").contains) ||
      Option(runner).forall(_.trim.isEmpty) ||
      !conf.get(COMPUTE_BINDING_TRUSTED_RUNNER_USERS).contains(runner)) {
      throw ComputeException.accessDenied("An authenticated trusted compute runner is required")
    }
  }

  def reserve(
      runner: String,
      principal: EngineProfilePrincipal,
      request: ReserveManagedCompute): ManagedJobView = {
    requireRunner(runner)
    requireUuid(request.runId)
    requireUuid(request.attemptId)
    if (request.profileId != "default") {
      requireUuid(request.profileId)
    }
    if (!Set(ComputeWorkloadType.DBT, ComputeWorkloadType.NOTEBOOK)
        .contains(request.workloadType) ||
      !Set(ComputeTriggerType.MANUAL, ComputeTriggerType.API, ComputeTriggerType.SCHEDULE)
        .contains(request.triggerType)) {
      throw ComputeException.invalid("Unsupported managed workload or trigger type")
    }
    val allocation = allocations.reserveJob(
      principal.copy(admin = false),
      request.profileId,
      request.workloadType,
      request.triggerType,
      request.runId,
      request.attemptId,
      Some(runner))
    if (!allocation.managedRunnerUser.contains(runner)) {
      throw ComputeException.versionConflict("Attempt ID is already bound to another runner")
    }
    view(allocation)
  }

  def status(
      runner: String,
      principal: EngineProfilePrincipal,
      allocationId: String): ManagedJobView =
    view(owned(runner, principal, allocationId))

  /** Issuance is separate from idempotent reserve; a lost token is never reconstructed. */
  def issueBinding(
      runner: String,
      principal: EngineProfilePrincipal,
      allocationId: String): IssuedComputeBinding = {
    val allocation = owned(runner, principal, allocationId)
    requireLive(allocation)
    bindings.issue(allocation.id, runner)
  }

  def heartbeat(
      runner: String,
      principal: EngineProfilePrincipal,
      allocationId: String): ManagedJobView = {
    val allocation = owned(runner, principal, allocationId)
    requireLive(allocation)
    allocations.heartbeatJob(
      principal.copy(admin = false),
      allocationId,
      allocation.runId.get,
      allocation.attemptId.get)
    status(runner, principal, allocationId)
  }

  /** First terminal outcome wins; an identical retry also repairs interrupted revocation. */
  def complete(
      runner: String,
      principal: EngineProfilePrincipal,
      allocationId: String,
      outcome: String): ManagedJobView = {
    if (!Set("SUCCEEDED", "FAILED", "CANCELED").contains(outcome)) {
      throw ComputeException.invalid("Outcome must be SUCCEEDED, FAILED or CANCELED")
    }
    var retries = 0
    while (retries < 8) {
      val allocation = owned(runner, principal, allocationId)
      allocation.workloadOutcome match {
        case Some(existing) if existing == outcome =>
          bindings.revokeAllocation(allocationId)
          return view(allocation)
        case Some(_) =>
          throw ComputeException.versionConflict("A different terminal outcome already exists")
        case None =>
      }
      requireLive(allocation)
      val now = math.max(clock(), allocation.updatedAt + 1)
      if (store.completeJobAllocation(
          allocationId,
          runner,
          principal.user,
          allocation.version,
          outcome,
          now)) {
        return status(runner, principal, allocationId)
      }
      retries += 1
    }
    throw ComputeException.versionConflict("JOB changed concurrently; read current status")
  }

  private def owned(
      runner: String,
      principal: EngineProfilePrincipal,
      allocationId: String): ComputeAllocation = {
    requireRunner(runner)
    requireUuid(allocationId)
    store.getAllocation(allocationId).filter { allocation =>
      allocation.mode == ComputeMode.JOB &&
      allocation.owner == principal.user && allocation.effectiveUser == principal.user &&
      allocation.managedRunnerUser.contains(runner)
    }.getOrElse {
      throw ComputeException.notFound(
        ComputeErrorCode.ALLOCATION_NOT_FOUND,
        "The managed allocation is not available to this runner and effective user")
    }
  }

  private def requireLive(allocation: ComputeAllocation): Unit = {
    if (!Set(
        ComputeAllocationState.RESERVED,
        ComputeAllocationState.STARTING,
        ComputeAllocationState.ACTIVE).contains(allocation.state)) {
      throw ComputeException.versionConflict("The managed allocation is no longer attachable")
    }
    val now = clock()
    if (allocation.workloadDeadlineAt.forall(_ <= now) ||
      allocation.workloadHeartbeatAt.forall(_ <= now - conf.get(COMPUTE_JOB_HEARTBEAT_TIMEOUT))) {
      allocations.requestRelease(allocation.id, "managed workload liveness expired")
      throw ComputeException.versionConflict("The managed allocation deadline or heartbeat expired")
    }
  }

  private def requireUuid(value: String): Unit = {
    if (value == null ||
      !value.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")) {
      throw ComputeException.invalid("Managed identifiers must be canonical lowercase UUIDs")
    }
  }

  private def view(allocation: ComputeAllocation): ManagedJobView = {
    val state = allocation.workloadOutcome.getOrElse {
      if (allocation.state == ComputeAllocationState.ACTIVE) "RUNNING"
      else allocation.state.toString
    }
    val cleanup = allocation.state match {
      case ComputeAllocationState.RELEASED => "RELEASED"
      case ComputeAllocationState.RELEASING => "PENDING"
      case _ => "NOT_REQUESTED"
    }
    ManagedJobView(
      allocation.id,
      allocation.profileId,
      allocation.effectiveUser,
      allocation.runId.get,
      allocation.attemptId.get,
      allocation.workloadType.toString,
      allocation.triggerType.toString,
      state,
      allocation.state.toString,
      cleanup,
      allocation.workloadDeadlineAt,
      allocation.workloadHeartbeatAt,
      allocation.workloadCompletedAt,
      ManagedComputeStatus.safeError(allocation.lastError, allocation.launchError))
  }
}
