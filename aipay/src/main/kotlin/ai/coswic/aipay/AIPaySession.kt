package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One user's sign-in on this device: signs in, keeps the tokens in the token store and renews the access
 * token before it expires and after a 401.
 *
 * Pass it to `AIPayClient(baseUrl, session)`; one session per app (per client_id) is enough, and only one
 * process should use its store (two processes renewing the same refresh token at once end the session).
 * Renewals are single-flight: concurrent requests share one refresh, which matters because every refresh invalidates the
 * previous refresh token. A renewal runs in the session's own scope, so a caller that is cancelled meanwhile
 * cannot lose the rotated refresh token the server already issued.
 *
 * Signing in takes two steps: [beginSignIn] gives the URL to open in the browser (on Android,
 * `AIPaySignInContract` opens it in a Custom Tab), then [completeSignIn] takes the URL the redirect delivered.
 * The sign-in in progress is kept by the token store, so it survives the app being killed in between, and
 * the code exchange runs in the session's own scope, so a caller cancelled meanwhile (an Activity recreated)
 * does not lose it. A sign-out also finishes in the session's own scope, and a sign-in whose code was being
 * exchanged during a sign-out is dropped ([completeSignIn] throws [ConnectError.Kind.SIGN_IN_REQUIRED]) rather
 * than undoing the sign-out.
 *
 * Errors: [ConnectError] with kind [ConnectError.Kind.SIGN_IN_REQUIRED] means there is nothing to renew with
 * (never signed in, signed out, the access token expired without a refresh token, or the token endpoint
 * refused the refresh token with `invalid_grant` or `token_inactive`): sign in again. Any other renewal
 * failure keeps the tokens: no network ([AIPayTransportError] or an IOException) or another token endpoint
 * error ([ConnectError.Kind.TOKEN_ENDPOINT], such as a 401 `invalid_client` or a 5xx while the server is
 * unwell). The access token in use still serves until it expires, and the next call tries again. Store reads
 * and writes run under the session's lock together with the state they reflect, and are not interrupted by
 * cancellation, so a sign-out or sign-in during a renewal never leaves older tokens in the store.
 */
class AIPaySession internal constructor(
  val config: ConnectConfig,
  private val store: AIPayTokenStore,
  private val transport: AIPayHttpTransport,
  private val now: () -> Long,
) : AIPayAccessTokenProvider {
  /**
   * @param store where the tokens are kept. Default: memory only. On Android pass `KeystoreTokenStore`
   *   (or create the session with `AIPayAndroid.session(context, config)`).
   * @param transport the HTTP transport for the authorization server.
   */
  constructor(
    config: ConnectConfig,
    store: AIPayTokenStore = InMemoryTokenStore(),
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ) : this(config, store, transport, System::currentTimeMillis)

  private val mutex = Mutex()
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private var tokens: TokenSet? = null
  private var loaded = false
  private var unsaved = false
  private var pending: PendingSignIn? = null
  private var pendingLoaded = false
  private var refresh: Deferred<TokenSet>? = null
  private var refreshId = 0

  /** Bumped by every sign-in and sign-out: a renewal that started before one is discarded. */
  private var generation = 0

  /** Bumped by every sign-out only: a code exchange that was in flight during one is dropped. */
  private var signOuts = 0

  /**
   * Access tokens this sign-in renewed away (the latest few). A request refused with one of them may be sent
   * again with the current token; one refused with a token of an earlier sign-in never is: the user signed
   * out since, perhaps in again as someone else.
   */
  private val replacedAccessTokens = ArrayList<String>()

  /**
   * The last error from saving to the token store, or null after a successful save. The tokens stay in
   * memory and saving is tried again on the next use.
   */
  @Volatile
  var lastPersistenceError: Throwable? = null
    private set

  // Signing in

  /**
   * Step one: the authorization URL to open in the browser. Starting again replaces the sign-in in progress
   * (its callback is then refused).
   */
  suspend fun beginSignIn(): String {
    val request = AIPayConnect.createConnectUrl(config)
    mutex.withLock {
      val fresh = PendingSignIn(request.state, request.codeVerifier, now())
      pending = fresh
      pendingLoaded = true
      persistPendingLocked(fresh)
    }
    return request.url
  }

  /**
   * Step two: checks the callback URL (error, state, code), exchanges the code and saves the tokens. The
   * exchange and the save finish in the session's own scope even when the caller is cancelled meanwhile: the
   * code is spent once sent. If [signOut] runs while the code is exchanged, the new tokens are revoked instead
   * of kept and this throws [ConnectError.Kind.SIGN_IN_REQUIRED].
   */
  suspend fun completeSignIn(callbackUrl: String): TokenSet {
    val saved: PendingSignIn
    val code: String
    val signOutsBefore: Int
    mutex.withLock {
      val current = currentPendingLocked()
      code = AIPayConnect.checkCallback(config, callbackUrl, current?.state, current?.codeVerifier)
      saved = current!!
      signOutsBefore = signOuts
      // One code, one exchange.
      pending = null
      persistPendingLocked(null)
    }
    val exchange =
      scope.async {
        val fresh = AIPayConnect.exchangeCode(config, code, saved.codeVerifier, transport, now())
        val kept =
          mutex.withLock {
            // Signed out meanwhile: the sign-out stands (the user asked for it last).
            if (signOuts != signOutsBefore) return@withLock false
            generation += 1
            refresh = null
            replacedAccessTokens.clear()
            tokens = fresh
            loaded = true
            persistLocked(fresh)
            true
          }
        if (!kept) {
          revokeQuietly(fresh)
          throw ConnectError(ConnectError.Kind.SIGN_IN_REQUIRED, "signed out before the sign-in completed (sign in again)")
        }
        fresh
      }
    return exchange.await()
  }

  /** Whether there are tokens to use (it does not check them with the server). */
  suspend fun isSignedIn(): Boolean =
    try {
      currentTokenSet() != null
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      false
    }

  /** The tokens in use, or null when signed out. Never log them. */
  suspend fun currentTokenSet(): TokenSet? = mutex.withLock { currentTokensLocked() }

  /**
   * Signs out: forgets the tokens on this device, then asks the authorization server to revoke them (best
   * effort). Returns whether the server confirmed. The user's grant to your app stays; they can revoke it in
   * AI Pay. Forgetting the tokens finishes in the session's own scope even when the caller is cancelled
   * meanwhile (for example while it waits for a renewal's save).
   */
  suspend fun signOut(): Boolean {
    val current =
      scope
        .async {
          mutex.withLock {
            val current =
              try {
                currentTokensLocked()
              } catch (e: CancellationException) {
                throw e
              } catch (e: Exception) {
                tokens
              }
            signOuts += 1
            pending = null
            pendingLoaded = true
            persistPendingLocked(null)
            endSessionLocked()
            current
          }
        }.await() ?: return false
    return revokeQuietly(current)
  }

  /** Asks the authorization server to revoke [tokens] (best effort); whether it confirmed. */
  private suspend fun revokeQuietly(tokens: TokenSet): Boolean {
    var revoked = false
    for (token in listOfNotNull(tokens.refreshToken, tokens.accessToken)) {
      try {
        AIPayConnect.revokeToken(config, token, transport)
        revoked = true
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        // Offline or refused: the tokens are already gone from this device.
      }
    }
    return revoked
  }

  // Access tokens

  /**
   * A valid access token, renewed first when it expires within a minute. When that renewal fails for now (see
   * the class documentation) the token in use is returned while it has not expired.
   */
  override suspend fun accessToken(): String {
    val current = mutex.withLock { currentTokensLocked() } ?: throw signInRequired()
    val expiresAt = current.expiresAtMillis
    if (current.refreshToken == null || expiresAt == null || now() < expiresAt - REFRESH_LEEWAY_MILLIS) {
      return current.accessToken
    }
    return try {
      renew(null).accessToken
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      if (e is ConnectError && e.kind == ConnectError.Kind.SIGN_IN_REQUIRED) throw e
      // The renewal failed for now (no network, the server unwell): the token in use may have a moment left.
      // Read the tokens again (a sign-out or a sign-in may have happened meanwhile) and use them until they
      // expire.
      val latest = mutex.withLock { currentTokensLocked() } ?: throw e
      val latestExpiry = latest.expiresAtMillis
      if (latestExpiry == null || now() < latestExpiry) latest.accessToken else throw e
    }
  }

  /**
   * After a 401: a newer access token of the same sign-in to send the request again with, or null when there
   * is none (nothing to renew with, or the user signed out since the refused token was in use: a request is
   * never sent again with the token of another sign-in).
   */
  override suspend fun refreshAfterUnauthorized(rejectedAccessToken: String): String? {
    val (current, startedIn, renewedAway) =
      mutex.withLock { Triple(currentTokensLocked(), generation, rejectedAccessToken in replacedAccessTokens) }
    if (current == null) return null
    // Another request of this sign-in renewed already: use its token.
    if (current.accessToken != rejectedAccessToken) return if (renewedAway) current.accessToken else null
    if (current.refreshToken == null) {
      // Nothing to renew with. The tokens stay: the API also answers 401 while it cannot check tokens (an
      // outage on its side), and they end at their expiry anyway. Without a known expiry nothing would end
      // them: then the 401 does.
      if (current.expiresAtMillis == null) mutex.withLock { if (generation == startedIn) endSessionLocked() }
      return null
    }
    val renewed = renew(rejectedAccessToken)
    // A sign-out and a new sign-in just before the renewal started: those tokens are not this request's.
    return mutex.withLock { if (generation == startedIn) renewed.accessToken else null }
  }

  /** The user's identity (userinfo), renewing the token once after a 401. */
  suspend fun userInfo(): AIPayUserInfo {
    val token = accessToken()
    return try {
      AIPayConnect.getUserInfo(config, token, transport)
    } catch (e: ConnectError) {
      if (e.kind != ConnectError.Kind.USER_INFO_ENDPOINT || e.status != 401) throw e
      val fresh = refreshAfterUnauthorized(token) ?: throw e
      AIPayConnect.getUserInfo(config, fresh, transport)
    }
  }

  // Internals (the "Locked" functions run with the mutex held)

  private suspend fun currentTokensLocked(): TokenSet? {
    if (!loaded) {
      tokens = store.load()
      loaded = true
    }
    val current = tokens ?: return null
    val expiresAt = current.expiresAtMillis
    if (current.refreshToken == null && expiresAt != null && now() >= expiresAt) {
      // Expired, and nothing can renew it: signed out.
      endSessionLocked()
      return null
    }
    if (unsaved) persistLocked(current)
    return current
  }

  /** Forgets the tokens, here and in the store; a renewal in progress is discarded. */
  private suspend fun endSessionLocked() {
    generation += 1
    refresh = null
    replacedAccessTokens.clear()
    tokens = null
    loaded = true
    unsaved = false
    // Not interrupted by the caller's cancellation: memory is already cleared, the store must follow.
    withContext(NonCancellable) {
      try {
        store.remove()
        lastPersistenceError = null
      } catch (e: Exception) {
        lastPersistenceError = e
      }
    }
  }

  private suspend fun currentPendingLocked(): PendingSignIn? {
    if (!pendingLoaded) {
      pending =
        try {
          store.loadPendingSignIn()
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          null
        }
      pendingLoaded = true
    }
    val current = pending ?: return null
    // A sign-in older than this is abandoned (its authorization page has expired long ago).
    if (now() - current.createdAtMillis > PENDING_SIGN_IN_MAX_AGE_MILLIS) {
      pending = null
      persistPendingLocked(null)
      return null
    }
    return current
  }

  /** Single-flight renewal in the session's scope. */
  private suspend fun renew(rejected: String?): TokenSet {
    val task =
      mutex.withLock {
        refresh?.let { return@withLock it }
        refreshId += 1
        val id = refreshId
        val started =
          scope.async {
            try {
              performRefresh(rejected)
            } finally {
              // Only this renewal's own slot: a sign-out may have cleared it and a newer renewal taken it.
              mutex.withLock { if (refreshId == id) refresh = null }
            }
          }
        refresh = started
        started
      }
    return task.await()
  }

  private suspend fun performRefresh(rejected: String?): TokenSet {
    val startedIn: Int
    var current: TokenSet
    mutex.withLock {
      startedIn = generation
      current = tokens ?: throw signInRequired()
      // Another process sharing this store may have renewed already: its refresh token replaced ours, which
      // the server now refuses. (Not when our own newer tokens are still waiting to be saved: then the stored
      // ones are the older.)
      if (!unsaved) {
        val stored =
          try {
            store.load()
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            null
          }
        val storedRefresh = stored?.refreshToken
        if (stored != null && storedRefresh != null && storedRefresh != current.refreshToken) {
          noteReplacedLocked(current.accessToken, stored.accessToken)
          tokens = stored
          current = stored
          val expiresAt = stored.expiresAtMillis
          if (stored.accessToken != rejected && (expiresAt == null || now() < expiresAt - REFRESH_LEEWAY_MILLIS)) {
            return stored
          }
        }
      }
    }
    val refreshToken = current.refreshToken ?: throw signInRequired()
    val issuedAt = now()
    val renewed =
      try {
        AIPayConnect.refreshAccessToken(config, refreshToken, transport, issuedAt)
      } catch (e: ConnectError) {
        if (!endsSession(e)) throw e
        // Expired, revoked or already used: only a new sign-in helps.
        mutex.withLock { if (generation == startedIn) endSessionLocked() }
        throw ConnectError(
          ConnectError.Kind.SIGN_IN_REQUIRED, "the session ended (the refresh token was rejected); sign in again",
          status = e.status, body = e.body, oauthError = e.oauthError,
        )
      }
    return mutex.withLock {
      // Signed out (or in again) meanwhile: never bring these tokens back.
      if (generation != startedIn) throw signInRequired()
      val fresh =
        renewed.copy(
          refreshToken = renewed.refreshToken ?: refreshToken,
          idToken = renewed.idToken ?: current.idToken,
        )
      noteReplacedLocked(current.accessToken, fresh.accessToken)
      tokens = fresh
      persistLocked(fresh)
      fresh
    }
  }

  /** Saves [tokens]; not interrupted by the caller's cancellation, so the store follows the memory. */
  private suspend fun persistLocked(tokens: TokenSet) {
    withContext(NonCancellable) {
      try {
        store.save(tokens)
        unsaved = false
        lastPersistenceError = null
      } catch (e: Exception) {
        unsaved = true
        lastPersistenceError = e
      }
    }
  }

  private suspend fun persistPendingLocked(pending: PendingSignIn?) {
    withContext(NonCancellable) {
      try {
        store.savePendingSignIn(pending)
      } catch (e: Exception) {
        // The sign-in still works while this process lives.
        lastPersistenceError = e
      }
    }
  }

  private fun noteReplacedLocked(old: String, new: String) {
    if (old == new) return
    replacedAccessTokens.add(old)
    while (replacedAccessTokens.size > REPLACED_TOKENS_KEPT) replacedAccessTokens.removeAt(0)
  }

  private fun signInRequired(): ConnectError =
    ConnectError(ConnectError.Kind.SIGN_IN_REQUIRED, "not signed in to AI Pay (sign in first)")

  internal companion object {
    /**
     * Token endpoint errors after which the refresh token can never work again: expired, revoked or not
     * found (`invalid_grant`), or already used or revoked (`token_inactive`). Not `invalid_client` nor any
     * other 401: the authorization server also reports a failed client lookup (its database unavailable for
     * a moment) that way, and ending every session then would sign every user out.
     */
    val SESSION_ENDING_ERRORS = setOf("invalid_grant", "token_inactive")

    fun endsSession(error: ConnectError): Boolean =
      error.kind == ConnectError.Kind.TOKEN_ENDPOINT && error.oauthError in SESSION_ENDING_ERRORS

    /** Renew this long before the access token expires. */
    const val REFRESH_LEEWAY_MILLIS = 60_000L

    /** How many renewed-away access tokens a sign-in remembers (a request outlives one or two renewals). */
    const val REPLACED_TOKENS_KEPT = 8

    /** A sign-in in progress is dropped after this long. */
    const val PENDING_SIGN_IN_MAX_AGE_MILLIS = 30 * 60_000L
  }
}
