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

import java.nio.file.Files
import java.util.Locale

import scala.collection.JavaConverters._
import scala.util.control.NonFatal

import com.fasterxml.jackson.core.JsonParser
import com.fasterxml.jackson.databind.{DeserializationFeature, JsonNode, ObjectMapper}

import org.apache.kyuubi.Utils
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.{ComputeException, ComputeLaunchSnapshot}

/** Operator-configured images, not an attestation of their contents. */
private[server] case class EngineProfileNativeRuntime(
    runtimeId: String,
    driverImage: String,
    executorImage: String)

/** Resolve once, before reservation. Recovery and cleanup use only the frozen snapshot. */
class EngineProfileLaunchResolver(conf: KyuubiConf) {
  import EngineProfileAcceleration._
  import EngineProfileLaunchResolver._

  val policy: EngineProfileAccelerationPolicy = new EngineProfileAccelerationPolicy {
    override protected def nativeResourcePolicy: EngineProfileAccelerationPolicy.ResourcePolicy =
      checkedResourcePolicy()

    override def capabilities: EngineProfileAccelerationCapabilities = {
      // Advertise the integrated feature, not a deployment preflight or runtime approval.
      // Bad operator settings must surface on Save/Start, not silently disable the checkbox.
      val defaults =
        try checkedResourcePolicy()
        catch {
          case _: ComputeException => EngineProfileAccelerationPolicy.DefaultResourcePolicy
        }
      EngineProfileAccelerationCapabilities(
        Seq(NONE, GLUTEN_VELOX),
        Some(defaults.nativeMemoryDefault),
        defaults.nativeMemoryOptions,
        Some(PresetVersion),
        None,
        nativeMemoryCustomizable = true)
    }
  }

  private def runtime(settings: Map[String, String]): EngineProfileNativeRuntime = {
    val common = settings.get(CommonImage)
    val driver = settings.get(DriverImage).orElse(common)
    val executor = settings.get(ExecutorImage).orElse(common)
    if (driver.isEmpty || executor.isEmpty) {
      throw ComputeException.invalid("Configure Spark driver and executor images before Start")
    }
    if (!driver.exists(validImageReference) || !executor.exists(validImageReference)) {
      throw ComputeException.invalid("Invalid Spark driver or executor image reference")
    }
    EngineProfileNativeRuntime(RuntimeId, driver.get, executor.get)
  }

  private def checkedResourcePolicy(): EngineProfileAccelerationPolicy.ResourcePolicy = {
    try {
      resourcePolicy()
    } catch {
      // Never expose parser input, filesystem paths or credentials in an API error.
      case NonFatal(_) => throw ComputeException.invalid("Invalid native resource policy")
    }
  }

  private def resourcePolicy(): EngineProfileAccelerationPolicy.ResourcePolicy = {
    // Retain the legacy filename only for optional memory defaults/suggestions. No approval,
    // version, checksum or image metadata in this file is required or used for activation.
    val file = Utils.getPropertiesFile(DescriptorFileName, conf.getEnvs)
    if (file.isEmpty) return EngineProfileAccelerationPolicy.DefaultResourcePolicy
    val path = file.get.toPath
    if (!Files.isRegularFile(path) || Files.size(path) > 16384) {
      throw ComputeException.invalid("Invalid native resource policy file")
    }
    val mapper = new ObjectMapper()
      .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
      .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    val input = Files.newInputStream(path)
    val document =
      try mapper.readTree(input)
      finally input.close()
    if (document == null || !document.isObject) {
      throw ComputeException.invalid("Invalid native resource policy file")
    }
    parseResourcePolicy(document)
  }

  private def parseResourcePolicy(document: JsonNode)
      : EngineProfileAccelerationPolicy.ResourcePolicy = {
    import EngineProfileAccelerationPolicy._
    if (!document.has("resourcePolicy")) return DefaultResourcePolicy
    val node = document.get("resourcePolicy")
    val fields = Set(
      "nativeMemoryDefault",
      "nativeMemoryOptions",
      "driverOverheadMiB",
      "executorOverheadMiB",
      // Legacy caps are accepted but ignored; Kubernetes owns admission and quota.
      "maxDriverMiB",
      "maxExecutorMiB",
      "maxEngineMiB")
    def invalid(): Nothing = throw ComputeException.invalid("Invalid native resource policy")
    if (!node.isObject || !node.fieldNames().asScala.forall(fields.contains)) invalid()
    def number(key: String, fallback: Long): Long = {
      if (!node.has(key)) return fallback
      val value = node.get(key)
      if (!value.isIntegralNumber || !value.canConvertToLong || value.longValue() <= 0) invalid()
      value.longValue()
    }
    def memory(value: JsonNode): String = {
      if (!value.isTextual) invalid()
      normalizeNativeMemory(value.asText())
    }
    val options = if (node.has("nativeMemoryOptions")) {
      val values = node.get("nativeMemoryOptions")
      if (!values.isArray || values.size() > 32) invalid()
      values.elements().asScala.map(memory).toVector
    } else NativeMemoryOptions
    val default = if (node.has("nativeMemoryDefault")) {
      memory(node.get("nativeMemoryDefault"))
    } else DefaultNativeMemory
    if (options.distinct.size != options.size) invalid()
    val suggestions = if (options.contains(default)) options else default +: options
    if (suggestions.size > 32) invalid()
    ResourcePolicy(
      default,
      suggestions,
      number("driverOverheadMiB", OverheadMiB),
      number("executorOverheadMiB", OverheadMiB))
  }

  def resolve(snapshot: EngineProfileSnapshot): ComputeLaunchSnapshot = {
    EngineProfileCapabilities.requireSupported(snapshot)
    val settings = snapshot.sparkConfig
    val native = snapshot.acceleration == GLUTEN_VELOX
    EngineProfileAcceleration.validate(snapshot.acceleration)
    if (!native && snapshot.nativeMemoryPerExecutor.nonEmpty) {
      throw ComputeException.invalid("NONE Profile cannot contain native memory")
    }
    val nativeRuntime = if (native) {
      Some(runtime(settings))
    } else None
    val profile = EngineProfile(
      snapshot.profileId,
      snapshot.profileId,
      snapshot.subdomain,
      snapshot.owner,
      Map.empty,
      snapshot.notebookRuntimeIdleTimeout,
      snapshot.engineIdleTimeout,
      snapshot.capturedAt,
      snapshot.capturedAt,
      acceleration = snapshot.acceleration,
      nativeMemoryPerExecutor = snapshot.nativeMemoryPerExecutor)
    // Recheck at dispatch: server defaults may have changed since Profile CRUD.
    if (native) policy.validateLaunch(profile, settings)
    val inherited = freeze(settings)
    val config = if (native) {
      // Operator-owned tuning is extensible across clusters and Gluten releases. Freeze it
      // into the allocation; never silently drop an unfamiliar key or let a client supply it.
      // Validate known keys here; Spark/Gluten validates any additional options it consumes.
      val tuning = settings.filter { case (key, _) => isOperatorNativeTuning(key) }
      nativePreset(
        inherited ++ tuning ++ normalizeTuning(settings, NativeTuningKeys),
        snapshot.nativeMemoryPerExecutor.get)
    } else {
      if (settings.get("spark.gluten.enabled").exists(value =>
          !Set("false", "").contains(value.trim.toLowerCase(Locale.ROOT))) ||
        NativeActivationKeys.exists(key => inherited.get(key).exists(containsNative))) {
        throw ComputeException.invalid(
          "NONE Profile conflicts with global Gluten settings; remove the global native preset")
      }
      inherited
    }
    val commonImage = config.get(CommonImage)
    val images = config.get(DriverImage).orElse(commonImage).map(DriverImage -> _).toMap ++
      config.get(ExecutorImage).orElse(commonImage).map(ExecutorImage -> _).toMap
    val resolved = nativeRuntime.map { value =>
      config ++ Map(
        CommonImage -> value.driverImage,
        DriverImage -> value.driverImage,
        ExecutorImage -> value.executorImage) ++ NativeSelectors
    }.getOrElse(config ++ images)
    val estimate = policy.estimate(profile, resolved)
    ComputeLaunchSnapshot(
      snapshot.profileId,
      snapshot.owner,
      snapshot.profileVersion,
      resolved,
      snapshot.capturedAt,
      snapshot.notebookRuntimeIdleTimeout,
      snapshot.engineIdleTimeout,
      snapshot.pythonEnvironmentRevisionId,
      resolved.get(DriverImage).orElse(resolved.get(CommonImage)),
      acceleration = snapshot.acceleration,
      nativeMemoryPerExecutor = snapshot.nativeMemoryPerExecutor,
      presetVersion = nativeRuntime.map(_ => PresetVersion),
      runtimeId = nativeRuntime.map(_.runtimeId),
      executorImageReference = resolved.get(ExecutorImage).orElse(resolved.get(CommonImage)),
      resourceEstimate = Some(estimate.copy(basis = "RESOLVED_LAUNCH_CONFIGURATION")))
  }

  private def freeze(settings: Map[String, String]): Map[String, String] = {
    // A narrow allowlist: no Hadoop credentials, env values, Java options or tokens in JSON.
    val useCeleborn = settings.get("spark.shuffle.manager").contains(CelebornShuffle)
    val selected = settings.filter { case (key, _) =>
      FrozenKeys.contains(key) && (useCeleborn || !CelebornLaunchKeys.contains(key))
    }
    Seq("spark.plugins", "spark.sql.extensions").foreach { key =>
      if (selected.get(key).exists(value =>
          csv(value).exists(!_.matches("[A-Za-z_$][A-Za-z0-9_$.]*")))) {
        throw ComputeException.invalid("Invalid server plugin or extension class list")
      }
    }
    Seq("spark.driver.extraClassPath", "spark.executor.extraClassPath").foreach { key =>
      if (selected.get(key).exists(value =>
          value.nonEmpty &&
            !value.split(":", -1).forall(_.matches("/[A-Za-z0-9_./*+-]+")))) {
        throw ComputeException.invalid(
          "Profile launch classpaths must contain absolute local paths")
      }
    }
    EmptyDefaults ++ selected ++ normalizeTuning(settings, SparkOptimizerTuningKeys)
  }

  private def nativePreset(settings: Map[String, String], memory: String): Map[String, String] = {
    val shuffle = settings("spark.shuffle.manager")
    if (!Set(
        "sort",
        "org.apache.spark.shuffle.sort.SortShuffleManager",
        NativeShuffle,
        CelebornShuffle)
        .contains(shuffle) || containsNative(settings("spark.sql.extensions")) ||
      csv(settings("spark.plugins")).exists(value =>
        containsNative(value) && value != NativePlugin)) {
      throw ComputeException.invalid(
        "Native preset conflicts with server shuffle or SQL extensions")
    }
    NativeSelectors.foreach { case (key, value) =>
      if (settings.get(key).exists(_ != value)) {
        throw ComputeException.invalid("Native runtime requires Linux amd64 driver and executors")
      }
    }
    def classpath(key: String): String =
      (settings(key).split(":").filter(_.nonEmpty).toSeq :+ BundleClassPath).distinct.mkString(":")
    settings ++ policy.overheadSettings(settings) ++ Map(
      "spark.plugins" -> (csv(settings("spark.plugins")) :+ NativePlugin).distinct.mkString(","),
      "spark.shuffle.manager" -> (if (shuffle == CelebornShuffle) NativeCelebornShuffle
                                  else NativeShuffle),
      "spark.driver.extraClassPath" -> classpath("spark.driver.extraClassPath"),
      "spark.executor.extraClassPath" -> classpath("spark.executor.extraClassPath"),
      "spark.memory.offHeap.enabled" -> "true",
      "spark.memory.offHeap.size" -> memory,
      "spark.gluten.enabled" -> "true",
      "spark.gluten.memory.isolation" -> "true",
      "spark.gluten.loadLibFromJar" -> "false")
  }
}

object EngineProfileLaunchResolver {
  val DescriptorFileName = "engine-profile-runtime.json"
  val PresetVersion = "gluten-velox-k8s-v1"
  // Persisted preset identity for recovery compatibility, not a verified image version.
  val RuntimeId = "gluten-velox-1.6.0-spark3.5.5-py310-bookworm-amd64"
  val CommonImage = "spark.kubernetes.container.image"
  val DriverImage = "spark.kubernetes.driver.container.image"
  val ExecutorImage = "spark.kubernetes.executor.container.image"
  val NativePlugin = "org.apache.gluten.GlutenPlugin"
  val NativeShuffle = "org.apache.spark.shuffle.sort.ColumnarShuffleManager"
  val CelebornShuffle = "org.apache.spark.shuffle.celeborn.SparkShuffleManager"
  val NativeCelebornShuffle = "org.apache.spark.shuffle.gluten.celeborn.CelebornShuffleManager"
  val BundleClassPath = "/opt/gluten/jars/*"
  // Operator-owned experiment only; these are never accepted as Profile resource overrides.
  // Forwarding a legacy key does not prove the packaged Gluten version consumes that key.
  private[engineprofile] val NativeTuningBooleanKeys = Set(
    "spark.gluten.sql.columnar.filescan",
    "spark.gluten.sql.columnar.batchscan",
    "spark.gluten.sql.columnar.fallback.enabled",
    "spark.gluten.sql.columnar.fallback.reporter",
    "spark.gluten.sql.columnar.shuffle.celeborn.fallback.enabled",
    "spark.gluten.sql.columnar.hashagg",
    "spark.gluten.sql.columnar.sort",
    "spark.gluten.sql.columnar.window",
    "spark.gluten.sql.columnar.forceShuffledHashJoin",
    "spark.gluten.sql.columnar.shuffledHashJoin")
  private[engineprofile] val NativeTuningIntegerKeys = Set(
    "spark.gluten.sql.columnar.maxBatchSize",
    "spark.gluten.sql.columnar.backend.velox.IOThreads")
  private[engineprofile] val NativeTuningKeys = NativeTuningBooleanKeys ++
    NativeTuningIntegerKeys + "spark.gluten.sql.columnar.backend.lib"

  private[engineprofile] def isOperatorNativeTuning(key: String): Boolean =
    key.startsWith("spark.gluten.") || key.startsWith("spark.sql.columnar.")

  private[engineprofile] val SparkOptimizerTuningKeys = Set(
    "spark.sql.optimizer.runtime.bloomFilter.enabled",
    "spark.sql.optimizer.runtimeFilter.semiJoinReduction.enabled",
    "spark.sql.optimizer.dynamicPartitionPruning.enabled")

  private def normalizeTuning(
      settings: Map[String, String],
      keys: Set[String]): Map[String, String] = {
    settings.filter { case (key, _) => keys.contains(key) }.map { case (key, raw) =>
      val value = raw.trim
      val normalized = if (key == "spark.gluten.sql.columnar.backend.lib") {
        if (value != "velox") {
          throw ComputeException.invalid("Native tuning backend must be velox")
        }
        value
      } else if (NativeTuningIntegerKeys.contains(key)) {
        if (!value.matches("[1-9][0-9]{0,9}") || BigInt(value) > Int.MaxValue) {
          throw ComputeException.invalid(s"Native tuning '$key' requires a positive integer")
        }
        BigInt(value).toString
      } else {
        val boolean = value.toLowerCase(Locale.ROOT)
        if (!Set("true", "false").contains(boolean)) {
          throw ComputeException.invalid(s"Spark tuning '$key' requires true or false")
        }
        boolean
      }
      key -> normalized
    }
  }

  // Tags are operator-owned too. Freeze their reference string, not a claim about image contents.
  private val ImageReferencePattern =
    "[a-z0-9]+(?:[._-]+[a-z0-9]+)*(?::[0-9]+)?" +
      "(?:/[a-z0-9]+(?:[._-]+[a-z0-9]+)*)*" +
      "(?::[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})?(?:@sha256:[a-f0-9]{64})?"

  private def validImageReference(value: String): Boolean =
    value.length <= 512 && value.matches(ImageReferencePattern)
  private val NativeSelectors = (for {
    role <- Seq("driver", "executor")
    (label, value) <- Seq("arch" -> "amd64", "os" -> "linux")
  } yield s"spark.kubernetes.$role.node.selector.kubernetes.io/$label" -> value).toMap
  private val EmptyDefaults = Map(
    "spark.plugins" -> "",
    "spark.sql.extensions" -> "",
    "spark.driver.extraClassPath" -> "",
    "spark.executor.extraClassPath" -> "",
    "spark.dynamicAllocation.enabled" -> "false",
    "spark.shuffle.manager" -> "sort",
    "spark.memory.offHeap.enabled" -> "false",
    "spark.memory.offHeap.size" -> "0",
    "spark.gluten.enabled" -> "false")
  private val NativeActivationKeys = Set(
    "spark.plugins",
    "spark.shuffle.manager",
    "spark.sql.extensions",
    "spark.driver.extraClassPath",
    "spark.executor.extraClassPath")
  private val CelebornLaunchKeys = Set(
    "spark.celeborn.master.endpoints",
    "spark.celeborn.client.spark.shuffle.writer",
    "spark.celeborn.client.push.replicate.enabled",
    "spark.celeborn.client.spark.shuffle.fallback.policy",
    "spark.shuffle.service.enabled",
    "spark.serializer",
    "spark.sql.adaptive.localShuffleReader.enabled")
  private[engineprofile] val FrozenKeys = EngineProfilePolicy.AllowedKeys ++
    EmptyDefaults.keySet ++ NativeSelectors.keySet ++ SparkOptimizerTuningKeys ++
    CelebornLaunchKeys ++ Set(
      "spark.master",
      "spark.submit.deployMode",
      "spark.kubernetes.namespace",
      "spark.kubernetes.context",
      CommonImage,
      DriverImage,
      ExecutorImage,
      "spark.driver.memoryOverhead",
      "spark.executor.memoryOverhead",
      "spark.driver.memoryOverheadFactor",
      "spark.executor.memoryOverheadFactor",
      "spark.kubernetes.memoryOverheadFactor",
      "spark.executor.pyspark.memory",
      "spark.gluten.memory.isolation",
      "spark.gluten.loadLibFromJar")

  private def csv(value: String): Seq[String] =
    value.split(",").map(_.trim).filter(_.nonEmpty).toSeq
  private def containsNative(value: String): Boolean = {
    val normalized = value.toLowerCase(Locale.ROOT)
    normalized.contains("gluten") || normalized.contains("velox") ||
    normalized.contains("columnarshufflemanager")
  }

  /** Static launch controls must not be smuggled in through the SQL session-key exception. */
  private[server] def isStaticSqlKey(key: String): Boolean =
    key == "spark.sql.extensions" || key.startsWith("spark.sql.columnar.")

  /** Old OFF snapshots remain readable. Incomplete native snapshots must never launch vanilla. */
  private[server] def validateFrozen(snapshot: ComputeLaunchSnapshot): Unit = {
    EngineProfileAcceleration.validate(snapshot.acceleration)
    val config = snapshot.sparkConfig
    normalizeTuning(config, SparkOptimizerTuningKeys)
    if (snapshot.acceleration == EngineProfileAcceleration.NONE) {
      if (snapshot.nativeMemoryPerExecutor.nonEmpty || snapshot.presetVersion.nonEmpty ||
        snapshot.runtimeId.nonEmpty ||
        NativeActivationKeys.exists(key => config.get(key).exists(containsNative)) ||
        config.get("spark.gluten.enabled").exists(_.equalsIgnoreCase("true"))) {
        throw ComputeException.invalid("Inconsistent NONE allocation snapshot")
      }
    } else {
      normalizeTuning(config, NativeTuningKeys)
      val memory = snapshot.nativeMemoryPerExecutor.getOrElse("")
      val expected = Map(
        "spark.memory.offHeap.enabled" -> "true",
        "spark.memory.offHeap.size" -> memory,
        "spark.gluten.enabled" -> "true",
        "spark.gluten.memory.isolation" -> "true",
        "spark.gluten.loadLibFromJar" -> "false") ++ NativeSelectors
      val profile = EngineProfile(
        "frozen",
        "frozen",
        "ep-frozen",
        snapshot.profileOwner,
        Map.empty,
        None,
        None,
        0L,
        0L,
        acceleration = snapshot.acceleration,
        nativeMemoryPerExecutor = snapshot.nativeMemoryPerExecutor)
      // Recovery validates the frozen budget, never today's deployment policy or descriptor.
      val estimate = new EngineProfileAccelerationPolicy().estimate(profile, config)
      if (EngineProfileAccelerationPolicy.normalizeNativeMemory(memory) != memory ||
        !snapshot.presetVersion.contains(PresetVersion) || !snapshot.runtimeId.contains(
          RuntimeId) ||
        !snapshot.runtimeImageReference.exists(validImageReference) ||
        !snapshot.executorImageReference.exists(validImageReference) ||
        config.get(DriverImage) != snapshot.runtimeImageReference ||
        config.get(ExecutorImage) != snapshot.executorImageReference ||
        !config.get("spark.shuffle.manager").exists(Set(NativeShuffle, NativeCelebornShuffle)) ||
        !config.get("spark.plugins").exists(csv(_).contains(NativePlugin)) ||
        !Seq("spark.driver.extraClassPath", "spark.executor.extraClassPath").forall(key =>
          config.get(key).exists(_.split(":").contains(BundleClassPath))) ||
        !Seq("spark.driver.memoryOverhead", "spark.executor.memoryOverhead")
          .forall(config.contains) ||
        !estimate.complete || !snapshot.resourceEstimate.exists(saved =>
          saved.copy(basis = estimate.basis) == estimate) ||
        expected.exists { case (key, value) => !config.get(key).contains(value) }) {
        throw ComputeException.invalid("Native allocation snapshot is incomplete or inconsistent")
      }
    }
  }
}
