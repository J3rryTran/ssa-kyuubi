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

package org.apache.kyuubi.server.api.v1

import com.fasterxml.jackson.databind.ObjectMapper
import org.mockito.Mockito.when
import org.scalatestplus.mockito.MockitoSugar.mock

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.config.KyuubiReservedKeys.KYUUBI_SESSION_REAL_USER_KEY
import org.apache.kyuubi.server.KyuubiRestFrontendService
import org.apache.kyuubi.server.api.{ComputeExceptionMapper, ComputePreconditionException}
import org.apache.kyuubi.server.compute.{ComputeErrorCode, ComputeException}
import org.apache.kyuubi.server.engineprofile.{EngineProfile, EngineProfileService, EngineProfileStore, EngineProfileToken}
import org.apache.kyuubi.session.Session

class ComputeSessionAccessSuite extends KyuubiFunSuite {
  test("obsolete false flag cannot bypass handle ownership or malformed handle checks") {
    val fe = mock[KyuubiRestFrontendService]
    when(fe.getConf).thenReturn(new KyuubiConf(false).set("kyuubi.compute.enabled", "false"))
    when(fe.getRealUser()).thenReturn("bob")
    when(fe.securityEnabled).thenReturn(true)
    when(fe.isAdministrator("bob")).thenReturn(false)
    val session = mock[Session]
    when(session.user).thenReturn("alice")
    when(session.conf).thenReturn(Map.empty[String, String])
    assert(!ComputeSessionAccess.visible(fe, session))
    val sessionError = intercept[ComputeException] {
      ComputeSessionAccess.session(fe, "invalid-session")
    }
    assert(sessionError.code === ComputeErrorCode.INVALID_REQUEST)
    val operationError = intercept[ComputeException] {
      ComputeSessionAccess.operation(fe, "invalid-operation")
    }
    assert(operationError.code === ComputeErrorCode.INVALID_REQUEST)
  }

  test("session ownership distinguishes effective owner, authenticated proxy and unrelated user") {
    val session = mock[Session]
    when(session.user).thenReturn("alice")
    when(session.conf).thenReturn(Map(KYUUBI_SESSION_REAL_USER_KEY -> "trusted-service"))
    assert(ComputeSessionAccess.allowed("alice", false, session))
    assert(ComputeSessionAccess.allowed("trusted-service", false, session))
    assert(!ComputeSessionAccess.allowed("bob", false, session))
    assert(ComputeSessionAccess.allowed("operator", true, session))
  }

  test("missing real-user metadata does not allow another user to use a handle") {
    val session = mock[Session]
    when(session.user).thenReturn("alice")
    when(session.conf).thenReturn(Map.empty[String, String])
    assert(!ComputeSessionAccess.allowed("bob", false, session))
  }

  private def profile: EngineProfile = EngineProfile(
    "profile-one",
    "heavy",
    "ep-profile-one",
    "alice",
    Map(
      "spark.driver.memory" -> "2g",
      "spark.hadoop.fs.s3a.secret.key" -> "must-not-be-exposed"),
    Some("PT15M"),
    Some("PT30M"),
    1L,
    1L)

  test("safe API projection excludes internal version, subdomain and non-resource settings") {
    val service = new EngineProfileService(new KyuubiConf(false), mock[EngineProfileStore])
    val projected = EngineProfileRequests.view(profile, service)
    assert(projected.sparkConfig === Map("spark.driver.memory" -> "2g"))
    assert(projected.profileToken === EngineProfileToken(profile))
    assert(EngineProfileToken(profile.copy(version = 2L)) != projected.profileToken)
    assert(EngineProfileToken(profile.copy(owner = "bob")) != projected.profileToken)
  }

  test("preconditions require the exact token for this owner and current configuration") {
    val current = profile
    val missing = intercept[ComputePreconditionException] {
      EngineProfileRequests.expectedVersion(current, null)
    }
    assert(missing.status === 428)
    val stale = intercept[ComputePreconditionException] {
      EngineProfileRequests.expectedVersion(current, "*")
    }
    assert(stale.status === 412)
    val quoted = "\"" + EngineProfileToken(current) + "\""
    assert(EngineProfileRequests.expectedVersion(current, quoted) === current.version)
  }

  test("Profile, handle, conflict and dependency errors never become authentication failures") {
    val expected = Seq(
      ComputeErrorCode.PROFILE_NOT_FOUND -> (404 -> "PROFILE_NOT_FOUND"),
      ComputeErrorCode.SESSION_NOT_FOUND -> (404 -> "SESSION_NOT_FOUND"),
      ComputeErrorCode.OPERATION_NOT_FOUND -> (404 -> "OPERATION_NOT_FOUND"),
      ComputeErrorCode.ACCESS_DENIED -> (403 -> "ACCESS_DENIED"),
      ComputeErrorCode.VERSION_CONFLICT -> (409 -> "PROFILE_STALE"),
      ComputeErrorCode.COMPUTE_ACTIVE -> (409 -> "COMPUTE_ACTIVE"),
      ComputeErrorCode.DEPENDENCY_UNAVAILABLE -> (503 -> "GATEWAY_UNAVAILABLE"))
    expected.foreach { case (code, response) =>
      val error = new ComputeException(code, "safe error")
      assert(ComputeExceptionMapper.classify(error) === response)
    }
  }

  test("request parsing rejects unknown fields and accepts only string Spark settings") {
    val mapper = new ObjectMapper
    intercept[ComputeException] {
      EngineProfileRequests.parse(mapper.readTree(
        """{"name":"profile","allocationId":"forged"}"""))
    }
    intercept[ComputeException] {
      EngineProfileRequests.parse(mapper.readTree(
        """{"name":"profile","sparkConfig":{"spark.driver.cores":2}}"""))
    }
    val parsed = EngineProfileRequests.parse(mapper.readTree(
      """{"name":"profile","sparkConfig":{"spark.driver.cores":"2"}}"""))
    assert(parsed.getSparkConfig.get("spark.driver.cores") === "2")
  }
}
