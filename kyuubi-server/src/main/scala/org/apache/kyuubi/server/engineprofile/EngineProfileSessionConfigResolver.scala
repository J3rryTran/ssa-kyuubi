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

import java.util.Locale

import org.apache.kyuubi.config.KyuubiConf
import org.apache.kyuubi.config.KyuubiReservedKeys._
import org.apache.kyuubi.server.compute._

case class PreparedProfileSession(
    configuration: Map[String, String],
    allocation: Option[ComputeAllocation],
    attachReservationId: Option[String] = None)

/** Called only after the frontend has authenticated and authorized any effective-user proxy. */
class EngineProfileSessionConfigResolver(
    conf: KyuubiConf,
    manager: () => Option[ComputeManager]) {

  import EngineProfileSessionConfigResolver._

  def prepare(
      authenticatedUser: String,
      sessionUser: String,
      configuration: Map[String, String]): PreparedProfileSession = {
    if (configuration.exists { case (key, value) => key == null || value == null }) {
      throw ComputeException.invalid("Session configuration keys and values must not be null")
    }
    configuration.keys.foreach { key =>
      val canonical = canonicalKey(key)
      if ((canonical.startsWith("kyuubi.compute.") && !ManagedKeys.contains(key)) ||
        canonical.startsWith("kyuubi.internal.") ||
        (key != canonical && canonical.startsWith("kyuubi.engine.profile.")) ||
        (CanonicalIdentityKeys.contains(canonical) && !IdentityKeys.contains(key))) {
        throw ComputeException.invalid("Client supplied a server-owned compute or identity key")
      }
    }
    if (ManagedSelectorKeys.exists(configuration.contains)) {
      return prepareManaged(authenticatedUser, sessionUser, configuration)
    }
    if (configuration.keys.exists(key =>
        canonicalKey(key).startsWith("kyuubi.engine.profile.") &&
          !Set(ProfileIdKey, ExpectedTokenKey).contains(key))) {
      throw ComputeException.unsupported(
        "Profile revisions and unbound run pins are unsupported; use a complete managed binding")
    }
    val selected = configuration.get(ProfileIdKey).map(_.trim)
    if (selected.isEmpty) {
      if (configuration.contains(ExpectedTokenKey)) {
        throw ComputeException.invalid("A Profile token requires a Profile ID")
      }
      if (conf.get(ComputeConf.COMPUTE_PROFILE_REQUIRED)) {
        throw ComputeException.invalid("An Engine Profile ID is required")
      }
      return PreparedProfileSession(configuration, None)
    }
    val profileId = selected.filter(_.nonEmpty).getOrElse {
      throw ComputeException.invalid("Engine Profile ID must not be empty")
    }
    if (Option(authenticatedUser).forall(_.trim.isEmpty) ||
      Option(sessionUser).forall(_.trim.isEmpty)) {
      throw ComputeException.accessDenied("An authenticated effective user is required")
    }
    val services = manager().getOrElse {
      throw new ComputeException(
        ComputeErrorCode.COMPUTE_DISABLED,
        "Standalone compute is disabled")
    }
    validateProfileConfiguration(configuration)
    configuration.filter { case (key, _) => ProxyKeys.contains(key) }.values.foreach { proxy =>
      if (proxy != sessionUser) {
        throw ComputeException.accessDenied(
          "The authorized effective user does not match proxy config")
      }
    }
    val principal = EngineProfilePrincipal(sessionUser, admin = false)
    services.engineProfiles.withAllocationSnapshot(profileId, principal) { snapshot =>
      configuration.get(ExpectedTokenKey).foreach { expected =>
        if (expected != EngineProfileToken(
            snapshot.profileId,
            snapshot.owner,
            snapshot.profileVersion)) {
          throw ComputeException.versionConflict("The selected Profile changed; reload it")
        }
      }
      val allocation = services.computeAllocations.acquireInteractive(
        principal,
        profileId,
        ComputeWorkloadType.SQL)
      // Classification is observational only. A browser cannot claim managed/NOTEBOOK privileges.
      val resolved = (configuration - ProfileIdKey - ExpectedTokenKey) ++
        services.computeAllocations.routingConfiguration(allocation) ++
        Map(KYUUBI_SESSION_REAL_USER_KEY -> authenticatedUser)
      PreparedProfileSession(resolved, Some(allocation))
    }
  }

  private def prepareManaged(
      authenticatedUser: String,
      sessionUser: String,
      configuration: Map[String, String]): PreparedProfileSession = {
    val services = manager().getOrElse {
      throw ComputeException.unsupported("Managed compute is unavailable")
    }
    services.managedCompute.requireRunner(authenticatedUser)
    val values = ManagedKeys.map { key =>
      val value = configuration.get(key).filter(_.trim.nonEmpty).getOrElse {
        throw ComputeException.invalid("A complete managed binding is required")
      }
      key -> value
    }.toMap
    val remaining = configuration -- ManagedKeys
    if (remaining.contains(ExpectedTokenKey)) {
      throw ComputeException.invalid(
        "Managed sessions use the allocation snapshot, not a Profile token")
    }
    validateProfileConfiguration(remaining)
    if (remaining.get("kyuubi.session.engine.launch.async").exists(_.equalsIgnoreCase("true"))) {
      throw ComputeException.invalid("Managed JOB sessions must open synchronously")
    }
    remaining.filter { case (key, _) => ProxyKeys.contains(key) }.values.foreach { proxy =>
      if (proxy != sessionUser) {
        throw ComputeException.accessDenied(
          "The authorized effective user does not match proxy config")
      }
    }
    val attach = services.computeBindings.reserveAttach(
      values(BindingIdKey),
      values(BindingTokenKey),
      values(AllocationIdKey),
      authenticatedUser,
      sessionUser,
      values(ProfileIdKey),
      values(RunIdKey),
      values(AttemptIdKey))
    PreparedProfileSession(
      remaining ++ attach.routingConfiguration ++
        Map(
          KYUUBI_SESSION_REAL_USER_KEY -> authenticatedUser,
          "kyuubi.session.engine.launch.async" -> "false"),
      Some(attach.allocation),
      Some(attach.reservation.id))
  }
}

object EngineProfileSessionConfigResolver {
  val ProfileIdKey = "kyuubi.engine.profile.id"
  val ExpectedTokenKey = "kyuubi.engine.profile.expected.token"
  val RunIdKey = "kyuubi.engine.profile.run.id"
  val AttemptIdKey = "kyuubi.compute.attempt.id"
  val AllocationIdKey = "kyuubi.compute.allocation.id"
  val BindingIdKey = "kyuubi.compute.binding.id"
  val BindingTokenKey = "kyuubi.compute.binding.token"

  val ManagedKeys: Set[String] =
    Set(ProfileIdKey, RunIdKey, AttemptIdKey, AllocationIdKey, BindingIdKey, BindingTokenKey)
  private val ManagedSelectorKeys =
    Set(AttemptIdKey, AllocationIdKey, BindingIdKey, BindingTokenKey)

  private val ProxyKeys = Set("hive.server2.proxy.user", "kyuubi.session.proxy.user")
  private val IdentityKeys = ProxyKeys ++ Set(
    KYUUBI_SESSION_REAL_USER_KEY,
    KYUUBI_CLIENT_IP_KEY,
    KYUUBI_SERVER_IP_KEY,
    KYUUBI_SESSION_CONNECTION_URL_KEY)
  private val CanonicalIdentityKeys = IdentityKeys.map(_.toLowerCase(Locale.ROOT))

  /** Match SessionManager's JDBC prefix normalization before checking protected keys. */
  private[server] def canonicalKey(key: String): String = {
    val value = key.trim.toLowerCase(Locale.ROOT)
    if (value.startsWith("set:")) {
      val rest = value.stripPrefix("set:")
      Seq("system:", "hiveconf:", "hivevar:", "metaconf:")
        .find(rest.startsWith).map(rest.stripPrefix).getOrElse(rest)
    } else {
      value
    }
  }

  private[server] def validateProfileConfiguration(config: Map[String, String]): Unit = {
    if (config.exists { case (key, value) => key == null || value == null }) {
      throw ComputeException.invalid("Session configuration keys and values must not be null")
    }
    config.keys.foreach { key =>
      val canonical = canonicalKey(key)
      val allowedControl = key == "kyuubi.session.engine.launch.async"
      val reserved =
        canonical.startsWith("kyuubi.compute.") ||
          canonical.startsWith("kyuubi.internal.") ||
          canonical.startsWith("kyuubi.engine.") ||
          canonical.startsWith("kyuubi.engineenv.") ||
          canonical.startsWith("kyuubi.session.engine.") ||
          canonical.startsWith("kyuubi.authentication.") ||
          canonical.startsWith("kyuubi.backend.") ||
          canonical.startsWith("kyuubi.frontend.") ||
          canonical == "kyuubi.session.idle.timeout" ||
          canonical == "kyuubi.operation.idle.timeout" ||
          canonical.startsWith("set:env:") ||
          canonical.startsWith("env:") ||
          (canonical.startsWith("spark.") && !canonical.startsWith("spark.sql.")) ||
          EngineProfileLaunchResolver.isStaticSqlKey(canonical)
      if (reserved && !allowedControl &&
        !Set(ProfileIdKey, ExpectedTokenKey).contains(key)) {
        throw ComputeException.invalid(s"Engine Profile sessions cannot override '$key'")
      }
    }
    config.get("kyuubi.session.engine.launch.async").foreach { value =>
      if (!Set("true", "false").contains(value.toLowerCase(Locale.ROOT))) {
        throw ComputeException.invalid("Engine launch async must be true or false")
      }
    }
  }
}
