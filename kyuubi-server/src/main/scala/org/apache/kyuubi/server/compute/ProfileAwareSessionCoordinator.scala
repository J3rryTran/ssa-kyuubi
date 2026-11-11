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

import scala.util.control.NonFatal

import org.apache.kyuubi.Logging
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.engineprofile.EngineProfileSessionConfigResolver
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

/** One explicit prepare/open/record/rollback path for REST and both Thrift transports. */
class ProfileAwareSessionCoordinator(
    conf: KyuubiConf,
    manager: () => Option[ComputeManager],
    backend: () => BackendService) extends Logging {

  private val resolver = new EngineProfileSessionConfigResolver(conf, manager)

  def open(
      protocol: TProtocolVersion,
      authenticatedUser: String,
      effectiveUser: String,
      password: String,
      ipAddress: String,
      configuration: Map[String, String]): SessionHandle = {
    val prepared =
      try resolver.prepare(authenticatedUser, effectiveUser, configuration)
      catch {
        case error: ComputeException => throw error
        case NonFatal(error) =>
          warn(s"Profile session preparation failed: ${ComputeLogContext.safeFailure(error)}")
          throw new ComputeException(
            ComputeErrorCode.DEPENDENCY_UNAVAILABLE,
            "Profile storage or coordination is unavailable",
            retryable = true,
            cause = error)
      }
    var opened: Option[SessionHandle] = None
    try {
      prepared.allocation.foreach { allocation =>
        requireAttachable(allocation.id)
      }
      val handle = backend().openSession(
        protocol,
        effectiveUser,
        password,
        ipAddress,
        prepared.configuration)
      opened = Some(handle)
      prepared.allocation.foreach { allocation =>
        requireAttachable(allocation.id)
        manager().get.computeAllocations.recordEngineReference(
          allocation.id,
          handle.identifier.toString)
        requireAttachable(allocation.id)
      }
      prepared.attachReservationId.foreach { reservationId =>
        if (!manager().get.computeBindings.confirmAttach(reservationId)) {
          throw ComputeException.versionConflict(
            "Managed attach expired or was revoked during open")
        }
      }
      handle
    } catch {
      case NonFatal(error) =>
        opened.foreach { handle =>
          try backend().closeSession(handle)
          catch {
            case NonFatal(cleanupError) =>
              warn("Could not close a partially opened frontend session", cleanupError)
          }
        }
        if (prepared.attachReservationId.nonEmpty) {
          prepared.allocation.foreach { allocation =>
            try manager().foreach(_.computeStore.requeueLateJobCleanup(
                allocation.id,
                System.currentTimeMillis()))
            catch {
              case NonFatal(_) => warn("Could not requeue late managed JOB cleanup")
            }
          }
        }
        prepared.attachReservationId.foreach { reservationId =>
          try manager().foreach(_.computeBindings.releaseAttach(reservationId))
          catch {
            case NonFatal(_) => warn("Could not release a failed managed attach reservation")
          }
        }
        // Never release a shared interactive allocation merely because one OpenSession failed.
        // The lifecycle controller supervises absent/late launches and engine idle shutdown.
        error match {
          case typed: ComputeException => throw typed
          case _ if prepared.allocation.isEmpty => throw error
          case _ =>
            warn(s"Profile session initialization failed: ${ComputeLogContext.safeFailure(error)}")
            throw new ComputeException(
              ComputeErrorCode.DEPENDENCY_UNAVAILABLE,
              "Engine session initialization failed; inspect the authorized server logs",
              retryable = false,
              cause = error)
        }
    }
  }

  private def requireAttachable(allocationId: String): Unit = {
    if (!manager().exists(_.computeAllocations.isAttachable(allocationId))) {
      throw ComputeException.versionConflict("The selected engine is stopping; retry after cleanup")
    }
  }
}
