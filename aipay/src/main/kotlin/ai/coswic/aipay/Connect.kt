package ai.coswic.aipay

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.URI
import java.net.URISyntaxException

/**
 * Your app's sign-in settings.
 *
 * [redirectUri] is the one registered for your app in the AI Pay Console, character for character:
 * - an https App Link / Universal Link on your domain, for example `https://yourapp.com/auth/aipay`;
 * - or a custom scheme that is a domain you control written in reverse, for example
 *   `com.yourapp.android:/oauth/callback` (all lowercase, at least two parts; `myapp://` is not accepted).
 *   AI Pay always asks the user to confirm a custom-scheme sign-in.
 */
data class ConnectConfig(
  /** The authorization server's origin, for example `https://auth.aipay.example`. */
  val authOrigin: String,
  /** Your app's public client_id from the Console. */
  val clientId: String,
  val redirectUri: String,
  /**
   * Default: openid, email, ai.chat.create, wallet.charge and offline_access (a refresh token, so the user
   * stays signed in; it is kept by the token store). Leave out offline_access to have the user authorize
   * again whenever the 15-minute access token expires; a sign-in-only app asks for `openid`, `email`.
   */
  val scopes: List<String> = DEFAULT_SCOPES,
) {
  companion object {
    val DEFAULT_SCOPES: List<String> = listOf("openid", "email", "ai.chat.create", "wallet.charge", "offline_access")
  }
}

/** A sign-in in progress: the URL to open and the secrets to check its callback with. */
class ConnectUrl(val url: String, val state: String, val codeVerifier: String) {
  // The state and verifier protect this sign-in: never print them.
  override fun toString(): String = "ConnectUrl(url=<authorization URL>, state=<redacted>, codeVerifier=<redacted>)"
}

/** The secrets of a sign-in in progress, kept by the token store so it survives the app being killed. */
class PendingSignIn(val state: String, val codeVerifier: String, val createdAtMillis: Long) {
  override fun toString(): String = "PendingSignIn(createdAtMillis=$createdAtMillis)"

  /** The stored form (JSON). Contains secrets: store it encrypted, never log it. */
  fun encode(): String = buildJsonObject {
    put("state", state)
    put("code_verifier", codeVerifier)
    put("created_at_ms", createdAtMillis)
  }.toString()

  companion object {
    /** The inverse of [encode]; null when the text is not one. */
    fun decode(text: String): PendingSignIn? {
      val json = parseJson(text) as? JsonObject ?: return null
      val state = json["state"].stringValue ?: return null
      val verifier = json["code_verifier"].stringValue ?: return null
      val createdAt = json["created_at_ms"].longValue ?: return null
      return PendingSignIn(state, verifier, createdAt)
    }
  }
}

/** The tokens of one signed-in user. Never log them (their [toString] hides them). */
data class TokenSet(
  /** Sent as `Authorization: Bearer` (15 minutes). */
  val accessToken: String,
  /** Present with offline_access (30 days, rotating: every refresh returns a new one). */
  val refreshToken: String?,
  val idToken: String?,
  val expiresInSeconds: Long,
  val scope: String,
  val tokenType: String,
  /** When the access token expires (epoch milliseconds, counted from when it was requested); null when unknown. */
  val expiresAtMillis: Long?,
) {
  /** The granted scopes (may be fewer than requested). */
  val grantedScopes: List<String> get() = scope.split(' ').filter { it.isNotEmpty() }

  override fun toString(): String =
    "TokenSet(accessToken=<redacted>, refreshToken=${if (refreshToken == null) "null" else "<redacted>"}, " +
      "idToken=${if (idToken == null) "null" else "<redacted>"}, scope=$scope, expiresAtMillis=$expiresAtMillis)"

  /** The stored form (JSON). Contains the tokens: store it encrypted, never log it. */
  fun encode(): String = buildJsonObject {
    put("access_token", accessToken)
    refreshToken?.let { put("refresh_token", it) }
    idToken?.let { put("id_token", it) }
    put("expires_in", expiresInSeconds)
    put("scope", scope)
    put("token_type", tokenType)
    expiresAtMillis?.let { put("expires_at_ms", it) }
  }.toString()

  companion object {
    /** The inverse of [encode]; null when the text is not one. */
    fun decode(text: String): TokenSet? {
      val json = parseJson(text) as? JsonObject ?: return null
      val accessToken = json["access_token"].stringValue?.takeIf { it.isNotEmpty() } ?: return null
      return TokenSet(
        accessToken = accessToken,
        refreshToken = json["refresh_token"].stringValue,
        idToken = json["id_token"].stringValue,
        expiresInSeconds = json["expires_in"].longValue ?: 0,
        scope = json["scope"].stringValue ?: "",
        tokenType = json["token_type"].stringValue ?: "bearer",
        expiresAtMillis = json["expires_at_ms"].longValue,
      )
    }
  }
}

/** Who the user is, from the OpenID Connect userinfo endpoint. */
data class AIPayUserInfo(
  /**
   * The user's stable identifier for your app: use it as the account key, never the email (emails change).
   * Each app sees a different `sub` for the same person.
   */
  val sub: String,
  /** Present only when the `email` scope was granted; accounts opened with a Coswic account have none. */
  val email: String?,
  /** Whether an external identity provider (such as Google sign-in) ever verified the email. */
  val emailVerified: Boolean,
  /** Present only when the `profile` scope was granted; accounts opened with a Coswic account have none. */
  val name: String?,
)

/**
 * A sign-in step that failed. Branch on [kind]; [oauthError] is the server's OAuth error code when it sent
 * one (`access_denied` when the user declined, `invalid_grant` when a code or refresh token is no longer valid).
 */
class ConnectError(
  val kind: Kind,
  message: String,
  /** The HTTP status of the failing response (400 for a bad callback, 0 when no response is involved). */
  val status: Int = 0,
  /** The start of the server's error body (it carries no secrets), or the callback's error_description. */
  val body: String = "",
  val oauthError: String? = null,
  /**
   * Set when this error ended a chat request (the token could not be renewed after a 401): that
   * request's keys. For [Kind.SIGN_IN_REQUIRED] sign in again; for any other kind try again later. Then
   * resend the same payload with them to learn its outcome.
   */
  val requestKeys: RequestKeys? = null,
  cause: Throwable? = null,
) : Exception(message, cause) {
  enum class Kind {
    /** The callback carried an OAuth error ([oauthError]; `access_denied` = the user declined). */
    AUTHORIZATION_FAILED,

    /** No sign-in is in progress (it was lost, replaced or expired): start again. */
    MISSING_FLOW_STATE,

    /** The callback's `state` is not the one this sign-in sent (possible CSRF): start again. */
    STATE_MISMATCH,

    /** The callback has no `code`. */
    MISSING_CODE,

    /** The callback is not the configured redirect URI. */
    REDIRECT_MISMATCH,

    /** The token endpoint answered with an error ([status], [body], [oauthError]). */
    TOKEN_ENDPOINT,

    /** The userinfo endpoint answered with an error (401: the access token is no longer valid). */
    USER_INFO_ENDPOINT,

    /** The revocation endpoint answered with an error. */
    REVOCATION_ENDPOINT,

    /** A response that is not what the protocol specifies. */
    INVALID_RESPONSE,

    /** No usable tokens: never signed in, signed out, or the refresh token was rejected. Sign in again. */
    SIGN_IN_REQUIRED,

    /** The configuration cannot work ([message] says what to change). */
    CONFIGURATION,
  }

  override fun toString(): String =
    "ConnectError($kind, status=$status${oauthError?.let { ", oauthError=$it" } ?: ""}, message=$message)"
}

/** The OAuth steps one by one. Most apps use [AIPaySession], which runs them and keeps the tokens. */
object AIPayConnect {
  /** The audience of the API's access tokens. */
  internal const val AUDIENCE = "aipay-api"

  /**
   * Builds the authorization URL, with a fresh `state` and PKCE verifier from the system CSPRNG. Keep the
   * returned value until the callback arrives. Makes no network call.
   */
  fun createConnectUrl(config: ConnectConfig): ConnectUrl {
    redirectUriProblem(config.redirectUri)?.let { throw ConnectError(ConnectError.Kind.CONFIGURATION, it) }
    if (config.clientId.isEmpty()) {
      throw ConnectError(ConnectError.Kind.CONFIGURATION, "AI Pay: ConnectConfig.clientId is empty (the Console shows your app's client_id)")
    }
    val codeVerifier = AIPayCrypto.randomBase64Url(32) // 43 characters (RFC 7636)
    val state = AIPayCrypto.randomBase64Url(16)
    val query =
      formEncode(
        listOf(
          "client_id" to config.clientId,
          "response_type" to "code",
          "scope" to config.scopes.joinToString(" "),
          "state" to state,
          "redirect_uri" to config.redirectUri,
          "code_challenge" to AIPayCrypto.codeChallenge(codeVerifier),
          "code_challenge_method" to "S256",
          "audience" to AUDIENCE,
        ),
      )
    return ConnectUrl(endpoint(config, "/oauth2/auth", query), state, codeVerifier)
  }

  /**
   * Checks the callback (error, then state, then code) and exchanges its code for tokens.
   *
   * @param callbackUrl the whole URL the redirect delivered, query included.
   * @param saved the value [createConnectUrl] returned for this sign-in; null when it was lost (you get a
   *   [ConnectError.Kind.MISSING_FLOW_STATE] error).
   */
  suspend fun handleCallback(
    config: ConnectConfig,
    callbackUrl: String,
    saved: ConnectUrl?,
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ): TokenSet {
    val code = checkCallback(config, callbackUrl, saved?.state, saved?.codeVerifier)
    return exchangeCode(config, code, saved!!.codeVerifier, transport)
  }

  /** The callback checks, without the exchange: returns the authorization code. */
  internal fun checkCallback(config: ConnectConfig, callbackUrl: String, savedState: String?, savedVerifier: String?): String {
    if (!callbackMatches(callbackUrl, config.redirectUri)) {
      throw ConnectError(ConnectError.Kind.REDIRECT_MISMATCH, "callback URL is not the configured redirect URI (restart the flow)", status = 400)
    }
    val items = queryItems(callbackUrl)
    val error = items["error"]
    if (!error.isNullOrEmpty()) {
      throw ConnectError(
        ConnectError.Kind.AUTHORIZATION_FAILED, "authorization failed: $error", status = 400,
        body = (items["error_description"] ?: "").take(500), oauthError = error,
      )
    }
    if (savedState.isNullOrEmpty() || savedVerifier.isNullOrEmpty()) {
      throw ConnectError(ConnectError.Kind.MISSING_FLOW_STATE, "missing saved flow state (session lost or expired; restart the flow)", status = 400)
    }
    val state = items["state"]
    if (state == null || !constantTimeEquals(state, savedState)) {
      throw ConnectError(ConnectError.Kind.STATE_MISMATCH, "state mismatch (possible CSRF; restart the flow)", status = 400)
    }
    val code = items["code"]
    if (code.isNullOrEmpty()) throw ConnectError(ConnectError.Kind.MISSING_CODE, "callback URL missing code", status = 400)
    return code
  }

  /** Exchanges an authorization code for tokens (the verifier is the one [createConnectUrl] made). */
  suspend fun exchangeCode(
    config: ConnectConfig,
    code: String,
    codeVerifier: String,
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ): TokenSet =
    exchangeCode(config, code, codeVerifier, transport, System.currentTimeMillis())

  internal suspend fun exchangeCode(
    config: ConnectConfig,
    code: String,
    codeVerifier: String,
    transport: AIPayHttpTransport,
    nowMillis: Long,
  ): TokenSet =
    tokenRequest(
      config,
      listOf(
        "grant_type" to "authorization_code",
        "client_id" to config.clientId,
        "redirect_uri" to config.redirectUri,
        "code" to code,
        "code_verifier" to codeVerifier,
      ),
      transport,
      nowMillis,
    )

  /**
   * Trades the refresh token for a new set. Store the refresh token that comes back: the old one stops
   * working at once (rotation).
   */
  suspend fun refreshAccessToken(
    config: ConnectConfig,
    refreshToken: String,
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ): TokenSet = refreshAccessToken(config, refreshToken, transport, System.currentTimeMillis())

  internal suspend fun refreshAccessToken(
    config: ConnectConfig,
    refreshToken: String,
    transport: AIPayHttpTransport,
    nowMillis: Long,
  ): TokenSet =
    tokenRequest(
      config,
      listOf("grant_type" to "refresh_token", "client_id" to config.clientId, "refresh_token" to refreshToken),
      transport,
      nowMillis,
    )

  /**
   * The user's identity from the userinfo endpoint (the server checks the access token). A 401 means the
   * token is no longer valid: renew it or sign in again.
   */
  suspend fun getUserInfo(
    config: ConnectConfig,
    accessToken: String,
    transport: AIPayHttpTransport = OkHttpTransport.shared,
  ): AIPayUserInfo {
    val request = AIPayHttpRequest("GET", endpoint(config, "/userinfo"), mapOf("Authorization" to "Bearer $accessToken"))
    val (status, data) = send(request, transport)
    if (status !in 200..299) {
      throw ConnectError(
        ConnectError.Kind.USER_INFO_ENDPOINT, "userinfo endpoint returned $status", status = status,
        body = bodyPrefix(data), oauthError = parseJson(data)["error"].stringValue,
      )
    }
    val json = parseJson(data)
    val sub = json["sub"].stringValue
    if (sub.isNullOrEmpty()) throw ConnectError(ConnectError.Kind.INVALID_RESPONSE, "userinfo response missing sub", status = status)
    return AIPayUserInfo(sub, json["email"].stringValue, json["email_verified"].boolValue == true, json["name"].stringValue)
  }

  /**
   * Revokes a token at the authorization server (RFC 7009). Revoking the refresh token also ends the access
   * tokens issued from it.
   */
  suspend fun revokeToken(config: ConnectConfig, token: String, transport: AIPayHttpTransport = OkHttpTransport.shared) {
    val request =
      AIPayHttpRequest(
        "POST", endpoint(config, "/oauth2/revoke"), mapOf("Content-Type" to "application/x-www-form-urlencoded"),
        formEncode(listOf("token" to token, "client_id" to config.clientId)).toByteArray(Charsets.UTF_8),
      )
    val (status, data) = send(request, transport)
    if (status !in 200..299) {
      throw ConnectError(
        ConnectError.Kind.REVOCATION_ENDPOINT, "revocation endpoint returned $status", status = status,
        body = bodyPrefix(data), oauthError = parseJson(data)["error"].stringValue,
      )
    }
  }

  private suspend fun tokenRequest(
    config: ConnectConfig,
    form: List<Pair<String, String>>,
    transport: AIPayHttpTransport,
    nowMillis: Long,
  ): TokenSet {
    val request =
      AIPayHttpRequest(
        "POST", endpoint(config, "/oauth2/token"),
        mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "application/json"),
        formEncode(form).toByteArray(Charsets.UTF_8),
      )
    val (status, data) = send(request, transport)
    if (status !in 200..299) {
      // The body is the server's error description (no secrets), cut short.
      throw ConnectError(
        ConnectError.Kind.TOKEN_ENDPOINT, "token endpoint returned $status", status = status,
        body = bodyPrefix(data), oauthError = parseJson(data)["error"].stringValue,
      )
    }
    val json = parseJson(data)
    val accessToken = json["access_token"].stringValue
    if (accessToken.isNullOrEmpty()) throw ConnectError(ConnectError.Kind.INVALID_RESPONSE, "token response missing access_token", status = status)
    // At most ten years: an absurd value must not overflow the expiry.
    val expiresIn = (json["expires_in"].longValue ?: 0).coerceIn(0, MAX_EXPIRES_IN_SECONDS)
    return TokenSet(
      accessToken = accessToken,
      refreshToken = json["refresh_token"].stringValue,
      idToken = json["id_token"].stringValue,
      expiresInSeconds = expiresIn,
      scope = json["scope"].stringValue ?: "",
      tokenType = json["token_type"].stringValue ?: "bearer",
      expiresAtMillis = if (expiresIn > 0) nowMillis + expiresIn * 1000 else null,
    )
  }

  /** Sends and reads the whole (bounded) response; transport failures become [AIPayTransportError]. */
  private suspend fun send(request: AIPayHttpRequest, transport: AIPayHttpTransport): Pair<Int, ByteArray> {
    val response =
      try {
        transport.send(request)
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        throw AIPayTransportError(AIPayTransportError.Phase.CONNECTION, null, e, null)
      }
    try {
      return response.status to response.collectBody(1024 * 1024)
    } catch (e: CancellationException) {
      throw e
    } catch (e: Exception) {
      throw AIPayTransportError(AIPayTransportError.Phase.RESPONSE, response.status, e, null)
    } finally {
      response.close()
    }
  }

  private fun bodyPrefix(data: ByteArray): String = data.copyOf(minOf(data.size, 2048)).decodeToString().take(500)

  /** [ConnectConfig.authOrigin] with [path] (any path in the origin is replaced, as `new URL(path, origin)` does). */
  internal fun endpoint(config: ConnectConfig, path: String, query: String? = null): String {
    val origin =
      try {
        URI(config.authOrigin)
      } catch (e: URISyntaxException) {
        null
      }
    val scheme = origin?.scheme?.lowercase()
    val host = origin?.host
    if (origin == null || scheme == null || host.isNullOrEmpty()) {
      throw ConnectError(
        ConnectError.Kind.CONFIGURATION,
        "AI Pay: ConnectConfig.authOrigin must be an absolute URL such as https://auth.aipay.example (got ${config.authOrigin})",
      )
    }
    if (!(scheme == "https" || (scheme == "http" && isLoopbackHost(host)))) {
      throw ConnectError(
        ConnectError.Kind.CONFIGURATION,
        "AI Pay: ConnectConfig.authOrigin must use https (http only for 127.0.0.1 or localhost; got ${config.authOrigin})",
      )
    }
    val port = if (origin.port >= 0) ":${origin.port}" else ""
    return "$scheme://${host.lowercase()}$port$path" + (query?.let { "?$it" } ?: "")
  }
}

// Redirect URIs

/**
 * Why [uri] cannot be a redirect URI an AI Pay app registers, or null when it can. The same rule as app
 * registration: https anywhere; http only on 127.0.0.1 or localhost; or an RFC 8252 §7.1 reverse-domain
 * custom scheme.
 */
internal fun redirectUriProblem(uri: String): String? {
  val parsed =
    try {
      URI(uri)
    } catch (e: URISyntaxException) {
      null
    }
  val scheme = parsed?.scheme?.lowercase()
  if (scheme == "https") {
    if (!parsed.host.isNullOrEmpty()) return null
  } else if (scheme == "http") {
    val host = parsed.host
    if (host != null && isLoopbackName(host)) return null
    return "AI Pay: an http redirect URI is accepted only on 127.0.0.1 or localhost; use https (an App Link / Universal Link) or a reverse-domain custom scheme such as com.yourapp.android:/oauth/callback (got $uri)"
  }
  if (isPrivateUseRedirectUri(uri)) return null
  return "AI Pay: the redirect URI must be an https URL (an App Link / Universal Link) or a reverse-domain custom scheme such as com.yourapp.android:/oauth/callback: all lowercase, at least two dot-separated parts, then a colon and a path starting with /; a dotless scheme such as myapp:// is not accepted (got $uri)"
}

internal const val PRIVATE_USE_MAX_LENGTH = 2048

/** Token lifetimes are capped at ten years. */
internal const val MAX_EXPIRES_IN_SECONDS = 10L * 365 * 24 * 3600

/** `com.example.app` and the like: a lowercase reverse domain name with at least two labels. */
internal fun isReverseDomainScheme(scheme: String): Boolean {
  val labels = scheme.split('.')
  if (labels.size < 2) return false
  for ((index, label) in labels.withIndex()) {
    if (label.isEmpty()) return false
    val first = label.first()
    val last = label.last()
    if (index == 0) {
      if (first !in 'a'..'z') return false
    } else if (first !in 'a'..'z' && first !in '0'..'9') {
      return false
    }
    if (last !in 'a'..'z' && last !in '0'..'9') return false
    if (!label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }) return false
  }
  return true
}

private const val PRIVATE_USE_ALLOWED = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&+,;=:/?"

/**
 * RFC 8252 §7.1 private-use scheme redirect in AI Pay's strict form: reverse-domain scheme, then a part that
 * starts with `/`, is not only slashes, and uses only letters, digits, `-._~!$&+,;=:/?` and `%XX` (so no
 * credentials, no fragment, no spaces).
 */
internal fun isPrivateUseRedirectUri(uri: String): Boolean {
  if (uri.length > PRIVATE_USE_MAX_LENGTH) return false
  val colon = uri.indexOf(':')
  if (colon <= 0) return false
  val rest = uri.substring(colon + 1)
  if (!isReverseDomainScheme(uri.substring(0, colon)) || !rest.startsWith("/") || rest.all { it == '/' }) return false
  var index = 0
  while (index < rest.length) {
    val char = rest[index]
    if (char == '%') {
      if (index + 2 >= rest.length || !isHexDigit(rest[index + 1]) || !isHexDigit(rest[index + 2])) return false
      index += 3
    } else if (PRIVATE_USE_ALLOWED.indexOf(char) >= 0) {
      index += 1
    } else {
      return false
    }
  }
  return true
}

private fun isHexDigit(char: Char): Boolean = char in '0'..'9' || char in 'A'..'F' || char in 'a'..'f'

/** 127.0.0.1 or localhost (the names app registration accepts for http). */
internal fun isLoopbackName(host: String): Boolean {
  val lower = host.lowercase()
  return lower == "127.0.0.1" || lower == "localhost"
}

/** Loopback for the authorization server origin during local development (also `::1`). */
internal fun isLoopbackHost(host: String): Boolean = isLoopbackName(host) || host == "::1" || host == "[::1]"

/**
 * Whether [callback] is a redirect to [redirectUri]: the same scheme, host, port and path. The callback's
 * query carries the result.
 */
internal fun callbackMatches(callback: String, redirectUri: String): Boolean {
  val expected = parseUri(redirectUri) ?: return false
  val actual = parseUri(callback) ?: return false
  return expected.scheme?.lowercase() == actual.scheme?.lowercase() &&
    (expected.host ?: "").lowercase() == (actual.host ?: "").lowercase() &&
    effectivePort(expected) == effectivePort(actual) &&
    normalizedPath(expected) == normalizedPath(actual)
}

private fun parseUri(text: String): URI? =
  try {
    URI(text).takeIf { !it.isOpaque }
  } catch (e: URISyntaxException) {
    null
  }

private fun effectivePort(uri: URI): Int? =
  when {
    uri.port >= 0 -> uri.port
    uri.scheme?.lowercase() == "https" -> 443
    uri.scheme?.lowercase() == "http" -> 80
    else -> null
  }

private fun normalizedPath(uri: URI): String {
  val path = uri.rawPath ?: ""
  // An https URL with no path is the same as "/".
  return if (path.isEmpty() && uri.host != null) "/" else path
}

/**
 * The callback's query parameters (the first value of each name), decoded as application/x-www-form-urlencoded
 * as RFC 6749 4.1.2 sends them: `+` is a space (the authorization server writes `error_description` that way).
 */
internal fun queryItems(url: String): Map<String, String> {
  val withoutFragment = url.substringBefore('#')
  val query = withoutFragment.substringAfter('?', "")
  val items = LinkedHashMap<String, String>()
  if (query.isEmpty()) return items
  for (pair in query.split('&')) {
    if (pair.isEmpty()) continue
    val name = percentDecode(pair.substringBefore('=').replace('+', ' '))
    val value = if (pair.contains('=')) percentDecode(pair.substringAfter('=').replace('+', ' ')) else ""
    if (name != null && value != null && name !in items) items[name] = value
  }
  return items
}

/** Strict percent-decoding (UTF-8); null when an escape is malformed. */
private fun percentDecode(text: String): String? {
  if ('%' !in text) return text
  val out = java.io.ByteArrayOutputStream()
  var index = 0
  var runStart = 0
  while (index < text.length) {
    if (text[index] == '%') {
      if (index + 2 >= text.length || !isHexDigit(text[index + 1]) || !isHexDigit(text[index + 2])) return null
      out.write(text.substring(runStart, index).toByteArray(Charsets.UTF_8))
      out.write(text.substring(index + 1, index + 3).toInt(16))
      index += 3
      runStart = index
    } else {
      index += 1
    }
  }
  out.write(text.substring(runStart).toByteArray(Charsets.UTF_8))
  return out.toByteArray().decodeToString()
}

/** `application/x-www-form-urlencoded`, strict: everything but ALPHA, DIGIT and `-._~` is percent-encoded. */
internal fun formEncode(pairs: List<Pair<String, String>>): String =
  pairs.joinToString("&") { (name, value) -> "${percentEncode(name)}=${percentEncode(value)}" }

internal fun percentEncode(text: String): String {
  val out = StringBuilder(text.length)
  for (byte in text.toByteArray(Charsets.UTF_8)) {
    val b = byte.toInt() and 0xff
    val char = b.toChar()
    if (char in '0'..'9' || char in 'A'..'Z' || char in 'a'..'z' || char == '-' || char == '.' || char == '_' || char == '~') {
      out.append(char)
    } else {
      out.append('%').append("0123456789ABCDEF"[b shr 4]).append("0123456789ABCDEF"[b and 15])
    }
  }
  return out.toString()
}

/** Compares two secrets without stopping at the first difference. */
internal fun constantTimeEquals(a: String, b: String): Boolean {
  val x = a.toByteArray(Charsets.UTF_8)
  val y = b.toByteArray(Charsets.UTF_8)
  if (x.size != y.size) return false
  var difference = 0
  for (index in x.indices) difference = difference or (x[index].toInt() xor y[index].toInt())
  return difference == 0
}
