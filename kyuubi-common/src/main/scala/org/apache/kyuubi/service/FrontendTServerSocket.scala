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

package org.apache.kyuubi.service

import java.net.ServerSocket

import scala.collection.mutable
import scala.util.control.NonFatal

import org.apache.kyuubi.Utils
import org.apache.kyuubi.shaded.thrift.transport.{TServerSocket, TSocket, TTransportException}

/** Closes accepted connections on shutdown, including clients still negotiating SASL or TLS. */
private[service] class FrontendTServerSocket(serverSocket: ServerSocket)
  extends TServerSocket(serverSocket) {

  private val clients = mutable.HashSet.empty[TSocket]
  private var stopping = false

  override def accept(): TSocket = {
    val socket =
      try {
        getServerSocket.accept()
      } catch {
        case NonFatal(e) => throw new TTransportException(e)
      }
    val client =
      try {
        new TSocket(socket) {
          override def close(): Unit = {
            try {
              // TSocket closes its buffered streams first. Close the socket before those streams
              // so a worker blocked in read cannot prevent shutdown from acquiring a stream lock.
              socket.close()
            } finally {
              try {
                super.close()
              } finally {
                clients.synchronized { clients -= this }
              }
            }
          }
        }
      } catch {
        case NonFatal(e) =>
          Utils.tryLogNonFatalError(socket.close())
          throw e
      }
    val registered = clients.synchronized {
      if (stopping) {
        false
      } else {
        clients += client
        true
      }
    }
    if (!registered) {
      client.close()
      throw new TTransportException(TTransportException.NOT_OPEN, "Thrift frontend is stopping")
    }
    client
  }

  override def close(): Unit = {
    val connections = clients.synchronized {
      stopping = true
      val connections = clients.toList
      clients.clear()
      connections
    }
    try {
      super.close()
    } finally {
      // Do not hold the registry lock while closing sockets: workers unregister on close too.
      connections.foreach(client => Utils.tryLogNonFatalError(client.close()))
    }
  }

  override def interrupt(): Unit = close()
}
