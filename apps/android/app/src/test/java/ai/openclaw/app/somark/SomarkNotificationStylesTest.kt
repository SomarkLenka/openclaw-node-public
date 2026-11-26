package ai.openclaw.app.somark

import ai.openclaw.app.node.SystemNotifyRequest
import ai.openclaw.app.node.buildStyledSystemNotification
import android.app.Notification
import android.app.NotificationManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SomarkNotificationStylesTest {
  private val context = RuntimeEnvironment.getApplication()
  private val manager get() = context.getSystemService(NotificationManager::class.java)

  @Before
  fun reset() = SomarkNotificationStyles.resetForTest(context)

  @After
  fun cleanUp() = reset()

  @Test
  fun builtInStylesHaveDistinctImportantSoundAndExpandedDigests() {
    val important = SomarkNotificationStyles.style(context, "important")!!
    val digest = SomarkNotificationStyles.style(context, "DIGEST")!!
    assertEquals(SomarkAlertLevel.Urgent, important.alert)
    assertEquals(SomarkNotificationStyles.SOUND_CHIME, important.sound)
    assertEquals(SomarkStyleLayout.Expanded, digest.layout)
    assertNotEquals(important.sound, digest.sound)
    assertEquals(SomarkNotificationStyles.BUILT_IN_IDS, SomarkNotificationStyles.styles(context).value.map { it.id })
  }

  @Test
  fun channelCarriesTheStyleSoundAndIsReplacedOnChange() {
    val important = SomarkNotificationStyles.style(context, "important")!!
    val first = SomarkNotificationStyles.ensureChannel(context, important)
    val channel = manager.getNotificationChannel(first)
    assertEquals(NotificationManager.IMPORTANCE_HIGH, channel.importance)
    assertTrue(channel.sound.toString().endsWith("/${ai.openclaw.app.R.raw.somark_chime}"))

    SomarkNotificationStyles.save(context, important.copy(sound = SomarkNotificationStyles.SOUND_PULSE))
    val updated = SomarkNotificationStyles.style(context, "important")!!
    val second = SomarkNotificationStyles.ensureChannel(context, updated)
    assertNotEquals(first, second)
    assertNull(manager.getNotificationChannel(first))
    assertNotNull(manager.getNotificationChannel(second))
  }

  @Test
  fun gatewayCanTuneAndAddStylesWithPartialUpdates() {
    val result =
      SomarkNotificationStyles.handleSet(
        context,
        """{"styles":[{"id":"digest","layout":"list","sound":"none"},{"id":"family","name":"Family","alert":"urgent"}]}""",
      )
    assertTrue(result.ok)
    val digest = SomarkNotificationStyles.style(context, "digest")!!
    assertEquals(SomarkStyleLayout.List, digest.layout)
    assertEquals(SomarkNotificationStyles.SOUND_NONE, digest.sound)
    assertEquals(SomarkAlertLevel.Normal, digest.alert)
    val family = SomarkNotificationStyles.style(context, "family")!!
    assertEquals("Family", SomarkNotificationStyles.displayName(family))
    assertEquals(SomarkAlertLevel.Urgent, family.alert)

    assertFalse(SomarkNotificationStyles.handleSet(context, """{"styles":[{"id":"digest","sound":"https://example.com/a.mp3"}]}""").ok)
    assertFalse(SomarkNotificationStyles.handleSet(context, """{"styles":[{"id":"Bad Id"}]}""").ok)
    assertFalse(SomarkNotificationStyles.handleSet(context, """{"styles":[{"id":"digest","alert":"loud"}]}""").ok)
  }

  @Test
  fun stylesPersistAndResetRestoresDefaultsOrRemovesCustomStyles() {
    assertTrue(SomarkNotificationStyles.handleSet(context, """{"styles":[{"id":"digest","layout":"compact"},{"id":"family"}]}""").ok)
    SomarkNotificationStyles.reloadForTest()
    val reloaded = Json.parseToJsonElement(SomarkNotificationStyles.handleGet(context).payloadJson!!).jsonObject
    assertEquals(6, reloaded["styles"]!!.jsonArray.size)

    assertTrue(SomarkNotificationStyles.handleSet(context, """{"reset":["digest","family"]}""").ok)
    assertEquals(SomarkStyleLayout.Expanded, SomarkNotificationStyles.style(context, "digest")!!.layout)
    assertNull(SomarkNotificationStyles.style(context, "family"))
  }

  @Test
  fun styledSystemNotificationsUseTheStyleChannelAndLayout() {
    SomarkNotificationStyles.handleSet(context, """{"styles":[{"id":"digest","layout":"list"}]}""")
    val digest = SomarkNotificationStyles.style(context, "digest")!!
    val notification =
      buildStyledSystemNotification(
        context,
        digest,
        SystemNotifyRequest("Digest", "WhatsApp: 2 messages\nZomato: on the way\n\nCalendar: 6 PM", sound = null, priority = null, style = "digest"),
      )
    assertEquals(SomarkNotificationStyles.channelId(digest), notification.channelId)
    assertEquals("android.app.Notification\$InboxStyle", notification.extras.getString(Notification.EXTRA_TEMPLATE))
    assertEquals(3, notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)!!.size)
    assertEquals("WhatsApp: 2 messages", notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString())

    val important = SomarkNotificationStyles.style(context, "important")!!
    val urgent = buildStyledSystemNotification(context, important, SystemNotifyRequest("Bank", "Card used abroad", null, null, "important"))
    assertEquals("android.app.Notification\$BigTextStyle", urgent.extras.getString(Notification.EXTRA_TEMPLATE))
  }
}
