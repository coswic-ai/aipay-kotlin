package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An authorization server with rotating refresh tokens: every refresh issues `at-N`/`rt-N` and makes the
 * previous refresh token invalid. Also answers the chat API: 401 to any access token it no longer accepts.
 */
class FakeAuthServer {
  private val lock = Any()
  private var issued = 0
  private val valid = HashSet<String>()
  private val validAccess = HashSet<String>()
  private var refreshCalls = 0
  private val revoked = ArrayList<String>()

  @Volatile var refreshDelayMillis = 0L

  @Volatile var omitRotatedTokens = false

  @Volatile var offline = false

  /** How a spent or revoked refresh token is refused. */
  @Volatile var rejection: Pair<Int, String> = 400 to "invalid_grant"

  /** Sign-ins without offline_access: no refresh token. */
  @Volatile var signInWithoutRefresh = false

  val refreshCount: Int get() = synchronized(lock) { refreshCalls }
  val revokedTokens: List<String> get() = synchronized(lock) { revoked.toList() }

  /** The access token stops working early (as after a revocation); its refresh token still works. */
  fun expireAccessToken(token: String) {
    synchronized(lock) { validAccess.remove(token) }
  }

  private fun issue(omitRefresh: Boolean): String =
    synchronized(lock) {
      issued += 1
      validAccess.add("at-$issued")
      if (!omitRefresh) valid.add("rt-$issued")
      tokenJson("at-$issued", if (omitRefresh) null else "rt-$issued", if (omitRefresh) null else "id-$issued")
    }

  private fun accessTokenIsValid(request: AIPayHttpRequest): Boolean {
    val header = request.header("Authorization") ?: return false
    if (!header.startsWith("Bearer ")) return false
    return synchronized(lock) { header.removePrefix("Bearer ") in validAccess }
  }

  suspend fun handle(request: AIPayHttpRequest): AIPayHttpResponse {
    if (offline) throw NetworkLost()
    return when (request.path) {
      "/oauth2/token" -> {
        val form = request.form
        if (form["grant_type"] == "authorization_code") return jsonResponse(200, issue(signInWithoutRefresh))
        synchronized(lock) { refreshCalls += 1 }
        if (refreshDelayMillis > 0) delay(refreshDelayMillis)
        val token = form["refresh_token"] ?: ""
        if (!synchronized(lock) { valid.remove(token) }) {
          val (status, error) = rejection
          return jsonResponse(status, """{"error":"$error","error_description":"token inactive"}""")
        }
        if (omitRotatedTokens) {
          // The old refresh token stays valid when the server does not rotate it.
          synchronized(lock) { valid.add(token) }
          return jsonResponse(200, issue(omitRefresh = true))
        }
        jsonResponse(200, issue(omitRefresh = false))
      }
      "/oauth2/revoke" -> {
        val token = request.form["token"] ?: ""
        synchronized(lock) {
          revoked.add(token)
          valid.remove(token)
        }
        jsonResponse(200, "")
      }
      "/userinfo" -> if (accessTokenIsValid(request)) jsonResponse(200, """{"sub":"pairwise-1"}""") else jsonResponse(401, """{"error":"request_unauthorized"}""")
      "/v1/chat/completions" -> if (accessTokenIsValid(request)) jsonResponse(200, COMPLETION_JSON) else errorResponse(401, "unauthorized")
      else -> jsonResponse(404, "{}")
    }
  }
}

/** A token store whose saves wait while the test holds the gate closed. */
class GatedStore : AIPayTokenStore {
  private val lock = Any()
  private var stored: TokenSet? = null
  private val started = AtomicInteger(0)

  @Volatile private var gate: CompletableDeferred<Unit>? = null

  val savesStarted: Int get() = started.get()
  val tokens: TokenSet? get() = synchronized(lock) { stored }

  fun close() {
    gate = CompletableDeferred()
  }

  fun open() {
    gate?.complete(Unit)
    gate = null
  }

  override suspend fun load(): TokenSet? = synchronized(lock) { stored }

  override suspend fun save(tokens: TokenSet) {
    started.incrementAndGet()
    gate?.await()
    synchronized(lock) { stored = tokens }
  }

  override suspend fun remove() {
    synchronized(lock) { stored = null }
  }
}

/** A token store whose saves can fail, and whose content a test can replace (another process). */
class FlakyStore(failingSaves: Int = 0) : AIPayTokenStore {
  class SaveFailed : IOException("save failed")

  private val lock = Any()
  private var stored: TokenSet? = null
  private var failing = failingSaves

  val tokens: TokenSet? get() = synchronized(lock) { stored }

  override suspend fun load(): TokenSet? = synchronized(lock) { stored }

  override suspend fun save(tokens: TokenSet) {
    synchronized(lock) {
      if (failing > 0) {
        failing -= 1
        throw SaveFailed()
      }
      stored = tokens
    }
  }

  override suspend fun remove() {
    synchronized(lock) { stored = null }
  }

  fun replace(tokens: TokenSet?) {
    synchronized(lock) { stored = tokens }
  }

  fun failNextSaves(count: Int) {
    synchronized(lock) { failing = count }
  }
}

/** Plays the browser: approves at once and redirects with `code` and the request's state. */
suspend fun AIPaySession.signInForTest(): TokenSet {
  val state = queryOf(beginSignIn())["state"] ?: error("no state")
  return completeSignIn("${config.redirectUri}?code=code-1&state=$state")
}

class SessionTest {
  private fun makeSession(
    server: FakeAuthServer,
    store: AIPayTokenStore = InMemoryTokenStore(),
    clock: TestClock = TestClock(),
  ): Pair<AIPaySession, MockTransport> {
    val transport = MockTransport { request, _ -> server.handle(request) }
    return AIPaySession(testConfig, store, transport) { clock.now } to transport
  }

  private fun client(session: AIPaySession, transport: MockTransport) =
    AIPayClient("https://api.aipay.test", session, transport = transport)

  @Test
  fun signInSavesTheTokens() = blocking {
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val (session, transport) = makeSession(server, store)
    assertFalse(session.isSignedIn())
    val tokens = session.signInForTest()
    assertEquals("at-1", tokens.accessToken)
    assertTrue(session.isSignedIn())
    assertEquals("rt-1", store.load()?.refreshToken)
    assertEquals("at-1", session.accessToken())
    assertEquals("code-1", transport.requests("/oauth2/token").first().form["code"])
  }

  @Test
  fun completeSignInChecksTheFlow() = blocking {
    val (session, _) = makeSession(FakeAuthServer())
    val noFlow = assertIs<ConnectError>(thrown { session.completeSignIn("com.example.aidd:/oauth/callback?code=c&state=s") })
    assertEquals(ConnectError.Kind.MISSING_FLOW_STATE, noFlow.kind)

    val state = queryOf(session.beginSignIn())["state"]
    val wrong = assertIs<ConnectError>(thrown { session.completeSignIn("com.example.aidd:/oauth/callback?code=c&state=x") })
    assertEquals(ConnectError.Kind.STATE_MISMATCH, wrong.kind)

    val callback = "com.example.aidd:/oauth/callback?code=c&state=$state"
    session.completeSignIn(callback)
    // One code, one exchange: the same callback again finds no sign-in in progress.
    assertEquals(ConnectError.Kind.MISSING_FLOW_STATE, assertIs<ConnectError>(thrown { session.completeSignIn(callback) }).kind)
  }

  @Test
  fun signInInProgressSurvivesTheProcess() = blocking {
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val clock = TestClock()
    val (first, _) = makeSession(server, store, clock)
    val url = first.beginSignIn()
    val pending = assertNotNull(store.loadPendingSignIn())
    assertEquals(queryOf(url)["state"], pending.state)
    // The process died while the browser was open; the new one completes the sign-in.
    val (second, transport) = makeSession(server, store, clock)
    assertEquals("at-1", second.completeSignIn("${testConfig.redirectUri}?code=code-1&state=${pending.state}").accessToken)
    assertNull(store.loadPendingSignIn())
    assertEquals(pending.codeVerifier, transport.requests("/oauth2/token").first().form["code_verifier"])
  }

  @Test
  fun abandonedSignInExpiresAndANewOneReplacesTheOld() = blocking {
    val store = InMemoryTokenStore()
    val clock = TestClock()
    val (session, _) = makeSession(FakeAuthServer(), store, clock)
    val oldState = queryOf(session.beginSignIn())["state"]
    clock.advanceSeconds(31 * 60)
    val expired = assertIs<ConnectError>(thrown { session.completeSignIn("${testConfig.redirectUri}?code=c&state=$oldState") })
    assertEquals(ConnectError.Kind.MISSING_FLOW_STATE, expired.kind)
    assertNull(store.loadPendingSignIn())

    val first = queryOf(session.beginSignIn())["state"]
    val second = queryOf(session.beginSignIn())["state"]
    val replaced = assertIs<ConnectError>(thrown { session.completeSignIn("${testConfig.redirectUri}?code=c&state=$first") })
    assertEquals(ConnectError.Kind.STATE_MISMATCH, replaced.kind)
    assertEquals("at-1", session.completeSignIn("${testConfig.redirectUri}?code=c&state=$second").accessToken)
  }

  @Test
  fun renewsShortlyBeforeExpiryAndRotates() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, transport) = makeSession(server, store, clock)
    session.signInForTest()
    clock.advanceSeconds(839)
    assertEquals("at-1", session.accessToken())
    clock.advanceSeconds(2) // within a minute of the 900-second expiry
    assertEquals("at-2", session.accessToken())
    assertEquals("rt-1", transport.requests("/oauth2/token").last().form["refresh_token"])
    val stored = assertNotNull(store.load())
    assertEquals("rt-2", stored.refreshToken)
    assertEquals("id-2", stored.idToken)
    assertEquals(clock.now + 900_000, stored.expiresAtMillis)
  }

  @Test
  fun concurrentRenewalsShareOneRefresh() = blocking {
    val server = FakeAuthServer().apply { refreshDelayMillis = 50 }
    val clock = TestClock()
    val (session, _) = makeSession(server, clock = clock)
    session.signInForTest()
    clock.advanceSeconds(3600)
    val tokens = (0 until 8).map { async { session.accessToken() } }.awaitAll()
    assertEquals(setOf("at-2"), tokens.toSet())
    assertEquals(1, server.refreshCount)
  }

  @Test
  fun keepsTheRefreshAndIdTokenWhenTheServerOmitsThem() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    server.omitRotatedTokens = true
    clock.advanceSeconds(3600)
    session.accessToken()
    val stored = assertNotNull(store.load())
    assertEquals("at-2", stored.accessToken)
    assertEquals("rt-1", stored.refreshToken)
    assertEquals("id-1", stored.idToken)
  }

  @Test
  fun rejectedRefreshTokenEndsTheSession() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    // Revoked elsewhere (for example the user revoked the app in AI Pay).
    server.handle(AIPayHttpRequest("POST", "https://auth.aipay.test/oauth2/revoke", body = "token=rt-1&client_id=client-123".toByteArray()))
    clock.advanceSeconds(3600)
    val error = assertIs<ConnectError>(thrown { session.accessToken() })
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, error.kind)
    assertEquals("invalid_grant", error.oauthError)
    assertNull(store.load())
    assertFalse(session.isSignedIn())
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, assertIs<ConnectError>(thrown { session.accessToken() }).kind)
    assertEquals(1, server.refreshCount)
  }

  @Test
  fun inactiveRefreshTokenEndsTheSessionToo() = blocking {
    // Hydra refuses a refresh token that was already used or revoked with 401 token_inactive.
    for (rejection in listOf(401 to "token_inactive", 400 to "invalid_grant")) {
      val server = FakeAuthServer().apply { this.rejection = rejection }
      val clock = TestClock()
      val store = InMemoryTokenStore()
      val (session, transport) = makeSession(server, store, clock)
      session.signInForTest()
      AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport)
      clock.advanceSeconds(3600)
      val error = assertIs<ConnectError>(thrown { session.accessToken() }, rejection.second)
      assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, error.kind, rejection.second)
      assertEquals(rejection.second, error.oauthError)
      assertNull(store.load(), rejection.second)
      assertFalse(session.isSignedIn(), rejection.second)
    }
  }

  @Test
  fun otherTokenEndpointErrorsKeepTheTokens() = blocking {
    // invalid_client is also how the server reports a client lookup that failed (its database unavailable for
    // a moment): ending the session on it, or on any 401, would sign everyone out.
    val rejections =
      listOf(400 to "invalid_request", 401 to "invalid_client", 400 to "unauthorized_client", 401 to "request_unauthorized", 500 to "server_error")
    for (rejection in rejections) {
      val server = FakeAuthServer().apply { this.rejection = rejection }
      val clock = TestClock()
      val store = InMemoryTokenStore()
      val (session, transport) = makeSession(server, store, clock)
      session.signInForTest()
      AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport)
      clock.advanceSeconds(3600)
      val error = assertIs<ConnectError>(thrown { session.accessToken() }, rejection.second)
      assertEquals(ConnectError.Kind.TOKEN_ENDPOINT, error.kind, rejection.second)
      assertEquals(rejection.first, error.status)
      assertTrue(session.isSignedIn(), rejection.second)
      assertEquals("rt-1", store.load()?.refreshToken, rejection.second)
    }
  }

  @Test
  fun networkFailureWhileRenewingKeepsTheTokens() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val (session, _) = makeSession(server, clock = clock)
    session.signInForTest()
    clock.advanceSeconds(3600)
    server.offline = true
    assertEquals(AIPayTransportError.Phase.CONNECTION, assertIs<AIPayTransportError>(thrown { session.accessToken() }).phase)
    assertTrue(session.isSignedIn())
    server.offline = false
    assertEquals("at-2", session.accessToken())
  }

  @Test
  fun clientRenewsAfterUnauthorizedAndResendsTheSameKeys() = blocking {
    val server = FakeAuthServer()
    val (session, transport) = makeSession(server)
    session.signInForTest()
    server.expireAccessToken("at-1")
    assertEquals("chatcmpl_1", client(session, transport).chat.completions.create(basicParams).id)
    val chats = transport.requests("/v1/chat/completions")
    assertEquals(2, chats.size)
    assertEquals("Bearer at-1", chats[0].header("Authorization"))
    assertEquals("Bearer at-2", chats[1].header("Authorization"))
    assertEquals(chats[0].header("Idempotency-Key"), chats[1].header("Idempotency-Key"))
    assertEquals(1, server.refreshCount)
  }

  @Test
  fun unauthorizedWithASpentRefreshTokenAsksForSignIn() = blocking {
    val server = FakeAuthServer()
    val (session, transport) = makeSession(server)
    session.signInForTest()
    // Someone else used rt-1 (rotation): at-1 still works for the server here, so expire it too.
    AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport)
    server.expireAccessToken("at-1")
    val error = assertIs<ConnectError>(thrown { client(session, transport).chat.completions.create(basicParams) })
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, error.kind)
    val chats = transport.requests("/v1/chat/completions")
    assertEquals(1, chats.size)
    assertEquals(chats[0].header("Idempotency-Key"), error.requestKeys?.idempotencyKey)
    assertFalse(session.isSignedIn())
  }

  @Test
  fun renewalFailureInTheLastMinuteUsesTheTokenUntilItExpires() = blocking {
    // The renewal within the last minute fails for now (here invalid_client, as while the server cannot look up
    // the client): the token in use still serves until it expires.
    val server = FakeAuthServer().apply { rejection = 401 to "invalid_client" }
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, transport) = makeSession(server, store, clock)
    session.signInForTest()
    AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport) // the server now refuses rt-1
    clock.advanceSeconds(870)
    assertEquals("at-1", session.accessToken())
    assertEquals(2, server.refreshCount)
    clock.advanceSeconds(31)
    val error = assertIs<ConnectError>(thrown { session.accessToken() })
    assertEquals(ConnectError.Kind.TOKEN_ENDPOINT, error.kind)
    assertEquals("rt-1", store.load()?.refreshToken, "the tokens are kept")
  }

  @Test
  fun unauthorizedFromAnEarlierSignInIsNeverSentWithTheNewToken() = blocking {
    // While a request with at-1 is on its way the user signs out and in again (perhaps as someone else): the
    // 401 it gets is not resent with the new sign-in's token.
    val server = FakeAuthServer()
    val holder = CompletableDeferred<AIPaySession>()
    val transport =
      MockTransport { request, _ ->
        if (request.path == "/v1/chat/completions" && request.header("Authorization") == "Bearer at-1") {
          val session = holder.await()
          session.signOut()
          session.signInForTest()
          errorResponse(401, "unauthorized")
        } else {
          server.handle(request)
        }
      }
    val clock = TestClock()
    val session = AIPaySession(testConfig, InMemoryTokenStore(), transport) { clock.now }
    holder.complete(session)
    session.signInForTest()
    val error = assertIs<AIPayApiError>(thrown { client(session, transport).chat.completions.create(basicParams) })
    assertEquals(401, error.status)
    assertNotNull(requestKeysOf(error))
    assertEquals(listOf("Bearer at-1"), transport.requests("/v1/chat/completions").map { it.header("Authorization") })
    assertEquals(0, server.refreshCount)
    assertEquals("at-2", session.accessToken())
  }

  @Test
  fun unauthorizedWithNoRefreshTokenAndNoExpiryEndsTheSession() = blocking {
    // Without a known expiry nothing else would end such tokens.
    val store = InMemoryTokenStore(TokenSet("at-x", null, null, 0, "openid", "bearer", null))
    val (session, _) = makeSession(FakeAuthServer(), store)
    assertTrue(session.isSignedIn())
    assertNull(session.refreshAfterUnauthorized("at-x"))
    assertFalse(session.isSignedIn())
    assertNull(store.load())
  }

  @Test
  fun signInFinishesWhenTheCallerIsCancelledDuringTheExchange() = blocking {
    // An Activity recreated while the code is being exchanged: the code is spent, the sign-in must not be lost.
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val exchanging = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val transport =
      MockTransport { request, _ ->
        if (request.path == "/oauth2/token" && request.form["grant_type"] == "authorization_code") {
          exchanging.complete(Unit)
          release.await()
        }
        server.handle(request)
      }
    val clock = TestClock()
    val session = AIPaySession(testConfig, store, transport) { clock.now }
    val state = queryOf(session.beginSignIn())["state"]
    val caller = async { session.completeSignIn("${testConfig.redirectUri}?code=code-1&state=$state") }
    exchanging.await()
    caller.cancel()
    assertIs<CancellationException>(thrown { caller.await() })
    release.complete(Unit)
    while (store.load() == null) delay(5)
    assertEquals("at-1", store.load()?.accessToken)
    assertEquals("at-1", session.accessToken())
  }

  @Test
  fun signOutCancelledWhileTheStoreDeletesStillEmptiesIt() = blocking {
    // Memory is cleared first; the store must follow even when the caller is cancelled meanwhile, or the next
    // launch would be signed in again.
    val removing = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()
    val inner = InMemoryTokenStore()
    val store =
      object : AIPayTokenStore by inner {
        override suspend fun remove() {
          removing.complete(Unit)
          gate.await()
          inner.remove()
        }
      }
    val (session, _) = makeSession(FakeAuthServer(), store)
    session.signInForTest()
    val caller = async { session.signOut() }
    removing.await()
    caller.cancel()
    gate.complete(Unit)
    assertIs<CancellationException>(thrown { caller.await() })
    while (inner.load() != null) delay(5)
    assertNull(inner.load())
    assertFalse(session.isSignedIn())
  }

  @Test
  fun signOutCancelledBeforeItHoldsTheLockStillSignsOut() = blocking {
    // The sign-out waits behind a renewal's save, and its caller (a screen closing) is cancelled meanwhile.
    val saving = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()
    val inner = InMemoryTokenStore()
    val gated = AtomicBoolean(false)
    val store =
      object : AIPayTokenStore by inner {
        override suspend fun save(tokens: TokenSet) {
          if (gated.get()) {
            saving.complete(Unit)
            gate.await()
          }
          inner.save(tokens)
        }
      }
    val clock = TestClock()
    val (session, _) = makeSession(FakeAuthServer(), store, clock)
    session.signInForTest()
    gated.set(true)
    clock.advanceSeconds(3600)
    val renewal = async { session.accessToken() }
    saving.await()
    val caller = async { session.signOut() }
    delay(50) // the sign-out is waiting for the session's lock
    caller.cancel()
    assertIs<CancellationException>(thrown { caller.await() })
    gate.complete(Unit)
    assertEquals("at-2", renewal.await())
    withTimeout(5_000) { while (inner.load() != null) delay(5) }
    assertFalse(session.isSignedIn())
  }

  @Test
  fun signOutWhileTheCodeIsExchangedDropsTheSignIn() = blocking {
    // The user signs out (or cancels and the app signs out) while the code is being exchanged: the sign-out
    // stands, and the tokens the exchange bought are revoked instead of kept.
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val exchanging = CompletableDeferred<Unit>()
    val release = CompletableDeferred<Unit>()
    val transport =
      MockTransport { request, _ ->
        if (request.path == "/oauth2/token" && request.form["grant_type"] == "authorization_code") {
          exchanging.complete(Unit)
          release.await()
        }
        server.handle(request)
      }
    val clock = TestClock()
    val session = AIPaySession(testConfig, store, transport) { clock.now }
    val state = queryOf(session.beginSignIn())["state"]
    // (Caught inside: a failed child would fail the test's scope.)
    val signIn = async { runCatching { session.completeSignIn("${testConfig.redirectUri}?code=code-1&state=$state") }.exceptionOrNull() }
    exchanging.await()
    assertFalse(session.signOut(), "nothing to revoke yet")
    release.complete(Unit)
    val error = assertIs<ConnectError>(signIn.await())
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, error.kind)
    assertNull(store.load())
    assertFalse(session.isSignedIn())
    assertEquals(listOf("rt-1", "at-1"), server.revokedTokens)
    // A sign-in after that works as usual.
    assertEquals("at-2", session.signInForTest().accessToken)
  }

  @Test
  fun unauthorizedAfterAnotherRequestRenewedUsesTheNewerToken() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val (session, _) = makeSession(server, clock = clock)
    session.signInForTest()
    clock.advanceSeconds(3600)
    session.accessToken() // renewed to at-2
    assertEquals("at-2", session.refreshAfterUnauthorized("at-1"))
    assertEquals(1, server.refreshCount)
  }

  @Test
  fun userInfoRenewsOnceAfterUnauthorized() = blocking {
    val server = FakeAuthServer()
    val (session, transport) = makeSession(server)
    session.signInForTest()
    server.expireAccessToken("at-1")
    assertEquals("pairwise-1", session.userInfo().sub)
    assertEquals(listOf("Bearer at-1", "Bearer at-2"), transport.requests("/userinfo").map { it.header("Authorization") })
  }

  @Test
  fun signOutForgetsLocallyThenRevokes() = blocking {
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store)
    session.signInForTest()
    assertTrue(session.signOut())
    assertEquals(listOf("rt-1", "at-1"), server.revokedTokens)
    assertNull(store.load())
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, assertIs<ConnectError>(thrown { session.accessToken() }).kind)
    assertFalse(session.signOut(), "nothing to sign out")
  }

  @Test
  fun signOutOfflineStillForgets() = blocking {
    val server = FakeAuthServer()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store)
    session.signInForTest()
    server.offline = true
    assertFalse(session.signOut())
    assertNull(store.load())
  }

  @Test
  fun signOutDuringARenewalNeverBringsTheTokensBack() = blocking {
    val server = FakeAuthServer().apply { refreshDelayMillis = 200 }
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    clock.advanceSeconds(3600)
    val renewal = async { runCatching { session.accessToken() } }
    delay(50)
    session.signOut()
    val error = assertIs<ConnectError>(renewal.await().exceptionOrNull())
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, error.kind)
    assertNull(store.load())
    assertFalse(session.isSignedIn())
  }

  @Test
  fun cancelledCallerDoesNotLoseTheRotatedToken() = blocking {
    val server = FakeAuthServer().apply { refreshDelayMillis = 200 }
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    clock.advanceSeconds(3600)
    val caller = async { session.accessToken() }
    delay(50)
    caller.cancel()
    caller.join()
    // The refresh runs to the end on its own and its rotated token is kept.
    assertEquals("at-2", session.accessToken())
    assertEquals("rt-2", store.load()?.refreshToken)
    assertEquals(1, server.refreshCount)
  }

  @Test
  fun saveFailureKeepsTokensInMemoryAndRetries() = blocking {
    val store = FlakyStore(failingSaves = 1)
    val (session, _) = makeSession(FakeAuthServer(), store)
    session.signInForTest()
    assertIs<FlakyStore.SaveFailed>(session.lastPersistenceError)
    assertEquals("at-1", session.accessToken()) // usable from memory; saving is tried again
    assertNull(session.lastPersistenceError)
    assertEquals("rt-1", store.tokens?.refreshToken)
  }

  @Test
  fun unsavedNewerTokensAreNotReplacedByOlderStoredOnes() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = FlakyStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest() // saved: rt-1
    store.failNextSaves(100)
    clock.advanceSeconds(3600)
    assertEquals("at-2", session.accessToken()) // renewed to rt-2, which cannot be saved
    clock.advanceSeconds(3600)
    // The store still holds the spent rt-1: the session must renew with its own rt-2.
    assertEquals("at-3", session.accessToken())
    assertEquals(2, server.refreshCount)
    assertNotNull(session.lastPersistenceError)
  }

  @Test
  fun expiredTokensWithoutARefreshTokenAreSignedOut() = blocking {
    val server = FakeAuthServer().apply { signInWithoutRefresh = true }
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    clock.advanceSeconds(870) // inside the last minute: still valid, and nothing to renew it with
    assertEquals("at-1", session.accessToken())
    clock.advanceSeconds(60) // expired
    assertFalse(session.isSignedIn())
    assertNull(store.load())
    assertEquals(ConnectError.Kind.SIGN_IN_REQUIRED, assertIs<ConnectError>(thrown { session.accessToken() }).kind)
    assertEquals(0, server.refreshCount)
  }

  @Test
  fun unauthorizedWithoutARefreshTokenKeepsTheTokensUntilTheyExpire() = blocking {
    // The API also answers 401 while it cannot check tokens (an outage on its side): no sign-out on a 401.
    val server = FakeAuthServer().apply { signInWithoutRefresh = true }
    val clock = TestClock()
    val store = InMemoryTokenStore()
    val (session, transport) = makeSession(server, store, clock)
    session.signInForTest()
    server.expireAccessToken("at-1")
    val error = assertIs<AIPayApiError>(thrown { client(session, transport).chat.completions.create(basicParams) })
    assertEquals(401, error.status)
    assertNotNull(requestKeysOf(error))
    assertEquals(1, transport.requests("/v1/chat/completions").size)
    assertTrue(session.isSignedIn())
    assertEquals("at-1", store.load()?.accessToken)
    clock.advanceSeconds(901)
    assertFalse(session.isSignedIn())
    assertNull(store.load())
  }

  @Test
  fun signOutWaitsForASaveInProgress() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = GatedStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    store.close()
    clock.advanceSeconds(3600)
    val renewal = async { runCatching { session.accessToken() } }
    // The renewal's save has started and waits at the gate.
    while (store.savesStarted < 2) delay(2)
    val signOut = async { session.signOut() }
    delay(50)
    assertEquals(2, store.savesStarted)
    assertEquals("at-1", store.tokens?.accessToken, "the sign-out waits for the renewal's save")
    store.open()
    signOut.await()
    renewal.await()
    // The sign-out's delete ran after the renewal's save, never before it.
    assertNull(store.tokens)
    assertFalse(session.isSignedIn())
    assertTrue(server.revokedTokens.contains("rt-2"))
  }

  @Test
  fun signInWaitsForASaveInProgress() = blocking {
    // A renewal of the previous user's tokens finishing during a new sign-in must not overwrite it.
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = GatedStore()
    val (session, _) = makeSession(server, store, clock)
    session.signInForTest()
    store.close()
    clock.advanceSeconds(3600)
    val renewal = async { runCatching { session.accessToken() } }
    while (store.savesStarted < 2) delay(2)
    val signIn = async { session.signInForTest() }
    delay(50)
    assertEquals(2, store.savesStarted, "the sign-in waits for the renewal's save")
    store.open()
    val signedIn = signIn.await()
    renewal.await()
    assertEquals("at-3", signedIn.accessToken)
    assertEquals("at-3", store.tokens?.accessToken)
    assertEquals("at-3", session.accessToken())
  }

  @Test
  fun adoptsTokensAnotherProcessRenewed() = blocking {
    val server = FakeAuthServer()
    val clock = TestClock()
    val store = FlakyStore()
    val (session, transport) = makeSession(server, store, clock)
    session.signInForTest()
    // Another process sharing the store renewed: rt-1 is spent, rt-2 is in the store.
    store.replace(AIPayConnect.refreshAccessToken(testConfig, "rt-1", transport, clock.now + 3_000_000))
    clock.advanceSeconds(3600 - 900) // the session's own token is past its expiry; the stored one is fresh
    val refreshesBefore = server.refreshCount
    assertEquals("at-2", session.accessToken())
    assertEquals(refreshesBefore, server.refreshCount, "no refresh with the spent token")
  }

  @Test
  fun loadsSavedTokensAtStart() = blocking {
    val clock = TestClock()
    val saved = TokenSet("saved-at", "saved-rt", null, 900, "openid", "bearer", clock.now + 600_000)
    val (session, transport) = makeSession(FakeAuthServer(), InMemoryTokenStore(saved), clock)
    assertEquals("saved-at", session.accessToken())
    assertTrue(transport.requests.isEmpty())
    assertEquals(saved, session.currentTokenSet())
  }
}
