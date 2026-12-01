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

package org.apache.kyuubi.server.api

import javax.ws.rs.core.{MediaType, Response}
import javax.ws.rs.ext.{ExceptionMapper, Provider}

import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException}

/** A REST precondition is transport state, not a Profile revision or authentication failure. */
class ComputePreconditionException(val status: Int, message: String)
  extends ComputeException(ComputeErrorCode.VERSION_CONFLICT, message)

@Provider
class ComputeExceptionMapper extends ExceptionMapper[ComputeException] {
  override def toResponse(error: ComputeException): Response = {
    val (status, code) = ComputeExceptionMapper.classify(error)
    Response.status(status)
      .`type`(MediaType.APPLICATION_JSON)
      .header("Cache-Control", "no-store")
      .entity(Map(
        "code" -> code,
        "message" -> error.getMessage,
        "retryable" -> error.retryable))
      .build()
  }
}

object ComputeExceptionMapper {
  def classify(error: ComputeException): (Int, String) = error match {
    case precondition: ComputePreconditionException =>
      precondition.status -> (if (precondition.status == 428) {
                                "PRECONDITION_REQUIRED"
                              } else {
                                "PROFILE_STALE"
                              })
    case _ => error.code match {
        case ComputeErrorCode.PROFILE_NOT_FOUND => 404 -> "PROFILE_NOT_FOUND"
        case ComputeErrorCode.ALLOCATION_NOT_FOUND => 404 -> "ALLOCATION_NOT_FOUND"
        case ComputeErrorCode.SESSION_NOT_FOUND => 404 -> "SESSION_NOT_FOUND"
        case ComputeErrorCode.OPERATION_NOT_FOUND => 404 -> "OPERATION_NOT_FOUND"
        case ComputeErrorCode.ACCESS_DENIED => 403 -> "ACCESS_DENIED"
        case ComputeErrorCode.INVALID_REQUEST => 400 -> "INVALID_REQUEST"
        case ComputeErrorCode.VERSION_CONFLICT => 409 -> "PROFILE_STALE"
        case ComputeErrorCode.MANAGED_JOB_CONFLICT => 409 -> "MANAGED_JOB_CONFLICT"
        case ComputeErrorCode.COMPUTE_ACTIVE => 409 -> "COMPUTE_ACTIVE"
        case ComputeErrorCode.RATE_LIMITED => 429 -> "QUOTA_EXCEEDED"
        case ComputeErrorCode.UNSUPPORTED_CAPABILITY => 400 -> "UNSUPPORTED_CAPABILITY"
        case ComputeErrorCode.COMPUTE_DISABLED => 503 -> "COMPUTE_DISABLED"
        case ComputeErrorCode.DEPENDENCY_UNAVAILABLE => 503 -> "GATEWAY_UNAVAILABLE"
      }
  }
}
