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

import java.util.concurrent.TimeUnit

import scala.util.control.NonFatal

import org.apache.kyuubi.Logging
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.{ComputeAllocation, ComputeAllocationService, ComputeConf, ComputeStore}
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion
import org.apache.kyuubi.util.ThreadUtils

/** A bounded bootstrap session warms an engine; it is not a Notebook execution session. */
class KyuubiProfileEngineLauncher(
    conf: KyuubiConf,
    backend: () => BackendService,
    allocations: ComputeAllocationService,
    store: ComputeStore,
    ready: ComputeAllocation => Boolean) extends EngineProfileEngineLauncher with Logging {

  private val executor = ThreadUtils.newDaemonFixedThreadPool(2, "profile-engine-bootstrap")
  private val timeoutMillis = conf.get(ComputeConf.COMPUTE_ENGINE_REGISTRATION_TIMEOUT)

  override def start(allocation: ComputeAllocation): Unit =
    executor.execute(new Runnable {
      override def run(): Unit = bootstrap(allocation)
    })

  private def bootstrap(allocation: ComputeAllocation): Unit = {
    try {
      if (!allocations.isAttachable(allocation.id)) {
        return
      }
      val handle = backend().openSession(
        TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11,
        allocation.effectiveUser,
        "",
        "127.0.0.1",
        allocations.routingConfiguration(allocation) ++ Map(
          "kyuubi.session.tag" -> s"profile-warmup-${allocation.profileId}",
          // The bootstrap already runs in the background. Wait for its engine RPC session,
          // otherwise closing this temporary session could cancel a still-running launch.
          KyuubiConf.SESSION_ENGINE_LAUNCH_ASYNC.key -> "false"))
      try {
        allocations.recordEngineReference(allocation.id, handle.identifier.toString)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var registered = false
        while (!registered && allocations.isAttachable(allocation.id) &&
          System.nanoTime() < deadline) {
          registered = ready(allocation)
          if (!registered) {
            Thread.sleep(100L)
          }
        }
        if (!registered && allocations.isAttachable(allocation.id)) {
          store.recordLaunchFailure(allocation.id, "Engine registration timed out")
          allocations.requestRelease(allocation.id, "Engine registration timed out")
        }
      } finally {
        try backend().closeSession(handle)
        catch {
          case NonFatal(error) =>
            warn(s"Could not close bootstrap session for allocation ${allocation.id}", error)
        }
      }
    } catch {
      case error: InterruptedException =>
        Thread.currentThread().interrupt()
        release(allocation, error)
      case NonFatal(error) => release(allocation, error)
    }
  }

  private def release(allocation: ComputeAllocation, error: Throwable): Unit = {
    if (!allocations.isAttachable(allocation.id)) return
    warn(s"Engine bootstrap failed for allocation ${allocation.id}", error)
    try {
      val failure =
        if (allocation.launchSnapshot.acceleration == EngineProfileAcceleration.GLUTEN_VELOX) {
          "Gluten/Velox engine bootstrap failed; no fallback"
        } else {
          "Engine bootstrap failed"
        }
      store.recordLaunchFailure(allocation.id, failure)
      allocations.requestRelease(allocation.id, failure)
    } catch {
      case NonFatal(cleanupError) =>
        warn(s"Could not request bootstrap cleanup for allocation ${allocation.id}", cleanupError)
    }
  }

  override def close(): Unit = ThreadUtils.shutdown(executor)
}
