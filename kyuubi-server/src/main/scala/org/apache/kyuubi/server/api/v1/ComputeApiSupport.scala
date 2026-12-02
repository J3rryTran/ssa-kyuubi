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

package org.apache.kyuubi.server.api.v1

import scala.util.control.NonFatal

import org.apache.kyuubi.Logging
import org.apache.kyuubi.server.KyuubiServer
import org.apache.kyuubi.server.api.ApiRequestContext
import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException, ComputeManager}
import org.apache.kyuubi.server.engineprofile.EngineProfilePrincipal

/** Management identity is authenticated first; a proxy header is verified by the existing FE. */
private[v1] trait ComputeApiSupport extends ApiRequestContext with Logging {
  protected def compute: ComputeManager = fe.serverable match {
    case server: KyuubiServer => server.computeManager.getOrElse {
        throw new ComputeException(
          ComputeErrorCode.COMPUTE_DISABLED,
          "Standalone compute is disabled")
      }
    case _ =>
      throw new ComputeException(
        ComputeErrorCode.COMPUTE_DISABLED,
        "Standalone compute is unavailable")
  }

  protected def principal: EngineProfilePrincipal = {
    val realUser = fe.getRealUser()
    val proxy = httpRequest.getHeader("X-Kyuubi-Proxy-User")
    val effective = fe.getSessionUser(proxy)
    val admin = effective == realUser &&
      fe.securityEnabled && fe.isAdministrator(realUser)
    EngineProfilePrincipal(effective, admin)
  }

  protected def computeCall[T](body: => T): T = {
    try body
    catch {
      case error: ComputeException => throw error
      case error: javax.ws.rs.WebApplicationException => throw error
      case NonFatal(error) =>
        warn("Compute API dependency or backend call failed", error)
        throw new ComputeException(
          ComputeErrorCode.DEPENDENCY_UNAVAILABLE,
          "Compute dependencies are unavailable; retry later",
          retryable = true)
    }
  }
}
