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

import scala.beans.BeanProperty

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

import org.apache.kyuubi.server.compute.ComputeException

/** One current owner-scoped configuration, with a store-private concurrency token. */
@JsonIgnoreProperties(Array("version"))
case class EngineProfile(
    profileId: String,
    name: String,
    subdomain: String,
    owner: String,
    sparkConfig: Map[String, String],
    notebookRuntimeIdleTimeout: Option[String],
    engineIdleTimeout: Option[String],
    createdAt: Long,
    updatedAt: Long,
    pythonEnvironmentRevisionId: Option[String] = None,
    private[server] version: Long = 1L,
    acceleration: String = EngineProfileAcceleration.NONE,
    nativeMemoryPerExecutor: Option[String] = None)

class UpsertEngineProfileRequest {
  @BeanProperty var name: String = _
  @BeanProperty var sparkConfig: java.util.Map[String, String] = _
  @BeanProperty var notebookRuntimeIdleTimeout: String = _
  @BeanProperty var engineIdleTimeout: String = _
  @BeanProperty var acceleration: String = _
  @BeanProperty var nativeMemoryPerExecutor: String = _
}

/** No binding credential or internal launch settings are exposed in this projection. */
case class EngineProfileEngineStatusView(
    profileId: String,
    state: String,
    engineCount: Int,
    errorSummary: Option[String] = None,
    allocationId: Option[String] = None)

/** Explicit capability gate until persistent Python environments are ported separately. */
object EngineProfileCapabilities {
  def requireSupported(profile: EngineProfile): Unit =
    requireSupported(profile.pythonEnvironmentRevisionId)

  def requireSupported(snapshot: EngineProfileSnapshot): Unit =
    requireSupported(snapshot.pythonEnvironmentRevisionId)

  private def requireSupported(environmentId: Option[String]): Unit = {
    if (environmentId.nonEmpty) {
      throw ComputeException.unsupported(
        "Persistent Python environments are not enabled; use packages in the Spark image")
    }
  }
}
