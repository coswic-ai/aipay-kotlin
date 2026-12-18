package ai.coswic.aipay.android

import ai.coswic.aipay.AIPayHttpTransport
import ai.coswic.aipay.AIPaySession
import ai.coswic.aipay.AIPayTokenStore
import ai.coswic.aipay.ConnectConfig
import ai.coswic.aipay.OkHttpTransport
import ai.coswic.aipay.PendingSignIn
import ai.coswic.aipay.TokenSet
import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Sessions whose tokens are kept with [KeystoreTokenStore]. */
object AIPayAndroid {
  /**
   * An [AIPaySession] for [config] whose tokens (and sign-in in progress) are encrypted with a key in the
   * Android Keystore. Create one per app and keep it (for example in your Application).
   */
  fun createSession(
    context: Context,
    config: ConnectConfig,
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ): AIPaySession = AIPaySession(config, KeystoreTokenStore(context, config.clientId), transport)
}

/**
 * Keeps the tokens and the sign-in in progress in files under `noBackupFilesDir` (never in backups or
 * device transfers), encrypted with AES-256-GCM under a key that stays in the Android Keystore (it cannot
 * be exported, and it is usable without the user present so renewals work in the background).
 *
 * A file that can never be decrypted reads as signed out and is deleted: the file is damaged or not a token
 * file, the Keystore reports the key can never be used again, or the key is missing on every try (the
 * Keystore also answers "no such key" while it fails, so one answer is not enough). Any other Keystore failure
 * (busy, or unavailable for a moment) is tried again shortly, then throws [IOException] and deletes nothing:
 * the session keeps its tokens and tries again on its next use (meanwhile `isSignedIn()` is false). A new key
 * is generated only when no file needs the current one, the current one is missing on every try, or the
 * Keystore reports it can never be used again.
 *
 * @param name separates the stores of several apps or accounts in one app; [AIPayAndroid.createSession]
 *   uses the client_id.
 */
class KeystoreTokenStore internal constructor(
  private val directory: File,
  private val name: String,
  private val cipher: TokenCipher,
) : AIPayTokenStore {
  constructor(context: Context, name: String) :
    this(context.applicationContext.noBackupFilesDir, name, AndroidKeystoreCipher("ai.coswic.aipay." + fileId(name)))

  private val tokensFile = AtomicFile(File(directory, "aipay-${fileId(name)}.tokens"))
  private val pendingFile = AtomicFile(File(directory, "aipay-${fileId(name)}.pending"))

  override suspend fun load(): TokenSet? = read(tokensFile, TOKENS)?.let(TokenSet::decode)

  override suspend fun save(tokens: TokenSet) = write(tokensFile, TOKENS, tokens.encode(), other = pendingFile)

  override suspend fun remove() = delete(tokensFile)

  override suspend fun loadPendingSignIn(): PendingSignIn? = read(pendingFile, PENDING)?.let(PendingSignIn::decode)

  override suspend fun savePendingSignIn(pending: PendingSignIn?) {
    if (pending == null) delete(pendingFile) else write(pendingFile, PENDING, pending.encode(), other = tokensFile)
  }

  /** The additional data each file is bound to: a tokens file cannot be read as another store's or kind's. */
  private fun aad(kind: String): ByteArray = "ai.coswic.aipay:$kind:v1:$name".toByteArray(Charsets.UTF_8)

  private suspend fun read(file: AtomicFile, kind: String): String? =
    withContext(Dispatchers.IO) {
      val blob =
        try {
          file.readFully()
        } catch (e: FileNotFoundException) {
          return@withContext null
        }
      decrypt(file, blob, kind)
    }

  private suspend fun decrypt(file: AtomicFile, blob: ByteArray, kind: String): String? {
    var attempt = 1
    var missingEveryTime = true
    while (true) {
      try {
        return cipher.decrypt(blob, aad(kind)).decodeToString()
      } catch (e: Exception) {
        when (e) {
          // Never decryptable (the file was damaged, swapped or is not a token file, or its key can never be used
          // again): signed out.
          is AEADBadTagException, is IllegalArgumentException, is KeyUnusableException -> {
            file.delete()
            return null
          }
          // No key, or the Keystore failed for now (busy, or unavailable): try again shortly. A key missing on
          // every try is gone (signed out); otherwise keep the file and let the session try again on its next use.
          is GeneralSecurityException, is ProviderException -> {
            if (e !is KeyGoneException) missingEveryTime = false
            if (attempt >= KEYSTORE_ATTEMPTS) {
              if (missingEveryTime) {
                file.delete()
                return null
              }
              throw IOException("the Android Keystore could not decrypt the AI Pay tokens now", e)
            }
            delay(KEYSTORE_RETRY_MILLIS * attempt)
            attempt += 1
          }
          else -> throw e
        }
      }
    }
  }

  /**
   * Encrypts [plaintext] for [kind]. A new key would make [other] unreadable, so one is generated at once only
   * when [other] does not exist, and otherwise only when the key is missing on every try. A key the Keystore
   * can never use again is deleted and replaced: nothing written with it can be read anyway.
   */
  private suspend fun encrypt(plaintext: ByteArray, kind: String, other: AtomicFile): ByteArray {
    var mayCreate = !hasData(other)
    var replaced = false
    var attempt = 1
    var missingEveryTime = true
    while (true) {
      try {
        return cipher.encrypt(plaintext, aad(kind), createKey = mayCreate || (attempt == KEYSTORE_ATTEMPTS && missingEveryTime))
      } catch (e: Exception) {
        when (e) {
          is KeyUnusableException -> {
            if (replaced) throw IOException("the Android Keystore could not encrypt the AI Pay tokens", e)
            try {
              cipher.deleteKey()
            } catch (d: Exception) {
              if (d is GeneralSecurityException || d is ProviderException) {
                throw IOException("the Android Keystore could not replace its key now", d)
              }
              throw d
            }
            replaced = true
            mayCreate = true
          }
          is GeneralSecurityException, is ProviderException -> {
            if (e !is KeyGoneException) missingEveryTime = false
            if (attempt >= KEYSTORE_ATTEMPTS) throw IOException("the Android Keystore could not encrypt the AI Pay tokens now", e)
            delay(KEYSTORE_RETRY_MILLIS * attempt)
            attempt += 1
          }
          else -> throw e
        }
      }
    }
  }

  /** Whether [file] holds data (also a backup an interrupted write left, which reading would restore). */
  private fun hasData(file: AtomicFile): Boolean = file.baseFile.exists() || File(file.baseFile.path + ".bak").exists()

  private suspend fun write(file: AtomicFile, kind: String, text: String, other: AtomicFile) {
    withContext(Dispatchers.IO) {
      val blob = encrypt(text.toByteArray(Charsets.UTF_8), kind, other)
      val stream = file.startWrite()
      try {
        stream.write(blob)
        file.finishWrite(stream)
      } catch (e: IOException) {
        file.failWrite(stream)
        throw e
      }
    }
  }

  private suspend fun delete(file: AtomicFile) {
    withContext(Dispatchers.IO) { file.delete() }
  }

  internal companion object {
    private const val TOKENS = "tokens"
    private const val PENDING = "pending"

    /** Tries of a Keystore operation that failed for now, 150, 300 then 450 ms apart (0.9 s in all). */
    const val KEYSTORE_ATTEMPTS = 4
    private const val KEYSTORE_RETRY_MILLIS = 150L
  }
}

/** A file-system-safe id for a store name: the first 16 bytes of its SHA-256, in hex. */
private fun fileId(name: String): String =
  MessageDigest.getInstance("SHA-256").digest(name.toByteArray(Charsets.UTF_8)).take(16).joinToString("") {
    "%02x".format(it.toInt() and 0xff)
  }

/** Encrypts and decrypts the store's files (replaceable in tests, where there is no Android Keystore). */
internal interface TokenCipher {
  /**
   * Encrypts [plaintext] bound to [aad]; the result carries everything [decrypt] needs but the key. With
   * [createKey], the key is generated when the Keystore has none; without it, that throws [KeyGoneException].
   */
  fun encrypt(plaintext: ByteArray, aad: ByteArray, createKey: Boolean): ByteArray

  /**
   * Throws [AEADBadTagException] (wrong key, or a damaged or swapped file), [IllegalArgumentException] (not a
   * token file) or [KeyUnusableException] when [blob] can never be decrypted, [KeyGoneException] when the
   * Keystore reports no key (which it also does while it fails), and another [GeneralSecurityException] or a
   * [ProviderException] when the Keystore fails for now.
   */
  fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray

  /** Deletes the key (one the Keystore can never use again). */
  fun deleteKey()
}

/**
 * The Keystore reports no such key: it is gone (for example after the user removed the screen lock on some
 * devices), or the Keystore failed to look it up (Android 12 and later report a failed lookup the same way).
 */
internal class KeyGoneException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/** The Keystore holds the key but can never use it again (permanently invalidated, or corrupted). */
internal class KeyUnusableException(message: String, cause: Throwable? = null) : GeneralSecurityException(message, cause)

/**
 * AES-256-GCM with a key generated in, and never leaving, the Android Keystore. Blob: 1, IV length (12), IV,
 * ciphertext with its 16-byte tag.
 */
internal open class AesGcmCipher(
  /** The key; with `create`, generated when missing; without, [KeyGoneException] when missing. */
  private val keyOf: (create: Boolean) -> SecretKey,
  /** Deletes the key. */
  private val removeKey: () -> Unit = {},
) : TokenCipher {
  override fun encrypt(plaintext: ByteArray, aad: ByteArray, createKey: Boolean): ByteArray {
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, keyOf(createKey)) // a fresh random IV per encryption
    cipher.updateAAD(aad)
    val ciphertext = cipher.doFinal(plaintext)
    val iv = cipher.iv
    check(iv.size == IV_LENGTH) { "unexpected GCM IV length ${iv.size}" }
    return byteArrayOf(VERSION, iv.size.toByte()) + iv + ciphertext
  }

  override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray {
    require(blob.size > 2 && blob[0] == VERSION) { "not an AI Pay token file" }
    val ivLength = blob[1].toInt() and 0xff
    // The Keystore's AES-GCM takes only 12-byte IVs, and the store writes no other.
    require(ivLength == IV_LENGTH && blob.size > 2 + ivLength + 16) { "not an AI Pay token file" }
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, keyOf(false), GCMParameterSpec(128, blob, 2, ivLength))
    cipher.updateAAD(aad)
    return cipher.doFinal(blob, 2 + ivLength, blob.size - 2 - ivLength)
  }

  override fun deleteKey() = removeKey()

  private companion object {
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val VERSION: Byte = 1
    const val IV_LENGTH = 12
  }
}

internal class AndroidKeystoreCipher(alias: String) :
  AesGcmCipher(keyOf = { create -> keystoreKey(alias, create) }, removeKey = { deleteKeystoreKey(alias) }) {
  override fun encrypt(plaintext: ByteArray, aad: ByteArray, createKey: Boolean): ByteArray =
    try {
      super.encrypt(plaintext, aad, createKey)
    } catch (e: Exception) {
      throw classifyKeystoreFailure(e)
    }

  override fun decrypt(blob: ByteArray, aad: ByteArray): ByteArray =
    try {
      super.decrypt(blob, aad)
    } catch (e: Exception) {
      throw classifyKeystoreFailure(e)
    }
}

/**
 * Tells the Keystore failures that are certain from those that may pass: a key the Keystore can never use
 * again (permanently invalidated; on Android 13 and later also one reported corrupted) becomes
 * [KeyUnusableException], and on Android 13 and later a key reported missing becomes [KeyGoneException].
 * Anything else is returned unchanged (tried again).
 */
internal fun classifyKeystoreFailure(e: Exception): Exception {
  if (e is KeyGoneException || e is KeyUnusableException || e is AEADBadTagException) return e
  if (e !is GeneralSecurityException && e !is ProviderException) return e
  if (e is KeyPermanentlyInvalidatedException) return KeyUnusableException("the Android Keystore key can no longer be used", e)
  if (Build.VERSION.SDK_INT >= 33) {
    when (keystoreErrorCode(e)) {
      android.security.KeyStoreException.ERROR_KEY_CORRUPTED ->
        return KeyUnusableException("the Android Keystore key is corrupted", e)
      android.security.KeyStoreException.ERROR_KEY_DOES_NOT_EXIST ->
        return KeyGoneException("the Android Keystore has no such key", e)
    }
  }
  return e
}

@RequiresApi(33)
private fun keystoreErrorCode(e: Throwable): Int? =
  generateSequence(e) { it.cause }
    .take(8)
    .filterIsInstance<android.security.KeyStoreException>()
    .firstOrNull()
    ?.numericErrorCode

private val keyLock = Any()

/**
 * The key [alias] from the Android Keystore; with [create], generated when the Keystore has no such entry.
 * An entry that exists but cannot be read now throws ([UnrecoverableKeyException], tried again).
 */
private fun keystoreKey(alias: String, create: Boolean): SecretKey =
  synchronized(keyLock) {
    val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (keyStore.containsAlias(alias)) {
      return keyStore.getKey(alias, null) as? SecretKey
        ?: throw UnrecoverableKeyException("the Android Keystore entry $alias cannot be read now")
    }
    if (!create) throw KeyGoneException("the Android Keystore has no key $alias")
    val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    generator.init(
      KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(256)
        .setRandomizedEncryptionRequired(true)
        .build(),
    )
    generator.generateKey()
  }

private fun deleteKeystoreKey(alias: String) =
  synchronized(keyLock) {
    KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(alias)
  }
