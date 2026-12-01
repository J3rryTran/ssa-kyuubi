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

import java.util.UUID
import java.util.concurrent.{ScheduledExecutorService, TimeUnit}

import scala.util.control.NonFatal

import org.apache.kyuubi.Logging
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.engineprofile._
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf.METADATA_STORE_JDBC_DATABASE_TYPE
import org.apache.kyuubi.service.{AbstractService, BackendService, ServiceState}
import org.apache.kyuubi.util.ThreadUtils

/** Standalone composition root. It has no dependency on REST or the Notebook product. */
class ComputeManager(
    backend: () => BackendService,
    controllerFactory: (KyuubiConf, () => BackendService) => ComputeEngineController =
      (settings: KyuubiConf, service: () => BackendService) =>
        new KyuubiComputeEngineController(settings, service))
  extends AbstractService("ComputeManager") with Logging {

  private var profileStore: EngineProfileStore = _
  private var _engineProfiles: EngineProfileService = _
  private var _computeStore: ComputeStore = _
  private var _computeAllocations: ComputeAllocationService = _
  private var _computeBindings: ComputeBindingService = _
  private var _managedCompute: ManagedComputeService = _
  private var _engineProfileRuntimes: EngineProfileRuntimeService = _
  private var _computeLifecycle: ComputeLifecycleReconciler = _
  private var scheduler: ScheduledExecutorService = _

  def engineProfiles: EngineProfileService = _engineProfiles
  def computeStore: ComputeStore = _computeStore
  def computeAllocations: ComputeAllocationService = _computeAllocations
  def computeBindings: ComputeBindingService = _computeBindings
  def managedCompute: ManagedComputeService = _managedCompute
  def engineProfileRuntimes: EngineProfileRuntimeService = _engineProfileRuntimes
  def computeLifecycle: ComputeLifecycleReconciler = _computeLifecycle

  override def initialize(settings: KyuubiConf): Unit = synchronized {
    if (getServiceState != ServiceState.LATENT) {
      throw new IllegalStateException("ComputeManager must be latent before initialization")
    }
    this.conf = settings
    if (settings.getOption("kyuubi.compute.enabled").isDefined) {
      info("kyuubi.compute.enabled is obsolete and ignored; standalone compute is always present")
    }
    if (settings.getOption("kyuubi.compute.lifecycle.enabled").isDefined) {
      info("kyuubi.compute.lifecycle.enabled is obsolete; compute always supervises allocations")
    }
    ManagedComputeDeploymentValidator.validate(settings)
    if (settings.get(METADATA_STORE_JDBC_DATABASE_TYPE) == "SQLITE") {
      warn("Standalone compute is using SQLite metadata: only a single Gateway is supported. " +
        "Use shared MySQL/PostgreSQL metadata before deploying multiple Gateway replicas.")
    }
    try {
      profileStore = EngineProfileStore.create(settings)
      _engineProfiles = new EngineProfileService(settings, profileStore)
      _engineProfiles.initialize()
      _computeStore = new JDBCComputeStore(settings)
      if (settings.get(ComputeConf.COMPUTE_SCHEMA_INIT)) {
        _computeStore.initSchema()
      }
      _computeStore.healthCheck()
      _computeAllocations = ComputeAllocationService.create(
        settings,
        _computeStore,
        _engineProfiles)
      _computeAllocations.initialize()
      _computeBindings = new ComputeBindingService(settings, _computeStore, _computeAllocations)
      _managedCompute = new ManagedComputeService(
        settings,
        _computeStore,
        _computeAllocations,
        _computeBindings)
      val controller = controllerFactory(settings, backend)
      _computeLifecycle = new ComputeLifecycleReconciler(
        settings,
        _computeStore,
        controller,
        s"compute-${UUID.randomUUID()}")
      val launcher = new KyuubiProfileEngineLauncher(
        settings,
        backend,
        _computeAllocations,
        _computeStore,
        allocation => controller.observe(allocation).state == ComputeEngineResourceState.RUNNING)
      _engineProfileRuntimes = new EngineProfileRuntimeService(
        settings,
        _engineProfiles,
        _computeAllocations,
        _computeStore,
        controller,
        launcher)
      _engineProfiles.onBeforeUpdate { (principal, profile) =>
        _engineProfileRuntimes.requireStopped(principal, profile.profileId)
      }
      _engineProfiles.onBeforeDelete { (principal, profile) =>
        _engineProfileRuntimes.requireStopped(principal, profile.profileId, "deleting it")
      }
      super.initialize(settings)
    } catch {
      case NonFatal(error) =>
        closeResources()
        throw error
    }
  }

  override def start(): Unit = synchronized {
    super.start()
    try {
      scheduler = ThreadUtils.newDaemonSingleThreadScheduledExecutor("compute-lifecycle")
      scheduler.scheduleWithFixedDelay(
        new Runnable {
          override def run(): Unit = {
            try _computeLifecycle.reconcile()
            catch {
              case NonFatal(error) =>
                warn("Compute reconciliation failed; it will be retried", error)
            }
          }
        },
        0L,
        conf.get(ComputeConf.COMPUTE_LIFECYCLE_RECONCILE_INTERVAL),
        TimeUnit.MILLISECONDS)
    } catch {
      case NonFatal(error) =>
        closeResources()
        super.stop()
        throw error
    }
  }

  override def stop(): Unit = synchronized {
    closeResources()
    super.stop()
  }

  private def closeResources(): Unit = {
    def safely(action: => Unit): Unit =
      try action
      catch { case NonFatal(error) => warn("Could not close a compute resource", error) }

    if (scheduler != null) {
      safely(ThreadUtils.shutdown(scheduler))
      scheduler = null
    }
    if (_engineProfileRuntimes != null) {
      safely(_engineProfileRuntimes.close())
    }
    if (_computeAllocations != null) {
      safely(_computeAllocations.close())
    }
    if (_computeStore != null) {
      safely(_computeStore.close())
    }
    if (profileStore != null) {
      safely(profileStore.close())
    }
  }
}
