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

import java.util.concurrent.{Callable, Executors, TimeUnit}

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.scala.DefaultScalaModule
import org.mockito.Mockito.{verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.client.DiscoveryClient
import org.apache.kyuubi.ha.client.DiscoveryClientProvider.withDiscoveryClient
import org.apache.kyuubi.server.engineprofile._

class ComputeDomainSuite extends ComputeTestBase {

  test("Profile updates retain omitted resources and both idle timeouts without revisions") {
    val input = request("current-profile", Map("spark.driver.memory" -> "4g"))
    input.setNotebookRuntimeIdleTimeout("PT15M")
    input.setEngineIdleTimeout("PT30M")
    val first = manager.engineProfiles.create(alice, input)
    val patch = new UpsertEngineProfileRequest
    patch.setName("renamed-current")
    val updated = manager.engineProfiles.update(
      first.profileId,
      alice,
      patch,
      expectedVersion = Some(first.version))

    assert(updated.sparkConfig === first.sparkConfig)
    assert(updated.notebookRuntimeIdleTimeout === Some("PT15M"))
    assert(updated.engineIdleTimeout === Some("PT30M"))
    assert(updated.subdomain === first.subdomain)
    assert(updated.version === first.version + 1L)
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.engineProfiles.update(
        first.profileId,
        alice,
        patch,
        expectedVersion = Some(first.version))
    }
    val mapper = new ObjectMapper().registerModule(DefaultScalaModule)
    assert(!mapper.readTree(mapper.writeValueAsString(updated)).has("version"))
  }

  test("Profile ownership is checked before allocation or mutation") {
    val owned = createProfile("owned")
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      manager.engineProfiles.getOwned(owned.profileId, bob)
    }
    interceptCompute(ComputeErrorCode.ACCESS_DENIED) {
      manager.computeAllocations.acquireInteractive(
        bob,
        owned.profileId,
        ComputeWorkloadType.NOTEBOOK)
    }
    assert(manager.computeStore.listOpenAllocationsForProfile(owned.profileId).isEmpty)
  }

  test("unwired Profile mutation guards fail closed") {
    val service = new EngineProfileService(conf, EngineProfileStore.create(conf))
    service.initialize()
    try {
      val owned = service.create(alice, request("guard-not-installed"))
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        service.update(owned.profileId, alice, request("guard-still-missing"))
      }
      interceptCompute(ComputeErrorCode.INVALID_REQUEST) {
        service.delete(owned.profileId, alice)
      }
    } finally service.close()
  }

  test("persistent environment references are retained but cannot launch or be deleted") {
    val owned = createProfile("environment")
    val store = EngineProfileStore.create(conf)
    store.initialize()
    try {
      assert(store.update(
        owned.copy(pythonEnvironmentRevisionId = Some("legacy-environment")),
        owned.version).nonEmpty)
      interceptCompute(ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
        manager.computeAllocations.acquireInteractive(
          alice,
          owned.profileId,
          ComputeWorkloadType.NOTEBOOK)
      }
      interceptCompute(ComputeErrorCode.UNSUPPORTED_CAPABILITY) {
        manager.engineProfiles.delete(owned.profileId, alice)
      }
      assert(store.getOwned(owned.profileId, alice.user)
        .flatMap(_.pythonEnvironmentRevisionId).contains("legacy-environment"))
    } finally store.close()
  }

  test("two service replicas reserve one interactive allocation with immutable configuration") {
    val profile = createProfile("parallel")
    val store = new JDBCComputeStore(conf)
    val peer = ComputeAllocationService.create(conf, store, manager.engineProfiles)
    peer.initialize()
    val executor = Executors.newFixedThreadPool(2)
    try {
      val services = Seq(manager.computeAllocations, peer)
      val calls = services.map(service =>
        executor.submit(new Callable[ComputeAllocation] {
          override def call(): ComputeAllocation =
            service.acquireInteractive(alice, profile.profileId, ComputeWorkloadType.NOTEBOOK)
        }))
      val allocations = calls.map(_.get(20L, TimeUnit.SECONDS))
      assert(allocations.map(_.id).distinct.size === 1)
      assert(allocations.head.subdomain === profile.subdomain)
      assert(manager.computeStore.listOpenAllocationsForProfile(profile.profileId).size === 1)
      interceptCompute(ComputeErrorCode.COMPUTE_ACTIVE) {
        manager.engineProfiles.update(profile.profileId, alice, request("cannot-save"))
      }
      interceptCompute(ComputeErrorCode.COMPUTE_ACTIVE) {
        manager.engineProfiles.delete(profile.profileId, alice)
      }
    } finally {
      executor.shutdownNow()
      peer.close()
      store.close()
    }
  }

  test("engine reference can be recorded during a controller claim but not after release") {
    val profile = createProfile("attach-fence")
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    val now = System.currentTimeMillis()
    assert(manager.computeStore.claimAllocation(
      allocation.id,
      allocation.version,
      "peer-controller",
      now,
      now + 30000L))
    manager.computeAllocations.recordEngineReference(allocation.id, "engine-one")
    val claimed = manager.computeStore.getAllocation(allocation.id).get
    assert(claimed.engineReferenceId === Some("engine-one"))
    assert(claimed.controllerId === Some("peer-controller"))
    manager.computeAllocations.requestRelease(allocation.id, "stop")
    interceptCompute(ComputeErrorCode.VERSION_CONFLICT) {
      manager.computeAllocations.recordEngineReference(allocation.id, "engine-two")
    }
  }

  test("default Profile uses server resources and cleanup timeout without an S3 row") {
    conf.set("spark.driver.memory", "3g")
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      EngineProfileService.DefaultProfileId,
      ComputeWorkloadType.NOTEBOOK)
    assert(allocation.launchSnapshot.sparkConfig("spark.driver.memory") === "3g")
    assert(manager.engineProfiles.find(EngineProfileService.DefaultProfileId).isEmpty)
    assert(manager.computeAllocations.routingConfiguration(allocation)
      .contains("kyuubi.internal.compute.allocation.id"))
  }

  test("HA validation rejects local SQLite; lifecycle needs no separate enable flag") {
    val settings = conf.clone()
    settings.set(ComputeConf.COMPUTE_HA_REQUIRED, true)
    intercept[org.apache.kyuubi.KyuubiException] {
      ManagedComputeDeploymentValidator.validate(settings)
    }
    settings.set(ComputeConf.COMPUTE_HA_REQUIRED, false)
    settings.set("kyuubi.compute.lifecycle.enabled", "false")
    ManagedComputeDeploymentValidator.validate(settings)
  }

  test("discovery distinguishes missing paths from unavailable or incomplete reads") {
    val client = mock[DiscoveryClient]
    withDiscoveryClient(conf) { connected =>
      assert(ComputeDiscovery.readNodes(connected, "/missing-compute-engines").isEmpty)
    }

    when(client.getChildren("/offline")).thenThrow(new IllegalStateException("disconnected"))
    intercept[IllegalStateException] {
      ComputeDiscovery.readNodes(client, "/offline")
    }

    when(client.getChildren("/partial")).thenReturn(List("engine-one"))
    when(client.getServiceNodesInfo("/partial", None, true)).thenReturn(Seq.empty)
    intercept[org.apache.kyuubi.KyuubiException] {
      ComputeDiscovery.readNodes(client, "/partial")
    }
    verify(client).getServiceNodesInfo("/partial", None, true)

    when(client.getChildren("/unavailable")).thenReturn(List("engine-one"))
    when(client.getServiceNodesInfo("/unavailable", None, true)).thenReturn(null)
    intercept[org.apache.kyuubi.KyuubiException] {
      ComputeDiscovery.readNodes(client, "/unavailable")
    }
  }

  override protected def configureTest(settings: KyuubiConf): Unit = {
    settings.set("spark.master", "local")
  }
}
