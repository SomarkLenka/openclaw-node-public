package ai.openclaw.app.somark

import ai.openclaw.app.R
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class SomarkIconsTest {
  private val context = RuntimeEnvironment.getApplication()

  @Before
  fun reset() = SomarkIcons.resetForTest(context)

  @After
  fun cleanUp() = reset()

  @Test
  fun manifestHasOneLauncherAliasPerIconAndOnlyTheDefaultStartsEnabled() {
    val launchers =
      context.packageManager
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0)
        .map { it.activityInfo.name }
    assertEquals(listOf(SomarkIcons.launcherIcon(SomarkIcons.DEFAULT_LAUNCHER).alias), launchers)
    SomarkIcons.launcherIcons.forEach { icon ->
      val info = context.packageManager.getActivityInfo(ComponentName(context.packageName, icon.alias), PackageManager.MATCH_DISABLED_COMPONENTS)
      assertEquals("ai.openclaw.app.MainActivity", info.targetActivity)
    }
  }

  @Test
  fun chosenLauncherIconBecomesTheOnlyEnabledAlias() {
    SomarkIcons.chooseLauncher(context, "champagne_radiant")
    ShadowLooper.idleMainLooper()

    val pm = context.packageManager
    SomarkIcons.launcherIcons.forEach { icon ->
      val expected =
        if (icon.id == "champagne_radiant") PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
      assertEquals(icon.id, expected, pm.getComponentEnabledSetting(ComponentName(context.packageName, icon.alias)))
    }
    assertEquals("champagne_radiant", SomarkIcons.state(context).value!!.appliedLauncher)
  }

  @Test
  fun eventsSwapIconsByPriorityAndExpire() {
    var now = 1_000_000L
    SomarkIcons.clock = { now }
    SomarkIcons.chooseStatus(context, "reactor")
    assertTrue(
      SomarkIcons
        .handleRulesSet(
          context,
          """{"rules":[{"event":"call.active","status":"core","launcher":"glacier_radiant","priority":5},{"event":"digest.ready","status":"reactor","priority":1,"ttlSeconds":60}]}""",
        ).ok,
    )
    assertFalse(SomarkIcons.handleEvent(context, """{"event":"no.rule"}""").ok)

    assertTrue(SomarkIcons.handleEvent(context, """{"event":"digest.ready"}""").ok)
    assertTrue(SomarkIcons.handleEvent(context, """{"event":"call.active","ttlSeconds":30}""").ok)
    assertEquals(R.drawable.somark_status_core, SomarkIcons.smallIcon(context))
    assertEquals("glacier_radiant", SomarkIcons.state(context).value!!.launcher)

    now += 31_000
    ShadowLooper.idleMainLooper(31, TimeUnit.SECONDS)
    val afterCall = SomarkIcons.state(context).value!!
    assertEquals(setOf("digest.ready"), afterCall.active.keys)
    assertEquals(SomarkIcons.DEFAULT_LAUNCHER, afterCall.launcher)

    assertTrue(SomarkIcons.handleEvent(context, """{"event":"digest.ready","active":false}""").ok)
    assertTrue(SomarkIcons.state(context).value!!.active.isEmpty())
  }
}
