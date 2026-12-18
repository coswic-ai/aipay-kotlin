# Changelog

## 0.1.0

First release of the AI Pay Kotlin SDK: `ai.coswic:aipay` (the core, JVM 11+) and `ai.coswic:aipay-android` (Android 7.0+, API 24).

- Sign in with AI Pay: `AIPaySession` (PKCE S256, state check); on Android `AIPaySignInContract` opens a Custom Tab and `AIPayRedirectActivity` receives a reverse-domain custom scheme or an https App Link. Tokens encrypted with an Android Keystore key (`AIPayAndroid.createSession`, `KeystoreTokenStore`), renewed before expiry and once after a 401, single-flight because refresh tokens rotate; a sign-in in progress survives the app process being killed; `signOut` revokes. Step-by-step functions on `AIPayConnect`.
- Chat: `client.chat.completions.create` and `stream` (a `Flow` of events; the receipt event is the financial final state, `StreamTruncatedError` when a stream ends without it). Idempotency-Key on every request, opt-in Replay-Key, automatic retries only where the TypeScript SDK retries, 422 budget shrink with new keys. Cancelling the coroutine cancels the HTTP call.
- `client.models.list()` (public catalog, cached at most 30 seconds and never past `valid_until`).
- Errors and receipt fields named as in the TypeScript SDK (`AIPayApiError` and its subclasses, `requestKeysOf`, `costUUsd`, …).
