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

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

import com.fasterxml.jackson.databind.{JsonNode, ObjectMapper}
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.scala.DefaultScalaModule

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException, ComputeLaunchSnapshot}

/** Server-owned test images and backwards-compatible optional policy file. */
private[server] object EngineProfileNativeTestFixture {
  import EngineProfileLaunchResolver._

  val driverImage: String = "registry.test/spark@sha256:" + "a" * 64
  val executorImage: String = "registry.test/spark@sha256:" + "b" * 64
  val settings: Map[String, String] = Map(
    CommonImage -> driverImage,
    DriverImage -> driverImage,
    ExecutorImage -> executorImage,
    "spark.master" -> "k8s://https://kubernetes.default.svc",
    "spark.submit.deployMode" -> "cluster",
    "spark.kubernetes.namespace" -> "test",
    "spark.driver.memory" -> "1g",
    "spark.executor.memory" -> "2g",
    "spark.executor.instances" -> "1",
    "spark.sql.extensions" -> "org.example.IcebergExtension,org.example.RangerExtension",
    "spark.plugins" -> "org.example.OtherPlugin",
    "spark.driver.extraClassPath" -> "/opt/runtime/ranger-conf",
    "spark.executor.extraClassPath" -> "/opt/runtime/ranger-conf")

  val nativeTuning: Map[String, String] = Map(
    "spark.gluten.sql.columnar.backend.lib" -> "velox",
    "spark.gluten.sql.columnar.filescan" -> "false",
    "spark.gluten.sql.columnar.batchscan" -> "false",
    "spark.gluten.sql.columnar.fallback.enabled" -> "true",
    "spark.gluten.sql.columnar.fallback.reporter" -> "true",
    "spark.gluten.sql.columnar.hashagg" -> "true",
    "spark.gluten.sql.columnar.sort" -> "true",
    "spark.gluten.sql.columnar.window" -> "true",
    "spark.gluten.sql.columnar.maxBatchSize" -> "4096",
    "spark.gluten.sql.columnar.backend.velox.IOThreads" -> "1",
    "spark.gluten.sql.columnar.forceShuffledHashJoin" -> "false",
    "spark.gluten.sql.columnar.shuffledHashJoin" -> "true")

  val optimizerTuning: Map[String, String] = Map(
    "spark.sql.optimizer.runtime.bloomFilter.enabled" -> "true",
    "spark.sql.optimizer.runtimeFilter.semiJoinReduction.enabled" -> "true",
    "spark.sql.optimizer.dynamicPartitionPruning.enabled" -> "true")

  // Deliberately outside the original list; forwarding is not proof a runtime consumes them.
  val additionalNativeTuning: Map[String, String] = Map(
    "spark.gluten.sql.columnar.backend.velox.someOption" -> "1",
    "spark.gluten.operator.testDuration" -> "30s",
    "spark.sql.columnar.backend.velox.enabled" -> "false")

  def descriptor: ObjectNode = new ObjectMapper().createObjectNode()
    .put("schemaVersion", 1)
    .put("approval", "EXPERIMENTAL")
    .put("runtimeId", RuntimeId)
    .put("sparkVersion", "3.5.5")
    .put("scalaBinaryVersion", "2.12")
    .put("javaMajor", "17")
    .put("pythonMinor", "3.10")
    .put("platform", "linux/amd64")
    .put("presetVersion", PresetVersion)
    .put("bundleSha256", "3f82f85b450225494a8dc16c73326706d8beae5623a26c43b4a2a3301860c421")
    .put("driverImage", driverImage)
    .put("executorImage", executorImage)

  def write(directory: Path, document: ObjectNode = descriptor): Path =
    Files.write(
      directory.resolve(DescriptorFileName),
      document.toString.getBytes(StandardCharsets.UTF_8))

  def conf(directory: Path): KyuubiConf = new KyuubiConf(false)
    .set("kyuubi.engineEnv.KYUUBI_CONF_DIR", directory.toString)

  def snapshot(
      native: Boolean = true,
      config: Map[String, String] = settings,
      memory: String = "1g"): EngineProfileSnapshot = EngineProfileSnapshot(
    "profile",
    "alice",
    "ep-profile",
    config,
    1L,
    acceleration = if (native) EngineProfileAcceleration.GLUTEN_VELOX
    else EngineProfileAcceleration.NONE,
    nativeMemoryPerExecutor = if (native) Some(memory) else None)
}

class EngineProfileLaunchResolverSuite extends KyuubiFunSuite {
  import EngineProfileLaunchResolver._
  import EngineProfileNativeTestFixture._

  private def fixture(): (Path, EngineProfileLaunchResolver) = {
    val directory = Files.createTempDirectory("native-descriptor")
    write(directory)
    (directory, new EngineProfileLaunchResolver(conf(directory)))
  }

  private def withResourcePolicy(json: String): ObjectNode = {
    val document = descriptor
    document.set[JsonNode]("resourcePolicy", new ObjectMapper().readTree(json))
    document
  }

  private val clusterPolicy = """{
    "nativeMemoryDefault": "24g",
    "nativeMemoryOptions": ["1g", "2g", "1536m", "24g"],
    "driverOverheadMiB": 1536,
    "executorOverheadMiB": 2048,
    "maxDriverMiB": 8192,
    "maxExecutorMiB": 65536,
    "maxEngineMiB": 262144
  }"""

  test("deployment memory policy supports larger clusters without changing Notebook or binary") {
    val (directory, resolver) = fixture()
    write(directory, withResourcePolicy(clusterPolicy))
    val capabilities = resolver.policy.capabilities
    assert(capabilities.nativeMemoryDefault.contains("24g"))
    assert(capabilities.nativeMemoryOptions === Seq("1g", "2g", "1536m", "24g"))
    assert(capabilities.nativeMemoryCustomizable)
    val request = new UpsertEngineProfileRequest
    request.setAcceleration("GLUTEN_VELOX")
    assert(resolver.policy.create(request).nativeMemoryPerExecutor.contains("24g"))
    val launch = resolver.resolve(snapshot(
      memory = "24g",
      config = settings + ("spark.executor.instances" -> "2")))
    assert(launch.sparkConfig("spark.driver.memoryOverhead") === "1536m")
    assert(launch.sparkConfig("spark.executor.memoryOverhead") === "2g")
    assert(launch.resourceEstimate.get.maxTotalMiB.contains(59904L))
    validateFrozen(launch)
    val fractional = resolver.resolve(snapshot(memory = "1536m"))
    assert(fractional.sparkConfig("spark.memory.offHeap.size") === "1536m")
    validateFrozen(fractional)
    request.setNativeMemoryPerExecutor("3g")
    assert(resolver.policy.create(request).nativeMemoryPerExecutor.contains("3g"))
    validateFrozen(resolver.resolve(snapshot(memory = "3g")))
  }

  test("explicit Spark overhead is respected by both estimates and the resolved native launch") {
    val (directory, resolver) = fixture()
    write(directory, withResourcePolicy(clusterPolicy))
    val config = settings ++ Map(
      "spark.driver.memoryOverhead" -> "2048",
      "spark.executor.memoryOverhead" -> "3g")
    val launch = resolver.resolve(snapshot(config = config, memory = "24g"))
    assert(launch.sparkConfig("spark.driver.memoryOverhead") === "2048")
    assert(launch.sparkConfig("spark.executor.memoryOverhead") === "3g")
    assert(launch.resourceEstimate.get.driverContainerMiB.contains(3072L))
    assert(launch.resourceEstimate.get.executorContainerMiB.contains(29696L))
    validateFrozen(launch)
    Seq(
      "spark.driver.memoryOverhead" -> "0",
      "spark.executor.memoryOverhead" -> "broken").foreach { setting =>
      intercept[ComputeException] {
        resolver.resolve(snapshot(config = settings + setting, memory = "24g"))
      }
    }
  }

  test("frozen native recovery ignores changed policy but rejects tampered memory accounting") {
    val (directory, resolver) = fixture()
    write(directory, withResourcePolicy(clusterPolicy))
    val launch = resolver.resolve(snapshot(memory = "24g"))
    write(directory)
    validateFrozen(launch)
    validateFrozen(resolver.resolve(snapshot(memory = "24g")))
    val stored = EngineProfile(
      "one",
      "profile",
      "ep-one",
      "alice",
      Map.empty,
      None,
      None,
      1L,
      1L,
      acceleration = "GLUTEN_VELOX",
      nativeMemoryPerExecutor = Some("24g"))
    assert(resolver.policy.unavailableReason(stored).isEmpty)
    assert(resolver.policy.update(stored, new UpsertEngineProfileRequest)
      .nativeMemoryPerExecutor.contains("24g"))
    Files.delete(directory.resolve(DescriptorFileName))
    validateFrozen(launch)
    intercept[ComputeException] {
      validateFrozen(launch.copy(resourceEstimate = launch.resourceEstimate.map(
        _.copy(executorContainerMiB = Some(1L)))))
    }
    intercept[ComputeException] {
      validateFrozen(launch.copy(sparkConfig = launch.sparkConfig - "spark.driver.memoryOverhead"))
    }
  }

  test("malformed memory defaults do not hide the feature but fail native Save and Start") {
    val (directory, resolver) = fixture()
    Seq(
      "null",
      "[]",
      "{\"driverOverheadMiB\":1.5}",
      "{\"nativeMemoryOptions\":[\"1g\",\"1024m\"]}",
      "{\"nativeMemoryDefault\":\"0g\"}",
      "{\"nativeMemoryOptions\":[24]}",
      "{\"nativeMemoryOptions\":[\"0g\"]}",
      "{\"maxEngineMiB\":99999,\"ignoreLimits\":true}").foreach { json =>
      write(directory, withResourcePolicy(json))
      assert(resolver.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
      assert(resolver.policy.capabilities.unavailableReason.isEmpty)
      assert(resolver.policy.capabilities.nativeMemoryCustomizable)
      val request = new UpsertEngineProfileRequest
      request.setAcceleration("GLUTEN_VELOX")
      assert(intercept[ComputeException](resolver.policy.create(request)).code ===
        ComputeErrorCode.INVALID_REQUEST)
      assert(intercept[ComputeException](resolver.resolve(snapshot())).code ===
        ComputeErrorCode.INVALID_REQUEST)
      validateFrozen(resolver.resolve(snapshot(native = false)))
    }
  }

  test("legacy caps do not constrain large native Save, dispatch or frozen recovery") {
    val (directory, resolver) = fixture()
    write(
      directory,
      withResourcePolicy("""{
      "nativeMemoryOptions": [], "maxDriverMiB": 1,
      "maxExecutorMiB": 1, "maxEngineMiB": 1
    }"""))
    assert(resolver.policy.capabilities.nativeMemoryCustomizable)
    val config = settings ++ Map(
      "spark.driver.memory" -> "4g",
      "spark.executor.memory" -> "16g",
      "spark.executor.instances" -> "4")
    val profile = EngineProfile(
      "one",
      "large",
      "ep-one",
      "alice",
      Map.empty,
      None,
      None,
      1L,
      1L,
      acceleration = "GLUTEN_VELOX",
      nativeMemoryPerExecutor = Some("24g"))
    resolver.policy.validateWrite(profile, None, config)
    val launch = resolver.resolve(snapshot(config = config, memory = "24g"))
    assert(launch.resourceEstimate.get.maxTotalMiB.contains((5L + 41L * 4) * 1024))
    validateFrozen(launch)
  }

  test("native capability accepts configured registry tags without any descriptor or image proof") {
    val directory = Files.createTempDirectory("native-other-cluster")
    val relocated = "registry.mentor.test:5000/team/engines/spark-gluten:3.5.5-velox"
    val config = settings ++ Map(
      CommonImage -> relocated,
      DriverImage -> relocated,
      ExecutorImage -> relocated,
      "spark.kubernetes.namespace" -> "mentor-compute")
    val resolver = new EngineProfileLaunchResolver(conf(directory))
    assert(!Files.exists(directory.resolve(DescriptorFileName)))
    assert(resolver.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
    assert(resolver.policy.capabilities.unavailableReason.isEmpty)
    val launch = resolver.resolve(snapshot(config = config))
    assert(launch.runtimeImageReference.contains(relocated))
    assert(launch.executorImageReference.contains(relocated))
    assert(launch.sparkConfig("spark.kubernetes.namespace") === "mentor-compute")
    validateFrozen(launch)
    val commonOnly = config - DriverImage - ExecutorImage
    val inherited = new EngineProfileLaunchResolver(conf(directory))
      .resolve(snapshot(config = commonOnly))
    assert(inherited.runtimeImageReference.contains(relocated))
    assert(inherited.executorImageReference.contains(relocated))
    validateFrozen(inherited)
  }

  test("native preset preserves extensions and plugins and applies both immutable images") {
    val (_, resolver) = fixture()
    assert(resolver.policy.capabilities.supportedModes.contains("GLUTEN_VELOX"))
    val launch = resolver.resolve(snapshot())
    val config = launch.sparkConfig
    assert(config("spark.shuffle.manager") === NativeShuffle)
    assert(config("spark.sql.extensions") === settings("spark.sql.extensions"))
    assert(config("spark.plugins") === s"org.example.OtherPlugin,$NativePlugin")
    assert(config("spark.driver.extraClassPath") === s"/opt/runtime/ranger-conf:$BundleClassPath")
    assert(config("spark.executor.extraClassPath") === s"/opt/runtime/ranger-conf:$BundleClassPath")
    assert(config(DriverImage) === driverImage)
    assert(config(ExecutorImage) === executorImage)
    assert(launch.presetVersion.contains(PresetVersion))
    assert(launch.resourceEstimate.get.maxTotalMiB.contains(6144L))
    validateFrozen(launch)
    val two = resolver.resolve(snapshot(memory = "2g"))
    assert(two.resourceEstimate.get.executorContainerMiB.contains(5120L))
    assert(two.resourceEstimate.get.maxTotalMiB.contains(7168L))
  }

  test("descriptor removal keeps capability, new ON launches, frozen recovery and OFF available") {
    val (directory, resolver) = fixture()
    val launch = resolver.resolve(snapshot())
    Files.delete(directory.resolve(DescriptorFileName))
    assert(resolver.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
    assert(resolver.policy.capabilities.nativeMemoryOptions ===
      EngineProfileAccelerationPolicy.NativeMemoryOptions)
    assert(resolver.policy.capabilities.nativeMemoryCustomizable)
    assert(resolver.resolve(snapshot()) === launch)
    validateFrozen(launch)
    val off = resolver.resolve(snapshot(native = false))
    assert(off.sparkConfig("spark.plugins") === "org.example.OtherPlugin")
    assert(!off.sparkConfig.values.exists(_.contains(BundleClassPath)))
    assert(off.presetVersion.isEmpty)
    // A bundle-capable image name says nothing about activation; OFF must still work.
    val bundled = resolver.resolve(snapshot(
      native = false,
      config = settings ++ Map(
        CommonImage -> "localhost/spark-gluten:dev",
        DriverImage -> "localhost/spark-gluten:dev",
        ExecutorImage -> "localhost/spark-gluten:dev")))
    assert(!bundled.sparkConfig("spark.plugins").contains(NativePlugin))
  }

  test("operator tuning is optional, frozen for ON, and never activates an OFF Profile") {
    val (directory, resolver) = fixture()
    val baseline = resolver.resolve(snapshot())
    assert(!baseline.sparkConfig.keys.exists(NativeTuningKeys.contains))
    val tuned = settings ++ nativeTuning ++ optimizerTuning
    val on = resolver.resolve(snapshot(config = tuned))
    (nativeTuning ++ optimizerTuning).foreach { case (key, value) =>
      assert(on.sparkConfig.get(key).contains(value))
    }
    assert(on.sparkConfig("spark.sql.extensions") === settings("spark.sql.extensions"))
    assert(on.resourceEstimate === baseline.resourceEstimate)
    validateFrozen(on)
    Files.delete(directory.resolve(DescriptorFileName))
    val off = resolver.resolve(snapshot(native = false, config = tuned))
    assert(!off.sparkConfig.keys.exists(NativeTuningKeys.contains))
    assert(!off.sparkConfig("spark.plugins").contains(NativePlugin))
    assert(off.sparkConfig("spark.gluten.enabled") === "false")
    assert(off.sparkConfig("spark.memory.offHeap.size") === "0")
    optimizerTuning.foreach { case (key, value) =>
      assert(off.sparkConfig.get(key).contains(value))
    }
    validateFrozen(off)
    // Existing snapshots do not consult today's descriptor/defaults to recover their tuning.
    validateFrozen(on)
    assert(on.sparkConfig("spark.gluten.sql.columnar.filescan") === "false")
  }

  test("operator tuning validates values and corrupt frozen tuning fails closed") {
    val (_, resolver) = fixture()
    Seq(
      "spark.gluten.sql.columnar.backend.lib" -> "other",
      "spark.gluten.sql.columnar.filescan" -> "yes",
      "spark.gluten.sql.columnar.fallback.reporter" -> "invalid",
      "spark.gluten.sql.columnar.maxBatchSize" -> "0",
      "spark.gluten.sql.columnar.maxBatchSize" -> "2147483648",
      "spark.gluten.sql.columnar.backend.velox.IOThreads" -> "-1",
      "spark.gluten.sql.columnar.backend.velox.IOThreads" -> "1.5").foreach { pair =>
      assert(intercept[ComputeException] {
        resolver.resolve(snapshot(config = settings ++ nativeTuning + pair))
      }.code === ComputeErrorCode.INVALID_REQUEST)
    }
    SparkOptimizerTuningKeys.foreach { key =>
      Seq(true, false).foreach { native =>
        intercept[ComputeException] {
          resolver.resolve(snapshot(native = native, config = settings + (key -> "invalid")))
        }
      }
    }
    val normalized = resolver.resolve(snapshot(config = settings ++ nativeTuning +
      ("spark.gluten.sql.columnar.hashagg" -> " TRUE ")))
    assert(normalized.sparkConfig("spark.gluten.sql.columnar.hashagg") === "true")
    validateFrozen(normalized)
    val on = resolver.resolve(snapshot(config = settings ++ nativeTuning))
    intercept[ComputeException] {
      validateFrozen(on.copy(sparkConfig = on.sparkConfig +
        ("spark.gluten.sql.columnar.maxBatchSize" -> "0")))
    }
  }

  test("legacy approval, version, checksum and image metadata no longer gate or override runtime") {
    val (directory, resolver) = fixture()
    Seq(
      descriptor.put("pythonMinor", "3.11"),
      descriptor.put("bundleSha256", "0" * 64),
      descriptor.put("approval", "PRODUCTION"),
      descriptor.put("driverImage", "spark:latest"),
      descriptor.put("schemaVersion", "1"),
      descriptor.put("extra", "forged")).foreach { document =>
      write(directory, document)
      assert(resolver.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
      assert(!resolver.policy.capabilities.toString.contains(driverImage))
      val launch = resolver.resolve(snapshot())
      assert(launch.runtimeImageReference.contains(driverImage))
      assert(launch.executorImageReference.contains(executorImage))
      validateFrozen(launch)
    }
    val policyOnly = new ObjectMapper().createObjectNode()
    policyOnly.set[JsonNode]("resourcePolicy", new ObjectMapper().readTree(clusterPolicy))
    write(directory, policyOnly)
    assert(resolver.policy.capabilities.nativeMemoryDefault.contains("24g"))
    validateFrozen(resolver.resolve(snapshot(memory = "24g")))
  }

  test("malformed optional policy fails closed without leaking its contents, while OFF works") {
    val (directory, resolver) = fixture()
    Files.write(directory.resolve(DescriptorFileName), "{broken".getBytes(StandardCharsets.UTF_8))
    assert(resolver.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
    assert(resolver.policy.capabilities.unavailableReason.isEmpty)
    val failure = intercept[ComputeException](resolver.resolve(snapshot()))
    assert(failure.code === ComputeErrorCode.INVALID_REQUEST)
    assert(failure.getMessage === "Invalid native resource policy")
    validateFrozen(resolver.resolve(snapshot(native = false)))
  }

  test("Spark image configuration never disables native capability but is validated at Start") {
    val directory = Files.createTempDirectory("native-invalid-images")
    val missing = settings - CommonImage - DriverImage - ExecutorImage
    val absent = new EngineProfileLaunchResolver(conf(directory))
    assert(absent.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
    assert(absent.policy.capabilities.unavailableReason.isEmpty)
    assert(intercept[ComputeException](absent.resolve(snapshot(config = missing))).code ===
      ComputeErrorCode.INVALID_REQUEST)
    Seq(
      "",
      "https://registry.test/spark:tag",
      "repo:bad tag",
      "user:password@repo",
      "repo@sha256:broken").foreach { value =>
      val config = settings + (DriverImage -> value)
      val invalid = new EngineProfileLaunchResolver(conf(directory))
      assert(invalid.policy.capabilities.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
      assert(invalid.policy.capabilities.unavailableReason.isEmpty)
      assert(!invalid.policy.capabilities.toString.contains("password"))
      assert(intercept[ComputeException](invalid.resolve(snapshot(config = config))).code ===
        ComputeErrorCode.INVALID_REQUEST)
    }
  }

  test("native capability and launch overlay do not add master or deploy-mode gates") {
    val directory = Files.createTempDirectory("native-no-deployment-gate")
    Seq(
      settings - "spark.master",
      settings - "spark.submit.deployMode",
      settings - "spark.master" - "spark.submit.deployMode",
      settings + ("spark.master" -> "yarn"),
      settings + ("spark.master" -> "local[2]"),
      settings + ("spark.submit.deployMode" -> "client")).foreach { config =>
      val resolver = new EngineProfileLaunchResolver(conf(directory))
      val capability = resolver.policy.capabilities
      assert(capability.supportedModes === Seq("NONE", "GLUTEN_VELOX"))
      assert(capability.unavailableReason.isEmpty)
      assert(capability.nativeMemoryCustomizable)
      val launch = resolver.resolve(snapshot(config = config))
      Seq("spark.master", "spark.submit.deployMode").foreach { key =>
        assert(launch.sparkConfig.get(key) === config.get(key))
      }
      validateFrozen(launch)
    }
  }

  test("operator native tuning is extensible, frozen and does not by itself block OFF") {
    val (_, resolver) = fixture()
    val config = settings ++ additionalNativeTuning
    val on = resolver.resolve(snapshot(config = config))
    additionalNativeTuning.foreach { case (key, value) =>
      assert(on.sparkConfig.get(key).contains(value))
    }
    validateFrozen(on)
    val off = resolver.resolve(snapshot(native = false, config = config))
    additionalNativeTuning.keys.foreach(key => assert(!off.sparkConfig.contains(key)))
    assert(!off.sparkConfig("spark.plugins").contains(NativePlugin))
    validateFrozen(off)
  }

  test(
    "operator tuning cannot override Profile-owned activation, memory or native library wiring") {
    val (_, resolver) = fixture()
    val on = resolver.resolve(snapshot(config = settings ++ additionalNativeTuning ++ Map(
      "spark.gluten.enabled" -> "false",
      "spark.gluten.memory.isolation" -> "false",
      "spark.gluten.loadLibFromJar" -> "true",
      "spark.memory.offHeap.enabled" -> "false",
      "spark.memory.offHeap.size" -> "99g")))
    assert(on.sparkConfig("spark.gluten.enabled") === "true")
    assert(on.sparkConfig("spark.gluten.memory.isolation") === "true")
    assert(on.sparkConfig("spark.gluten.loadLibFromJar") === "false")
    assert(on.sparkConfig("spark.memory.offHeap.enabled") === "true")
    assert(on.sparkConfig("spark.memory.offHeap.size") === "1g")
    validateFrozen(on)
  }

  test("OFF refuses global native activation; ON refuses conflicting shuffle or platform") {
    val (_, resolver) = fixture()
    Seq(
      "spark.plugins" -> NativePlugin,
      "spark.shuffle.manager" -> NativeShuffle,
      "spark.shuffle.manager" -> NativeCelebornShuffle,
      "spark.driver.extraClassPath" -> BundleClassPath,
      "spark.gluten.enabled" -> "true").foreach { pair =>
      assert(intercept[ComputeException] {
        resolver.resolve(snapshot(native = false, config = settings + pair))
      }.code === ComputeErrorCode.INVALID_REQUEST)
    }
    Seq(
      "spark.shuffle.manager" -> "com.example.CustomShuffle",
      "spark.kubernetes.driver.node.selector.kubernetes.io/arch" -> "arm64").foreach { pair =>
      assert(intercept[ComputeException] {
        resolver.resolve(snapshot(config = settings + pair))
      }.code === ComputeErrorCode.INVALID_REQUEST)
    }
  }

  test("only allowlisted launch keys are persisted and credentials cannot enter classpaths") {
    val (_, resolver) = fixture()
    val withSecrets = settings ++ Map(
      "spark.hadoop.fs.s3a.secret.key" -> "never-persist",
      "spark.driver.extraJavaOptions" -> "-Dsecret=never-persist",
      "spark.executorEnv.TOKEN" -> "never-persist")
    assert(!resolver.resolve(snapshot(config = withSecrets)).sparkConfig.values
      .exists(_.contains("never-persist")))
    intercept[ComputeException] {
      resolver.resolve(snapshot(config = settings +
        ("spark.driver.extraClassPath" -> "https://user:password@example.test/library")))
    }
  }

  test("dispatch accepts larger budgets but rejects missing, invalid or overflowing accounting") {
    val (_, resolver) = fixture()
    Seq(
      settings + ("spark.driver.memory" -> "2g"),
      settings + ("spark.executor.instances" -> "2"),
      settings ++ Map(
        "spark.dynamicAllocation.enabled" -> "true",
        "spark.dynamicAllocation.maxExecutors" -> "3")).foreach { config =>
      validateFrozen(resolver.resolve(snapshot(config = config)))
    }
    Seq(
      settings - "spark.executor.memory",
      settings + ("spark.driver.memory" -> "0g"),
      settings + ("spark.executor.instances" -> "-1"),
      settings ++ Map(
        "spark.executor.memory" -> "8000000t",
        "spark.executor.instances" -> "2147483647")).foreach { config =>
      assert(intercept[ComputeException](resolver.resolve(snapshot(config = config))).code ===
        ComputeErrorCode.INVALID_REQUEST)
    }
    intercept[ComputeException](resolver.resolve(snapshot().copy(nativeMemoryPerExecutor = None)))
    val jvm =
      resolver.resolve(snapshot(config = settings + ("spark.executor.pyspark.memory" -> "2g")))
    assert(jvm.resourceEstimate.get.executorContainerMiB.contains(4096L))
    val dynamic = resolver.resolve(snapshot(config = settings ++ Map(
      "spark.dynamicAllocation.enabled" -> "true",
      "spark.dynamicAllocation.maxExecutors" -> "1")))
    assert(dynamic.resourceEstimate.get.maxTotalMiB.contains(6144L))
  }

  test("old snapshot JSON defaults to NONE; incomplete native JSON is never used as vanilla") {
    val (_, resolver) = fixture()
    val mapper = new ObjectMapper().registerModule(DefaultScalaModule)
    val launch = resolver.resolve(snapshot(native = false))
    val tree = mapper.valueToTree[ObjectNode](launch)
    Seq(
      "acceleration",
      "nativeMemoryPerExecutor",
      "presetVersion",
      "runtimeId",
      "executorImageReference",
      "resourceEstimate").foreach(tree.remove)
    val old = mapper.readValue(tree.toString, classOf[ComputeLaunchSnapshot])
    assert(old.acceleration === "NONE")
    assert(old.resourceEstimate.isEmpty)
    validateFrozen(old)
    val native = resolver.resolve(snapshot())
    Seq(
      native.copy(presetVersion = None),
      native.copy(resourceEstimate = None),
      native.copy(acceleration = "NONE"),
      native.copy(executorImageReference = Some("spark:latest")),
      native.copy(sparkConfig = native.sparkConfig + ("spark.shuffle.manager" -> CelebornShuffle)),
      native.copy(sparkConfig = native.sparkConfig - "spark.plugins")).foreach { corrupt =>
      intercept[ComputeException](validateFrozen(corrupt))
    }
  }
}
