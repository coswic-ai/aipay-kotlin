# AI Pay Kotlin SDK (Android, JVM)

> **Open sign-up.** Anyone can open an AI Pay account with a Coswic account; no invitation is needed, and the same goes for your users the first time they use your app's "Sign in with AI Pay". New accounts have no free credit; top up and you can use AI. Create your app in the Console, then integrate with its public client ID and the flow below.

Sign users in with AI Pay and call models from an Android app (or any JVM program); each response carries its receipt (what the user was charged).

- `ai.coswic:aipay-android`: Android 7.0+ (API 24); your app compiles against API 36 or later (`compileSdk`, which AndroidX Activity and Browser require). Sign-in in a Custom Tab, tokens encrypted with an Android Keystore key. Includes the core.
- `ai.coswic:aipay`: the core, on any JVM 11+ (Kotlin coroutines; OkHttp 5, kotlinx-coroutines and kotlinx-serialization-json).
- **Developer guide**: https://ai-pay.coswic.ai/docs?lang=en — scopes, request rules, receipts, retry discipline, error codes.
- **Models and prices**: https://ai-pay.coswic.ai/models?lang=en (JSON at `GET /v1/models`). Use the exact model `id` from the catalog.

The examples use placeholder hosts (`https://api.aipay.example`, `https://auth.aipay.example`); use the API base and authorization server of the environment you integrate with — the developer guide fetched from that environment has both filled in.

## Install

```kotlin
dependencies {
  implementation("ai.coswic:aipay-android:0.7.0")
  // If the release is pending on Maven Central, use the HTTP example in the developer docs.
  // On a JVM without Android: implementation("ai.coswic:aipay:0.7.0")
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

Check `upstreamZeroDataRetention` in the `GET /v1/models` result. Only reachable
endpoints listed for zero data retention (ZDR) that explicitly exclude Safety Retention qualify.
The value is true if all qualify, false if any do not, and unknown when absent or null
(including older observations). This describes the last valid price observation.
It does not restrict the route of a future request.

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

### Reasoning and media requests (0.2.0)

For models with `aipay.image_generation.maximum_image_bytes` above 4 MiB, confirm that version 0.3.0 or later is available and installed before calling `images.generate`. A single image can use the entire 12 MiB decoded limit. A shorter response bills only delivered images. Save both request keys before retrying a lost response.

If an older SDK fails to display a generated image because it exceeds 4 MiB, AI Pay has already charged for the image and keeps it encrypted for 15 minutes. Within 15 minutes of settlement, upgrade and resend the same request with the original Idempotency-Key and Replay-Key to retrieve it without another charge; after that only the receipt is returned.

Use your signed-in `client` and run only the call you need after confirming the cost.

Choose exact IDs from `GET /v1/models` with `aipay.availability.status` set to `available`. In order the examples need chat (`operation` is `chat` or absent), `audio_transcription`, `embeddings` and `image_generation`. Disable the action if no matching model is available. Chat, transcription and images require `ai.chat.create wallet.charge`. Embeddings require separate consent for `ai.embeddings.create wallet.charge`.

Read `aipay.capabilities.reasoning` first. The `supported_efforts` list shows native levels. On a reasoning model, another positive level can be mapped to a supported setting. You can also set the effort with `reasoning_effort`. When `mandatory: true` you cannot turn reasoning off. A missing or `null` value means unknown. Only show the off switch if `can_disable: true` and send just `reasoning: {enabled: false}` to disable it. `include_reasoning: false` or `reasoning.exclude: true` hides the reasoning. Reasoning tokens can still cost money. Choose a cache lifetime from `aipay.capabilities.prompt_cache.cache_control_ttls`. Omitting the lifetime requires `5m`. TypeScript and Python take `cache_control` on a content part. Swift uses `.cached(.text("Hello"), ttl: "5m")` and Kotlin uses `ChatContentPart.Cached(ChatContentPart.Text("Hello"), "5m")`.

`max_completion_tokens` is an alias for `max_tokens`. If you send both, give them the same value.
Chat accepts `n` of 1 only. `usage` and `stream_options` are compatibility options and cannot suppress a receipt.
Use `maxCompletionTokens`, `maxTokens`, `streamOptions`, `reasoningEffort` and `includeReasoning` for the corresponding request fields. `ChatParams` also accepts `n`, `usage` and `reasoning`.

```kotlin
val answer = client.chat.completions.create(ChatParams(
  model = chatID, messages = listOf(ChatMessage.user("Hello")),
  reasoning = ReasoningOptions(effort = "low"), includeReasoning = false))
val transcript = client.audio.transcriptions.create(
  model = speechID, inputAudio = TranscriptionAudio(recording, "wav"), language = "zh")
val vector = client.embeddings.create(model = vectorID, input = "Hello")
val picture = client.images.generate(model = imageID, prompt = "A blue boat")
```

For transcription choose a model that accepts WAV. Use standard base64 without a URL prefix for TypeScript and Python, `Data` for Swift or `ByteArray` for Kotlin. Read `text` for the transcript. An empty string means silence. A receipt-only replay omits the transcript. Without a Replay-Key, a lost reply can leave you with a charge and no way to retrieve the transcript. Transcription, embedding and image calls have no automatic retries. Securely preserve the original payload, request keys and `aipay.request_id`. Check the original request if the outcome is unknown.

Media calls send one POST. On a 401 they return the error without automatically renewing the token or resending the request. Before a media call, generate and securely save your own `idempotencyKey` and `replayKey` with the original payload. A timeout or cancellation can occur after charging, before the SDK can give you the generated keys. Check the original outcome before sending anything else.

For recordings, use `TranscriptionAudio(bytes, format)`. The constructor copies the bytes to keep the request stable. Create large inputs off the main thread and avoid reading `data`, which materializes a base64 string. The SDK encodes media requests and processes responses on a background dispatcher. Allow space for the original, its snapshot and the encoded request (about 60 MB in total for an 18 MB recording), plus the response and normal app memory. On memory-constrained devices prefer smaller clips.

## 4. Request keys and retries

- Every chat request gets an `Idempotency-Key` (UUID). Every error it can end with keeps the pair: `requestKeysOf(error)`. A same-key resend of a settled request returns its receipt and charges nothing again. Until the request is settled (a moment after its response; longer after an unknown outcome, while AI Pay confirms the cost upstream) the resend answers `IdempotencyConflictError` with `reason == "in_flight"`: wait and send it again. **A same-key POST is not read-only**: if the original never arrived, it can run now.
- The `Replay-Key` is opt-in: `AIPayClient.Options(autoReplayKey = true)` generates one per request, so a resend within 15 minutes returns the original content instead of the receipt alone.
- Automatic chat retries, with the same keys and exponential backoff that honors `Retry-After` (`maxRetries`, default 2): `ProviderError` with `retryable == true`, `RateLimitedError` (429) and requests that got no response. Never retried automatically: unknown outcomes (`outcomeUnknown`), error frames inside a stream, failures while reading a response body, price refusals (`pricing_stale`, `model_price_unavailable`) and cancellation.
- On a chat 401 the session renews the token once and the same request is sent again with the same keys (never with the token of a later sign-in). A 401 that reaches your code means the token could not be renewed: `ConnectError` with `SIGN_IN_REQUIRED` means sign in again. An `AIPayApiError` with status 401 or another `ConnectError` keeps the session, so try again later: the API could not check the token for a moment, or there is no refresh token (the access token then serves until it expires). The exception: tokens with neither a refresh token nor a known expiry end the session at that 401 (`isSignedIn()` turns false and the next call throws `SIGN_IN_REQUIRED`).
- On `full_input_reserve` the SDK returns the original error immediately. Wait for pending calls to complete, reduce the input or raise the limit.
- If another chat request exceeds the spending limit, the SDK reads `maxAffordableOutputTokens` from the 422 error. A positive quote can trigger one smaller request with fresh keys. A zero quote stops the retry. With older servers that omit the token quote, the SDK uses the output price and the affordable amount.
- **If a chat coroutine may be cancelled**, set `shrinkOnBudgetExceeded = false` in `AIPayClient.Options`. Otherwise a budget rejection may start a smaller request with fresh keys before the caller sees them. Before each attempt, use `params.withNewKeys(replayKey = true)` once and securely save the returned parameters, including the output limits, `idempotencyKey` and `replayKey`. If cancelled, use those saved parameters unchanged to check the outcome. A changed payload after a confirmed refusal needs fresh keys. Cancelling the HTTP call does not tell you whether the request was charged.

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

Live audio and webhooks.

### Embed multiple texts (0.5.0)

Choose an available `embeddings` model in `/v1/models` and use its ID as `model`.
Ask for `ai.embeddings.create` and `wallet.charge`. Check `aipay.embedding.batch` for
the first call and `contextual_documents` for the second. Each example makes one
separately billed request. A flat list keeps texts independent. Nested lists keep chunks
of the same document together. Use flat input for queries.

```kotlin
val batch = client.embeddings.createBatch(model = model, inputs = listOf("red", "blue"))
val grouped = client.embeddings.createGrouped(
  model = model, documents = listOf(listOf("first page", "second page"), listOf("another document"))
)
// batch.vectors contains FloatArray vectors. grouped.documents keeps both groups.
```

Both methods request Base64 and decode little-endian Float32 vectors. Check
`ModelInfo.supportsBatchEmbeddings`, `maxEmbeddingBatchSize` (all chunks combined),
`supportsGroupedEmbeddings` and `supportsEmbeddingDimensions` before using optional features.
Keep using `create` for a single string. Each non-empty text must fit
`maximum_input_bytes` and together they must fit `maximum_batch_input_bytes`.
Use `dimensions` only when `dimensions_parameter` is true and keep a consistent
width across indexing and search. Check the actual width before saving a vector.

The SDK never splits or retries a batch. Save the vectors immediately. A result
over 1 MiB can only replay the receipt, even with a replay key. Empty results on
a replay mean the vectors could not be recovered. Resend only the same payload
with the same keys to avoid a second charge.

### Contextual embedding queries

Check `aipay.embedding.maximum_input_bytes` and `aipay.embedding.input_types` in the model list.
Use the same model and vector dimensions for indexing and searching. When the model
lists `query`, use `document` for indexing (the default) and `query` for searches. Omit the option on
other models. Some models automatically truncate long strings. Split long documents to preserve all
the text. Shorten a rejected input and use a new request key after changing it.

```kotlin
client.embeddings.create(model = model, input = "May weather", inputType = "query")
```

### Upload retries

Keep the original request keys and exactly the same content. For 429, wait for Retry-After. For 409 in_flight, wait until the first upload is no longer running before checking the same keys. A new key can start a second paid call. Do not automatically retry an unknown outcome.


### Ask about an MP4

Use a chat model with video in aipay.capabilities.inputs and aipay.video_input in the live
catalog. Use its ID and the MP4 bytes encoded as standard base64. Send at most one
5 MiB clip in an 8 MiB JSON request. When meter is prompt_tokens, the preauthorization
uses text, PDF page count and decoded text, and clip duration to estimate the input, up
to `max_input_tokens_reserved`. The output hold is added separately. AI Pay uses the larger of the page estimate and the decoded text size for a PDF. It first reserves twice the measured tokens per page or second. If the balance or spending limit is too low, it tries the measured token count once unless a full hold is required. The text allowance stays in place. A missing page count or duration requires the full input allowance.
Check aipay.capabilities.sampling_parameters for each model before setting seed or another sampling field. A new route may accept attachments and drop a sampling field. Omit fields that are missing from the list.
Dedicated models use
`input_tokens_reserved`. The charge for measured usage cannot exceed the hold. A full hold can apply if the gaps between the full and estimated holds on your
pending, unresolved or input-capped requests in the last 24 hours are nonzero and
would exceed US$10 with this request. It also applies if three distinct users on
this route reached the charge cap for extra input of that kind in 24 hours. Extra
output alone does not affect later holds.
For PDFs check native_pdf_input.maximum_files. For WAV or MP3 check audio_input.

```kotlin
val clip = client.chat.completions.create(ChatParams(
  model = videoID,
  messages = listOf(ChatMessage.user(listOf(
    ChatContentPart.Text("What happens first?"),
    ChatContentPart.VideoUrl("data:video/mp4;base64," + mp4Base64)
  ))),
  maxTokens = 128
))
```

## Native web search and usage details (0.3.0)

Select an available model with `native` in `aipay.capabilities.web_search.engines` (or `engine` equal to `native` on older servers) for this example.
Read `per_search_retail_usd` for the price of each search. Enable only on request.
The existing chat grant works. The default is one use, up to `max_uses_limit`.
You pay for searches up to the requested limit. If a native provider exceeds it,
AI Pay covers the extra search fees and pauses native search on that model
for 30 days. Check `/v1/models` again before requesting search. Ordinary
chat and previously issued receipts remain available.
The model can skip searching. Results count as input. The hold includes the
search budget and each round of input and output. Actual charges cannot exceed it.

```kotlin
val result = client.chat.completions.create(ChatParams(
  model = searchID,
  messages = listOf(ChatMessage.user("Find the latest Python release. Cite python.org.")),
  maxTokens = 512, webSearch = WebSearchOptions(engine = "native", maxUses = 1)))
val sources = result.choices.firstOrNull()?.message?.annotations.orEmpty()
val hits = result.usage.cachedTokens
```

Read URL citations from the assistant message or an `annotations` stream event.
To reuse streamed citations, append the entries from each `ChatStreamEvent.Annotations` event to `annotations` in arrival order without changes. You can also omit them.
Treat URLs and text as untrusted. Update exhaustive stream switches for the new event.
The legacy web plugin and `:online` suffix are alternatives to the search tool.
Check the receipt for actual charges. The response and final stream receipt can
include `created` (Unix seconds), `usage.prompt_tokens_details.cached_tokens`,
`usage.prompt_tokens_details.cache_write_tokens`, `usage.completion_tokens_details.reasoning_tokens`
and `usage.server_tool_use_details.web_search_requests`. Missing readings are unknown.
Older responses and replays may omit them. Never add the details to totals again.
Use `usage.created` on receipt events and `usage.cachedTokens`, `usage.cacheWriteTokens`, `usage.reasoningTokens` and `usage.webSearchRequests` on both paths.

### Choose a search engine (0.6.0)

Check `aipay.capabilities.web_search.engines` in `GET /v1/models`. With
automatic selection, `mode`, `max_characters` or `search_context_size` require
Exa. Other requests prefer native search when available and use Exa otherwise.
Pin `native` if the query must stay with the model provider.
Exa receives the search query. Keep confidential data out of it.

For Exa, keep all messages text-only. An attachment anywhere in the history
returns HTTP 400 with no charge. Use just one domain list. Search tools accept
`allowed_domains` or `excluded_domains` and the aliases `include_domains`
or `exclude_domains`. For `openrouter:web_search` use `parameters` only.
Check `web_search.exa` and read
`modes.auto.per_search_retail_usd` for the example below. Replace the
search tool in the example above with these settings. The charge for an
empty result can be the same as for a match. The receipt records billed
searches in `aipay.usage.web_search`.

```kotlin
val search = WebSearchOptions(
  engine = "exa", mode = "auto", maxUses = 1, maxResults = 2, maxCharacters = 512)
val withSearch = ChatParams(model = searchID, webSearch = search, maxTokens = 512,
  messages = listOf(ChatMessage.user("Find the latest Python release. Cite python.org.")))
```

Use `webSearchEngines` and `exaSearchPriceUsd()` on `ModelCapabilities` to check availability and the auto price. A missing price means the mode is unavailable.

For each result, `maxCharacters` overrides `searchContextSize` (`low`, `medium` or `high`). If HTTP 400 includes `details.limit = exa_first_band`, lower the result count, length, output or search count. This refusal is free.

## Optional controls and long text

Set `verbosity` to `low`, `medium` or `high` when the model lists `aipay.capabilities.verbosity` as true.
Use `provider = ProviderOptions(requireParameters = true)` to require supported options.
Otherwise check `ignoredParameters` on the receipt, including the final stream receipt and replay.
Compatibility fields such as `metadata`, `store`, `user`, `sessionId`,
`trace` and `prediction` do not reach the model. Do not send secrets in those fields.

For plain text, read `textContextTokens` from the model listing when present.
Leave room for tools and the answer. Use streaming for long prompts. A prompt rejected before execution with
`context_length_exceeded` releases the hold. Shorten the prompt and use fresh request keys.
When you leave the output limit unset, the gateway may reduce it to fit the budget.
Look for `appliedMaxOutputTokens` on the receipt.

## Continue a conversation

Use `developer` for app instructions. Give speakers a `name` on any role except `tool`.
Let `answer` be the previous assistant message for “Name a season.” On the next turn,
reusing that message also sends its `refusal` if present. The example requests a concise summary.

```kotlin
val next = client.chat.completions.create(ChatParams(
  model = model,
  messages = listOf(
    ChatMessage.developer("Answer briefly.", name = "Guide"),
    ChatMessage.user("Name a season."),
    ChatMessage.assistantReply(answer),
    ChatMessage(ChatRole.USER, ChatMessage.Content.Text("Another?"), name = "Bo"),
  ),
  reasoning = ReasoningOptions(summary = "concise"),
))
```

A name and a refusal count toward input. You may omit prior `annotations` or
send them back unchanged. They stay out of the prompt and cost nothing. The receipt
lists `messages.annotations` for unrecognized entries. Keep citation history within
512 KiB per request. Use the original array when retrying with the same keys.

`reasoning.summary` accepts `auto`, `concise` or `detailed`. The model can omit the
summary. Unsupported requests follow the optional control rules above. A summary alone keeps the usual default effort.

## Prompt length pricing

Check `model.pricing.inputPriceTiers` in the model list. Use the last tier for which the total
prompt token count **exceeds** `tier.afterPromptTokens`. Equality keeps the previous
rates. Cache reads and writes already count toward the total. If no tier
applies, use the base prices. Otherwise `tier.retailPricesPerMillionUUsd` applies to the full
request, including output. Prices are strings in micro-USD per million units.

The hold uses an estimate. Check `receipt.priceTierAfterPromptTokens` for the threshold used at settlement.
Zero means base rates on a tiered model. A flat-price receipt omits the field.
A tiered request needs a server token quote for an automatic smaller retry.

## License

MIT — see `LICENSE`.

## Require zero data retention

Start with an authorized `client`. Check `aipay.supports_zero_data_retention`
and send `provider.zdr=true`. The API verifies the route again at dispatch.
It excludes Safety Retention and never falls back to an unverified endpoint.

```kotlin
val route = client.models.list().firstOrNull {
  it.isChat && it.supportsZeroDataRetention == true
} ?: error("No verified inference route")
val result = client.chat.completions.create(ChatParams(
  model = route.id, messages = listOf(ChatMessage.user("Hello")),
  provider = ProviderOptions(zdr = true), maxTokens = 128,
))
```

For Messages, embeddings, images and transcription, use `provider = ProviderPrivacy.ZERO_DATA_RETENTION`.
The App owner can require this for every request in Console settings.
`provider.data_collection="deny"` alone only excludes training.
Keep the restriction on errors. `zdr_unavailable` means the model has no
verified route. Hosted search and the PDF parser return `zdr_external_processing`.
Live does not have a verified route. These refusals cost nothing.
The policy covers routine storage by inference providers. In-memory caching
and legally required safety review may still apply. AI Pay keeps its own
billing and replay records.

## OpenAI Responses

Check that the published SDK version is 0.7.0 or later and that its release notes include Responses.

Use `POST /v1/responses` with a signed-in AI Pay client authorized for `ai.chat.create` and `wallet.charge`. This example makes one paid request. Choose a model after checking availability, price and `aipay.capabilities.responses_api.endpoint` in `GET /v1/models`. The service is stateless. Send the conversation again as input and leave `previous_response_id` unset.

```kotlin
val row = client.models.list().firstOrNull {
  it.isAvailable && it.capabilities?.supportsResponses == true
} ?: error("No Responses model available")
val params = ResponsesParams(
  model = row.id, input = kotlinx.serialization.json.JsonPrimitive("Hello"),
  maxOutputTokens = 256, store = false,
)
val reply = client.responses.create(params)
println(reply.aipay.costUUsd)
reply.output?.let { println(it) }
```

Check `responsesToolChoiceModes` on the capabilities. For events, collect `client.responses.stream(params)` once and close the stream if you skip collection.

Read messages, reasoning and function items from `output`. Use tools only after a completed response and validate their arguments. When sending the result back, include the original `function_call` and a `function_call_output` with the same `call_id`. Check `responses_api.tool_choice_modes` before forcing a function.

On a stream, display `response.output_text.delta` events. The final `response.completed` or `response.incomplete` carries the receipt in `response.aipay`. Incomplete output can still cost money. Cache reads and writes are included in input tokens. On interruption, keep the exact payload with its original `max_output_tokens`, idempotency key and replay key. The client sends once. Recovery may return only an `aipay_receipt`, exposed on a stream as one `replay` event.

In a new turn, append the entire previous `output` array to `input` in order. Keep reasoning items, including any `signature`, `format` and `encrypted_content`, intact. Then add one `function_call_output` for each completed, validated call. Never run an undeclared function or execute partial arguments. A receipt alone contains no reusable answer.

With native text and function tools, the service can return `response.reasoning_text.delta` and `response.reasoning_summary_text.delta`. Read the terminal `response.output` as well. When using inline media or hosted search, earlier reasoning is omitted from the model request. Look for `aipay.note`. History annotations and log probabilities are omitted on the next request.

The receipt lists these local fields in `aipay.ignored_parameters` when supplied with non-null values. They do not reach the model. `user`, `prompt_cache_key`, `prompt_cache_retention`, `prompt_cache_options`, `safety_identifier`, `session_id`, `trace`, `stream_options`. A null optional field has the same effect as omission. Omit `models`, `plugins`, `conversation`, `prompt` and `context_management` or set them to null. Supplying values for them stops the request before payment.

## Anthropic Messages

For AI Pay Messages and per-value tool choices, use TypeScript 0.12.0+, Python, Swift or Kotlin 0.7.0+, or CLI 0.15.0+. Check that the required version is published before installing. These versions do not apply when using the official Anthropic SDK directly.

To choose a function, check `model.capabilities?.toolChoiceModes` for Chat and `model.capabilities?.messagesToolChoiceModes` for Messages. With `tools`, look for `required` (Chat) or `any` (Messages) to require a tool, and `function` (Chat) or `tool` (Messages) for a named function. With tools, omitting the choice and specifying auto both let the model decide. An absent list gives no per-value information.

AI Pay removes `metadata.user_id` before dispatch. If present, `stop_sequences` accepts one to four strings of 1 to 64 characters each. Ignore unknown events and check for new `stop_reason` values. If the output limit cuts off a strict tool call, its unfinished block is omitted. Even after `content_block_stop`, `partial_json` may be incomplete. Wait for the complete reply and require `stop_reason` of `tool_use`, an authorized tool name and valid input before invoking it.

Use an authorized AI Pay client with `ai.chat.create` and `wallet.charge`. Check the price and choose an available row advertising `aipay.capabilities.messages_api`. This example makes one paid call to `POST /v1/messages`.

**Kotlin**

```kotlin
val routes = client.models.list()
val row = routes.firstOrNull {
  it.isAvailable && it.capabilities?.supportsMessages == true
} ?: error("No Messages model available")
val input = kotlinx.serialization.json.JsonObject(mapOf(
  "role" to kotlinx.serialization.json.JsonPrimitive("user"),
  "content" to kotlinx.serialization.json.JsonPrimitive("Hello")
))
val reply = client.messages.create(MessagesParams(
  model = row.id, messages = listOf(input), maxTokens = 256
))
println(reply.aipay.costUUsd)
reply.content?.let { println(it) }
```

For streaming, use `client.messages.stream`. Read the cumulative `usage` and `aipay` receipt in `message_delta` once, then require `message_stop`. A JSON recovery response produces one `replay` event. A `type` of `aipay_receipt` means only the receipt is available. The SDK sends Messages once. Keep keys private and review the outcome before resending. Preserve document citations only when returned, and retain signatures with thinking blocks in conversation history.

If a chat request loses its response after automatic budget adjustment, inspect `requestKeysOf(error)?.sentOutputLimits` when request keys are present. Recreate the actual sent values of `max_tokens` and `max_completion_tokens`, omitting fields that were absent. Empty limits mean neither was sent. Missing limit metadata leaves the values unknown. Keep the original keys with that payload.

Use `expiration_date` and `aipay.stop_selling_at` from `GET /v1/models` to plan a move before the earlier UTC deadline. Check availability separately.
