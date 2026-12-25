# Changelog

## 0.7.0

- Create and stream stateless Responses. Recover a receipt using the original request keys. Require a verified zero data retention route when needed.
- Use `/v1/messages` with text, streaming, client tools and AI Pay receipts. Read each model’s supported tool choices for Chat and Messages before requiring a function.

## 0.6.0

- Choose Exa for text queries in `WebSearchOptions`. Set `maxCharacters` or `searchContextSize`. Check `webSearchEngines`, mode prices and result limits on the selected model.
- Automatic search can send the query to Exa. Specify the native engine to keep it with the model provider.

## 0.5.0

- Add `createBatch` and `createGrouped`, model capability helpers, optional dimensions and ordered Float32 results. Existing single-vector calls are unchanged.
- One request per batch. Results over 1 MiB replay only the original receipt.

## 0.4.0

- Unsupported optional controls previously returned HTTP 400. The gateway now skips them and lists them in `aipay.ignored_parameters`. Set `provider.require_parameters=true` to restore HTTP 400.
- Breaking for exhaustive `when`: handle the new `ChatRole.DEVELOPER` value.
- Read all prompt price tiers and the applied threshold on the receipt. Require a server token quote before retrying a tiered request.
- Continue a conversation with named speakers, developer instructions, assistant refusals and an optional reasoning summary.
- Return the original 422 on `full_input_reserve` without changing keys or reducing the output budget.
- Accept verbosity and provider requirements. Expose skipped fields, text context and reductions of an implicit output limit.
- Use the server's token quote on 422, including zero, and preserve caller options on a single smaller retry.

## 0.3.0

- Breaking for exhaustive `when`: handle the new `ChatStreamEvent.Annotations` and `ChatContentPart.VideoUrl` types.
- Add web search with `ChatParams(webSearch = WebSearchOptions(...))` or the legacy `plugins` (`WebSearchPlugin`). Read `webSearchMaxUses`, `webSearchPriceUsd` and `samplingParameters` from the model list.
- Read URL citations from `message.annotations` and `ChatStreamEvent.Annotations`. `ChatMessage.assistantReply(message)` sends them back unchanged.
- Read `created` and the optional `cachedTokens`, `cacheWriteTokens`, `reasoningTokens` and `webSearchRequests` usage details. A missing value is unknown, not zero.
- Send inline MP4 using `ChatContentPart.VideoUrl`. Write uploads to OkHttp in 8 KiB segments without replaying POSTs.
- Accept generated images up to 12 MiB each and 12 MiB in total per response.
- Use `inputType` to distinguish a query from a document when the embedding model advertises both.

## 0.2.0

- Send reasoning controls, explicit cache breakpoints, `max_completion_tokens`, `n`, `stream_options` and `usage`. Preserve the chosen token-limit spelling on a budget retry.
- Add `client.audio.transcriptions.create` with receipt recovery and no automatic retries.
- Add `client.embeddings.create` and `client.images.generate`. Read reasoning and prompt cache capabilities from the model list.
- Include the new cached content part in exhaustive switches over chat parts.
- Prevent OkHttp from silently repeating request bodies on timeouts. SDK-level chat retry options still apply.

## 0.1.0

First release of the AI Pay Kotlin SDK: `ai.coswic:aipay` (the core, JVM 11+) and `ai.coswic:aipay-android` (Android 7.0+, API 24).

- Sign in with AI Pay: `AIPaySession` (PKCE S256, state check); on Android `AIPaySignInContract` opens a Custom Tab and `AIPayRedirectActivity` receives a reverse-domain custom scheme or an https App Link. Tokens encrypted with an Android Keystore key (`AIPayAndroid.createSession`, `KeystoreTokenStore`), renewed before expiry and once after a 401, single-flight because refresh tokens rotate; a sign-in in progress survives the app process being killed; `signOut` revokes. Step-by-step functions on `AIPayConnect`.
- Chat: `client.chat.completions.create` and `stream` (a `Flow` of events; the receipt event is the financial final state, `StreamTruncatedError` when a stream ends without it). Idempotency-Key on every request, opt-in Replay-Key, automatic retries only where the TypeScript SDK retries, 422 budget shrink with new keys. Cancelling the coroutine cancels the HTTP call.
- `client.models.list()` (public catalog, cached at most 30 seconds and never past `valid_until`).
- Errors and receipt fields named as in the TypeScript SDK (`AIPayApiError` and its subclasses, `requestKeysOf`, `costUUsd`, …).
