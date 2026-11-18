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

package org.apache.kyuubi.auth.oidc

import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Date
import java.util.concurrent.atomic.AtomicInteger
import javax.security.sasl.AuthenticationException

import com.nimbusds.jose.{JOSEObjectType, JWSAlgorithm, JWSHeader, PlainHeader}
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.{JWKSet, RSAKey}
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.{JWTClaimsSet, PlainJWT, SignedJWT}
import com.sun.net.httpserver.{HttpExchange, HttpHandler, HttpServer}

import org.apache.kyuubi.KyuubiFunSuite
import org.apache.kyuubi.config.KyuubiConf

class JwtPasswordAuthenticationProviderSuite extends KyuubiFunSuite {

  private val keyId = "test-key"
  private var rsaKey: RSAKey = _
  private var otherKey: RSAKey = _
  private var server: HttpServer = _
  private var issuer: String = _
  private val audience = "kyuubi-test"

  private val discoveryRequestCount = new AtomicInteger(0)
  private val jwksRequestCount = new AtomicInteger(0)

  override def beforeAll(): Unit = {
    super.beforeAll()
    rsaKey = new RSAKeyGenerator(2048).keyID(keyId).generate()
    otherKey = new RSAKeyGenerator(2048).keyID(keyId).generate()

    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
    val port = server.getAddress.getPort
    issuer = s"http://127.0.0.1:$port"
    val jwksJson = new JWKSet(rsaKey.toPublicJWK).toString

    server.createContext(
      "/jwks",
      countingJsonHandler(jwksJson, jwksRequestCount))
    server.createContext(
      "/.well-known/openid-configuration",
      countingJsonHandler(
        s"""{"issuer":"$issuer","jwks_uri":"$issuer/jwks"}""",
        discoveryRequestCount))
    server.setExecutor(null)
    server.start()

    JwtPasswordAuthenticationProvider.resetVerifier()
  }

  override def afterAll(): Unit = {
    if (server != null) server.stop(0)
    JwtPasswordAuthenticationProvider.resetVerifier()
    super.afterAll()
  }

  override def beforeEach(): Unit = {
    super.beforeEach()
    // Each test chooses its own policy; keep the singleton cached within a test only.
    JwtPasswordAuthenticationProvider.resetVerifier()
  }

  private def countingJsonHandler(
      body: String,
      counter: AtomicInteger): HttpHandler = new HttpHandler {
    override def handle(exchange: HttpExchange): Unit = {
      counter.incrementAndGet()
      val bytes = body.getBytes(StandardCharsets.UTF_8)
      exchange.getResponseHeaders.set("Content-Type", "application/json")
      exchange.sendResponseHeaders(200, bytes.length)
      val os = exchange.getResponseBody
      os.write(bytes)
      os.close()
    }
  }

  private def baseConf(extra: Map[String, String] = Map.empty): KyuubiConf = {
    val conf = new KyuubiConf(false)
    conf.set(JwtTokenAuthenticationProvider.ISSUER, issuer)
    conf.set(JwtTokenAuthenticationProvider.AUDIENCE, audience)
    conf.set(JwtTokenAuthenticationProvider.CONNECT_TIMEOUT_MS, "5000")
    conf.set(JwtTokenAuthenticationProvider.READ_TIMEOUT_MS, "5000")
    // Business tests use RFC 9068 tokens; default-policy tests explicitly unset this key.
    conf.set(JwtTokenAuthenticationProvider.EXPECTED_TYP, "at+jwt")
    extra.foreach { case (k, v) => conf.set(k, v) }
    conf
  }

  private def signedToken(
      signer: RSAKey = rsaKey,
      iss: String = null,
      aud: String = audience,
      username: Option[String] = Some("alice"),
      expMillisFromNow: Long = 600000L,
      iatMillisFromNow: Long = 0L,
      typ: String = null): String = {
    val now = System.currentTimeMillis()
    val builder = new JWTClaimsSet.Builder()
      .subject("alice-subject")
      .issuer(if (iss == null) issuer else iss)
      .audience(aud)
      .expirationTime(new Date(now + expMillisFromNow))
      .issueTime(new Date(now + iatMillisFromNow))
    username.foreach(u => builder.claim("preferred_username", u))
    val headerBuilder = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(keyId)
    if (typ != null) headerBuilder.`type`(new JOSEObjectType(typ))
    val jwt = new SignedJWT(headerBuilder.build(), builder.build())
    jwt.sign(new RSASSASigner(signer))
    jwt.serialize()
  }

  private def assertNimbusTypePolicy(conf: KyuubiConf): Unit = {
    JwtPasswordAuthenticationProvider.resetVerifier()
    try {
      val provider = new JwtPasswordAuthenticationProvider(conf)
      Seq("JWT", null).foreach { typ =>
        assert(provider.authenticateAndResolve("alice", signedToken(typ = typ)) === "alice")
      }
      Seq("at+jwt", "custom+jwt").foreach { typ =>
        val error = intercept[AuthenticationException] {
          provider.authenticate("alice", signedToken(typ = typ))
        }
        assert(error.getMessage.contains("JOSE header typ"))
      }
    } finally {
      JwtPasswordAuthenticationProvider.resetVerifier()
    }
  }

  test("1. valid access token authenticates and matches user") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())
    provider.authenticate("alice", signedToken(typ = "at+jwt"))
    assert(provider.authenticateAndResolve("alice", signedToken(typ = "at+jwt")) === "alice")
  }

  test("1b. user placeholder aliases (token, empty, null) resolve to token user") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())
    val token = signedToken(typ = "at+jwt")
    // User alias 'token'
    assert(provider.authenticateAndResolve("token", token) === "alice")
    // Empty user
    assert(provider.authenticateAndResolve("", token) === "alice")
    assert(provider.authenticateAndResolve("  ", token) === "alice")
    // Null user
    assert(provider.authenticateAndResolve(null, token) === "alice")
  }

  test("1c. custom user aliases are honored") {
    val conf = baseConf(Map(
      JwtPasswordAuthenticationProvider.PASSWORD_USER_ALIASES -> "token, custom-placeholder"
    ))
    val provider = new JwtPasswordAuthenticationProvider(conf)
    val token = signedToken(typ = "at+jwt")
    assert(provider.authenticateAndResolve("custom-placeholder", token) === "alice")
  }

  test("1d. Bearer prefix in password field is stripped and accepted") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())
    val tokenWithPrefix = s"Bearer ${signedToken(typ = "at+jwt")}"
    assert(provider.authenticateAndResolve("token", tokenWithPrefix) === "alice")
    val lowerPrefix = s"bearer ${signedToken(typ = "at+jwt")}"
    assert(provider.authenticateAndResolve("alice", lowerPrefix) === "alice")
  }

  test("1e. password.enabled=false rejects any password with Deny message") {
    val conf = baseConf(Map(
      JwtPasswordAuthenticationProvider.PASSWORD_ENABLED -> "false"
    ))
    val provider = new JwtPasswordAuthenticationProvider(conf)
    val e = intercept[AuthenticationException] {
      provider.authenticate("alice", signedToken(typ = "at+jwt"))
    }
    assert(e.getMessage.contains("Password authentication is disabled; use OIDC/JWT bearer"))
  }

  test("2. valid access token with mismatching user is rejected") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())
    val e = intercept[AuthenticationException] {
      provider.authenticate("bob", signedToken(typ = "at+jwt"))
    }
    assert(e.getMessage.contains("does not match"))
  }

  test("3. plain password or non-jwt is rejected with informative message") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())
    Seq(
      "plainpassword",
      "only.two.parts.extra.parts",
      "onepart",
      "",
      "   ",
      null).foreach { pw =>
      val e = intercept[AuthenticationException] {
        provider.authenticate("alice", pw)
      }
      assert(e.getMessage.contains("pass an OIDC access token"))
    }
  }

  test("4. invalid tokens (expired, wrong iss, wrong aud, bad signature, alg=none) are rejected") {
    val provider = new JwtPasswordAuthenticationProvider(baseConf())

    // Expired
    val expired = intercept[AuthenticationException] {
      provider.authenticate("alice", signedToken(expMillisFromNow = -60000L, typ = "at+jwt"))
    }
    assert(expired.getMessage.contains("Expired JWT"))

    // Wrong issuer
    val wrongIssuer = intercept[AuthenticationException] {
      provider.authenticate("alice", signedToken(iss = "https://evil.example.com", typ = "at+jwt"))
    }
    assert(wrongIssuer.getMessage.contains("not in accepted issuers"))

    // Wrong audience
    val wrongAudience = intercept[AuthenticationException] {
      provider.authenticate("alice", signedToken(aud = "some-other-audience", typ = "at+jwt"))
    }
    assert(wrongAudience.getMessage.contains("audience rejected"))

    // Bad signature
    val badSignature = intercept[AuthenticationException] {
      provider.authenticate("alice", signedToken(signer = otherKey, typ = "at+jwt"))
    }
    assert(badSignature.getMessage.contains("Invalid signature"))

    // alg=none
    val now = System.currentTimeMillis()
    val claims = new JWTClaimsSet.Builder()
      .subject("alice-subject")
      .issuer(issuer)
      .audience(audience)
      .expirationTime(new Date(now + 600000L))
      .issueTime(new Date(now))
      .claim("preferred_username", "alice")
      .build()
    val header = new PlainHeader.Builder().`type`(new JOSEObjectType("at+jwt")).build()
    val plain = new PlainJWT(header, claims).serialize()
    val unsigned = intercept[AuthenticationException] {
      provider.authenticate("alice", plain)
    }
    // An empty signature segment is rejected by the password provider before JWT verification.
    assert(unsigned.getMessage.contains("pass an OIDC access token"))
  }

  test("unset expected.typ retains the Nimbus JWT or absent type policy") {
    assertNimbusTypePolicy(baseConf().unset(JwtTokenAuthenticationProvider.EXPECTED_TYP))
  }

  test("empty or whitespace expected.typ retains Nimbus type checking") {
    Seq("", "   ").foreach { value =>
      assertNimbusTypePolicy(baseConf(Map(JwtTokenAuthenticationProvider.EXPECTED_TYP -> value)))
    }
  }

  test("configured expected.typ JWT rejects at+jwt and missing types") {
    val provider = new JwtPasswordAuthenticationProvider(
      baseConf(Map(JwtTokenAuthenticationProvider.EXPECTED_TYP -> "JWT")))
    assert(provider.authenticateAndResolve("alice", signedToken(typ = "JWT")) === "alice")
    Seq("at+jwt", null).foreach { typ =>
      val error = intercept[AuthenticationException] {
        provider.authenticate("alice", signedToken(typ = typ))
      }
      assert(error.getMessage.contains("JOSE header typ"))
    }
  }

  test("configured expected.typ rejects a mismatching token") {
    // The verifier is a JVM-wide singleton built from the first conf it sees; rebuild it so
    // this conf takes effect, and reset afterwards so later tests get the default conf.
    JwtPasswordAuthenticationProvider.resetVerifier()
    try {
      val provider = new JwtPasswordAuthenticationProvider(
        baseConf(Map(JwtTokenAuthenticationProvider.EXPECTED_TYP -> "at+jwt")))
      Seq("JWT", "custom+jwt", null).foreach { typ =>
        val error = intercept[AuthenticationException] {
          provider.authenticate("alice", signedToken(typ = typ))
        }
        assert(error.getMessage.contains("JOSE header typ"))
      }
      assert(provider.authenticateAndResolve("alice", signedToken(typ = "at+jwt")) === "alice")
    } finally {
      JwtPasswordAuthenticationProvider.resetVerifier()
    }
  }

  test("5. authenticating 1000 times only fetches discovery and JWKS once") {
    val token = signedToken(typ = "at+jwt")
    val beforeDiscovery = discoveryRequestCount.get()
    val beforeJwks = jwksRequestCount.get()

    for (_ <- 1 to 1000) {
      val provider = new JwtPasswordAuthenticationProvider(baseConf())
      provider.authenticate("alice", token)
    }

    val afterDiscovery = discoveryRequestCount.get()
    val afterJwks = jwksRequestCount.get()

    // Since the verifier singleton is reused, no additional discovery or JWKS fetch occurs
    assert(afterDiscovery - beforeDiscovery <= 1)
    assert(afterJwks - beforeJwks <= 1)
  }

  test("null conf throws IllegalStateException") {
    val provider = new JwtPasswordAuthenticationProvider()
    intercept[IllegalStateException] {
      provider.authenticate("alice", signedToken(typ = "at+jwt"))
    }
  }
}
