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

import java.util.Locale

import org.apache.kyuubi.server.compute.ComputeException

object EngineProfileAcceleration {
  val NONE = "NONE"
  val GLUTEN_VELOX = "GLUTEN_VELOX"

  def validate(mode: String): Unit = {
    if (!Set(NONE, GLUTEN_VELOX).contains(mode)) {
      throw ComputeException.invalid("acceleration must be NONE or GLUTEN_VELOX")
    }
  }
}

case class EngineProfileAccelerationCapabilities(
    supportedModes: Seq[String],
    nativeMemoryDefault: Option[String],
    nativeMemoryOptions: Seq[String],
    presetVersion: Option[String],
    unavailableReason: Option[String],
    nativeMemoryCustomizable: Boolean = false)

/** MiB, for Spark containers only. Missing inputs are never reported as zero usage. */
case class EngineProfileResourceEstimate(
    complete: Boolean,
    reason: Option[String],
    driverHeapMiB: Option[Long] = None,
    driverOverheadMiB: Option[Long] = None,
    driverContainerMiB: Option[Long] = None,
    executorHeapMiB: Option[Long] = None,
    executorOverheadMiB: Option[Long] = None,
    nativeMemoryMiB: Option[Long] = None,
    pythonMemoryMiB: Option[Long] = None,
    executorContainerMiB: Option[Long] = None,
    initialExecutors: Option[Long] = None,
    maxExecutors: Option[Long] = None,
    initialTotalMiB: Option[Long] = None,
    maxTotalMiB: Option[Long] = None,
    scope: String = "SPARK_CONTAINERS_EXCLUDING_SIDECARS",
    basis: String = "CONFIGURATION_NOT_USAGE")

/**
 * Business-field validation, independent of image names and client launch settings.
 * The launch resolver supplies a server-owned runtime capability. The base policy is also
 * usable without a runtime for validation tests; calculations are budgets, not observed usage.
 */
class EngineProfileAccelerationPolicy {
  import EngineProfileAcceleration._
  import EngineProfileAccelerationPolicy._

  protected def nativeResourcePolicy: ResourcePolicy = DefaultResourcePolicy

  private[engineprofile] def overheadSettings(settings: Map[String, String]): Map[String, String] =
    Map(
      "spark.driver.memoryOverhead" -> settings.getOrElse(
        "spark.driver.memoryOverhead",
        normalizedMemory(nativeResourcePolicy.driverOverheadMiB)),
      "spark.executor.memoryOverhead" -> settings.getOrElse(
        "spark.executor.memoryOverhead",
        normalizedMemory(nativeResourcePolicy.executorOverheadMiB)))

  def capabilities: EngineProfileAccelerationCapabilities = EngineProfileAccelerationCapabilities(
    Seq(NONE),
    None,
    Seq.empty,
    None,
    Some("ACCELERATION_LAUNCH_NOT_INTEGRATED"))

  def create(request: UpsertEngineProfileRequest): Selection =
    selection(None, request)

  def update(existing: EngineProfile, request: UpsertEngineProfileRequest): Selection =
    selection(Some(existing), request)

  private def selection(
      existing: Option[EngineProfile],
      request: UpsertEngineProfileRequest): Selection = {
    val mode = Option(request.getAcceleration)
      .getOrElse(existing.map(_.acceleration).getOrElse(NONE))
    validate(mode)
    if (mode == NONE) {
      if (request.getNativeMemoryPerExecutor != null) {
        throw ComputeException.invalid("nativeMemoryPerExecutor must be omitted with NONE")
      }
      Selection(NONE, None)
    } else {
      val memory = Option(request.getNativeMemoryPerExecutor).orElse {
        existing.filter(_.acceleration == GLUTEN_VELOX).map { profile =>
          profile.nativeMemoryPerExecutor.getOrElse {
            throw ComputeException.invalid("Stored native Profile has no native memory selection")
          }
        }
      }.getOrElse(nativeResourcePolicy.nativeMemoryDefault)
      val normalized = normalizeNativeMemory(memory)
      Selection(GLUTEN_VELOX, Some(normalized))
    }
  }

  def requireAvailable(): Unit = {
    if (!capabilities.supportedModes.contains(GLUTEN_VELOX)) {
      throw ComputeException.unsupported("Gluten/Velox runtime is not available on this Gateway")
    }
  }

  def validateWrite(
      profile: EngineProfile,
      existing: Option[EngineProfile],
      settings: Map[String, String]): Unit = {
    if (profile.acceleration == GLUTEN_VELOX) {
      validateStored(profile)
      // A rename from an older client must not clear ON, nor prevent rollback to NONE.
      val unchanged = existing.exists(p =>
        p.acceleration == profile.acceleration &&
          p.nativeMemoryPerExecutor == profile.nativeMemoryPerExecutor &&
          p.sparkConfig == profile.sparkConfig)
      if (!unchanged) {
        requireAvailable()
        validateNativeBudget(profile, settings)
      }
    }
  }

  def unavailableReason(profile: EngineProfile): Option[String] = {
    try {
      validateStored(profile)
      if (profile.acceleration == GLUTEN_VELOX &&
        !capabilities.supportedModes.contains(GLUTEN_VELOX)) {
        capabilities.unavailableReason.orElse(Some("UNSUPPORTED_CAPABILITY"))
      } else None
    } catch {
      case _: ComputeException => Some("INVALID_ACCELERATION_CONFIGURATION")
    }
  }

  def estimate(
      profile: EngineProfile,
      settings: Map[String, String]): EngineProfileResourceEstimate = {
    try {
      validateStored(profile)
      calculate(profile, settings)
    } catch {
      case _: ComputeException => EngineProfileResourceEstimate(
          complete = false,
          reason = Some("INVALID_RESOURCE_CONFIGURATION"))
    }
  }

  private def validateStored(profile: EngineProfile): Unit = {
    validate(profile.acceleration)
    if (profile.acceleration == NONE && profile.nativeMemoryPerExecutor.nonEmpty) {
      throw ComputeException.invalid("NONE Profile cannot contain native memory")
    }
    if (profile.acceleration == GLUTEN_VELOX) {
      val memory = profile.nativeMemoryPerExecutor.getOrElse {
        throw ComputeException.invalid("Stored native Profile has no native memory selection")
      }
      if (normalizeNativeMemory(memory) != memory) {
        throw ComputeException.invalid("Stored native memory is not normalized")
      }
    }
  }

  private def validateNativeBudget(profile: EngineProfile, settings: Map[String, String]): Unit = {
    val estimate = calculate(profile, settings)
    if (!estimate.complete) {
      throw ComputeException.invalid("Native memory estimate requires explicit resource defaults")
    }
    // No local pilot quota: Kubernetes admission, quota and scheduling decide capacity.
    // calculate still rejects invalid values, inconsistent counts and arithmetic overflow.
  }

  private[engineprofile] def validateLaunch(
      profile: EngineProfile,
      settings: Map[String, String]): Unit = {
    validateStored(profile)
    validateNativeBudget(profile, settings)
  }

  private def calculate(
      profile: EngineProfile,
      settings: Map[String, String]): EngineProfileResourceEstimate = {
    val native = profile.acceleration == GLUTEN_VELOX
    def memory(key: String): Option[Long] = settings.get(key).map { value =>
      // Spark's memoryOverhead and pyspark.memory bare integers are MiB, unlike offHeap.size.
      val normalized =
        if (value.matches("[0-9]+") &&
          (key.endsWith("memoryOverhead") || key == "spark.executor.pyspark.memory")) {
          value + "m"
        } else {
          value
        }
      memoryMiB(normalized)
    }
    val driver = memory("spark.driver.memory")
    val executor = memory("spark.executor.memory")
    // Explicit Spark overhead wins; otherwise ON uses the operator-owned deployment policy.
    // NONE must not guess a platform/language factor.
    val driverOverhead = memory("spark.driver.memoryOverhead")
      .orElse(if (native) Some(nativeResourcePolicy.driverOverheadMiB) else None)
    val executorOverhead =
      memory("spark.executor.memoryOverhead")
        .orElse(if (native) Some(nativeResourcePolicy.executorOverheadMiB) else None)
    val offHeap = if (native) profile.nativeMemoryPerExecutor.map(memoryMiB)
    else {
      settings.get("spark.memory.offHeap.enabled") match {
        case Some(value) if value.equalsIgnoreCase("true") => memory("spark.memory.offHeap.size")
        case Some(value) if !value.equalsIgnoreCase("false") =>
          throw ComputeException.invalid("Invalid server off-heap setting")
        case _ => Some(0L)
      }
    }
    // Spark 3.5.5 ResourceProfile adds PySpark memory to the pod only for a Python main.
    // SparkSQLEngine is a JVM main even when a session executes PySpark cells.
    // Validate any explicit worker limit; Python still shares this engine's overhead.
    memory("spark.executor.pyspark.memory")
    val python = Some(0L)
    val dynamic = settings.getOrElse("spark.dynamicAllocation.enabled", "false")
    if (!Set("true", "false").contains(dynamic.toLowerCase(Locale.ROOT))) {
      throw ComputeException.invalid("Invalid dynamic allocation setting")
    }
    def count(key: String, allowZero: Boolean = false): Option[Long] = settings.get(key).map {
      value =>
        val number =
          try BigInt(value)
          catch {
            case _: NumberFormatException =>
              throw ComputeException.invalid("Invalid executor count")
          }
        if (number < (if (allowZero) 0 else 1) || number > Int.MaxValue) {
          throw ComputeException.invalid("Executor counts must be positive integers within bounds")
        }
        number.longValue
    }
    val instances = count("spark.executor.instances")
    val initial = if (dynamic.equalsIgnoreCase("true")) {
      val values = Seq(
        count("spark.dynamicAllocation.initialExecutors", allowZero = true),
        count("spark.dynamicAllocation.minExecutors", allowZero = true),
        instances).flatten
      if (values.isEmpty) None else Some(values.max)
    } else instances
    val maximum = if (dynamic.equalsIgnoreCase("true")) {
      count("spark.dynamicAllocation.maxExecutors")
    } else instances
    if (initial.exists(i => maximum.exists(_ < i))) {
      throw ComputeException.invalid("Initial executor count exceeds maximum")
    }
    def sum(values: Option[Long]*): Option[Long] =
      if (values.exists(_.isEmpty)) None else Some(checked(values.flatten.map(BigInt(_)).sum))
    val driverTotal = sum(driver, driverOverhead)
    val executorTotal = sum(executor, executorOverhead, offHeap, python)
    def total(count: Option[Long]): Option[Long] = for {
      d <- driverTotal
      e <- executorTotal
      n <- count
    } yield checked(BigInt(d) + BigInt(e) * n)
    val initialTotal = total(initial)
    val maxTotal = total(maximum)
    val complete = initialTotal.nonEmpty && maxTotal.nonEmpty
    EngineProfileResourceEstimate(
      complete,
      if (complete) None else Some("RESOURCE_DEFAULTS_OR_APPLICATION_ACCOUNTING_UNKNOWN"),
      driver,
      driverOverhead,
      driverTotal,
      executor,
      executorOverhead,
      offHeap,
      python,
      executorTotal,
      initial,
      maximum,
      initialTotal,
      maxTotal,
      basis = if (native) "CANDIDATE_PRESET_NOT_LAUNCHED" else "CONFIGURATION_NOT_USAGE")
  }
}

object EngineProfileAccelerationPolicy {
  case class Selection(acceleration: String, nativeMemoryPerExecutor: Option[String])

  val DefaultNativeMemory = "1g"
  // Suggestions only, never an allowlist or a capacity guarantee.
  val NativeMemoryOptions: Seq[String] = Seq("1g", "2g", "4g", "8g", "16g", "24g", "32g")
  val OverheadMiB = 1024L

  // Optional defaults and UI suggestions. Resource quota belongs to Kubernetes, not this preset.
  case class ResourcePolicy(
      nativeMemoryDefault: String = DefaultNativeMemory,
      nativeMemoryOptions: Seq[String] = NativeMemoryOptions,
      driverOverheadMiB: Long = OverheadMiB,
      executorOverheadMiB: Long = OverheadMiB)

  val DefaultResourcePolicy: ResourcePolicy = ResourcePolicy()
  private val NativePattern = "^([0-9]+)(m|g)$".r
  private val MemoryPattern = "^([0-9]+)(k|m|g|t|p)(?:b)?$".r

  def normalizeNativeMemory(value: String): String = {
    val mib = Option(value).map(_.trim.toLowerCase(Locale.ROOT)) match {
      case Some(NativePattern(number, unit)) =>
        BigInt(number) * (if (unit == "g") BigInt(1024) else BigInt(1))
      case _ => throw ComputeException.invalid("Native memory must be an integer with m or g units")
    }
    // A representable byte count, not a deployment quota or a pilot capacity limit.
    if (mib <= 0 || mib * 1024 * 1024 > Long.MaxValue) {
      throw ComputeException.invalid("Native memory must be positive and within byte bounds")
    }
    normalizedMemory(mib.longValue)
  }

  private[engineprofile] def normalizedMemory(mib: Long): String =
    if (mib % 1024 == 0) s"${mib / 1024}g" else s"${mib}m"

  private def memoryMiB(value: String): Long = value.toLowerCase(Locale.ROOT) match {
    case MemoryPattern(number, unit) =>
      val power = "kmgtp".indexOf(unit)
      val mib = BigInt(number) * BigInt(1024).pow(power + 1) / (1024 * 1024)
      if (mib <= 0) throw ComputeException.invalid("Memory must be positive in MiB")
      checked(mib)
    case _ => throw ComputeException.invalid("Invalid memory configuration")
  }

  private def checked(value: BigInt): Long = {
    if (value < 0 || !value.isValidLong) throw ComputeException.invalid("Memory estimate overflow")
    value.longValue
  }
}
