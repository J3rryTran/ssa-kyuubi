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

import scala.util.control.NonFatal

import org.apache.kyuubi.{KYUUBI_VERSION, Logging}
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.HA_NAMESPACE
import org.apache.kyuubi.ha.client.DiscoveryPaths
import org.apache.kyuubi.server.compute._

/** Bootstrap is an adapter boundary; the allocation, not a JVM-local map, owns command state. */
trait EngineProfileEngineLauncher extends AutoCloseable {
  def start(allocation: ComputeAllocation): Unit
  override def close(): Unit = {}
}

/** Owner-authorized lifecycle for the stable interactive engine of a current Profile. */
class EngineProfileRuntimeService(
    conf: KyuubiConf,
    profiles: EngineProfileService,
    allocations: ComputeAllocationService,
    store: ComputeStore,
    controller: ComputeEngineController,
    launcher: EngineProfileEngineLauncher) extends AutoCloseable with Logging {

  import EngineProfileRuntimeService._

  def status(
      principal: EngineProfilePrincipal,
      profileId: String): EngineProfileEngineStatusView = {
    val snapshot = profiles.snapshotForUse(profileId, principal)
    try {
      allocations.findInteractive(principal, profileId) match {
        case Some(allocation) =>
          val state = allocation.state match {
            case ComputeAllocationState.RESERVED | ComputeAllocationState.STARTING => STARTING
            case ComputeAllocationState.RELEASING => STOPPING
            case ComputeAllocationState.ACTIVE =>
              controller.observe(allocation).state match {
                case ComputeEngineResourceState.RUNNING => RUNNING
                case ComputeEngineResourceState.STARTING => STARTING
                case ComputeEngineResourceState.UNKNOWN => UNKNOWN
                case _ => STOPPING
              }
            case _ => UNKNOWN
          }
          EngineProfileEngineStatusView(
            profileId,
            state,
            if (state == RUNNING) 1 else 0,
            errorSummary = allocation.launchError.map(_ => launchFailureSummary(allocation)),
            allocationId = Some(allocation.id))
        case None =>
          // Guard legacy/untracked engines too, but never infer absence from a discovery error.
          val count = discoveryCount(snapshot)
          val latest = allocations.latestInteractive(principal, profileId)
          val released = latest.filter(_.state == ComputeAllocationState.RELEASED)
          // An engine registered under a managed Profile after release is residual cleanup,
          // not evidence of a new Start. Preserve its allocation identity until it disappears.
          if (count > 0 && released.nonEmpty) {
            return EngineProfileEngineStatusView(
              profileId,
              STOPPING,
              0,
              Some("Engine cleanup is not yet confirmed"),
              released.map(_.id))
          }
          val failed = latest
            .filter(a => a.state == ComputeAllocationState.RELEASED && a.launchError.nonEmpty)
          EngineProfileEngineStatusView(
            profileId,
            if (count > 0) RUNNING else if (failed.nonEmpty) FAILED else STOPPED,
            count,
            failed.map(launchFailureSummary))
      }
    } catch {
      case error: ComputeException => throw error
      case NonFatal(error) =>
        warn(s"Could not observe engine for Profile $profileId", error)
        EngineProfileEngineStatusView(
          profileId,
          UNKNOWN,
          0,
          Some("Engine state is unavailable; retry later"))
    }
  }

  def start(
      principal: EngineProfilePrincipal,
      profileId: String): EngineProfileEngineStatusView = {
    profiles.withAllocationSnapshot(profileId, principal) { _ =>
      val allocation = allocations.acquireInteractive(
        principal,
        profileId,
        ComputeWorkloadType.NOTEBOOK)
      if (allocation.state == ComputeAllocationState.RESERVED) {
        val now = math.max(System.currentTimeMillis(), allocation.updatedAt + 1L)
        val starting = allocation.copy(
          state = ComputeAllocationState.STARTING,
          updatedAt = now,
          version = allocation.version + 1L)
        // Only one replica dispatches a bootstrap. A crash is recovered by registration timeout.
        if (store.updateAllocation(
            starting,
            allocation.version,
            Set(ComputeAllocationState.RESERVED))) {
          try launcher.start(starting)
          catch {
            case NonFatal(error) =>
              store.recordLaunchFailure(allocation.id, "Engine bootstrap dispatch failed")
              allocations.requestRelease(allocation.id, "Engine bootstrap dispatch failed")
              throw error
          }
        }
      }
    }
    status(principal, profileId)
  }

  private def launchFailureSummary(allocation: ComputeAllocation): String = {
    if (allocation.launchSnapshot.acceleration == EngineProfileAcceleration.GLUTEN_VELOX) {
      "The Gluten/Velox engine launch failed; no vanilla fallback; inspect server logs"
    } else "The last engine launch failed; inspect server logs"
  }

  /** Stop is scoped to one allocation; replaying an old command cannot stop its replacement. */
  def stop(
      principal: EngineProfilePrincipal,
      profileId: String,
      expectedAllocationId: String): EngineProfileEngineStatusView = {
    profiles.withAllocationSnapshot(profileId, principal) { _ =>
      val allocation = store.getAllocation(expectedAllocationId).getOrElse {
        throw ComputeException.notFound(
          ComputeErrorCode.ALLOCATION_NOT_FOUND,
          "The selected engine allocation was not found")
      }
      if (allocation.owner != principal.user || allocation.effectiveUser != principal.user ||
        allocation.profileId != profileId || allocation.mode != ComputeMode.INTERACTIVE) {
        throw ComputeException.accessDenied(
          "The engine allocation does not match this user/Profile")
      }
      if (allocation.state != ComputeAllocationState.RELEASED) {
        allocations.requestRelease(allocation.id, "Interactive engine stopped by its owner")
      }
    }
    status(principal, profileId)
  }

  def requireStopped(
      principal: EngineProfilePrincipal,
      profileId: String,
      action: String = "changing its configuration"): Unit = {
    allocations.requireNoOpenAllocations(profileId, action)
    val observed = status(principal, profileId)
    if (!Set(STOPPED, FAILED).contains(observed.state)) {
      throw new ComputeException(
        ComputeErrorCode.COMPUTE_ACTIVE,
        s"Stop the Profile engine before $action: ${observed.state}")
    }
  }

  private def discoveryCount(snapshot: EngineProfileSnapshot): Int = {
    val namespace = s"${conf.get(HA_NAMESPACE)}_${KYUUBI_VERSION}_USER_SPARK_SQL"
    ComputeDiscovery.nodes(
      conf,
      DiscoveryPaths.makePath(namespace, snapshot.owner, snapshot.subdomain)).size
  }

  override def close(): Unit = launcher.close()
}

object EngineProfileRuntimeService {
  val STARTING = "STARTING"
  val RUNNING = "RUNNING"
  val STOPPING = "STOPPING"
  val STOPPED = "STOPPED"
  val FAILED = "FAILED"
  val UNKNOWN = "UNKNOWN"
}
