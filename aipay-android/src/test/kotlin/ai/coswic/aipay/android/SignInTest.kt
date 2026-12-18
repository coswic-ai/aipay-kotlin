package ai.coswic.aipay.android

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import androidx.test.core.app.ApplicationProvider
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
class SignInTest {
  private val context: Context = ApplicationProvider.getApplicationContext()
  private val url = "https://auth.aipay.test/oauth2/auth?client_id=client-123&state=state-1"
  private val callback = "com.example.aidd:/oauth/callback?code=code-1&state=state-1"

  private fun signInIntent() = AIPaySignInContract().createIntent(context, url)

  @Test
  fun contractBuildsTheIntentAndReadsEveryResult() {
    val contract = AIPaySignInContract()
    val intent = contract.createIntent(context, url)
    assertEquals(AIPayAuthorizationActivity::class.java.name, intent.component?.className)
    assertEquals(url, intent.getStringExtra(AIPayAuthorizationActivity.EXTRA_URL))

    val redirect = assertIs<AIPaySignInResult.Redirect>(contract.parseResult(Activity.RESULT_OK, Intent().setData(Uri.parse(callback))))
    assertEquals(callback, redirect.callbackUrl)
    assertFalse(redirect.toString().contains("code-1"), "the code never appears in logs")
    assertEquals(AIPaySignInResult.Cancelled, contract.parseResult(Activity.RESULT_OK, null))
    assertEquals(AIPaySignInResult.Cancelled, contract.parseResult(Activity.RESULT_CANCELED, null))
    assertEquals(AIPaySignInResult.NoBrowser, contract.parseResult(AIPayAuthorizationActivity.RESULT_NO_BROWSER, null))
  }

  @Test
  fun opensACustomTabThenReturnsTheRedirect() {
    val controller = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, signInIntent()).setup()
    val activity = controller.get()
    val browser = assertNotNull(shadowOf(activity).nextStartedActivity)
    assertEquals(Intent.ACTION_VIEW, browser.action)
    assertEquals(url, browser.dataString)
    assertTrue(browser.hasExtra(CustomTabsIntent.EXTRA_SESSION), "a Custom Tab (the user's browser), not a web view")
    assertFalse(activity.isFinishing)

    controller.pause().stop() // the browser covers it
    // AIPayRedirectActivity forwards the callback to the activity waiting for it, which comes back to the front.
    controller.newIntent(Intent(context, AIPayAuthorizationActivity::class.java).setData(Uri.parse(callback)))
    controller.restart().resume()
    assertTrue(activity.isFinishing)
    assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
    assertEquals(callback, shadowOf(activity).resultIntent.dataString)
    assertNull(shadowOf(activity).nextStartedActivity, "the browser opened once")
  }

  @Test
  fun comingBackWithoutARedirectIsCancelled() {
    val controller = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, signInIntent()).setup()
    val activity = controller.get()
    assertNotNull(shadowOf(activity).nextStartedActivity)
    controller.pause().resume() // the user closed the browser
    assertTrue(activity.isFinishing)
    assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
    assertNull(shadowOf(activity).nextStartedActivity)
  }

  @Test
  fun theOpenedBrowserSurvivesRecreation() {
    val first = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, signInIntent()).setup()
    assertNotNull(shadowOf(first.get()).nextStartedActivity)
    val saved = Bundle()
    first.saveInstanceState(saved).pause().stop().destroy()
    // Recreated (for example after the process was killed) and back without a redirect: cancelled, and the
    // browser is not opened a second time.
    val again = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, signInIntent()).setup(saved)
    assertTrue(again.get().isFinishing)
    assertEquals(Activity.RESULT_CANCELED, shadowOf(again.get()).resultCode)
    assertNull(shadowOf(again.get()).nextStartedActivity)
  }

  @Test
  fun noBrowserIsReported() {
    shadowOf(context as Application).checkActivities(true)
    val activity = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, signInIntent()).setup().get()
    assertTrue(activity.isFinishing)
    assertEquals(AIPayAuthorizationActivity.RESULT_NO_BROWSER, shadowOf(activity).resultCode)
  }

  @Test
  fun noUrlIsCancelled() {
    val activity = Robolectric.buildActivity(AIPayAuthorizationActivity::class.java, Intent(context, AIPayAuthorizationActivity::class.java)).setup().get()
    assertTrue(activity.isFinishing)
    assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
    assertNull(shadowOf(activity).nextStartedActivity)
  }

  @Test
  fun redirectActivityForwardsTheCallback() {
    val redirect = Robolectric.buildActivity(AIPayRedirectActivity::class.java, Intent(Intent.ACTION_VIEW, Uri.parse(callback))).create().get()
    val forwarded = assertNotNull(shadowOf(redirect).nextStartedActivity)
    assertEquals(AIPayAuthorizationActivity::class.java.name, forwarded.component?.className)
    assertEquals(callback, forwarded.dataString)
    val flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
    assertEquals(flags, forwarded.flags and flags)
    assertTrue(redirect.isFinishing)

    val empty = Robolectric.buildActivity(AIPayRedirectActivity::class.java, Intent(Intent.ACTION_VIEW)).create().get()
    assertNull(shadowOf(empty).nextStartedActivity)
    assertTrue(empty.isFinishing)
  }

  @Test
  fun manifestDeclaresTheActivities() {
    val packageManager = context.packageManager
    val authorization = packageManager.getActivityInfo(ComponentName(context, AIPayAuthorizationActivity::class.java), 0)
    assertFalse(authorization.exported, "only the app itself starts the sign-in")
    assertEquals(ActivityInfo.LAUNCH_SINGLE_TASK, authorization.launchMode)
    val redirect = packageManager.getActivityInfo(ComponentName(context, AIPayRedirectActivity::class.java), 0)
    assertTrue(redirect.exported, "the browser must be able to deliver the redirect")
  }
}
