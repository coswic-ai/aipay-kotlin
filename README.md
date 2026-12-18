# AI Pay Kotlin SDK (Android, JVM)

> **Invitation-only beta.** AI Pay's production environment is in a free beta limited to invited users: only invited users can create an account and use the service, and public registration is not open. Your users must also be invited before their first sign-in through your app's "Sign in with AI Pay". Create your app in the Console, then integrate with its public client ID and the flow below.

Sign users in with AI Pay and call models from an Android app (or any JVM program); each response carries its receipt (what the user was charged).

- `ai.coswic:aipay-android`: Android 7.0+ (API 24); your app compiles against API 36 or later (`compileSdk`, which AndroidX Activity and Browser require). Sign-in in a Custom Tab, tokens encrypted with an Android Keystore key. Includes the core.
- `ai.coswic:aipay`: the core, on any JVM 11+ (Kotlin coroutines; OkHttp 5, kotlinx-coroutines and kotlinx-serialization-json).
- **Developer guide**: https://ai-pay.coswic.ai/docs?lang=en (the "Android (Kotlin)" section) — scopes, request rules, receipts, retry discipline, error codes.
- **Models and prices**: https://ai-pay.coswic.ai/models?lang=en (JSON at `GET /v1/models`). Use the exact model `id` from the catalog.

The examples use placeholder hosts (`https://api.aipay.example`, `https://auth.aipay.example`); use the API base and authorization server of the environment you integrate with — the developer guide fetched from that environment has both filled in.

## Install

```kotlin
dependencies {
  implementation("ai.coswic:aipay-android:0.1.0")
  // On a JVM without Android: implementation("ai.coswic:aipay:0.1.0")
}
```

No R8/ProGuard rules are needed.

## 1. Register the redirect URI

In the AI Pay Console, add your app's redirect URI. It must match character for character:

| Callback | Example | Needs |
|---|---|---|
| Custom scheme (recommended on Android) | `com.yourapp.android:/oauth/callback` | The scheme is a domain you control written in reverse: all lowercase, at least two parts, then `:/` and a path. `myapp://` is not accepted. |
| https App Link | `https://yourapp.com/auth/aipay` | An intent filter with `android:autoVerify="true"` and `https://yourapp.com/.well-known/assetlinks.json` listing your package name and signing certificate. If Android has not verified the link (or the user turned it off), the browser shows the page instead of returning to your app, and the sign-in cannot finish. Test on a device. |

With a custom scheme, any app on the device could claim the same scheme, so AI Pay always asks the user to confirm on the consent screen, even when they connected before (RFC 8252 §8.6); the PKCE verifier that only your app holds keeps a stolen code useless.

Route the redirect to the SDK's `AIPayRedirectActivity` in your app's `AndroidManifest.xml` (the manifest merger adds your intent filter to the SDK's declaration):

```xml
<activity
  android:name="ai.coswic.aipay.android.AIPayRedirectActivity"
  android:exported="true">
  <intent-filter>
    <action android:name="android.intent.action.VIEW" />
    <category android:name="android.intent.category.DEFAULT" />
    <category android:name="android.intent.category.BROWSABLE" />
    <data android:scheme="com.yourapp.android" />
  </intent-filter>
</activity>
```

For an App Link, use `<intent-filter android:autoVerify="true">` with `<data android:scheme="https" android:host="yourapp.com" android:path="/auth/aipay" />`.

## 2. Sign in

```kotlin
import ai.coswic.aipay.*
import ai.coswic.aipay.android.*

val config = ConnectConfig(
  authOrigin = "https://auth.aipay.example",
  clientId = "<your app's client_id>",
  redirectUri = "com.yourapp.android:/oauth/callback",
)

// One session per app (for example in your Application): it keeps the tokens and renews them.
val session = AIPayAndroid.createSession(applicationContext, config)
```

In an activity (`ComponentActivity` or `AppCompatActivity`):

```kotlin
private val signIn = registerForActivityResult(AIPaySignInContract()) { result ->
  when (result) {
    is AIPaySignInResult.Redirect -> lifecycleScope.launch {
      try {
        session.completeSignIn(result.callbackUrl)
        val me = session.userInfo()  // me.sub: the user's stable id for your app
      } catch (e: ConnectError) {
        // e.kind: see the table below
      } catch (e: AIPayTransportError) {
        // no connection: let the user try again
      }
    }
    AIPaySignInResult.Cancelled -> {}  // the user came back without signing in
    AIPaySignInResult.NoBrowser -> {}  // no browser on the device can open the sign-in page
  }
}

// On the sign-in button:
lifecycleScope.launch {
  if (!session.isSignedIn()) signIn.launch(session.beginSignIn())
}
```

`beginSignIn` creates the PKCE verifier (S256) and `state` and keeps them in the token store, so a sign-in survives Android killing your app while the browser is open. The contract opens the page in a Custom Tab (the user's browser, never a WebView). `completeSignIn` checks `state`, exchanges the code and saves the tokens; the exchange finishes in the session's own scope, so an activity recreated meanwhile does not lose the sign-in. The default scopes are `openid email ai.chat.create wallet.charge offline_access`:

- `offline_access` gives a refresh token (30 days, rotating) so the user stays signed in; the access token lasts 15 minutes and the session renews it a minute before it expires and once after a 401. Renewals are single-flight, because each one invalidates the previous refresh token.
- Leave `offline_access` out of `scopes` to have the user authorize again whenever the access token expires. A sign-in-only app asks for `listOf("openid", "email")`.

The tokens are encrypted with AES-256-GCM under a key that stays in the Android Keystore (it cannot be exported), in files under `noBackupFilesDir` (never in backups or device transfers). A file that can never be decrypted again reads as signed out: it is damaged, the Keystore reports its key unusable (permanently invalidated or corrupted), or the key is missing every time it is asked for about a second (the Keystore also reports a key missing while it fails). When the Keystore only fails for a moment the tokens are kept: meanwhile `isSignedIn()` answers false and calls throw `IOException`, and the next call reads them again. Use one session in one process: two processes renewing the same refresh token at once end the session. `session.signOut()` forgets the tokens on this device and revokes them at AI Pay (best effort): the refresh token stops working at once, while an access token already issued can still call the API until it expires (at most 15 minutes). A sign-out while a sign-in is completing wins: that sign-in throws `ConnectError` with `SIGN_IN_REQUIRED` and its tokens are revoked.

Errors: `ConnectError` with `kind`:

| `kind` | Meaning |
|---|---|
| `AUTHORIZATION_FAILED` | AI Pay returned an error; `oauthError == "access_denied"` when the user declined. |
| `SIGN_IN_REQUIRED` | Nothing to renew with (never signed in, signed out, the access token expired without a refresh token, or the token endpoint refused the refresh token with `invalid_grant` or `token_inactive`: expired, revoked, or already used). Sign in again. When it ends a chat request, `requestKeys` holds that request's keys: after signing in, resend the same payload with them. |
| `CONFIGURATION` | The configuration cannot work; `message` says what to change (for example an unregistrable redirect URI). |
| others | `STATE_MISMATCH`, `MISSING_FLOW_STATE`, `MISSING_CODE`, `REDIRECT_MISMATCH` (restart the sign-in); `TOKEN_ENDPOINT`, `USER_INFO_ENDPOINT`, `REVOCATION_ENDPOINT`, `INVALID_RESPONSE` (`status`, `body`). |

A network failure is an `AIPayTransportError`. It and any other token endpoint error (`TOKEN_ENDPOINT`, for example `invalid_client` while AI Pay is having trouble) keep the tokens: the access token in use still serves until it expires, and the next call tries again.

On a JVM without Android, create `AIPaySession(config, store)` with your own `AIPayTokenStore` (the default keeps the tokens in memory only), open the URL from `beginSignIn()` in the browser and pass the URL that reached your redirect URI to `completeSignIn` (a desktop app can listen on `http://127.0.0.1:<port>/callback`). The step-by-step functions are on `AIPayConnect` (`createConnectUrl`, `handleCallback`, `exchangeCode`, `refreshAccessToken`, `getUserInfo`, `revokeToken`).

## 3. Call models (the bill travels with the response)

```kotlin
val client = AIPayClient("https://api.aipay.example", session)

val models = client.models.list()  // public catalog, cached up to 30 seconds
val model = models.first { it.isChat && it.isAvailable }.id

val reply = client.chat.completions.create(
  ChatParams(model = model, messages = listOf(ChatMessage.user("Hello")), maxTokens = 256))
println(reply.choices.first().message.content)
println(reply.aipay.totalChargedUUsd ?: reply.aipay.costUUsd)  // µUSD, as a string of digits
```

Streaming (a `Flow` that can be collected once; the connection closes when collection ends or is cancelled):

```kotlin
client.chat.completions.stream(ChatParams(model = model, messages = listOf(ChatMessage.user("Hello")))).collect { event ->
  when (event) {
    is ChatStreamEvent.Delta -> print(event.text)
    is ChatStreamEvent.Receipt -> println("\ncharged: ${event.aipay.costUUsd} ${event.finishReason}")
    is ChatStreamEvent.Replay -> println(event.completion.choices.first().message.content)
    else -> {}  // Reasoning, Audio, ToolCalls, Refusal, Logprobs
  }
}
```

- The financial final state of a stream is its `Receipt` event. A stream that ends, fails or is cancelled before it throws `StreamTruncatedError`: the outcome is unknown and the request may have been charged. Resend the same `ChatParams` with `idempotencyKey`/`replayKey` set from `error.requestKeys` to learn the result; never start over with new keys.
- After the receipt the charge is booked; a disconnect then is harmless.
- `ChatParams` also takes images, audio and files (`ChatContentPart`), tools (`ChatTool`, `ChatToolChoice`), structured output (`ChatResponseFormat`), logprobs, `modalities` and `audio`. Send only what the model's `capabilities` declare.
- Network and file work runs on background threads, so you can call these functions from the main thread; `stream.close()` (for a Stop button) also returns at once there.

## 4. Request keys and retries

- Every chat request gets an `Idempotency-Key` (UUID). Every error it can end with keeps the pair: `requestKeysOf(error)`. A same-key resend of a settled request returns its receipt and charges nothing again. Until the request is settled (a moment after its response; longer after an unknown outcome, while AI Pay confirms the cost upstream) the resend answers `IdempotencyConflictError` with `reason == "in_flight"`: wait and send it again. **A same-key POST is not read-only**: if the original never arrived, it can run now.
- The `Replay-Key` is opt-in: `AIPayClient.Options(autoReplayKey = true)` generates one per request, so a resend within 15 minutes returns the original content instead of the receipt alone.
- Automatic retries, with the same keys and exponential backoff that honors `Retry-After` (`maxRetries`, default 2): `ProviderError` with `retryable == true`, `RateLimitedError` (429) and requests that got no response. Never retried automatically: unknown outcomes (`outcomeUnknown`), error frames inside a stream, failures while reading a response body, price refusals (`pricing_stale`, `model_price_unavailable`) and cancellation.
- 401: the session renews the token once and the same request is sent again with the same keys (never with the token of a later sign-in). A 401 that reaches your code means the token could not be renewed: `ConnectError` with `SIGN_IN_REQUIRED` means sign in again. An `AIPayApiError` with status 401 or another `ConnectError` keeps the session, so try again later: the API could not check the token for a moment, or there is no refresh token (the access token then serves until it expires). The exception: tokens with neither a refresh token nor a known expiry end the session at that 401 (`isSignedIn()` turns false and the next call throws `SIGN_IN_REQUIRED`).
- 422 `budget_exceeded`: `maxTokens` is shrunk from `max_affordable_uusd` and the request is sent once more with new keys (nothing ran on a 422). Turn it off with `shrinkOnBudgetExceeded = false`.
- Cancelling the coroutine cancels the HTTP call. To recover a request you might cancel, give it keys first: `params.withNewKeys()`.

## 5. Errors

API errors are `AIPayApiError` (`status`, `code`, `message`, `requestId`, `details`, `retryable`, `reason`, `outcomeUnknown`, `charged`, `requestKeys`). Catch a subclass for one kind:

| Class | When |
|---|---|
| `InsufficientBalanceError` | 402: the user's AI balance is too low (`shortfallUUsd`). |
| `BudgetExceededError` | 422: over a limit the user set (`which`, `limitUUsd`, `maxAffordableUUsd`). |
| `AuthorizationError` | 403: the authorization is revoked, paused, or needs the user's consent again. |
| `IdempotencyConflictError` | 409 (`reason`: `payload_mismatch`, `in_flight`, `unknown_outcome`, `reclaimed_before_dispatch`). |
| `RateLimitedError` | 429. |
| `ProviderError` | Provider, accounting, catalog and capacity errors, including 500 `usage_unknown`. |

Below the API: `AIPayTransportError` (`phase` `CONNECTION` = no response arrived, `RESPONSE` = the body could not be read) and `StreamTruncatedError`. Branch on `code`, never on `message`. The SDK logs nothing; tokens and the Replay-Key never appear in `toString()`.

## Testing your app

Every network call goes through `AIPayHttpTransport`; pass your own to `AIPayClient`, `AIPaySession` and `AIPayConnect` functions to test without a network. `InMemoryTokenStore` replaces the Keystore store.

## Not included yet

Embeddings, image generation, live audio, webhooks, web search.

## License

MIT — see `LICENSE`.
