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

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.util.UUID

import scala.collection.mutable.ArrayBuffer

import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.when
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.{KyuubiConf, KyuubiReservedKeys}
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

/** Real durable allocation/binding stores; mocked engine boundary, never submits Spark. */
class EngineProfileNativeAllocationSuite extends ComputeTestBase {
  import EngineProfileLaunchResolver._
  import EngineProfileSessionConfigResolver._

  private var descriptorDirectory: Path = _

  override protected def configureTest(settings: KyuubiConf): Unit = {
    descriptorDirectory = Files.createTempDirectory("native-allocation-descriptor")
    EngineProfileNativeTestFixture.write(descriptorDirectory)
    EngineProfileNativeTestFixture.settings.foreach { case (key, value) =>
      settings.set(key, value)
    }
    settings.set("kyuubi.engineEnv.KYUUBI_CONF_DIR", descriptorDirectory.toString)
      .set(KyuubiConf.AUTHENTICATION_METHOD, Seq("LDAP"))
      .set(ComputeConf.COMPUTE_MANAGED_ENABLED, true)
  }

  private def nativeProfile(): EngineProfile = {
    val value = request("native", Map.empty)
    value.setAcceleration(EngineProfileAcceleration.GLUTEN_VELOX)
    manager.engineProfiles.create(alice, value)
  }

  private class Launcher extends EngineProfileEngineLauncher {
    val started: ArrayBuffer[ComputeAllocation] = ArrayBuffer.empty
    var fail = false
    override def start(allocation: ComputeAllocation): Unit = {
      started += allocation
      if (fail) throw new IllegalStateException("native dispatch failed")
    }
  }

  private def runtime(launcher: Launcher): EngineProfileRuntimeService =
    new EngineProfileRuntimeService(
      conf,
      manager.engineProfiles,
      manager.computeAllocations,
      manager.computeStore,
      new ComputeEngineController {
        override def observe(allocation: ComputeAllocation): ComputeEngineObservation =
          ComputeEngineObservation(ComputeEngineResourceState.STARTING, None)
        override def terminate(
            allocation: ComputeAllocation,
            observation: ComputeEngineObservation): ComputeEngineObservation =
          ComputeEngineObservation(ComputeEngineResourceState.TERMINATED, None)
      },
      launcher)

  test(
    "Start and Connect use one native snapshot and preserve " +
      "service-account/effective-user identity") {
    val profile = nativeProfile()
    val launcher = new Launcher
    val runtimes = runtime(launcher)
    val started = runtimes.start(alice, profile.profileId)
    runtimes.start(alice, profile.profileId)
    assert(launcher.started.size === 1)
    val captured = ArrayBuffer.empty[Map[String, String]]
    val backend = mock[BackendService]
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer(new Answer[SessionHandle] {
      override def answer(invocation: InvocationOnMock): SessionHandle = {
        assert(invocation.getArgument[String](1) === "alice")
        captured += invocation.getArgument[Map[String, String]](4)
        SessionHandle()
      }
    })
    val coordinator = new ProfileAwareSessionCoordinator(conf, () => Some(manager), () => backend)
    coordinator.open(
      TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11,
      "notebook-sa",
      "alice",
      "",
      "127.0.0.1",
      Map(ProfileIdKey -> profile.profileId, "hive.server2.proxy.user" -> "alice"))
    assert(captured.size === 1)
    assert(captured.head(ComputeAllocationService.InternalAllocationIdKey) ===
      started.allocationId.get)
    assert(captured.head(KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY) === "notebook-sa")
    assert(captured.head(ExecutorImage) === EngineProfileNativeTestFixture.executorImage)
    assert(captured.head("spark.plugins").contains(NativePlugin))
    assert(launcher.started.head.launchSnapshot.sparkConfig.forall { case (key, value) =>
      captured.head.get(key).contains(value)
    })
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).size === 1)
  }

  test("JDBC reopen and interactive retry keep the snapshot after deployment defaults change") {
    val tuning = EngineProfileNativeTestFixture.nativeTuning ++
      EngineProfileNativeTestFixture.additionalNativeTuning
    tuning.foreach { case (key, value) =>
      conf.set(key, value)
    }
    val profile = nativeProfile()
    val first = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    val oldRouting = manager.computeAllocations.routingConfiguration(first)
    conf.set(DriverImage, "https://invalid-image").set("spark.executor.memory", "8g")
      .set("spark.plugins", "org.example.NewPlugin")
      .set("spark.gluten.sql.columnar.filescan", "true")
      .set("spark.gluten.sql.columnar.maxBatchSize", "8192")
    EngineProfileNativeTestFixture.additionalNativeTuning.keys.foreach { key =>
      conf.set(key, "operator-changed-default")
    }
    Files.delete(descriptorDirectory.resolve(DescriptorFileName))
    val peer = new JDBCComputeStore(conf)
    try {
      assert(peer.getAllocation(first.id).get.launchSnapshot === first.launchSnapshot)
      val retry = manager.computeAllocations.acquireInteractive(
        alice,
        profile.profileId,
        ComputeWorkloadType.SQL)
      assert(retry.id === first.id)
      assert(manager.computeAllocations.routingConfiguration(retry) === oldRouting)
      tuning.foreach { case (key, value) =>
        assert(oldRouting.get(key).contains(value))
        assert(peer.getAllocation(first.id).get.launchSnapshot.sparkConfig.get(key).contains(value))
      }
      assert(manager.engineProfiles.unavailableReason(profile).isEmpty)
      assert(runtime(new Launcher).status(alice, profile.profileId).state === "STARTING")
    } finally peer.close()
  }

  test("operator tuning does not become client-owned Profile or OpenSession configuration") {
    val profile = nativeProfile()
    val resolver = new EngineProfileSessionConfigResolver(conf, () => Some(manager))
    val tuning = EngineProfileNativeTestFixture.nativeTuning ++
      EngineProfileNativeTestFixture.additionalNativeTuning
    tuning.foreach { case (key, value) =>
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        resolver.prepare(
          "notebook-sa",
          "alice",
          Map(ProfileIdKey -> profile.profileId, key -> value))
      }
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        manager.engineProfiles.create(alice, request("forged", Map(key -> value)))
      }
    }
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).isEmpty)
  }

  test("descriptor loss allows new ON allocations, Stop and cleanup, and OFF rollback") {
    val profile = nativeProfile()
    val first = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    Files.delete(descriptorDirectory.resolve(DescriptorFileName))
    val service = runtime(new Launcher)
    assert(service.stop(alice, profile.profileId, first.id).state === "STOPPING")
    manager.computeAllocations.completeRelease(first.id)
    assert(manager.engineProfiles.unavailableReason(profile).isEmpty)
    val next = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.SQL)
    assert(next.id != first.id)
    assert(next.launchSnapshot.acceleration === "GLUTEN_VELOX")
    assert(next.launchSnapshot.sparkConfig("spark.plugins").contains(NativePlugin))
    service.stop(alice, profile.profileId, next.id)
    manager.computeAllocations.completeRelease(next.id)
    val off = new UpsertEngineProfileRequest
    off.setAcceleration(EngineProfileAcceleration.NONE)
    manager.engineProfiles.update(profile.profileId, alice, off, Some(profile.version))
    val replacement = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    assert(replacement.id != first.id)
    assert(replacement.launchSnapshot.acceleration === "NONE")
    assert(!manager.computeAllocations.routingConfiguration(replacement)("spark.plugins")
      .contains(NativePlugin))
  }

  test("Profile creation and Start do not require a descriptor, including tagged Spark images") {
    Files.delete(descriptorDirectory.resolve(DescriptorFileName))
    val image = "registry.mentor.test:5000/compute/spark-gluten:3.5.5-py310"
    Seq(CommonImage, DriverImage, ExecutorImage).foreach(conf.set(_, image))
    val profile = nativeProfile()
    val launcher = new Launcher
    runtime(launcher).start(alice, profile.profileId)
    assert(launcher.started.size === 1)
    val snapshot = launcher.started.head.launchSnapshot
    assert(snapshot.runtimeImageReference.contains(image))
    assert(snapshot.executorImageReference.contains(image))
    assert(snapshot.sparkConfig("spark.plugins").contains(NativePlugin))
    validateFrozen(snapshot)
  }

  test("large native Profile saves, updates and starts without the old pilot quotas") {
    Files.delete(descriptorDirectory.resolve(DescriptorFileName))
    conf.set("spark.driver.memory", "4g")
      .set("spark.executor.memory", "16g")
      .set("spark.executor.instances", "4")
    val input = request("large-native", Map.empty)
    input.setAcceleration(EngineProfileAcceleration.GLUTEN_VELOX)
    input.setNativeMemoryPerExecutor("24g")
    val created = manager.engineProfiles.create(alice, input)
    assert(created.nativeMemoryPerExecutor.contains("24g"))
    val update = new UpsertEngineProfileRequest
    update.setNativeMemoryPerExecutor("49152m")
    val profile = manager.engineProfiles.update(
      created.profileId,
      alice,
      update,
      Some(created.version))
    assert(profile.nativeMemoryPerExecutor.contains("48g"))
    val launcher = new Launcher
    runtime(launcher).start(alice, profile.profileId)
    assert(launcher.started.size === 1)
    val frozen = launcher.started.head.launchSnapshot
    assert(frozen.sparkConfig("spark.memory.offHeap.size") === "48g")
    assert(frozen.resourceEstimate.get.driverContainerMiB.contains(5L * 1024))
    assert(frozen.resourceEstimate.get.executorContainerMiB.contains(65L * 1024))
    assert(frozen.resourceEstimate.get.maxTotalMiB.contains((5L + 65L * 4) * 1024))
    validateFrozen(frozen)
  }

  test("managed JOB uses the same preset but a separate engine and a scoped binding on retry") {
    val profile = nativeProfile()
    val interactive = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    val request = ReserveManagedCompute(
      profile.profileId,
      UUID.randomUUID().toString,
      UUID.randomUUID().toString,
      ComputeWorkloadType.DBT,
      ComputeTriggerType.SCHEDULE)
    val job = manager.managedCompute.reserve("dbt-runner", alice, request)
    val stored = manager.computeStore.getAllocation(job.allocationId).get
    assert(stored.launchSnapshot.sparkConfig === interactive.launchSnapshot.sparkConfig)
    assert(stored.engineKey != interactive.engineKey)
    assert(stored.subdomain != interactive.subdomain)
    val binding = manager.managedCompute.issueBinding("dbt-runner", alice, job.allocationId)
    val config = Map(
      ProfileIdKey -> profile.profileId,
      RunIdKey -> request.runId,
      AttemptIdKey -> request.attemptId,
      AllocationIdKey -> job.allocationId,
      BindingIdKey -> binding.bindingId,
      BindingTokenKey -> binding.token)
    Files.delete(descriptorDirectory.resolve(DescriptorFileName))
    conf.set(ExecutorImage, "different:latest")
    assert(manager.managedCompute.reserve("dbt-runner", alice, request).allocationId ===
      job.allocationId)
    val resolver = new EngineProfileSessionConfigResolver(conf, () => Some(manager))
    val prepared = resolver.prepare("dbt-runner", "alice", config)
    assert(prepared.allocation.get.launchSnapshot === stored.launchSnapshot)
    assert(prepared.configuration(ExecutorImage) === EngineProfileNativeTestFixture.executorImage)
    assert(prepared.configuration("kyuubi.session.engine.idle.timeout") === "0")
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      resolver.prepare("dbt-runner", "bob", config)
    }
    interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
      resolver.prepare("dbt-runner", "alice", config + ("spark.sql.extensions" -> "forged"))
    }
    manager.managedCompute.complete("dbt-runner", alice, job.allocationId, "SUCCEEDED")
    assert(manager.computeStore.getAllocation(job.allocationId).get.state ===
      ComputeAllocationState.RELEASING)
    assert(manager.computeStore.getAllocation(interactive.id).get.state ===
      ComputeAllocationState.RESERVED)
  }

  test("a changed persisted mode cannot attach to an existing OFF engine") {
    val profile = manager.engineProfiles.create(alice, request("off", Map.empty))
    val off = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.SQL)
    val peer = new JDBCEngineProfileStore(conf)
    peer.initialize()
    try {
      // Bypass the lifecycle guard deliberately to test the attach boundary independently.
      assert(peer.update(
        profile.copy(acceleration = "GLUTEN_VELOX", nativeMemoryPerExecutor = Some("1g")),
        profile.version).nonEmpty)
      interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
        manager.computeAllocations.acquireInteractive(
          alice,
          profile.profileId,
          ComputeWorkloadType.NOTEBOOK)
      }
      assert(manager.computeStore.getAllocation(off.id).get.launchSnapshot.acceleration === "NONE")
    } finally peer.close()
  }

  test("native dispatch failure is retained for status and never retries as vanilla") {
    val profile = nativeProfile()
    val launcher = new Launcher
    launcher.fail = true
    val service = runtime(launcher)
    intercept[IllegalStateException](service.start(alice, profile.profileId))
    val allocation = manager.computeAllocations.findInteractive(alice, profile.profileId).get
    assert(allocation.state === ComputeAllocationState.RELEASING)
    assert(service.status(alice, profile.profileId).errorSummary.exists(_.contains("no vanilla")))
    manager.computeAllocations.completeRelease(allocation.id)
    assert(service.status(alice, profile.profileId).state === "FAILED")
    assert(launcher.started.size === 1)
    assert(launcher.started.head.launchSnapshot.acceleration === "GLUTEN_VELOX")
  }

  test("launch freezes extensions and classpaths from Spark defaults without losing Ranger") {
    val directory = Files.createTempDirectory("native-spark-defaults")
    Files.write(
      directory.resolve("spark-defaults.conf"),
      (
        "spark.sql.extensions org.example.RangerExtension,org.example.IcebergExtension\n" +
          "spark.driver.extraClassPath /opt/runtime/ranger-conf\n" +
          "spark.executor.extraClassPath /opt/runtime/ranger-conf\n").getBytes(
        StandardCharsets.UTF_8))
    Seq("spark.sql.extensions", "spark.driver.extraClassPath", "spark.executor.extraClassPath")
      .foreach(conf.unset)
    conf.set("kyuubi.engineEnv.SPARK_CONF_DIR", directory.toString)
    val profile = nativeProfile()
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    assert(allocation.launchSnapshot.sparkConfig("spark.sql.extensions") ===
      "org.example.RangerExtension,org.example.IcebergExtension")
    assert(allocation.launchSnapshot.sparkConfig("spark.driver.extraClassPath") ===
      s"/opt/runtime/ranger-conf:$BundleClassPath")
  }

  test("Spark defaults select the Celeborn shuffle manager for each acceleration mode") {
    val directory = Files.createTempDirectory("celeborn-spark-defaults")
    val sharedSettings = Map(
      "spark.celeborn.master.endpoints" -> "celeborn-master:9097",
      "spark.celeborn.client.spark.shuffle.writer" -> "hash",
      "spark.celeborn.client.push.replicate.enabled" -> "false",
      "spark.celeborn.client.spark.shuffle.fallback.policy" -> "NEVER",
      "spark.shuffle.service.enabled" -> "false",
      "spark.serializer" -> "org.apache.spark.serializer.KryoSerializer",
      "spark.sql.adaptive.localShuffleReader.enabled" -> "false")
    val nativeFallback = "spark.gluten.sql.columnar.shuffle.celeborn.fallback.enabled"
    val secretKey = "spark.celeborn.test.secret"
    val defaults = sharedSettings ++ Map(
      "spark.shuffle.manager" -> CelebornShuffle,
      nativeFallback -> "false",
      secretKey -> "never-persist")
    Files.write(
      directory.resolve("spark-defaults.conf"),
      defaults.map { case (key, value) => s"$key=$value" }.mkString("\n")
        .getBytes(StandardCharsets.UTF_8))
    conf.set("kyuubi.engineEnv.SPARK_CONF_DIR", directory.toString)

    val vanilla = manager.engineProfiles.create(alice, request("vanilla", Map.empty))
    val velox = nativeProfile()
    Seq(vanilla -> CelebornShuffle, velox -> NativeCelebornShuffle).foreach {
      case (profile, shuffleManager) =>
        val allocation = manager.computeAllocations.acquireInteractive(
          alice,
          profile.profileId,
          ComputeWorkloadType.NOTEBOOK)
        val stored = manager.computeStore.getAllocation(allocation.id).get
        val routing = manager.computeAllocations.routingConfiguration(stored)
        assert(routing("spark.shuffle.manager") === shuffleManager)
        sharedSettings.foreach { case (key, value) => assert(routing(key) === value) }
        assert(!routing.contains(secretKey))
        if (shuffleManager == NativeCelebornShuffle) {
          assert(routing(nativeFallback) === "false")
          assert(routing("spark.plugins").contains(NativePlugin))
        } else {
          assert(!routing.contains(nativeFallback))
          assert(!routing("spark.plugins").contains(NativePlugin))
        }
    }
  }
}
