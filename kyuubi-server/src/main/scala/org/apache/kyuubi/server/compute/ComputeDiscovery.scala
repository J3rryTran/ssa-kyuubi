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

import org.apache.kyuubi.KyuubiException
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.client.{DiscoveryClient, ServiceNodeInfo}
import org.apache.kyuubi.ha.client.DiscoveryClientProvider.withDiscoveryClient
import org.apache.kyuubi.shaded.zookeeper.KeeperException.NoNodeException

/** Do not interpret the legacy discovery API's swallowed exceptions as proof of absence. */
private[server] object ComputeDiscovery {

  def nodes(conf: KyuubiConf, namespace: String): Seq[ServiceNodeInfo] =
    withDiscoveryClient(conf)(client => readNodes(client, namespace))

  private[compute] def readNodes(
      client: DiscoveryClient,
      namespace: String): Seq[ServiceNodeInfo] = {
    val children =
      try client.getChildren(namespace)
      catch { case _: NoNodeException => Nil }
    if (children.isEmpty) {
      Nil
    } else {
      val observed = client.getServiceNodesInfo(namespace, None, true)
      // A disappearing/appearing node or a swallowed read/parse failure requires a retry.
      // Never let a partial observation authorize mutation or mark cleanup complete.
      if (observed == null || observed.map(_.nodeName).toSet != children.toSet) {
        throw new KyuubiException("Compute discovery changed or could not be read completely")
      }
      observed
    }
  }
}
