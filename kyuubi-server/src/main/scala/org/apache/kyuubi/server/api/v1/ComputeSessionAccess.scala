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

import org.apache.kyuubi.KyuubiSQLException
import org.apache.kyuubi.config.KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY
import org.apache.kyuubi.operation.OperationHandle
import org.apache.kyuubi.server.KyuubiRestFrontendService
import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException}
import org.apache.kyuubi.server.engineprofile.EngineProfileSessionConfigResolver
import org.apache.kyuubi.session.{Session, SessionHandle}

/** Protect REST handles unconditionally, including legacy sessions without a Profile. */
private[v1] object ComputeSessionAccess {
  def visible(fe: KyuubiRestFrontendService, session: Session): Boolean =
    allowed(
      fe.getRealUser(),
      fe.securityEnabled && fe.isAdministrator(fe.getRealUser()),
      session)

  private[v1] def allowed(user: String, admin: Boolean, session: Session): Boolean =
    admin || session.user == user || session.conf.get(KYUUBI_SESSION_REAL_USER_KEY).contains(user)

  def session(fe: KyuubiRestFrontendService, handle: String): Unit = {
    val current = ownedSession(fe, handle)
    if (!visible(fe, current)) {
      throw ComputeException.accessDenied("The session is not owned by this authenticated user")
    }
  }

  def operation(fe: KyuubiRestFrontendService, handle: String): Unit = {
    val parsed =
      try OperationHandle(handle)
      catch {
        case _: IllegalArgumentException =>
          throw ComputeException.invalid("Invalid operation handle")
      }
    val current =
      try fe.be.sessionManager.operationManager.getOperation(parsed)
      catch {
        case _: KyuubiSQLException =>
          throw ComputeException.notFound(
            ComputeErrorCode.OPERATION_NOT_FOUND,
            "The operation is no longer available on this Gateway instance")
      }
    if (!visible(fe, current.getSession)) {
      throw ComputeException.accessDenied("The operation is not owned by this authenticated user")
    }
  }

  def overlay(
      fe: KyuubiRestFrontendService,
      handle: String,
      configuration: Map[String, String]): Unit = {
    val current = ownedSession(fe, handle)
    if (current.conf.contains("kyuubi.internal.compute.allocation.id")) {
      EngineProfileSessionConfigResolver.validateProfileConfiguration(configuration)
      if (configuration.keys.exists(key =>
          EngineProfileSessionConfigResolver.canonicalKey(key)
            .startsWith("kyuubi.engine.profile."))) {
        throw ComputeException.invalid("A statement cannot change its session's Engine Profile")
      }
    }
  }

  private def ownedSession(fe: KyuubiRestFrontendService, handle: String): Session = {
    val parsed =
      try SessionHandle.fromUUID(handle)
      catch {
        case _: IllegalArgumentException => throw ComputeException.invalid("Invalid session handle")
      }
    fe.be.sessionManager.getSessionOption(parsed).getOrElse {
      throw ComputeException.notFound(
        ComputeErrorCode.SESSION_NOT_FOUND,
        "The session is no longer available on this Gateway instance")
    }
  }
}
