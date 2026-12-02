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

import org.apache.kyuubi.server.compute._
import org.apache.kyuubi.server.engineprofile.EngineProfilePrincipal

private[v1] object ManagedComputeRequests {
  private val ReserveFields =
    Set("profileId", "runId", "attemptId", "workloadType", "triggerType")

  private def objectFields(body: JsonNode, allowed: Set[String]): Unit = {
    if (body == null || !body.isObject ||
      (body.fieldNames().asScala.toSet -- allowed).nonEmpty) {
      throw ComputeException.invalid("A JSON object with only documented fields is required")
    }
  }

  private def text(body: JsonNode, name: String): String = {
    val field = body.get(name)
    if (field == null || !field.isTextual || field.asText().isEmpty ||
      field.asText().length > 128 || field.asText() != field.asText().trim) {
      throw ComputeException.invalid(s"$name must be a nonempty canonical string")
    }
    field.asText()
  }

  def reserve(body: JsonNode): ReserveManagedCompute = {
    objectFields(body, ReserveFields)
    val workload = text(body, "workloadType")
    val trigger = text(body, "triggerType")
    ReserveManagedCompute(
      text(body, "profileId"),
      text(body, "runId"),
      text(body, "attemptId"),
      ComputeWorkloadType.values.find(_.toString == workload).getOrElse {
        throw ComputeException.invalid("Unknown workload type")
      },
      ComputeTriggerType.values.find(_.toString == trigger).getOrElse {
        throw ComputeException.invalid("Unknown trigger type")
      })
  }

  def outcome(body: JsonNode): String = {
    objectFields(body, Set("outcome"))
    text(body, "outcome")
  }

  def empty(body: JsonNode): Unit = {
    if (body != null) {
      objectFields(body, Set.empty)
    }
  }
}

/** Authenticated compute control only: no Notebook source, dbt project or scheduler here. */
@Produces(Array(MediaType.APPLICATION_JSON))
@Consumes(Array(MediaType.APPLICATION_JSON))
private[v1] class ManagedComputeResource extends ComputeApiSupport {
  private def managed[T](body: (String, EngineProfilePrincipal) => T): T = computeCall {
    if (!fe.securityEnabled) {
      throw ComputeException.accessDenied("Managed compute requires authenticated Gateway access")
    }
    val runner = fe.getRealUser()
    compute.managedCompute.requireRunner(runner)
    // getSessionUser authorizes X-Kyuubi-Proxy-User via existing Hadoop proxy rules.
    try body(runner, principal.copy(admin = false))
    catch {
      case error: ComputeException if error.code == ComputeErrorCode.VERSION_CONFLICT =>
        throw new ComputeException(ComputeErrorCode.MANAGED_JOB_CONFLICT, error.getMessage)
    }
  }

  private def response(entity: AnyRef, status: Int = 200): Response =
    Response.status(status).entity(entity)
      .header("Cache-Control", "no-store").header("Pragma", "no-cache").build()

  @POST
  def reserve(body: JsonNode): Response = managed { (runner, actor) =>
    response(
      compute.managedCompute.reserve(runner, actor, ManagedComputeRequests.reserve(body)),
      201)
  }

  @GET
  @Path("{allocationId}")
  def status(@PathParam("allocationId") id: String): Response = managed { (runner, actor) =>
    response(compute.managedCompute.status(runner, actor, id))
  }

  @POST
  @Path("{allocationId}/bindings")
  def issueBinding(@PathParam("allocationId") id: String, body: JsonNode): Response =
    managed { (runner, actor) =>
      ManagedComputeRequests.empty(body)
      response(compute.managedCompute.issueBinding(runner, actor, id), 201)
    }

  @POST
  @Path("{allocationId}:heartbeat")
  def heartbeat(@PathParam("allocationId") id: String, body: JsonNode): Response =
    managed { (runner, actor) =>
      ManagedComputeRequests.empty(body)
      response(compute.managedCompute.heartbeat(runner, actor, id))
    }

  @POST
  @Path("{allocationId}:complete")
  def complete(@PathParam("allocationId") id: String, body: JsonNode): Response =
    managed { (runner, actor) =>
      response(
        compute.managedCompute.complete(
          runner,
          actor,
          id,
          ManagedComputeRequests.outcome(body)),
        202)
    }

  @POST
  @Path("{allocationId}:cancel")
  def cancel(@PathParam("allocationId") id: String, body: JsonNode): Response =
    managed { (runner, actor) =>
      ManagedComputeRequests.empty(body)
      response(compute.managedCompute.complete(runner, actor, id, "CANCELED"), 202)
    }
}
