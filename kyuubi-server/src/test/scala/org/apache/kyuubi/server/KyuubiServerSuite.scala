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

package org.apache.kyuubi.server

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.server.compute.ComputeTestBase
import org.apache.kyuubi.server.metadata.jdbc.JDBCMetadataStoreConf.METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT
import org.apache.kyuubi.service.ServiceState._

class KyuubiServerSuite extends ComputeTestBase {

  override protected def configureTest(settings: KyuubiConf): Unit = {
    // Unlike a compute-only fixture, a full server also recovers core metadata via REST.
    settings.set(METADATA_STORE_JDBC_DATABASE_SCHEMA_INIT, true)
      .set(KyuubiConf.FRONTEND_REST_BIND_PORT, 0)
  }

  private def closeServer(server: KyuubiServer): Unit = {
    server.stop()
    // initialize() can fail before Serverable marks itself started. Close initialized children
    // explicitly so an invalid frontend config cannot leak JDBC pools or ZooKeeper clients.
    server.getServices.reverse.filter(_.getServiceState == INITIALIZED).foreach(_.stop())
  }

  test("standalone compute is present without a feature flag and uses one manager instance") {
    val server = new KyuubiServer()
    assert(server.getConf === null)
    assert(server.computeManager.nonEmpty)
    assert(server.computeManager.get eq server.computeManager.get)
    server.stop()
  }

  test("kyuubi server basic") {
    val server = new KyuubiServer()
    server.stop()
    val settings = conf.clone()
      .set(KyuubiConf.FRONTEND_THRIFT_BINARY_BIND_PORT, 0)
      .set("kyuubi.compute.enabled", "false")
    assert(server.getServices.isEmpty)
    assert(server.getServiceState === LATENT)
    assert(server.getConf === null)
    // server.frontendServices should access after initializing
    assertThrows[NullPointerException](server.frontendServices)

    try {
      server.initialize(settings)
      assert(server.getServiceState === INITIALIZED)
      val backendServices = server.getServices.filter(_.isInstanceOf[KyuubiBackendService])
      assert(backendServices.size == 1)
      val backendService = backendServices(0).asInstanceOf[KyuubiBackendService]
      assert(backendService.getServiceState == INITIALIZED)
      assert(backendService.getServices.forall(_.getServiceState === INITIALIZED))
      assert(server.frontendServices.head.connectionUrl.split(":").length === 2)
      assert(server.getConf === settings)
      assert(server.getServices.contains(server.computeManager.get))
      assert(server.computeManager.get.getServiceState === INITIALIZED)
      assert(server.getStartTime === 0)
      server.stop()

      server.start()
      assert(server.getServiceState === STARTED)
      assert(backendService.getServiceState == STARTED)
      assert(backendService.getServices.forall(_.getServiceState === STARTED))
      assert(server.getStartTime !== 0)

      server.stop()
      assert(server.getServiceState === STOPPED)
      assert(backendService.getServiceState == STOPPED)
      assert(backendService.getServices.forall(_.getServiceState === STOPPED))
      server.stop()
    } finally {
      closeServer(server)
    }
  }

  test("invalid port") {
    val settings = conf.clone().set(KyuubiConf.FRONTEND_THRIFT_BINARY_BIND_PORT, 100)
    val server = new KyuubiServer()
    try {
      val e = intercept[IllegalArgumentException](server.initialize(settings))
      assert(e.getMessage contains "Invalid Port number")
    } finally {
      closeServer(server)
    }
  }
}
