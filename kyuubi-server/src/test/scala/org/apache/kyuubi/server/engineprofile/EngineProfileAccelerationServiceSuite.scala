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

import org.apache.kyuubi.server.compute._

class EngineProfileAccelerationServiceSuite extends ComputeTestBase {
  import EngineProfileAcceleration._

  // Capability injection tests persistence independently of configured Kubernetes Spark images.
  private def service(): EngineProfileService = {
    val available = new EngineProfileAccelerationPolicy {
      override def capabilities: EngineProfileAccelerationCapabilities =
        EngineProfileAccelerationCapabilities(
          Seq(NONE, GLUTEN_VELOX),
          Some("1g"),
          Seq("1g", "2g"),
          Some("test-only"),
          None)
    }
    val result = new EngineProfileService(conf, new JDBCEngineProfileStore(conf), available)
    result.initialize()
    result.onBeforeUpdate((actor, profile) =>
      manager.computeAllocations.requireNoOpenAllocations(profile.profileId, "updating"))
    result.onBeforeDelete((actor, profile) =>
      manager.computeAllocations.requireNoOpenAllocations(profile.profileId, "deleting"))
    result
  }

  private def nativeRequest(): UpsertEngineProfileRequest = {
    val value = request(
      "native-profile",
      Map(
        "spark.driver.memory" -> "1g",
        "spark.executor.memory" -> "2g",
        "spark.executor.instances" -> "1"))
    value.setAcceleration(GLUTEN_VELOX)
    value
  }

  test("concrete native choices survive omitted fields, updates, CAS and reopen") {
    val profiles = service()
    try {
      val first = profiles.create(alice, nativeRequest())
      assert(first.acceleration === GLUTEN_VELOX)
      assert(first.nativeMemoryPerExecutor.contains("1g"))
      assert(manager.computeStore.listOpenAllocationsForProfile(first.profileId).isEmpty)
      val rename = new UpsertEngineProfileRequest
      rename.setName("native-renamed")
      val renamed = profiles.update(first.profileId, alice, rename, Some(first.version))
      assert(renamed.acceleration === GLUTEN_VELOX)
      assert(renamed.nativeMemoryPerExecutor === first.nativeMemoryPerExecutor)
      assert(EngineProfileToken(renamed) != EngineProfileToken(first))
      val memory = new UpsertEngineProfileRequest
      memory.setNativeMemoryPerExecutor("2048M")
      val two = profiles.update(first.profileId, alice, memory, Some(renamed.version))
      assert(two.nativeMemoryPerExecutor.contains("2g"))
      assert(manager.engineProfiles.getOwned(first.profileId, alice) === two)
      interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
        profiles.update(first.profileId, alice, rename, Some(first.version))
      }
      interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
        profiles.update(first.profileId, bob, rename, Some(two.version))
      }
      // Rollback remains possible through the ordinary production service.
      val off = new UpsertEngineProfileRequest
      off.setAcceleration(NONE)
      val rolledBack = manager.engineProfiles.update(first.profileId, alice, off, Some(two.version))
      assert(rolledBack.acceleration === NONE)
      assert(rolledBack.nativeMemoryPerExecutor.isEmpty)
    } finally profiles.close()
  }

  test("missing launch images do not hide native Profiles and fail before reserving an engine") {
    val profiles = service()
    try {
      val native = profiles.create(alice, nativeRequest())
      assert(manager.engineProfiles.unavailableReason(native).isEmpty)
      assert(manager.engineProfileRuntimes.status(alice, native.profileId).state === "STOPPED")
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        manager.engineProfileRuntimes.start(alice, native.profileId)
      }
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        manager.computeAllocations.reserveJob(
          alice,
          native.profileId,
          ComputeWorkloadType.NOTEBOOK,
          ComputeTriggerType.SCHEDULE,
          "run",
          "attempt")
      }
      assert(manager.computeStore.listOpenAllocationsForProfile(native.profileId).isEmpty)
      manager.engineProfiles.delete(native.profileId, alice, Some(native.version))
      assert(manager.engineProfiles.find(native.profileId).isEmpty)
    } finally profiles.close()
  }

  test("active allocation still blocks acceleration changes and Stop remains available") {
    val profile = createProfile("active-native")
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.SQL)
    val on = new UpsertEngineProfileRequest
    on.setAcceleration(GLUTEN_VELOX)
    interceptCompute(ComputeErrorCode.COMPUTE_ACTIVE) {
      manager.engineProfiles.update(profile.profileId, alice, on, Some(profile.version))
    }
    // Simulate a persisted ON intent without changing the running allocation snapshot.
    val peer = new JDBCEngineProfileStore(conf)
    peer.initialize()
    try {
      peer.update(
        profile.copy(acceleration = GLUTEN_VELOX, nativeMemoryPerExecutor = Some("1g")),
        profile.version).get
      val stopping = manager.engineProfileRuntimes.stop(alice, profile.profileId, allocation.id)
      assert(stopping.state === "STOPPING")
      assert(manager.computeStore.getAllocation(allocation.id).get.state ===
        ComputeAllocationState.RELEASING)
    } finally peer.close()
  }
}
