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

import java.util.concurrent.{CountDownLatch, TimeUnit}

import scala.concurrent.duration._

import org.apache.kyuubi.KyuubiFunSuite

class ThreadUtilsSuite extends KyuubiFunSuite {

  test("workers shut down their own executor without awaiting themselves") {
    val executors = Seq(
      ThreadUtils.newDaemonSingleThreadScheduledExecutor("self-stop-scheduled"),
      ThreadUtils.newDaemonFixedThreadPool(1, "self-stop-fixed"),
      ThreadUtils.newDaemonCachedThreadPool("self-stop-cached"),
      ThreadUtils.newDaemonQueuedThreadPool(1, 1, 1000, "self-stop-queued"))
    try {
      executors.foreach { executor =>
        val result = executor.submit(new java.util.concurrent.Callable[Long] {
          override def call(): Long = {
            val started = System.nanoTime()
            ThreadUtils.shutdown(executor, 3.seconds)
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
          }
        })
        assert(result.get(1, TimeUnit.SECONDS) < 500)
        assert(executor.awaitTermination(1, TimeUnit.SECONDS))
      }
    } finally {
      executors.foreach(_.shutdownNow())
    }
  }

  test("shutdown interrupts tasks that exceed the grace period") {
    val executor = ThreadUtils.newDaemonFixedThreadPool(1, "bounded-shutdown")
    val entered = new CountDownLatch(1)
    val interrupted = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    executor.execute(() => {
      entered.countDown()
      try release.await()
      catch { case _: InterruptedException => interrupted.countDown() }
    })
    try {
      assert(entered.await(1, TimeUnit.SECONDS))
      ThreadUtils.shutdown(executor, 50.milliseconds)
      assert(interrupted.await(1, TimeUnit.SECONDS))
      assert(executor.awaitTermination(1, TimeUnit.SECONDS))
    } finally {
      release.countDown()
      executor.shutdownNow()
    }
  }

  test("New daemon single thread scheduled executor for shutdown") {
    val service = ThreadUtils.newDaemonSingleThreadScheduledExecutor("ThreadUtilsTest")
    @volatile var threadName = ""
    service.submit(new Runnable {
      override def run(): Unit = {
        threadName = Thread.currentThread().getName
      }
    })
    service.shutdown()
    service.awaitTermination(10, TimeUnit.SECONDS)
    assert(threadName startsWith "ThreadUtilsTest")
  }

  test("New daemon single thread scheduled executor for shutdownNow") {
    val service = ThreadUtils.newDaemonSingleThreadScheduledExecutor("ThreadUtilsTest")
    @volatile var threadName = ""
    service.submit(new Runnable {
      override def run(): Unit = {
        threadName = Thread.currentThread().getName
      }
    })
    service.shutdownNow()
    service.awaitTermination(10, TimeUnit.SECONDS)
    assert(threadName startsWith "")
  }

  test("New daemon single thread scheduled executor for cancel delayed tasks") {
    val service = ThreadUtils.newDaemonSingleThreadScheduledExecutor("ThreadUtilsTest", false)
    @volatile var threadName = ""
    service.submit(new Runnable {
      override def run(): Unit = {
        threadName = Thread.currentThread().getName
      }
    })
    service.shutdown()
    service.awaitTermination(10, TimeUnit.SECONDS)
    assert(threadName startsWith "")
  }
}
