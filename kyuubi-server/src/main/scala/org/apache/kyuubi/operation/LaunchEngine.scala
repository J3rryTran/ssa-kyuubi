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

package org.apache.kyuubi.operation

import java.util.concurrent.atomic.AtomicBoolean

import org.apache.kyuubi.engine.{ApplicationInfo, ApplicationState}
import org.apache.kyuubi.operation.log.OperationLog
import org.apache.kyuubi.session.KyuubiSessionImpl

class LaunchEngine(session: KyuubiSessionImpl, override val shouldRunAsync: Boolean)
  extends KyuubiApplicationOperation(session) {

  private val launchCancelled = new AtomicBoolean(false)

  private[kyuubi] def cancelLaunch(): Unit = {
    launchCancelled.set(true)
    val background: Option[java.util.concurrent.Future[_]] = Option(getBackgroundHandle)
    if (background.forall(!_.isDone)) session.cancelPendingEngineLaunch()
    background.foreach(_.cancel(true))
  }

  override def close(): Unit = {
    cancelLaunch()
    super.close()
  }

  override def cancel(): Unit = {
    cancelLaunch()
    super.cancel()
  }

  private lazy val _operationLog: OperationLog =
    if (shouldRunAsync) {
      OperationLog.createOperationLog(session, getHandle)
    } else {
      // when launch engine synchronously, operation log is not needed
      null
    }
  override def getOperationLog: Option[OperationLog] = Option(_operationLog)

  override protected def currentApplicationInfo(): Option[ApplicationInfo] = {
    Option(client).map { cli =>
      ApplicationInfo(
        cli.engineId.orNull,
        cli.engineName.orNull,
        ApplicationState.RUNNING,
        cli.engineUrl)
    }
  }

  override protected def beforeRun(): Unit = {
    OperationLog.setCurrentOperationLog(_operationLog)
    setHasResultSet(false)
    setState(OperationState.PENDING)
  }

  override protected def afterRun(): Unit = {
    OperationLog.removeCurrentOperationLog()
  }

  override protected def runInternal(): Unit = {
    val asyncOperation: Runnable = () => {
      if (!launchCancelled.get()) {
        try {
          setState(OperationState.RUNNING)
          session.openEngineSession(getOperationLog)
          if (!launchCancelled.get()) setState(OperationState.FINISHED)
        } catch {
          case _: InterruptedException if launchCancelled.get() =>
            Thread.currentThread().interrupt()
          case error: Throwable =>
            if (!launchCancelled.get()) onError()(error)
        }
      }
    }
    try {
      val opHandle = session.sessionManager.submitBackgroundOperation(asyncOperation)
      setBackgroundHandle(opHandle)
      if (launchCancelled.get()) opHandle.cancel(true)
    } catch onError("submitting open engine operation in background, request rejected")

    if (!shouldRunAsync) getBackgroundHandle.get()
  }

  override protected def applicationInfoMap: Option[Map[String, String]] = {
    super.applicationInfoMap.map { _ + ("refId" -> session.engine.getEngineRefId) }
  }

}
