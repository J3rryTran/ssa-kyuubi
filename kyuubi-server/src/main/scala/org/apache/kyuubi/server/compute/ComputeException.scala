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

/** Stable domain errors. Transport-specific rendering belongs to the REST/Thrift layer. */
object ComputeErrorCode extends Enumeration {
  type ComputeErrorCode = Value
  val PROFILE_NOT_FOUND, ALLOCATION_NOT_FOUND, ACCESS_DENIED, INVALID_REQUEST = Value
  val SESSION_NOT_FOUND, OPERATION_NOT_FOUND, MANAGED_JOB_CONFLICT = Value
  val VERSION_CONFLICT, COMPUTE_ACTIVE, RATE_LIMITED, UNSUPPORTED_CAPABILITY = Value
  val COMPUTE_DISABLED, DEPENDENCY_UNAVAILABLE = Value
}

class ComputeException(
    val code: ComputeErrorCode.Value,
    val message: String,
    val retryable: Boolean = false,
    val details: Map[String, String] = Map.empty,
    cause: Throwable = null)
  extends RuntimeException(message, cause)

object ComputeException {
  def notFound(code: ComputeErrorCode.Value, message: String): ComputeException =
    new ComputeException(code, message)

  def accessDenied(message: String): ComputeException =
    new ComputeException(ComputeErrorCode.ACCESS_DENIED, message)

  def invalid(message: String, details: Map[String, String] = Map.empty): ComputeException =
    new ComputeException(ComputeErrorCode.INVALID_REQUEST, message, details = details)

  def versionConflict(message: String): ComputeException =
    new ComputeException(ComputeErrorCode.VERSION_CONFLICT, message)

  def unsupported(message: String): ComputeException =
    new ComputeException(ComputeErrorCode.UNSUPPORTED_CAPABILITY, message)
}
