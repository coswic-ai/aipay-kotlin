package ai.coswic.aipay

import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectTest {
  // Authorization URL

  @Test
  fun connectUrlCarriesPkceStateAndEveryParameter() {
    val request = AIPayConnect.createConnectUrl(testConfig)
    val url = URI(request.url)
    assertEquals("https", url.scheme)
    assertEquals("auth.aipay.test", url.host)
    assertEquals("/oauth2/auth", url.path)
    val items = queryOf(request.url)
    assertEquals("client-123", items["client_id"])
    assertEquals("code", items["response_type"])
    assertEquals("openid email ai.chat.create wallet.charge offline_access", items["scope"])
    assertEquals("com.example.aidd:/oauth/callback", items["redirect_uri"])
    assertEquals("S256", items["code_challenge_method"])
    assertEquals("aipay-api", items["audience"])
    assertEquals(request.state, items["state"])
    assertEquals(AIPayCrypto.codeChallenge(request.codeVerifier), items["code_challenge"])
    assertEquals(43, request.codeVerifier.length)
    assertEquals(22, request.state.length)
    // Spaces as %20 and the redirect URI's ':' and '/' escaped: one reading for every server.
    val query = url.rawQuery
    assertTrue(query.contains("scope=openid%20email%20ai.chat.create%20wallet.charge%20offline_access"), query)
    assertTrue(query.contains("redirect_uri=com.example.aidd%3A%2Foauth%2Fcallback"), query)

    val again = AIPayConnect.createConnectUrl(testConfig)
    assertNotEquals(request.state, again.state)
    assertNotEquals(request.codeVerifier, again.codeVerifier)
  }

  @Test
  fun authOriginPathIsReplacedAndInsecureOriginsRefused() {
    assertEquals("/oauth2/auth", URI(AIPayConnect.createConnectUrl(testConfig.copy(authOrigin = "https://auth.aipay.test/some/path?x=1")).url).path)
    assertEquals(4444, URI(AIPayConnect.createConnectUrl(testConfig.copy(authOrigin = "http://127.0.0.1:4444")).url).port)
    for (origin in listOf("http://auth.aipay.test", "auth.aipay.test", "ftp://auth.aipay.test", "")) {
      val error = assertFailsWith<ConnectError>(origin) { AIPayConnect.createConnectUrl(testConfig.copy(authOrigin = origin)) }
      assertEquals(ConnectError.Kind.CONFIGURATION, error.kind)
    }
    assertEquals(ConnectError.Kind.CONFIGURATION, assertFailsWith<ConnectError> { AIPayConnect.createConnectUrl(testConfig.copy(clientId = "")) }.kind)
  }

  @Test
  fun signInOnlyScopes() {
    val url = AIPayConnect.createConnectUrl(testConfig.copy(scopes = listOf("openid", "email"))).url
    assertTrue(url.contains("scope=openid%20email&"), url)
  }

  // Redirect URIs (the registration rule's own vectors)

  @Test
  fun redirectUriRule() {
    val nativeOk =
      listOf(
        "com.example.aidd:/oauth/callback",
        "com.example.aidd://oauth/callback",
        "tw.com.aidd.app:/cb",
        "com.example-app.ios:/cb?x=1",
        "com.123app.x:/cb",
        "com.example.app:/cb%20x",
      )
    val nativeBad =
      listOf(
        "aidd:/cb",
        "myapp://callback",
        "javascript:alert(1)",
        "javascript:/x",
        "data:text/html,x",
        "file:///etc/passwd",
        "ftp://127.0.0.1/cb",
        "app.example.com:443/cb",
        "Com.Example.App:/cb",
        "com.example.app:/cb#frag",
        "com.example.app://user:pw@cb/x",
        "com.example.app://@cb/x",
        "com..example:/cb",
        "com.example-:/cb",
        "-com.example:/cb",
        "1com.example:/cb",
        "com.example+x.app:/cb",
        "com.example.app:/c b",
        "com.example.app:/cb\n",
        "com.example.app:/cb\t",
        "com.example.app:/é",
        "com.example.app:/*",
        "com.example.app:",
        "com.example.app:/",
        "com.example.app://",
        "com.example.app:cb",
        "com.example.app:/cb%2",
        "com.example.app:/a\\b",
        "com.example.app:/\"x\"",
        "com.example.app:/<x>",
        "com.example.app:/" + "a".repeat(PRIVATE_USE_MAX_LENGTH),
      )
    for (uri in nativeOk) {
      assertTrue(isPrivateUseRedirectUri(uri), uri)
      assertNull(redirectUriProblem(uri), uri)
    }
    for (uri in nativeBad) {
      assertFalse(isPrivateUseRedirectUri(uri), uri)
      assertNotNull(redirectUriProblem(uri), uri)
    }
    for (uri in listOf("https://app.example.com/cb", "http://127.0.0.1:4567/callback", "http://localhost:3000/auth/aipay/callback")) {
      assertNull(redirectUriProblem(uri), uri)
    }
    for (uri in listOf("http://evil.example.com/cb", "http://[::1]:3000/cb", "ftp://127.0.0.1/x", "not a url", "")) {
      assertNotNull(redirectUriProblem(uri), uri)
    }
    assertTrue(isReverseDomainScheme("com.example"))
    assertFalse(isReverseDomainScheme("com"))
    assertFalse(isReverseDomainScheme("com."))
    assertFalse(isReverseDomainScheme(".com"))
    assertFalse(isReverseDomainScheme("com.exa_mple"))
  }

  @Test
  fun unregistrableRedirectUriIsRefusedBeforeTheBrowserOpens() {
    val error = assertFailsWith<ConnectError> { AIPayConnect.createConnectUrl(testConfig.copy(redirectUri = "myapp://callback")) }
    assertEquals(ConnectError.Kind.CONFIGURATION, error.kind)
    assertTrue(error.message!!.contains("reverse-domain"))
  }

  @Test
  fun callbackMatching() {
    val custom = "com.example.aidd:/oauth/callback"
    assertTrue(callbackMatches("com.example.aidd:/oauth/callback?code=c&state=s", custom))
    assertTrue(callbackMatches("COM.EXAMPLE.AIDD:/oauth/callback?code=c", custom))
    assertFalse(callbackMatches("com.example.aidd:/other?code=c", custom))
    assertFalse(callbackMatches("com.evil.aidd:/oauth/callback?code=c", custom))
    val hosted = "com.example.aidd://oauth/callback"
    assertTrue(callbackMatches("com.example.aidd://oauth/callback?code=c", hosted))
    assertFalse(callbackMatches("com.example.aidd://evil/callback?code=c", hosted))
    val link = "https://app.example.com/auth/aipay"
    assertTrue(callbackMatches("https://app.example.com/auth/aipay?code=c", link))
    assertTrue(callbackMatches("https://app.example.com:443/auth/aipay?code=c", link))
    assertFalse(callbackMatches("https://evil.example.com/auth/aipay?code=c", link))
    assertFalse(callbackMatches("http://app.example.com/auth/aipay?code=c", link))
    assertFalse(callbackMatches("not a url", link))
  }

  @Test
  fun queryItemsAreStrict() {
    val items = queryItems("com.example.aidd:/cb?code=a%2Bb+c&code=second&state=%E5%8F%B0&bad=%zz&empty#code=fragment")
    assertEquals("a+b c", items["code"], "the first value wins; %2B is a plus and + a space (form encoding)")
    assertEquals("台", items["state"])
    assertNull(items["bad"], "a malformed escape is dropped")
    assertEquals("", items["empty"])
    assertTrue(queryItems("com.example.aidd:/cb").isEmpty())
  }

  // Callback and code exchange

  @Test
  fun handleCallbackExchangesTheCode() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, tokenJson("at-1", "rt-1", "id-1")) })
    val saved = AIPayConnect.createConnectUrl(testConfig)
    val before = System.currentTimeMillis()
    val tokens =
      AIPayConnect.handleCallback(testConfig, "com.example.aidd:/oauth/callback?code=the-code&state=${saved.state}&scope=openid", saved, transport)
    assertEquals("at-1", tokens.accessToken)
    assertEquals("rt-1", tokens.refreshToken)
    assertEquals("id-1", tokens.idToken)
    assertEquals(900L, tokens.expiresInSeconds)
    assertEquals("bearer", tokens.tokenType)
    assertEquals(listOf("openid", "email", "ai.chat.create", "wallet.charge", "offline_access"), tokens.grantedScopes)
    assertTrue(assertNotNull(tokens.expiresAtMillis) - before >= 899_000)

    val request = transport.requests.first()
    assertEquals("POST", request.method)
    assertEquals("https://auth.aipay.test/oauth2/token", request.url)
    assertEquals("application/x-www-form-urlencoded", request.header("Content-Type"))
    assertNull(request.header("Authorization"), "a public client sends no secret")
    assertEquals(
      mapOf(
        "grant_type" to "authorization_code", "client_id" to "client-123",
        "redirect_uri" to "com.example.aidd:/oauth/callback", "code" to "the-code", "code_verifier" to saved.codeVerifier,
      ),
      request.form,
    )
  }

  @Test
  fun callbackChecksComeBeforeAnyNetworkCall() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, tokenJson("at")) })
    val saved = AIPayConnect.createConnectUrl(testConfig)
    val base = "com.example.aidd:/oauth/callback"
    val cases =
      listOf(
        Triple("$base?error=access_denied&error_description=The%20user%20declined&state=${saved.state}", saved, ConnectError.Kind.AUTHORIZATION_FAILED),
        Triple("$base?code=c&state=${saved.state}", null, ConnectError.Kind.MISSING_FLOW_STATE),
        Triple("$base?code=c&state=other", saved, ConnectError.Kind.STATE_MISMATCH),
        Triple("$base?code=c", saved, ConnectError.Kind.STATE_MISMATCH),
        Triple("$base?state=${saved.state}", saved, ConnectError.Kind.MISSING_CODE),
        Triple("com.example.other:/oauth/callback?code=c&state=${saved.state}", saved, ConnectError.Kind.REDIRECT_MISMATCH),
      )
    for ((url, flow, kind) in cases) {
      val error = assertIs<ConnectError>(thrown { AIPayConnect.handleCallback(testConfig, url, flow, transport) }, url)
      assertEquals(kind, error.kind, url)
      assertEquals(400, error.status, url)
    }
    val denied = assertIs<ConnectError>(thrown { AIPayConnect.handleCallback(testConfig, cases[0].first, saved, transport) })
    assertEquals("access_denied", denied.oauthError)
    assertEquals("The user declined", denied.body)
    assertTrue(transport.requests.isEmpty())
  }

  @Test
  fun tokenEndpointErrors() = blocking {
    val rejected =
      MockTransport.of({ jsonResponse(400, """{"error":"invalid_grant","error_description":"The provided authorization grant is invalid"}""") })
    val error = assertIs<ConnectError>(thrown { AIPayConnect.exchangeCode(testConfig, "c", "v", rejected) })
    assertEquals(ConnectError.Kind.TOKEN_ENDPOINT, error.kind)
    assertEquals(400, error.status)
    assertEquals("invalid_grant", error.oauthError)
    assertTrue(error.body.contains("authorization grant is invalid"))

    val empty = MockTransport.of({ jsonResponse(200, """{"token_type":"bearer"}""") })
    assertEquals(ConnectError.Kind.INVALID_RESPONSE, assertIs<ConnectError>(thrown { AIPayConnect.exchangeCode(testConfig, "c", "v", empty) }).kind)

    val offline = MockTransport { _, _ -> throw NetworkLost() }
    val offlineError = assertIs<AIPayTransportError>(thrown { AIPayConnect.refreshAccessToken(testConfig, "rt", offline) })
    assertEquals(AIPayTransportError.Phase.CONNECTION, offlineError.phase)
  }

  @Test
  fun refreshForm() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, tokenJson("at-2", "rt-2")) })
    val tokens = AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport)
    assertEquals("rt-2", tokens.refreshToken)
    assertEquals(mapOf("grant_type" to "refresh_token", "client_id" to "client-123", "refresh_token" to "rt-1"), transport.requests.first().form)
  }

  @Test
  fun userInfo() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, """{"sub":"pairwise-1","email":"a@example.com","email_verified":true}""") })
    val info = AIPayConnect.getUserInfo(testConfig, "at-1", transport)
    assertEquals(AIPayUserInfo("pairwise-1", "a@example.com", true, null), info)
    assertEquals("https://auth.aipay.test/userinfo", transport.requests.first().url)
    assertEquals("Bearer at-1", transport.requests.first().header("Authorization"))

    val expired = MockTransport.of({ jsonResponse(401, """{"error":"request_unauthorized"}""") })
    val error = assertIs<ConnectError>(thrown { AIPayConnect.getUserInfo(testConfig, "x", expired) })
    assertEquals(ConnectError.Kind.USER_INFO_ENDPOINT, error.kind)
    assertEquals(401, error.status)

    val noSub = MockTransport.of({ jsonResponse(200, """{"email":"a@example.com"}""") })
    assertEquals(ConnectError.Kind.INVALID_RESPONSE, assertIs<ConnectError>(thrown { AIPayConnect.getUserInfo(testConfig, "x", noSub) }).kind)
  }

  @Test
  fun revokeForm() = blocking {
    val transport = MockTransport.of({ jsonResponse(200, "") })
    AIPayConnect.revokeToken(testConfig, "rt-1", transport)
    assertEquals("https://auth.aipay.test/oauth2/revoke", transport.requests.first().url)
    assertEquals(mapOf("token" to "rt-1", "client_id" to "client-123"), transport.requests.first().form)

    val refused = MockTransport.of({ jsonResponse(400, """{"error":"unsupported_token_type"}""") })
    val error = assertIs<ConnectError>(thrown { AIPayConnect.revokeToken(testConfig, "x", refused) })
    assertEquals(ConnectError.Kind.REVOCATION_ENDPOINT, error.kind)
    assertEquals("unsupported_token_type", error.oauthError)
  }

  @Test
  fun formEncodingIsStrict() {
    assertEquals("a%20b%2Bc%26d%3De%2Ff%3Ag~h.i_j-k", percentEncode("a b+c&d=e/f:g~h.i_j-k"))
    assertEquals("%E5%8F%B0", percentEncode("台"))
    assertEquals("x=1%202&y=", formEncode(listOf("x" to "1 2", "y" to "")))
  }

  // Stored forms

  @Test
  fun tokenSetAndPendingSignInRoundTrip() {
    val tokens = TokenSet("a", "r", null, 900, "openid", "bearer", 1_800_000_000_000L)
    assertEquals(tokens, TokenSet.decode(tokens.encode()))
    val minimal = TokenSet("a", null, null, 0, "", "bearer", null)
    assertEquals(minimal, TokenSet.decode(minimal.encode()))
    assertNull(TokenSet.decode("{}"))
    assertNull(TokenSet.decode("not json"))

    val pending = PendingSignIn("state-1", "verifier-1", 1_800_000_000_000L)
    val decoded = assertNotNull(PendingSignIn.decode(pending.encode()))
    assertEquals(listOf("state-1", "verifier-1"), listOf(decoded.state, decoded.codeVerifier))
    assertEquals(1_800_000_000_000L, decoded.createdAtMillis)
    assertNull(PendingSignIn.decode("""{"state":"s"}"""))
  }

  // Secrets stay out of toString

  @Test
  fun tokensNeverAppearInToString() {
    val tokens = TokenSet("secret-access", "secret-refresh", "secret-id", 900, "openid", "bearer", null)
    assertFalse(tokens.toString().contains("secret"), tokens.toString())
    assertFalse(tokens.copy(refreshToken = null).toString().contains("secret"))

    val request = AIPayConnect.createConnectUrl(testConfig)
    for (text in listOf(request.toString(), PendingSignIn(request.state, request.codeVerifier, 0).toString())) {
      assertFalse(text.contains(request.codeVerifier), text)
      assertFalse(text.contains(request.state), text)
    }
    val keys = RequestKeys("idem-1", "replay-secret-key")
    assertFalse(keys.toString().contains("replay-secret-key"))
    assertTrue(keys.toString().contains("idem-1"))
  }

  @Test
  fun constantTimeEquality() {
    assertTrue(constantTimeEquals("abc", "abc"))
    assertFalse(constantTimeEquals("abc", "abd"))
    assertFalse(constantTimeEquals("abc", "ab"))
    assertTrue(constantTimeEquals("", ""))
  }
}
