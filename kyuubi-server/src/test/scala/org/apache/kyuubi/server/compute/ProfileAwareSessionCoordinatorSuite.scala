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

import scala.collection.mutable.ArrayBuffer

import org.mockito.ArgumentMatchers.{any, anyString}
import org.mockito.Mockito.{verify, verifyNoInteractions, when}
import org.mockito.invocation.InvocationOnMock
import org.mockito.stubbing.Answer
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.SessionHandle
import org.apache.kyuubi.shaded.hive.service.rpc.thrift.TProtocolVersion

class ProfileAwareSessionCoordinatorSuite extends ComputeTestBase {
  private val protocol = TProtocolVersion.HIVE_CLI_SERVICE_PROTOCOL_V11

  private def fixture(
      onOpen: Map[String, String] => Unit = (_: Map[String, String]) => ()) = {
    val backend = mock[BackendService]
    val captured = ArrayBuffer.empty[Map[String, String]]
    when(backend.openSession(
      any[TProtocolVersion](),
      anyString(),
      anyString(),
      anyString(),
      any[Map[String, String]]())).thenAnswer(new Answer[SessionHandle] {
      override def answer(invocation: InvocationOnMock): SessionHandle = {
        val config = invocation.getArgument[Map[String, String]](4)
        captured += config
        onOpen(config)
        SessionHandle()
      }
    })
    val coordinator = new ProfileAwareSessionCoordinator(conf, () => Some(manager), () => backend)
    (coordinator, backend, captured)
  }

  private def open(
      coordinator: ProfileAwareSessionCoordinator,
      config: Map[String, String],
      realUser: String = "alice",
      effectiveUser: String = "alice"): SessionHandle =
    coordinator.open(protocol, realUser, effectiveUser, "", "127.0.0.1", config)

  test("REST and Thrift callers share routing but retain separate frontend sessions") {
    val profile = createProfile("routing")
    val (coordinator, _, captured) = fixture()
    val config = Map(EngineProfileSessionConfigResolver.ProfileIdKey -> profile.profileId)
    val warmed = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    val first = open(coordinator, config)
    val second = open(coordinator, config)
    assert(first != second)
    assert(captured.size === 2)
    assert(captured.map(_("kyuubi.internal.compute.allocation.id")).distinct === Seq(warmed.id))
    assert(captured.forall(_("spark.driver.memory") == "2g"))
    assert(captured.forall(_("kyuubi.engine.share.level.subdomain") == profile.subdomain))
    assert(captured.forall(!_.contains(EngineProfileSessionConfigResolver.ProfileIdKey)))
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).size === 1)
  }

  test("authorization fails before backend OpenSession and never falls back to default") {
    val profile = createProfile("private")
    val (coordinator, backend, _) = fixture()
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      open(coordinator, Map("kyuubi.engine.profile.id" -> profile.profileId), "bob", "bob")
    }
    interceptCompute(ComputeErrorCode.PROFILE_NOT_FOUND) {
      open(coordinator, Map("kyuubi.engine.profile.id" -> "missing-profile"))
    }
    verifyNoInteractions(backend)
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).isEmpty)
  }

  test("raw launch settings and JDBC-prefixed internal identity cannot bypass policy") {
    val profile = createProfile("protected")
    val (coordinator, backend, _) = fixture()
    Seq(
      "spark.executor.memory",
      "spark.memory.offHeap.enabled",
      "spark.memory.offHeap.size",
      "spark.plugins",
      "spark.gluten.enabled",
      "spark.driver.memoryOverhead",
      "spark.kubernetes.executor.container.image",
      "spark.sql.extensions",
      "set:hiveconf:spark.sql.extensions",
      "spark.sql.columnar.backend.velox.enabled",
      "kyuubi.engine.share.level",
      "set:hiveconf:spark.driver.memory",
      "set:system:kyuubi.engine.share.level.subdomain",
      "kyuubi.internal.compute.allocation.id",
      "set:hiveconf:kyuubi.internal.compute.allocation.id",
      "set:hiveconf:kyuubi.session.real.user",
      "kyuubi.engineEnv.SPARK_HOME").foreach { key =>
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        open(coordinator, Map("kyuubi.engine.profile.id" -> profile.profileId, key -> "forged"))
      }
    }
    interceptCompute(ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
      open(coordinator, Map("kyuubi.compute.binding.token" -> "forged"))
    }
    interceptCompute(ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
      open(
        coordinator,
        Map(
          "kyuubi.engine.profile.id" -> profile.profileId,
          "kyuubi.engine.profile.run.id" -> "unimplemented-run-pin"))
    }
    verifyNoInteractions(backend)
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).isEmpty)
  }

  test("legacy no-Profile sessions are explicit compatibility and strict mode can reject them") {
    val (coordinator, _, captured) = fixture()
    open(coordinator, Map("spark.sql.shuffle.partitions" -> "8"))
    assert(!captured.head.contains("kyuubi.internal.compute.allocation.id"))
    // Legacy anonymous fallback remains owned by the original backend, not the Profile resolver.
    val resolver = new EngineProfileSessionConfigResolver(conf, () => Some(manager))
    assert(resolver.prepare(null, null, Map.empty).allocation.isEmpty)
    conf.set(ComputeConf.COMPUTE_PROFILE_REQUIRED, true)
    conf.set("kyuubi.compute.enabled", "false")
    interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
      open(coordinator, Map.empty)
    }
  }

  test("unavailable compute rejects a selected Profile instead of silently launching legacy") {
    val backend = mock[BackendService]
    val unavailable = new ProfileAwareSessionCoordinator(conf, () => None, () => backend)
    interceptCompute(ComputeErrorCode.COMPUTE_DISABLED) {
      open(unavailable, Map("kyuubi.engine.profile.id" -> "default"))
    }
    verifyNoInteractions(backend)
  }

  test("a validated proxy routes by effective user and preserves authenticated user") {
    val profile = createProfile("proxy")
    val (coordinator, _, captured) = fixture()
    open(
      coordinator,
      Map("kyuubi.engine.profile.id" -> profile.profileId, "hive.server2.proxy.user" -> "alice"),
      "trusted-service",
      "alice")
    assert(captured.head(KYUUBI_SESSION_REAL_USER_KEY) === "trusted-service")
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId)
      .forall(_.effectiveUser == "alice"))
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      open(
        coordinator,
        Map("kyuubi.engine.profile.id" -> profile.profileId, "hive.server2.proxy.user" -> "bob"),
        "trusted-service",
        "alice")
    }
  }

  test("optional stale Profile token is rejected before reserving an allocation") {
    val profile = createProfile("stale")
    val (coordinator, backend, _) = fixture()
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      open(
        coordinator,
        Map(
          "kyuubi.engine.profile.id" -> profile.profileId,
          "kyuubi.engine.profile.expected.token" -> "old-token"))
    }
    verifyNoInteractions(backend)
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).isEmpty)
  }

  test("an OpenSession failure does not release another caller's shared allocation") {
    val profile = createProfile("shared-failure")
    val (coordinator, _, _) = fixture(_ => throw new IllegalStateException("backend unavailable"))
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.SQL)
    interceptCompute(ComputeErrorCode.DEPENDENCY_UNAVAILABLE) {
      open(coordinator, Map("kyuubi.engine.profile.id" -> profile.profileId))
    }
    assert(manager.computeAllocations.isAttachable(allocation.id))
  }

  test("release racing OpenSession closes only that partial session") {
    val profile = createProfile("stop-race")
    val (coordinator, backend, _) = fixture { config =>
      manager.computeAllocations.requestRelease(
        config("kyuubi.internal.compute.allocation.id"),
        "Stop raced OpenSession")
    }
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      open(coordinator, Map("kyuubi.engine.profile.id" -> profile.profileId))
    }
    verify(backend).closeSession(any[SessionHandle]())
    assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId)
      .forall(_.state == ComputeAllocationState.RELEASING))
  }

  test("default launch uses server defaults and refuses client resource overrides") {
    conf.set("spark.driver.memory", "3g")
    val (coordinator, _, captured) = fixture()
    open(coordinator, Map("kyuubi.engine.profile.id" -> "default"))
    assert(captured.head("spark.driver.memory") === "3g")
    assert(manager.engineProfiles.find("default").isEmpty)
    interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
      open(
        coordinator,
        Map(
          "kyuubi.engine.profile.id" -> "default",
          "spark.driver.memory" -> "100g"))
    }
  }

  test("Profile client and engine idle timeouts stay distinct on both frontend paths") {
    val input = request("idle-policy")
    input.setNotebookRuntimeIdleTimeout("PT15M")
    input.setEngineIdleTimeout("PT30M")
    val profile = manager.engineProfiles.create(alice, input)
    val (coordinator, _, captured) = fixture()
    open(coordinator, Map("kyuubi.engine.profile.id" -> profile.profileId))
    assert(captured.head("kyuubi.session.idle.timeout") === "900000")
    assert(captured.head("kyuubi.session.engine.idle.timeout") === "1800000")
  }
}
