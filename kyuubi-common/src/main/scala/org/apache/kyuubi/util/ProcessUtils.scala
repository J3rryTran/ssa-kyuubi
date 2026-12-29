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

package org.apache.kyuubi.util

import java.util.concurrent.TimeUnit
import java.util.stream.Stream

import scala.collection.JavaConverters._
import scala.util.control.NonFatal

import org.apache.kyuubi.{Logging, Utils}

object ProcessUtils extends Logging {

  /** Signal processes without Process.destroy's potentially blocking pipe cleanup. */
  def terminateProcessTree(process: Process, gracefulPeriod: Long): Unit = {
    // Reflection keeps the Java 8 build usable. ProcessHandle is available on Java 9 and later.
    val tree: Option[(Class[_], List[AnyRef])] =
      try {
        val handleClass = Class.forName("java.lang.ProcessHandle")
        val root = classOf[Process].getMethod("toHandle").invoke(process)
        val descendants = handleClass.getMethod("descendants").invoke(root)
          .asInstanceOf[Stream[_]]
        val handles =
          try {
            descendants.iterator().asScala.map(_.asInstanceOf[AnyRef]).toList.reverse :+ root
          } finally {
            descendants.close()
          }
        Some((handleClass, handles))
      } catch {
        case NonFatal(_) => None
      }
    tree match {
      case Some((handleClass, handles)) =>
        def signal(method: String): Unit = handles.foreach { handle =>
          Utils.tryLogNonFatalError(handleClass.getMethod(method).invoke(handle))
        }
        // Capture descendants before terminating their parent, which would reparent them.
        signal("destroy")
        try {
          process.waitFor(gracefulPeriod, TimeUnit.MILLISECONDS)
        } catch {
          case _: InterruptedException => Thread.currentThread().interrupt()
        } finally {
          signal("destroyForcibly")
        }
      case None =>
        // On Java 8 pipe cleanup must not block the caller performing engine shutdown.
        ThreadUtils.runInNewThread("process-termination") {
          Utils.terminateProcess(process, gracefulPeriod)
        }
    }
  }
}
