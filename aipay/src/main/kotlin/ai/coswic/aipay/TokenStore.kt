package ai.coswic.aipay

/**
 * Where [AIPaySession] keeps the user's tokens between launches, and the sign-in in progress (so a sign-in
 * survives the app process being killed while the browser is open). On Android use `KeystoreTokenStore`
 * from `ai.coswic:aipay-android`: it encrypts both with a key in the Android Keystore.
 */
interface AIPayTokenStore {
  /** The saved tokens, or null when there are none. */
  suspend fun load(): TokenSet?

  /** Saves (replaces) the tokens. */
  suspend fun save(tokens: TokenSet)

  /** Deletes the tokens; deleting nothing is not an error. */
  suspend fun remove()

  /** The saved sign-in in progress, or null. */
  suspend fun loadPendingSignIn(): PendingSignIn? = null

  /** Saves (replaces) the sign-in in progress; null deletes it. */
  suspend fun savePendingSignIn(pending: PendingSignIn?) {}
}

/**
 * Keeps everything in memory only: the user signs in again after every launch. For tests, and for
 * command-line or server use where your own storage is not needed.
 */
class InMemoryTokenStore(tokens: TokenSet? = null) : AIPayTokenStore {
  private val lock = Any()
  private var tokens: TokenSet? = tokens
  private var pending: PendingSignIn? = null

  override suspend fun load(): TokenSet? = synchronized(lock) { tokens }

  override suspend fun save(tokens: TokenSet) {
    synchronized(lock) { this.tokens = tokens }
  }

  override suspend fun remove() {
    synchronized(lock) { tokens = null }
  }

  override suspend fun loadPendingSignIn(): PendingSignIn? = synchronized(lock) { pending }

  override suspend fun savePendingSignIn(pending: PendingSignIn?) {
    synchronized(lock) { this.pending = pending }
  }
}
