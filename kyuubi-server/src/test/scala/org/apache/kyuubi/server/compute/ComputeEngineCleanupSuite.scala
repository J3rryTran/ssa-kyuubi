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

import org.mockito.ArgumentMatchers.{any, eq => eqTo}
import org.mockito.Mockito.{doAnswer, never, verify, when}
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.config.KyuubiReservedKeys
import org.apache.kyuubi.engine._
import org.apache.kyuubi.ha.client.DiscoveryClientProvider.withDiscoveryClient
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.service.BackendService
import org.apache.kyuubi.session.KyuubiSessionManager

class ComputeEngineCleanupSuite extends ComputeTestBase {
  private val reference = "cleanup-old-engine"
  private val allocationLabel = "kyuubi-compute-allocation-id"
  private val tagLabel = KubernetesApplicationOperation.LABEL_KYUUBI_UNIQUE_KEY

  private class Fixture {
    conf.set("spark.master", "k8s://https://127.0.0.1:6443")
    conf.set("spark.kubernetes.namespace", "cleanup-test")
    val profile = createProfile("cleanup")
    val allocation = manager.computeAllocations.acquireInteractive(
      alice,
      profile.profileId,
      ComputeWorkloadType.NOTEBOOK)
    manager.computeAllocations.recordEngineReference(allocation.id, reference)
    val backend = mock[BackendService]
    val sessions = mock[KyuubiSessionManager]
    val apps = mock[KyuubiApplicationManager]
    val kube = mock[KubernetesApplicationOperation]
    when(backend.sessionManager).thenReturn(sessions)
    when(sessions.applicationManager).thenReturn(apps)
    when(sessions.allSessions()).thenReturn(Seq.empty)
    when(apps.getKubernetesApplicationOperation).thenReturn(Some(kube))
    when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
      .thenReturn(None)
    val controller = new KyuubiComputeEngineController(conf, () => backend)
    var starts = 0
    var publishedManagerInfo: Option[ApplicationManagerInfo] = None
    val runtime = new EngineProfileRuntimeService(
      conf,
      manager.engineProfiles,
      manager.computeAllocations,
      manager.computeStore,
      controller,
      new EngineProfileEngineLauncher {
        override def start(allocation: ComputeAllocation): Unit = { starts += 1 }
      })
    val stopping = runtime.stop(alice, profile.profileId, allocation.id)
    assert(stopping.state == EngineProfileRuntimeService.STOPPING)
    var now: Long = manager.computeStore.getAllocation(allocation.id).get.releaseRequestedAt.get +
      conf.get(ComputeConf.COMPUTE_LIFECYCLE_LATE_LAUNCH_GRACE) + 2000L
    val reconciler = new ComputeLifecycleReconciler(
      conf,
      manager.computeStore,
      controller,
      "cleanup-test",
      () => now)

    def resource(state: ApplicationState.Value): KubernetesLabeledApplication =
      KubernetesLabeledApplication(Some(reference), Some("app-old"), Some("pod-uid"), state)

    def withRegistration(f: String => Unit): Unit = withDiscoveryClient(conf) { discovery =>
      val path = s"/${allocation.discoveryNamespace}/${allocation.effectiveUser}/" +
        s"${allocation.subdomain}/version=1.10.3;refId=$reference;sequence=0001" +
        publishedManagerInfo.map(info =>
          s";${KyuubiReservedKeys.KYUUBI_ENGINE_APP_MGR_INFO_KEY}=" +
            ApplicationManagerInfo.serialize(info)).getOrElse("")
      discovery.create(path, "EPHEMERAL", true)
      discovery.setData(path, "127.0.0.1:19999".getBytes(StandardCharsets.UTF_8))
      f(path)
    }

    def assertPending(): Unit = {
      val current = manager.computeStore.getAllocation(allocation.id).get
      assert(current.state == ComputeAllocationState.RELEASING)
      assert(current.lastError.nonEmpty)
      val view = runtime.status(alice, profile.profileId)
      assert(view.state == EngineProfileRuntimeService.STOPPING)
      assert(view.allocationId.contains(allocation.id))
    }
  }

  test("Stop removes residual discovery only after live resource checks and exact deletes") {
    val fixture = new Fixture
    import fixture._
    withRegistration { path =>
      assert(controller.observe(allocation).state == ComputeEngineResourceState.UNKNOWN)
      reconciler.reconcile()
      assert(manager.computeStore.getAllocation(allocation.id).get.state ==
        ComputeAllocationState.RELEASED)
      withDiscoveryClient(conf)(discovery => assert(!discovery.pathExists(path)))
      verify(kube).deleteApplicationByLabel(any[KubernetesInfo](), eqTo(tagLabel), eqTo(reference))
      verify(kube).deleteApplicationByLabel(
        any[KubernetesInfo](),
        eqTo(allocationLabel),
        eqTo(allocation.id))
      verify(apps, never()).getApplicationInfo(
        any[ApplicationManagerInfo](),
        any[String](),
        any[Option[String]](),
        any[Option[Long]]())
      val stopped = runtime.status(alice, profile.profileId)
      assert(stopped.state == EngineProfileRuntimeService.STOPPED)
      assert(stopped.allocationId.isEmpty)
      assert(starts == 0)
    }
  }

  test("failed pod still present after DELETE keeps its allocation and registration fenced") {
    val fixture = new Fixture
    import fixture._
    withRegistration { path =>
      when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
        .thenReturn(Some(resource(ApplicationState.FAILED)))
      reconciler.reconcile()
      assertPending()
      withDiscoveryClient(conf)(discovery => assert(discovery.pathExists(path)))
      when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
        .thenReturn(None)
      now += 10000L
      reconciler.reconcile()
      assert(manager.computeStore.getAllocation(allocation.id).get.state ==
        ComputeAllocationState.RELEASED)
      withDiscoveryClient(conf)(discovery => assert(!discovery.pathExists(path)))
    }
  }

  test("tag lookup finds a running pod even when the allocation label is missing") {
    val fixture = new Fixture
    import fixture._
    withRegistration { _ =>
      when(kube.getApplicationByLabel(
        any[KubernetesInfo](),
        eqTo(tagLabel),
        eqTo(reference)))
        .thenReturn(Some(resource(ApplicationState.RUNNING)))
      assert(controller.observe(allocation).state == ComputeEngineResourceState.RUNNING)
      doAnswer { _ =>
        when(kube.getApplicationByLabel(
          any[KubernetesInfo](),
          eqTo(tagLabel),
          eqTo(reference))).thenReturn(None)
        true
      }.when(kube).deleteApplicationByLabel(
        any[KubernetesInfo](),
        eqTo(tagLabel),
        eqTo(reference))
      reconciler.reconcile()
      assert(runtime.status(alice, profile.profileId).state == EngineProfileRuntimeService.STOPPED)
    }
  }

  Seq("read", "delete").foreach { failure =>
    test(s"Kubernetes $failure failure preserves cleanup intent and retries after recovery") {
      val fixture = new Fixture
      import fixture._
      withRegistration { path =>
        if (failure == "read") {
          when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
            .thenThrow(new IllegalStateException("Forbidden test read"))
        } else {
          when(kube.deleteApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
            .thenThrow(new IllegalStateException("Forbidden test delete"))
        }
        reconciler.reconcile()
        assertPending()
        withDiscoveryClient(conf)(discovery => assert(discovery.pathExists(path)))
        // doAnswer avoids invoking the deliberately failing stubs during recovery.
        doAnswer(_ => None).when(kube).getApplicationByLabel(
          any[KubernetesInfo](),
          any[String](),
          any[String]())
        doAnswer(_ => true).when(kube).deleteApplicationByLabel(
          any[KubernetesInfo](),
          any[String](),
          any[String]())
        now += 10000L
        reconciler.reconcile()
        assert(runtime.status(
          alice,
          profile.profileId).state == EngineProfileRuntimeService.STOPPED)
      }
    }
  }

  test("missing Kubernetes operation cannot authorize release") {
    val fixture = new Fixture
    import fixture._
    when(apps.getKubernetesApplicationOperation).thenReturn(None)
    reconciler.reconcile()
    assertPending()
  }

  test("a late terminal pod after discovery cleanup still prevents release") {
    val fixture = new Fixture
    import fixture._
    withRegistration { _ =>
      var reads = 0
      when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
        .thenAnswer { _ =>
          reads += 1
          if (reads <= 2) None else Some(resource(ApplicationState.FAILED))
        }
      val after = controller.terminate(
        allocation,
        ComputeEngineObservation(ComputeEngineResourceState.ABSENT, Some(reference)))
      assert(after.state == ComputeEngineResourceState.UNKNOWN)
    }
  }

  test("cleanup retains the published Kubernetes scope after removing discovery") {
    val fixture = new Fixture
    import fixture._
    val published = KubernetesInfo(Some("published-context"), Some("published-namespace"))
    publishedManagerInfo = Some(ApplicationManagerInfo(
      Some("k8s://https://127.0.0.1:6443"),
      published))
    withRegistration { _ =>
      when(kube.getApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
        .thenAnswer { invocation =>
          assert(invocation.getArgument[KubernetesInfo](0) == published)
          None
        }
      when(kube.deleteApplicationByLabel(any[KubernetesInfo](), any[String](), any[String]()))
        .thenAnswer { invocation =>
          assert(invocation.getArgument[KubernetesInfo](0) == published)
          true
        }
      reconciler.reconcile()
      assert(manager.computeStore.getAllocation(allocation.id).get.state ==
        ComputeAllocationState.RELEASED)
    }
  }
}
