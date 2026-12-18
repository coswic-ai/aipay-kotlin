package ai.coswic.aipay.android

import ai.coswic.aipay.AIPayHttpRequest
import ai.coswic.aipay.AIPayHttpResponse
import ai.coswic.aipay.AIPayHttpTransport
import ai.coswic.aipay.AIPaySession
import ai.coswic.aipay.ConnectConfig
import ai.coswic.aipay.PendingSignIn
import ai.coswic.aipay.TokenSet
import android.content.Context
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import java.security.InvalidKeyException
import java.security.KeyStoreException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

/** A cipher whose decryptions fail (as a busy Keystore fails them) while [failuresLeft] is above zero. */
private class BusyKeystoreCipher(private val inner: TokenCipher) : TokenCipher {
  @Volatile var failuresLeft = 0

  @Volatile var decrypts = 0

  override fun encrypt(plaintext: ByteArray, aad: ByteArray, createKey: Boolean): ByteArray = inner.encrypt(plaintext, aad, createKey)

  override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
    decrypts += 1
    if (failuresLeft > 0) {
      failuresLeft -= 1
      throw KeyStoreException("keystore busy")
    }
    return inner.decrypt(blob, aad)
  }

  override fun deleteKey() = inner.deleteKey()
}

/**
 * A Keystore holding one key, whose answers can be scripted the way the Android Keystore fails: it reports the
 * key missing while it fails (and then, asked to create, generates a new key over the old one), it is busy, or
 * the key can never be used again.
 */
private class FakeKeystore {
  private var key: SecretKey? = null

  /** The next lookups report no key. */
  @Volatile var missingFor = 0

  /** The next lookups fail as a busy Keystore fails them. */
  @Volatile var busyFor = 0

  /** The key can never be used again (until replaced). */
  @Volatile var unusable = false

  /** Whether a replacement key is unusable too. */
  @Volatile var replacementsUnusable = false

  /** The create flag of every lookup. */
  val creates = ArrayList<Boolean>()

  var generated = 0
    private set

  var deleted = 0
    private set

  private fun keyOf(create: Boolean): SecretKey =
    synchronized(this) {
      creates.add(create)
      if (busyFor > 0) {
        busyFor -= 1
        throw KeyStoreException("keystore busy")
      }
      val found = if (missingFor > 0) null.also { missingFor -= 1 } else key
      val current =
        found ?: run {
          if (!create) throw KeyGoneException("no key")
          generated += 1
          unusable = generated > 1 && replacementsUnusable
          newKey().also { key = it }
        }
      if (unusable) throw KeyUnusableException("permanently invalidated")
      current
    }

  private fun removeKey() =
    synchronized(this) {
      key = null
      deleted += 1
    }

  val cipher = AesGcmCipher(keyOf = ::keyOf, removeKey = ::removeKey)
}

/** An authorization server that issues one token set per code exchange. */
private class FakeTokenEndpoint : AIPayHttpTransport {
  var exchanges = 0
    private set
  val forms = ArrayList<Map<String, String>>()

  override suspend fun send(request: AIPayHttpRequest): AIPayHttpResponse {
    val form =
      (request.body?.decodeToString() ?: "").split('&').filter { it.isNotEmpty() }.associate {
        URLDecoder.decode(it.substringBefore('='), "UTF-8") to URLDecoder.decode(it.substringAfter('='), "UTF-8")
      }
    synchronized(this) {
      forms.add(form)
      exchanges += 1
    }
    val body =
      """{"access_token":"at-$exchanges","refresh_token":"rt-$exchanges","token_type":"bearer","expires_in":900,"scope":"openid"}"""
    return object : AIPayHttpResponse {
      private var sent = false
      override val status = 200

      override fun header(name: String): String? = if (name.equals("content-type", ignoreCase = true)) "application/json" else null

      override suspend fun read(): ByteArray? = if (sent) null else body.toByteArray().also { sent = true }

      override fun close() {}
    }
  }
}

@RunWith(RobolectricTestRunner::class)
class KeystoreTokenStoreTest {
  @get:Rule val folder = TemporaryFolder()

  private val key: SecretKey = newKey()
  private val tokens = TokenSet("secret-access", "secret-refresh", null, 900, "openid", "bearer", 1_800_000_000_000L)
  private val config = ConnectConfig("https://auth.aipay.test", "client-123", "com.example.aidd:/oauth/callback")

  private fun store(name: String = "client-123", with: SecretKey = key, directory: File = folder.root) =
    KeystoreTokenStore(directory, name, AesGcmCipher(keyOf = { with }))

  private fun file(kind: String): File = folder.root.listFiles()!!.single { it.name.endsWith(".$kind") }

  private fun exists(kind: String): Boolean = folder.root.listFiles()!!.any { it.name.endsWith(".$kind") }

  private val pending = PendingSignIn("state-1", "verifier-1", 1_800_000_000_000L)

  @Test
  fun savesLoadsAndRemovesTokensEncrypted() = runBlocking {
    val store = store()
    assertNull(store.load())
    store.save(tokens)
    assertEquals(tokens, store.load())
    assertEquals(tokens, store().load(), "another instance (the next launch) reads them")

    val bytes = file("tokens").readBytes()
    assertFalse(String(bytes, Charsets.ISO_8859_1).contains("secret"), "the file holds no readable token")
    assertEquals(1, bytes[0].toInt(), "format version")
    assertEquals(12, bytes[1].toInt(), "GCM IV length")

    store.remove()
    assertNull(store.load())
    store.remove() // nothing to delete is not an error
  }

  @Test
  fun keepsTheSignInInProgress() = runBlocking {
    val store = store()
    assertNull(store.loadPendingSignIn())
    store.savePendingSignIn(pending)
    val loaded = assertNotNull(store().loadPendingSignIn())
    assertEquals("state-1", loaded.state)
    assertEquals("verifier-1", loaded.codeVerifier)
    store.savePendingSignIn(null)
    assertNull(store.loadPendingSignIn())
  }

  @Test
  fun aDamagedFileReadsAsSignedOutAndIsDeleted() = runBlocking {
    store().save(tokens)
    val tokensFile = file("tokens")
    val bytes = tokensFile.readBytes()
    bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 1).toByte()
    tokensFile.writeBytes(bytes)
    assertNull(store().load())
    assertFalse(tokensFile.exists())

    tokensFile.writeBytes(byteArrayOf(9, 9, 9))
    assertNull(store().load())
    assertFalse(tokensFile.exists())
  }

  @Test
  fun aLostKeyReadsAsSignedOut() = runBlocking {
    store().save(tokens)
    assertNull(store(with = newKey()).load())
  }

  @Test
  fun aFileWithAnotherIvLengthIsNotATokenFile() = runBlocking {
    store().save(tokens)
    // The Keystore's AES-GCM takes 12-byte IVs only: a 16-byte one is not something the store wrote.
    file("tokens").writeBytes(byteArrayOf(1, 16) + ByteArray(16 + 48) { it.toByte() })
    assertNull(store().load())
    assertFalse(exists("tokens"))
  }

  @Test
  fun aKeyMissingOnEveryTryReadsAsSignedOut() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    assertEquals(listOf(true), keystore.creates, "no files yet: the first save creates the key at once")
    keystore.missingFor = Int.MAX_VALUE // gone
    keystore.creates.clear()
    assertNull(store.load())
    assertEquals(List(KeystoreTokenStore.KEYSTORE_ATTEMPTS) { false }, keystore.creates, "asked every time, never created")
    assertFalse(exists("tokens"), "the file is deleted")
    assertEquals(1, keystore.generated)
  }

  @Test
  fun aKeyMissingForAMomentKeepsTheTokens() = runBlocking {
    // The Keystore also answers "no such key" while it fails: one answer is not enough to sign out.
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    keystore.missingFor = KeystoreTokenStore.KEYSTORE_ATTEMPTS - 1
    assertEquals(tokens, store.load())
    assertTrue(exists("tokens"))
    assertEquals(1, keystore.generated)
  }

  @Test
  fun aKeyMissingOrFailingInTurnsKeepsTheTokens() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    keystore.busyFor = 1
    keystore.missingFor = KeystoreTokenStore.KEYSTORE_ATTEMPTS - 1
    assertIs<IOException>(runCatching { store.load() }.exceptionOrNull())
    assertTrue(exists("tokens"), "not certain the key is gone: kept")
    assertEquals(tokens, store.load())
  }

  @Test
  fun noNewKeyWhileAFileNeedsTheCurrentOne() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    // Saving the sign-in in progress while the Keystore reports the key missing for a moment: generating a key
    // then would make the tokens unreadable.
    keystore.missingFor = KeystoreTokenStore.KEYSTORE_ATTEMPTS - 2
    keystore.creates.clear()
    store.savePendingSignIn(pending)
    assertEquals(List(KeystoreTokenStore.KEYSTORE_ATTEMPTS - 1) { false }, keystore.creates, "never asked to create")
    assertEquals(1, keystore.generated)
    assertEquals(tokens, store.load())
    assertEquals("state-1", store.loadPendingSignIn()?.state)
  }

  @Test
  fun aNewKeyOnceTheKeyIsMissingOnEveryTry() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    keystore.missingFor = Int.MAX_VALUE
    keystore.creates.clear()
    store.savePendingSignIn(pending)
    assertEquals(List(KeystoreTokenStore.KEYSTORE_ATTEMPTS - 1) { false } + true, keystore.creates, "created on the last try")
    keystore.missingFor = 0
    assertEquals(2, keystore.generated)
    assertEquals("state-1", store.loadPendingSignIn()?.state)
    assertNull(store.load(), "the tokens needed the old key")
    assertFalse(exists("tokens"))
  }

  @Test
  fun anUnusableKeyReadsAsSignedOutAndIsReplacedOnSave() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    store.savePendingSignIn(pending)
    keystore.unusable = true
    keystore.creates.clear()
    assertNull(store.load(), "never decryptable: signed out at once")
    assertEquals(listOf(false), keystore.creates)
    assertFalse(exists("tokens"))

    // The pending file still exists (it needs the same, unusable key): the key is replaced all the same.
    store.save(tokens.copy(accessToken = "fresh"))
    assertEquals(1, keystore.deleted)
    assertEquals(2, keystore.generated)
    assertEquals("fresh", store.load()?.accessToken)
    assertNull(store.loadPendingSignIn(), "written with the old key")
  }

  @Test
  fun aKeyUnusableAgainAfterItsReplacementFailsTheSave() = runBlocking {
    val keystore = FakeKeystore()
    val store = KeystoreTokenStore(folder.root, "client-123", keystore.cipher)
    store.save(tokens)
    keystore.unusable = true
    keystore.replacementsUnusable = true
    assertIs<IOException>(runCatching { store.save(tokens.copy(accessToken = "fresh")) }.exceptionOrNull())
    assertEquals(1, keystore.deleted, "replaced once, not in a loop")
    assertEquals(2, keystore.generated)
  }

  @Test
  fun keystoreFailuresAreToldApart() {
    assertIs<KeyUnusableException>(classifyKeystoreFailure(KeyPermanentlyInvalidatedException()))
    assertIs<KeyUnusableException>(
      classifyKeystoreFailure(InvalidKeyException("init", platformError(android.security.KeyStoreException.ERROR_KEY_CORRUPTED))),
    )
    assertIs<KeyGoneException>(
      classifyKeystoreFailure(ProviderException("init", platformError(android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST))),
    )
    // Anything else may pass: tried again as it is.
    val busy = InvalidKeyException("init", platformError(android.security.KeyStoreException.ERROR_INTERNAL_SYSTEM_ERROR))
    assertSame(busy, classifyKeystoreFailure(busy))
    val plain = KeyStoreException("busy")
    assertSame(plain, classifyKeystoreFailure(plain))
    val damaged = AEADBadTagException("tag")
    assertSame(damaged, classifyKeystoreFailure(damaged))
    val other = IllegalStateException("not a Keystore failure")
    assertSame(other, classifyKeystoreFailure(other))
  }

  /** The platform's Keystore error that reads back as [numericCode] (its constructor takes Keystore's internal code). */
  private fun platformError(numericCode: Int): android.security.KeyStoreException {
    val constructor = android.security.KeyStoreException::class.java.getConstructor(Int::class.javaPrimitiveType, String::class.java)
    return (-200..200)
      .asSequence()
      .map { constructor.newInstance(it, "keystore") }
      .first { it.numericErrorCode == numericCode }
  }

  @Test
  fun aKeystoreFailingForNowKeepsTheTokens() = runBlocking {
    store().save(tokens)
    val busy = BusyKeystoreCipher(AesGcmCipher(keyOf = { key }))
    val store = KeystoreTokenStore(folder.root, "client-123", busy)
    busy.failuresLeft = 1
    assertEquals(tokens, store.load(), "one failure: tried again at once")
    busy.failuresLeft = KeystoreTokenStore.KEYSTORE_ATTEMPTS
    busy.decrypts = 0
    val error = runCatching { store.load() }.exceptionOrNull()
    assertIs<IOException>(error)
    // (Coroutines may hand back a copy of the exception with the original as its cause.)
    assertTrue(generateSequence(error as Throwable) { it.cause }.any { it is KeyStoreException })
    assertEquals(KeystoreTokenStore.KEYSTORE_ATTEMPTS, busy.decrypts)
    assertTrue(file("tokens").exists(), "the tokens are kept")
    assertEquals(tokens, store.load(), "read once the Keystore works again")
  }

  @Test
  fun aSessionKeepsItsTokensWhileTheKeystoreFailsForNow() = runBlocking {
    // The session uses the real clock: tokens valid for another hour.
    store().save(tokens.copy(expiresAtMillis = System.currentTimeMillis() + 3_600_000))
    val busy = BusyKeystoreCipher(AesGcmCipher(keyOf = { key }))
    val session = AIPaySession(config, KeystoreTokenStore(folder.root, "client-123", busy), FakeTokenEndpoint())
    busy.failuresLeft = KeystoreTokenStore.KEYSTORE_ATTEMPTS
    assertFalse(session.isSignedIn(), "unknown for now")
    assertTrue(file("tokens").exists())
    assertTrue(session.isSignedIn(), "the next call reads them")
    assertEquals("secret-access", session.accessToken())
  }

  @Test
  fun filesAreBoundToTheirStoreAndKind() = runBlocking {
    // Another store's file, or the pending file, copied over the tokens file is refused.
    val other = folder.newFolder("other")
    store(name = "client-other", directory = other).save(tokens)
    val foreign = other.listFiles()!!.single { it.name.endsWith(".tokens") }
    val mine = store()
    mine.save(tokens.copy(accessToken = "mine"))
    foreign.copyTo(file("tokens"), overwrite = true)
    assertNull(mine.load())

    mine.savePendingSignIn(PendingSignIn("s", "v", 0))
    file("pending").copyTo(File(folder.root, file("pending").name.replace(".pending", ".tokens")), overwrite = true)
    assertNull(mine.load())
  }

  @Test
  fun storesOfDifferentNamesAreSeparate() = runBlocking {
    store("a").save(tokens)
    assertNull(store("b").load())
    assertEquals(tokens, store("a").load())
  }

  @Test
  fun aSessionSignsInAcrossAProcessRestart() = runBlocking {
    val server = FakeTokenEndpoint()
    // Process 1: starts the sign-in, then dies while the browser is open.
    val url = AIPaySession(config, store(), server).beginSignIn()
    val state =
      URI(url).rawQuery.split('&').map { it.split('=') }.single { it[0] == "state" }[1]
    // Process 2: the redirect arrives.
    val session = AIPaySession(config, store(), server)
    val signedIn = session.completeSignIn("${config.redirectUri}?code=code-1&state=$state")
    assertEquals("at-1", signedIn.accessToken)
    assertEquals("code-1", server.forms.single()["code"])
    assertNull(store().loadPendingSignIn(), "one code, one exchange")
    // Process 3: still signed in.
    val restarted = AIPaySession(config, store(), server)
    assertTrue(restarted.isSignedIn())
    assertEquals("at-1", restarted.accessToken())
    assertEquals(1, server.exchanges)
  }

  @Test
  fun createSessionStartsSignedOutWithoutTouchingTheKeystore() = runBlocking {
    val context: Context = ApplicationProvider.getApplicationContext()
    val session = AIPayAndroid.createSession(context, config, FakeTokenEndpoint())
    assertFalse(session.isSignedIn())
    assertEquals(config, session.config)
  }
}
