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

import java.nio.file.Files
import java.util.concurrent.{Callable, CountDownLatch, Executors, TimeUnit}

import scala.collection.JavaConverters._

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HadoopPath}

import org.apache.kyuubi.{KyuubiException, KyuubiFunSuite}
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.ha.HighAvailabilityConf.{HA_ADDRESSES, HA_NAMESPACE}
import org.apache.kyuubi.server.compute.ComputeConf.{ENGINE_PROFILE_STORE_FS_PROBE_ENABLED, ENGINE_PROFILE_STORE_FS_ROOT}
import org.apache.kyuubi.zookeeper.{EmbeddedZookeeper, ZookeeperConf}

class S3EngineProfileStoreSuite extends KyuubiFunSuite {

  private val zkServer = new EmbeddedZookeeper()

  override def beforeAll(): Unit = {
    super.beforeAll()
    val conf = new KyuubiConf(false).set(ZookeeperConf.ZK_CLIENT_PORT, 0)
    zkServer.initialize(conf)
    zkServer.start()
  }

  override def afterAll(): Unit = {
    zkServer.stop()
    super.afterAll()
  }

  private def store(root: java.nio.file.Path, namespace: String): S3EngineProfileStore = {
    val conf = new KyuubiConf(false)
      .set(HA_ADDRESSES, zkServer.getConnectString)
      .set(HA_NAMESPACE, namespace)
      .set(ENGINE_PROFILE_STORE_FS_ROOT, root.toUri.toString)
      .set(ENGINE_PROFILE_STORE_FS_PROBE_ENABLED, false)
    S3EngineProfileStore.create(conf)
  }

  private def profile(
      id: String,
      owner: String = "alice",
      name: String = "heavy",
      generation: Long = 1L): EngineProfile =
    EngineProfile(
      profileId = id,
      name = name,
      subdomain = s"ep-$id",
      owner = owner,
      sparkConfig = Map("spark.driver.memory" -> "2g"),
      notebookRuntimeIdleTimeout = Some("PT10M"),
      engineIdleTimeout = Some("PT30M"),
      createdAt = 1L,
      updatedAt = 1L,
      version = generation)

  private def concurrently[A](actions: Seq[() => A]): Seq[A] = {
    val executor = Executors.newFixedThreadPool(actions.size)
    val ready = new CountDownLatch(actions.size)
    val start = new CountDownLatch(1)
    try {
      val calls = actions.map { action =>
        executor.submit(new Callable[A] {
          override def call(): A = {
            ready.countDown()
            assert(start.await(10, TimeUnit.SECONDS))
            action()
          }
        })
      }
      assert(ready.await(10, TimeUnit.SECONDS))
      start.countDown()
      calls.map(_.get(30, TimeUnit.SECONDS))
    } finally {
      start.countDown()
      executor.shutdownNow()
      executor.awaitTermination(5, TimeUnit.SECONDS)
    }
  }

  // Real coordination with two clients, but a local filesystem: NOT S3 lock-loss fencing proof.
  test("two store clients preserve concurrent creates and allow only one same-version update") {
    val root = Files.createTempDirectory("kyuubi-profile-p6-contention")
    val first = store(root, "s3-store-p6-contention")
    val second = store(root, "s3-store-p6-contention")
    try {
      first.initialize()
      second.initialize()
      concurrently(Seq(
        () => first.create(profile("one", name = "first")),
        () => second.create(profile("two", name = "second"))))
      assert(first.list("alice").map(_.profileId).toSet === Set("one", "two"))
      assert(second.list("alice").map(_.profileId).toSet === Set("one", "two"))

      val original = first.getOwned("one", "alice").get
      val updates = concurrently(Seq(
        () => first.update(original.copy(name = "winner-a"), original.version),
        () => second.update(original.copy(name = "winner-b"), original.version)))
      assert(updates.count(_.nonEmpty) === 1)
      val winner = updates.flatten.head
      assert(winner.version === original.version + 1L)
      assert(first.getOwned("one", "alice").contains(winner))
      assert(second.getOwned("one", "alice").contains(winner))
      assert(first.getOwned("two", "alice").exists(_.name == "second"))
      assert(first.list("bob").isEmpty)
    } finally {
      first.close()
      second.close()
    }
  }

  test("stores every profile of one owner in one shared document") {
    val root = Files.createTempDirectory("kyuubi-s3-engine-profile")
    val first = store(root, "s3-store-one")
    val second = store(root, "s3-store-one")
    try {
      first.initialize()
      second.initialize()
      val created = first.create(profile("one"))
      val secondCreated = first.create(profile("two", name = "light"))

      assert(second.list("alice").map(_.profileId).toSet === Set("one", "two"))
      val files = Files.list(root)
      try {
        assert(files.iterator().asScala.count(_.getFileName.toString.endsWith(".json")) === 1)
      } finally files.close()

      val updated = second.update(
        secondCreated.copy(sparkConfig = Map("spark.driver.memory" -> "8g")),
        secondCreated.version)
      assert(updated.exists(_.sparkConfig("spark.driver.memory") === "8g"))
      assert(first.getOwned(secondCreated.profileId, "alice").exists(_.version === 2L))
      assert(first.update(secondCreated, secondCreated.version).isEmpty)
      assert(second.getOwned(created.profileId, "alice").exists(_.profileId == created.profileId))
    } finally {
      first.close()
      second.close()
    }
  }

  test("rejects duplicate owner name while allowing another owner") {
    val root = Files.createTempDirectory("kyuubi-s3-engine-profile-owner")
    val engineProfiles = store(root, "s3-store-owner")
    try {
      engineProfiles.initialize()
      engineProfiles.create(profile("one"))
      intercept[KyuubiException] {
        engineProfiles.create(profile("two"))
      }
      engineProfiles.create(profile("two", owner = "bob"))
      assert(engineProfiles.list("bob").map(_.profileId) === Seq("two"))
    } finally engineProfiles.close()
  }

  test("owner coordination lock is reentrant for guarded service mutations") {
    val root = Files.createTempDirectory("kyuubi-s3-engine-profile-reentrant")
    val engineProfiles = store(root, "s3-store-reentrant")
    try {
      engineProfiles.initialize()
      engineProfiles.create(profile("one"))
      engineProfiles.withOwnerLock("alice") {
        engineProfiles.withOwnerLock("alice") {
          val current = engineProfiles.getOwned("one", "alice").get
          val updated = engineProfiles.update(
            current.copy(sparkConfig = Map("spark.driver.memory" -> "4g")),
            current.version)
          assert(updated.exists(_.sparkConfig("spark.driver.memory") === "4g"))
        }
      }
    } finally engineProfiles.close()
  }

  test("native JSON roundtrip, stale CAS and legacy missing fields preserve configuration") {
    val root = Files.createTempDirectory("kyuubi-profile-native-json")
    val first = store(root, "s3-native-json")
    val second = store(root, "s3-native-json")
    try {
      first.initialize()
      second.initialize()
      val native = first.create(profile("native").copy(
        acceleration = EngineProfileAcceleration.GLUTEN_VELOX,
        nativeMemoryPerExecutor = Some("2g")))
      assert(second.getById(native.profileId).contains(native))
      val off = second.update(
        native.copy(acceleration = EngineProfileAcceleration.NONE, nativeMemoryPerExecutor = None),
        native.version).get
      assert(first.update(native, native.version).isEmpty)
      assert(first.getById(off.profileId).contains(off))
      // Remove just the new properties to represent a genuine pre-Task-3 owner document.
      val files = Files.list(root)
      val path =
        try files.iterator().asScala.find(_.toString.endsWith(".json")).get
        finally files.close()
      val mapper = new ObjectMapper
      val document = mapper.readTree(Files.readAllBytes(path))
      val oldProfile = document.path("profiles").get(0)
        .asInstanceOf[com.fasterxml.jackson.databind.node.ObjectNode]
      oldProfile.remove("acceleration")
      oldProfile.remove("nativeMemoryPerExecutor")
      // The store uses Hadoop LocalFileSystem, which maintains a companion .crc file.
      // Write the legacy fixture through the same API so its checksum remains consistent.
      // Do not disable checksum validation or close the cached filesystem shared with the store.
      val hadoopPath = new HadoopPath(path.toUri)
      val output = hadoopPath.getFileSystem(new Configuration()).create(hadoopPath, true)
      try output.write(mapper.writeValueAsBytes(document))
      finally output.close()
      val legacy = second.getById(off.profileId).get
      assert(legacy.acceleration === EngineProfileAcceleration.NONE)
      assert(legacy.nativeMemoryPerExecutor.isEmpty)
      assert(legacy.version === off.version)
    } finally {
      first.close()
      second.close()
    }
  }
}
