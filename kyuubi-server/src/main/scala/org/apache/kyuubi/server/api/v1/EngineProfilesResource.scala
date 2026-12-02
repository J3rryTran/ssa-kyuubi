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

import javax.ws.rs._
import javax.ws.rs.core.{MediaType, Response}

import scala.collection.JavaConverters._

import com.fasterxml.jackson.databind.JsonNode

import org.apache.kyuubi.server.api.ComputePreconditionException
import org.apache.kyuubi.server.compute.ComputeException
import org.apache.kyuubi.server.engineprofile._

case class EngineProfileView(
    profileId: String,
    name: String,
    owner: String,
    sparkConfig: Map[String, String],
    notebookRuntimeIdleTimeout: Option[String],
    engineIdleTimeout: Option[String],
    createdAt: Long,
    updatedAt: Long,
    profileToken: String,
    available: Boolean,
    unavailableReason: Option[String],
    acceleration: String,
    nativeMemoryPerExecutor: Option[String],
    resourceEstimate: EngineProfileResourceEstimate)

private[v1] object EngineProfileRequests {
  private val Fields = Set(
    "name",
    "sparkConfig",
    "notebookRuntimeIdleTimeout",
    "engineIdleTimeout",
    "acceleration",
    "nativeMemoryPerExecutor")

  def parse(body: JsonNode): UpsertEngineProfileRequest = {
    if (body == null || !body.isObject) {
      throw ComputeException.invalid("A Profile JSON object is required")
    }
    val unknown = body.fieldNames().asScala.toSet -- Fields
    if (unknown.nonEmpty) {
      throw ComputeException.invalid("Unknown or server-owned Profile fields are not allowed")
    }
    val request = new UpsertEngineProfileRequest
    def string(name: String): String = {
      val value = body.get(name)
      if (value == null || value.isNull) {
        null
      } else if (value.isTextual) {
        value.asText()
      } else {
        throw ComputeException.invalid(s"$name must be a string")
      }
    }
    request.setName(string("name"))
    request.setNotebookRuntimeIdleTimeout(string("notebookRuntimeIdleTimeout"))
    request.setEngineIdleTimeout(string("engineIdleTimeout"))
    Seq("acceleration", "nativeMemoryPerExecutor").foreach { name =>
      if (body.has(name) && body.get(name).isNull) {
        throw ComputeException.invalid(s"$name must not be null; omit it to preserve the value")
      }
    }
    request.setAcceleration(string("acceleration"))
    request.setNativeMemoryPerExecutor(string("nativeMemoryPerExecutor"))
    Option(body.get("sparkConfig")).filterNot(_.isNull).foreach { config =>
      if (!config.isObject) {
        throw ComputeException.invalid("sparkConfig must be a string map")
      }
      val entries = config.fields().asScala.map { entry =>
        if (!entry.getValue.isTextual) {
          throw ComputeException.invalid("Spark config values must be strings")
        }
        entry.getKey -> entry.getValue.asText()
      }.toMap
      request.setSparkConfig(entries.asJava)
    }
    request
  }

  def view(profile: EngineProfile, service: EngineProfileService): EngineProfileView =
    EngineProfileView(
      profile.profileId,
      profile.name,
      profile.owner,
      EngineProfileService.defaultResourceConfig(Map.empty, profile.sparkConfig),
      profile.notebookRuntimeIdleTimeout,
      profile.engineIdleTimeout,
      profile.createdAt,
      profile.updatedAt,
      EngineProfileToken(profile),
      service.unavailableReason(profile).isEmpty,
      service.unavailableReason(profile),
      profile.acceleration,
      profile.nativeMemoryPerExecutor,
      service.resourceEstimate(profile))

  def expectedVersion(profile: EngineProfile, ifMatch: String): Long = {
    if (ifMatch == null || ifMatch.trim.isEmpty) {
      throw new ComputePreconditionException(
        428,
        "If-Match from the latest Profile GET is required")
    }
    val expectedTag = "\"" + EngineProfileToken(profile) + "\""
    if (ifMatch.trim != expectedTag) {
      throw new ComputePreconditionException(412, "The Profile changed; GET it again before saving")
    }
    profile.version
  }
}

@Produces(Array(MediaType.APPLICATION_JSON))
@Consumes(Array(MediaType.APPLICATION_JSON))
private[v1] class EngineProfilesResource extends ComputeApiSupport {
  import EngineProfileRequests._

  private def profileView(profile: EngineProfile): EngineProfileView =
    view(profile, compute.engineProfiles)

  @GET
  def list(): Response = computeCall {
    Response.ok(compute.engineProfiles.list(principal).map(profileView))
      .header("Cache-Control", "no-store").build()
  }

  @GET
  @Path("default/config")
  def defaultConfig(): Response = computeCall {
    principal
    Response.ok(Map(
      "profileId" -> EngineProfileService.DefaultProfileId,
      "readOnly" -> true,
      "sparkConfig" -> compute.engineProfiles.defaultResourceConfig,
      "acceleration" -> EngineProfileAcceleration.NONE,
      "nativeMemoryPerExecutor" -> None,
      "resourceEstimate" -> compute.engineProfiles.defaultResourceEstimate,
      "accelerationCapabilities" -> compute.engineProfiles.accelerationCapabilities))
      .header("Cache-Control", "no-store").build()
  }

  @GET
  @Path("{profileId}")
  def get(@PathParam("profileId") profileId: String): Response = computeCall {
    if (profileId == EngineProfileService.DefaultProfileId) {
      defaultConfig()
    } else {
      val profile = compute.engineProfiles.getOwned(profileId, principal)
      Response.ok(profileView(profile)).tag(EngineProfileToken(profile))
        .header("Cache-Control", "no-store").build()
    }
  }

  @POST
  def create(body: JsonNode): Response = computeCall {
    val profile = compute.engineProfiles.create(principal, parse(body))
    Response.status(201).entity(profileView(profile)).tag(EngineProfileToken(profile))
      .header("Cache-Control", "no-store").build()
  }

  @PATCH
  @Path("{profileId}")
  def update(
      @PathParam("profileId") profileId: String,
      @HeaderParam("If-Match") ifMatch: String,
      body: JsonNode): Response = computeCall {
    mutableProfile(profileId)
    val actor = principal
    val current = compute.engineProfiles.getOwned(profileId, actor)
    val version = expectedVersion(current, ifMatch)
    val saved = compute.engineProfiles.update(profileId, actor, parse(body), Some(version))
    Response.ok(profileView(saved)).tag(EngineProfileToken(saved))
      .header("Cache-Control", "no-store").build()
  }

  @DELETE
  @Path("{profileId}")
  def delete(
      @PathParam("profileId") profileId: String,
      @HeaderParam("If-Match") ifMatch: String): Response = computeCall {
    mutableProfile(profileId)
    val actor = principal
    val current = compute.engineProfiles.getOwned(profileId, actor)
    compute.engineProfiles.delete(profileId, actor, Some(expectedVersion(current, ifMatch)))
    Response.noContent().build()
  }

  @GET
  @Path("{profileId}/engine")
  def engine(@PathParam("profileId") profileId: String): Response = computeCall {
    Response.ok(compute.engineProfileRuntimes.status(principal, profileId))
      .header("Cache-Control", "no-store").build()
  }

  @POST
  @Path("{profileId}:start")
  def start(@PathParam("profileId") profileId: String): Response = computeCall {
    Response.status(202).entity(compute.engineProfileRuntimes.start(principal, profileId))
      .header("Cache-Control", "no-store").build()
  }

  @POST
  @Path("{profileId}:stop")
  def stop(@PathParam("profileId") profileId: String, body: JsonNode): Response = computeCall {
    if (body == null || !body.isObject ||
      body.fieldNames().asScala.toSet != Set("allocationId") ||
      !body.path("allocationId").isTextual || body.path("allocationId").asText().trim.isEmpty) {
      throw ComputeException.invalid("Stop requires only the current allocationId")
    }
    Response.status(202).entity(compute.engineProfileRuntimes.stop(
      principal,
      profileId,
      body.path("allocationId").asText()))
      .header("Cache-Control", "no-store").build()
  }

  private def mutableProfile(profileId: String): Unit = {
    if (profileId == EngineProfileService.DefaultProfileId) {
      throw ComputeException.invalid("The built-in default Profile is read-only")
    }
  }
}
