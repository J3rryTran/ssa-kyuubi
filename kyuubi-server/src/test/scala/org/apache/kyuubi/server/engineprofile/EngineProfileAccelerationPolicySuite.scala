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

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException}

class EngineProfileAccelerationPolicySuite extends KyuubiFunSuite {
  import EngineProfileAcceleration._

  private val policy = new EngineProfileAccelerationPolicy
  private val settings = Map(
    "spark.driver.memory" -> "1g",
    "spark.executor.memory" -> "2g",
    "spark.executor.instances" -> "1")
  private val vanilla =
    EngineProfile("one", "profile", "ep-one", "alice", Map.empty, None, None, 1L, 1L)
  private val native =
    vanilla.copy(acceleration = GLUTEN_VELOX, nativeMemoryPerExecutor = Some("1g"))

  private def request(mode: String = null, memory: String = null): UpsertEngineProfileRequest = {
    val result = new UpsertEngineProfileRequest
    result.setAcceleration(mode)
    result.setNativeMemoryPerExecutor(memory)
    result
  }

  private def invalid(body: => Any): Unit = {
    assert(intercept[ComputeException](body).code === ComputeErrorCode.INVALID_REQUEST)
  }

  test("old creates default to NONE; omitted updates retain a concrete native selection") {
    assert(policy.create(request()).acceleration === NONE)
    assert(policy.create(request()).nativeMemoryPerExecutor.isEmpty)
    assert(policy.create(request(GLUTEN_VELOX)).nativeMemoryPerExecutor.contains("1g"))
    assert(policy.update(native, request()).nativeMemoryPerExecutor.contains("1g"))
    assert(policy.update(native, request(memory = "2048M")).nativeMemoryPerExecutor.contains("2g"))
    assert(policy.update(native, request(NONE)).nativeMemoryPerExecutor.isEmpty)
    assert(policy.update(vanilla, request(GLUTEN_VELOX)).nativeMemoryPerExecutor.contains("1g"))
  }

  test("native memory is normalized without fractional, zero, negative or excessive values") {
    Seq("1g", "1024m", " 1G ").foreach { value =>
      assert(policy.create(request(GLUTEN_VELOX, value)).nativeMemoryPerExecutor.contains("1g"))
    }
    Seq(
      "",
      "0g",
      "-1g",
      "1.5g",
      "1024",
      "1t",
      "1gb",
      "8796093022208m",
      "999999999999999999999999999999999999999999g").foreach { value =>
      invalid(policy.create(request(GLUTEN_VELOX, value)))
    }
    Seq("", "velox", "gluten_velox", "OTHER").foreach { mode =>
      invalid(policy.create(request(mode)))
    }
    invalid(policy.create(request(NONE, "1g")))
    invalid(policy.update(vanilla, request(memory = "1g")))
  }

  test("native memory accepts positive MiB/GiB values outside all suggested levels") {
    Seq("1m", "512m", "1536m", "3g", "24g", "64g", "96g").foreach { value =>
      assert(policy.create(request(GLUTEN_VELOX, value))
        .nativeMemoryPerExecutor.contains(value))
    }
    assert(policy.create(request(GLUTEN_VELOX, " 24576M "))
      .nativeMemoryPerExecutor.contains("24g"))
  }

  test("corrupt stored ON is not silently assigned a default but may be turned OFF") {
    val corrupt = native.copy(nativeMemoryPerExecutor = None)
    invalid(policy.update(corrupt, request()))
    assert(policy.unavailableReason(corrupt).contains("INVALID_ACCELERATION_CONFIGURATION"))
    assert(policy.update(corrupt, request(NONE)).nativeMemoryPerExecutor.isEmpty)
    assert(!policy.estimate(corrupt, settings).complete)
  }

  test("candidate memory accounting includes overhead, native and all executor containers") {
    val one = policy.estimate(native, settings)
    assert(one.complete)
    assert(one.driverContainerMiB.contains(2048L))
    assert(one.executorContainerMiB.contains(4096L))
    assert(one.initialTotalMiB.contains(6144L))
    assert(one.maxTotalMiB.contains(6144L))
    assert(one.pythonMemoryMiB.contains(0L))
    val two = policy.estimate(native.copy(nativeMemoryPerExecutor = Some("2g")), settings)
    assert(two.executorContainerMiB.contains(5120L))
    assert(two.maxTotalMiB.contains(7168L))
    assert(two.basis === "CANDIDATE_PRESET_NOT_LAUNCHED")
  }

  test("dynamic allocation uses effective initial and maximum bounds, not instances alone") {
    val estimate = policy.estimate(
      native,
      settings ++ Map(
        "spark.dynamicAllocation.enabled" -> "true",
        "spark.dynamicAllocation.minExecutors" -> "0",
        "spark.dynamicAllocation.initialExecutors" -> "2",
        "spark.dynamicAllocation.maxExecutors" -> "3"))
    assert(estimate.initialExecutors.contains(2L))
    assert(estimate.maxExecutors.contains(3L))
    assert(estimate.initialTotalMiB.contains(10240L))
    assert(estimate.maxTotalMiB.contains(14336L))
    assert(!policy.estimate(
      native,
      settings ++ Map(
        "spark.dynamicAllocation.enabled" -> "true")).complete)
  }

  test("unknown defaults stay incomplete; Python worker limit is not added to a JVM main pod") {
    assert(!policy.estimate(native, Map.empty).complete)
    assert(!policy.estimate(vanilla, settings).complete)
    assert(policy.estimate(native, settings + ("spark.executor.pyspark.memory" -> "1g")).complete)
    assert(policy.estimate(
      native,
      settings + ("spark.executor.pyspark.memory" -> "1g")).pythonMemoryMiB.contains(0L))
    assert(policy.estimate(
      native,
      settings + ("spark.executor.pyspark.memory" -> "1g")).executorContainerMiB.contains(4096L))
    val off = policy.estimate(
      vanilla,
      settings ++ Map(
        "spark.driver.memoryOverhead" -> "1024",
        "spark.executor.memoryOverhead" -> "1g"))
    assert(off.complete)
    assert(off.executorContainerMiB.contains(3072L))
  }

  test("overflow and malformed effective resource counts are reported safely") {
    Seq("999999999999999999999999999p", "0g", "broken").foreach { value =>
      assert(!policy.estimate(native, settings + ("spark.executor.memory" -> value)).complete)
    }
    Seq("bad", "2147483648", "0", "-1").foreach { value =>
      assert(!policy.estimate(native, settings + ("spark.executor.instances" -> value)).complete)
    }
    val overflow = settings ++ Map(
      "spark.executor.memory" -> "8000000t",
      "spark.executor.instances" -> "2147483647")
    assert(!policy.estimate(native, overflow).complete)
  }

  test("unintegrated runtime never advertises ON or mutable image names as capabilities") {
    assert(policy.capabilities.supportedModes === Seq(NONE))
    assert(policy.capabilities.nativeMemoryDefault.isEmpty)
    assert(policy.capabilities.nativeMemoryOptions.isEmpty)
    assert(policy.unavailableReason(vanilla).isEmpty)
    assert(policy.unavailableReason(native).nonEmpty)
    assert(intercept[ComputeException] {
      policy.validateWrite(native, None, settings)
    }.code === ComputeErrorCode.UNSUPPORTED_CAPABILITY)
    policy.validateWrite(native.copy(name = "renamed"), Some(native), settings)
    policy.validateWrite(vanilla, Some(native), settings)
  }

  test("Save and Start validate accounting without imposing pilot memory or executor quotas") {
    val testPolicy = new EngineProfileAccelerationPolicy {
      override def capabilities: EngineProfileAccelerationCapabilities =
        EngineProfileAccelerationCapabilities(
          Seq(NONE, GLUTEN_VELOX),
          Some("1g"),
          Seq("1g", "2g"),
          Some("test-only"),
          None)
    }
    testPolicy.validateWrite(native, None, settings)
    testPolicy.validateWrite(native.copy(nativeMemoryPerExecutor = Some("2g")), None, settings)
    Seq(
      settings + ("spark.driver.memory" -> "2g"),
      settings + ("spark.executor.memory" -> "4g"),
      settings + ("spark.executor.instances" -> "2"),
      settings ++ Map(
        "spark.dynamicAllocation.enabled" -> "true",
        "spark.dynamicAllocation.maxExecutors" -> "3")).foreach { config =>
      testPolicy.validateWrite(native, None, config)
      testPolicy.validateLaunch(native, config)
    }
    val large = native.copy(nativeMemoryPerExecutor = Some("24g"))
    val config = settings ++ Map(
      "spark.driver.memory" -> "4g",
      "spark.executor.memory" -> "16g",
      "spark.executor.instances" -> "4",
      "spark.dynamicAllocation.enabled" -> "true",
      "spark.dynamicAllocation.maxExecutors" -> "8")
    testPolicy.validateWrite(large, None, config)
    testPolicy.validateLaunch(large, config)
    val estimate = testPolicy.estimate(large, config)
    assert(estimate.driverContainerMiB.contains(5L * 1024))
    assert(estimate.executorContainerMiB.contains(41L * 1024))
    assert(estimate.initialTotalMiB.contains((5L + 41L * 4) * 1024))
    assert(estimate.maxTotalMiB.contains((5L + 41L * 8) * 1024))
    Seq(
      config + ("spark.driver.memory" -> "broken"),
      config + ("spark.executor.instances" -> "0"),
      config + ("spark.dynamicAllocation.maxExecutors" -> "3"),
      config + ("spark.executor.memory" -> "8000000t") +
        ("spark.dynamicAllocation.maxExecutors" -> "2147483647"),
      config - "spark.executor.memory").foreach { invalidConfig =>
      invalid(testPolicy.validateWrite(large, None, invalidConfig))
      invalid(testPolicy.validateLaunch(large, invalidConfig))
    }
  }
}
