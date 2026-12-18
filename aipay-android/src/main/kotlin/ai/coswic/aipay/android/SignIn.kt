package ai.coswic.aipay.android

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContract
import androidx.browser.customtabs.CustomTabsIntent

/** How a sign-in in the browser ended. */
sealed class AIPaySignInResult {
  /** The browser redirected back: pass [callbackUrl] to `AIPaySession.completeSignIn`. */
  class Redirect(val callbackUrl: String) : AIPaySignInResult() {
    // The callback carries the authorization code and the state: never print them.
    override fun toString(): String = "Redirect(<callback URL>)"
  }

  /** The user closed the browser without finishing. */
  object Cancelled : AIPaySignInResult()

  /** No browser on the device can open the sign-in page. */
  object NoBrowser : AIPaySignInResult()
}

/**
 * Opens the authorization URL from `AIPaySession.beginSignIn()` in a Custom Tab (the user's browser,
 * never a web view) and returns the redirect.
 *
 * ```
 * private val signIn = registerForActivityResult(AIPaySignInContract()) { result ->
 *   if (result is AIPaySignInResult.Redirect) lifecycleScope.launch { session.completeSignIn(result.callbackUrl) }
 * }
 * // on the button: lifecycleScope.launch { signIn.launch(session.beginSignIn()) }
 * ```
 *
 * Your app must route its redirect URI to `AIPayRedirectActivity` (an intent filter in your manifest; see
 * the README). The result survives the app process being killed while the browser is open, and the session
 * keeps the sign-in in progress in its token store, so `completeSignIn` still works then.
 */
class AIPaySignInContract : ActivityResultContract<String, AIPaySignInResult>() {
  override fun createIntent(context: Context, input: String): Intent =
    Intent(context, AIPayAuthorizationActivity::class.java).putExtra(AIPayAuthorizationActivity.EXTRA_URL, input)

  override fun parseResult(resultCode: Int, intent: Intent?): AIPaySignInResult {
    val data = intent?.data
    return when {
      resultCode == Activity.RESULT_OK && data != null -> AIPaySignInResult.Redirect(data.toString())
      resultCode == AIPayAuthorizationActivity.RESULT_NO_BROWSER -> AIPaySignInResult.NoBrowser
      else -> AIPaySignInResult.Cancelled
    }
  }
}

/**
 * Shows the sign-in page in a Custom Tab and finishes with the redirect (`RESULT_OK`, the callback URL as
 * data), `RESULT_CANCELED` when the user came back without one, or [RESULT_NO_BROWSER]. Started through
 * [AIPaySignInContract].
 */
class AIPayAuthorizationActivity : Activity() {
  private var browserOpened = false

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    browserOpened = savedInstanceState?.getBoolean(STATE_BROWSER_OPENED) ?: false
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    // The redirect, forwarded by AIPayRedirectActivity: handled in onResume, which follows.
    setIntent(intent)
  }

  override fun onResume() {
    super.onResume()
    val redirect = intent.data
    if (redirect != null) {
      finishWith(RESULT_OK, Intent().setData(redirect))
      return
    }
    if (browserOpened) {
      // Back here without a redirect: the user closed the browser.
      finishWith(RESULT_CANCELED, null)
      return
    }
    val url = intent.getStringExtra(EXTRA_URL)
    if (url == null) {
      finishWith(RESULT_CANCELED, null)
      return
    }
    browserOpened = true
    try {
      CustomTabsIntent.Builder().build().launchUrl(this, Uri.parse(url))
    } catch (e: ActivityNotFoundException) {
      finishWith(RESULT_NO_BROWSER, null)
    }
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean(STATE_BROWSER_OPENED, browserOpened)
  }

  private fun finishWith(resultCode: Int, data: Intent?) {
    setResult(resultCode, data)
    finish()
  }

  companion object {
    /** The extra with the authorization URL. */
    const val EXTRA_URL = "ai.coswic.aipay.android.AUTHORIZATION_URL"

    /** No browser could open the sign-in page. */
    const val RESULT_NO_BROWSER = Activity.RESULT_FIRST_USER + 1

    private const val STATE_BROWSER_OPENED = "ai.coswic.aipay.android.BROWSER_OPENED"
  }
}

/**
 * Receives the redirect from the browser and hands it to the sign-in in progress. Declare the intent filter
 * for your redirect URI on this activity in your app's manifest.
 *
 * Any app can open this activity with any URL: the session refuses a callback whose `state` is not the one
 * it sent, so a forged redirect cannot complete a sign-in.
 */
class AIPayRedirectActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val forward =
      Intent(this, AIPayAuthorizationActivity::class.java)
        .setData(intent.data)
        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    if (intent.data != null) startActivity(forward)
    finish()
  }
}
