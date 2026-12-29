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

package org.apache.kyuubi.engine.spark.operation

import java.io.{DataInputStream, DataOutputStream, IOException}
import java.lang.ProcessBuilder.Redirect
import java.nio.file.Paths
import java.util.concurrent.{CountDownLatch, FutureTask, TimeUnit}

import scala.concurrent.duration._

import org.apache.kyuubi.KyuubiFunSuite

class SessionPythonWorkerSuite extends KyuubiFunSuite {

  private def async[T](name: String)(body: => T): (FutureTask[T], Thread) = {
    val task = new FutureTask[T](() => body)
    val thread = new Thread(task, name)
    thread.setDaemon(true)
    thread.start()
    (task, thread)
  }

  private def checkClose(
      stallOnTermination: Boolean = false,
      interruptClose: Boolean = false,
      spawnChild: Boolean = false,
      exitBeforeClose: Boolean = false): Unit = {
    if (spawnChild) assume(classOf[Process].getMethods.exists(_.getName == "pid"))
    // A JVM subprocess exercises real process pipes without requiring Python or PySpark in CI.
    val process = new ProcessBuilder(
      Paths.get(System.getProperty("java.home"), "bin", "java").toString,
      "-cp",
      System.getProperty("java.class.path"),
      SessionPythonWorkerSuite.getClass.getName.stripSuffix("$"),
      stallOnTermination.toString,
      spawnChild.toString,
      exitBeforeClose.toString).start()
    val errorReader = new Thread()
    val monitor = new Thread()
    val worker = SessionPythonWorker(errorReader, monitor, process)
    val (running, runThread) = async("python-worker-run-code") {
      try {
        assert(worker.runCode("import time; time.sleep(60)").isEmpty)
      } catch {
        // Terminating the subprocess can also close the underlying pipe with an IOException.
        case _: IOException =>
      }
    }
    val (ready, _) = async("python-worker-ready") { process.getErrorStream.read() }
    var closing: Option[FutureTask[Boolean]] = None
    var childPid: Option[Long] = None
    try {
      assert(ready.get(10, TimeUnit.SECONDS) == 1)
      if (spawnChild) {
        childPid = Some(new DataInputStream(process.getErrorStream).readLong())
      }
      if (exitBeforeClose) assert(process.waitFor(5, TimeUnit.SECONDS))
      eventually(timeout(5.seconds)) {
        assert(runThread.getStackTrace.exists { frame =>
          frame.getClassName == "java.util.concurrent.FutureTask" && frame.getMethodName == "get"
        })
      }
      val (task, _) = async("python-worker-close") {
        if (interruptClose) {
          Thread.currentThread().interrupt()
        }
        worker.close()
        Thread.currentThread().isInterrupted
      }
      closing = Some(task)
      assert(task.get(5, TimeUnit.SECONDS) == interruptClose)
      assert(process.waitFor(5, TimeUnit.SECONDS))
      running.get(5, TimeUnit.SECONDS)
      assert(errorReader.isInterrupted)
      assert(monitor.isInterrupted)
      // Closing an already terminated worker must also be safe.
      worker.close()
    } finally {
      childPid.foreach { pid =>
        val handleClass = Class.forName("java.lang.ProcessHandle")
        val handle = handleClass.getMethod("of", java.lang.Long.TYPE).invoke(null, Long.box(pid))
          .asInstanceOf[java.util.Optional[_]]
        if (handle.isPresent) handleClass.getMethod("destroyForcibly").invoke(handle.get())
      }
      process.destroyForcibly()
      assert(process.waitFor(5, TimeUnit.SECONDS))
      // Even with the old implementation, cleanup releases the reader and the blocked close.
      running.get(5, TimeUnit.SECONDS)
      ready.get(5, TimeUnit.SECONDS)
      closing.foreach(_.get(5, TimeUnit.SECONDS))
    }
  }

  test("close unblocks a thread waiting for a Python response") {
    checkClose()
  }

  test("close forcibly terminates a worker that does not exit on SIGTERM") {
    checkClose(stallOnTermination = true)
  }

  test("interrupted close still terminates the worker and preserves the interrupt") {
    checkClose(stallOnTermination = true, interruptClose = true)
  }

  test("close terminates descendants retaining the worker stdout pipe") {
    checkClose(spawnChild = true)
  }

  test("close releases runCode even if a reparented child retains stdout after the worker exits") {
    checkClose(spawnChild = true, exitBeforeClose = true)
  }
}

object SessionPythonWorkerSuite {
  def main(args: Array[String]): Unit = {
    if (args.head == "child") {
      Thread.sleep(60000L)
      return
    }
    if (args.head.toBoolean) {
      // Deliberately stall JVM termination to exercise the forced-kill fallback.
      // scalastyle:off runtimeaddshutdownhook
      Runtime.getRuntime.addShutdownHook(new Thread(() => new CountDownLatch(1).await()))
      // scalastyle:on runtimeaddshutdownhook
    }
    val child = if (args.lift(1).contains("true")) {
      Some(new ProcessBuilder(
        Paths.get(System.getProperty("java.home"), "bin", "java").toString,
        "-cp",
        System.getProperty("java.class.path"),
        SessionPythonWorkerSuite.getClass.getName.stripSuffix("$"),
        "child").redirectOutput(Redirect.INHERIT).start())
    } else None
    // Consume one request, then keep stdout open without returning a response.
    System.in.read()
    System.err.write(1)
    System.err.flush()
    child.foreach { process =>
      val pid = classOf[Process].getMethod("pid").invoke(process).asInstanceOf[java.lang.Long]
      val output = new DataOutputStream(System.err)
      output.writeLong(pid.longValue())
      output.flush()
    }
    if (args.lift(2).contains("true")) return
    Thread.sleep(60000L)
  }
}
