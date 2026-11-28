package ai.openclaw.app.somark

import ai.openclaw.app.node.DeviceNotificationEntry
import ai.openclaw.app.node.toJsonObject
import android.app.Notification
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SomarkPhase2Test {
  private val context = RuntimeEnvironment.getApplication()

  private val rulesJson =
    """
    {
      "version": 1,
      "protectedPackagesPattern": "^(com\\.whatsapp|com\\.google\\.android\\.dialer|com\\.phonepe\\.app)$",
      "systemPackagesPattern": "^(android|com\\.android\\.systemui)$",
      "hardProtectedPattern": "\\b(otp|verification code|security alert|delivered)\\b",
      "softFinancePattern": "\\b(bank|credit card|loan)\\b",
      "marketingChannelPattern": "promo|marketing",
      "emptyMarketingPushRule": "empty text on a marketing channel",
      "learnedPromoSources": [
        {"packageName": "com.shop.app", "channelId": "deals", "promoVerdicts": 4, "updatedAt": "2026-11-26T00:00:00Z"},
        {"packageName": "com.news.app", "channelId": "daily", "promoVerdicts": 2, "updatedAt": "2026-11-26T00:00:00Z"},
        {"packageName": "com.bank.offers", "channelId": "push", "promoVerdicts": 5, "updatedAt": "2026-11-26T00:00:00Z"}
      ],
      "disabledWhileInterestRulesActive": true,
      "updatedAt": "2026-11-26T00:00:00Z"
    }
    """.trimIndent()

  private fun rulesObject(): JsonObject = Json.parseToJsonElement(rulesJson).jsonObject

  private fun rules(): SomarkTriageRules = SomarkTriageRules.parse(rulesObject())!!

  private fun candidate(
    packageName: String = "com.shop.app",
    channelId: String? = "deals",
    category: String? = null,
    title: String? = "Big sale today",
    text: String? = "50% off everything",
    isClearable: Boolean = true,
    isOngoing: Boolean = false,
  ) = SomarkTriageRules.Candidate(packageName, channelId, category, title, text, null, isClearable, isOngoing)

  private fun pushRules(interestRulesActive: Boolean) {
    val params =
      buildJsonObject {
        put("rules", rulesObject())
        put("interestRulesActive", interestRulesActive)
      }
    val result = SomarkTriageRulesStore.handleSet(context, params.toString())
    assertTrue(result.ok)
  }

  @Before
  fun reset() {
    SomarkTriageRulesStore.resetForTest()
    context.filesDir.resolve("somark-triage-rules.json").delete()
    SomarkNotificationGate.resetForTest(context)
    SomarkNotificationStyles.resetForTest(context)
    SomarkAppDenylist.replace(context, emptyList())
  }

  @After
  fun cleanUp() = reset()

  @Test
  fun parseRejectsUnknownVersionsAndMissingPatterns() {
    assertNull(SomarkTriageRules.parse(buildJsonObject { put("version", 2) }))
    assertNull(SomarkTriageRules.parse(buildJsonObject { put("version", 1) }))
    assertEquals(3, rules().learnedSourceCount)
  }

  @Test
  fun fastPathDismissesKnownPromoSourcesAndEmptyMarketingPushes() {
    val rules = rules()
    assertEquals(SomarkTriageRules.RULE_KNOWN_PROMO_SOURCE, rules.fastPathDecision(candidate()))
    assertEquals(
      SomarkTriageRules.RULE_MARKETING_PUSH,
      rules.fastPathDecision(candidate(packageName = "com.other.app", channelId = "Promo_Channel", title = null, text = null)),
    )
    // Below the learned threshold, or an unknown source: leave it for Solen.
    assertNull(rules.fastPathDecision(candidate(packageName = "com.news.app", channelId = "daily")))
    assertNull(rules.fastPathDecision(candidate(channelId = "orders")))
    // Finance wording without ad words is kept; with ad words it is a promo.
    assertNull(rules.fastPathDecision(candidate(packageName = "com.bank.offers", channelId = "push", title = "Your bank statement", text = "is ready")))
    assertEquals(
      SomarkTriageRules.RULE_KNOWN_PROMO_SOURCE,
      rules.fastPathDecision(candidate(packageName = "com.bank.offers", channelId = "push", title = "Credit card offer", text = "cashback inside")),
    )
  }

  @Test
  fun protectedNotificationsAreNeverTouched() {
    val rules = rules()
    assertTrue(rules.isProtected(candidate(packageName = "com.whatsapp")))
    assertTrue(rules.isProtected(candidate(packageName = "com.android.systemui")))
    assertTrue(rules.isProtected(candidate(category = "call")))
    assertTrue(rules.isProtected(candidate(isClearable = false)))
    assertTrue(rules.isProtected(candidate(isOngoing = true)))
    assertTrue(rules.isProtected(candidate(text = "Your OTP is 1234")))
    assertTrue(rules.isProtected(candidate(packageName = "com.google.android.apps.messaging", category = "msg", title = null, text = null)))
    assertFalse(rules.isProtected(candidate(packageName = "com.google.android.apps.messaging", category = "msg", text = "Sale now")))
    SomarkAppDenylist.replace(context, listOf("com.shop.app"))
    assertTrue(rules.isProtected(candidate()))
    assertNull(rules.fastPathDecision(candidate()))
  }

  @Test
  fun storeKeepsFastPathOffUntilInterestRulesAreClear() {
    assertNull(SomarkTriageRulesStore.activeRules(context))
    pushRules(interestRulesActive = true)
    assertNull(SomarkTriageRulesStore.activeRules(context))
    assertNotNull(SomarkTriageRulesStore.loadedRules(context))
    pushRules(interestRulesActive = false)
    assertNotNull(SomarkTriageRulesStore.activeRules(context))
    // Survives a restart.
    SomarkTriageRulesStore.resetForTest()
    assertNotNull(SomarkTriageRulesStore.activeRules(context))
    val status = Json.parseToJsonElement(SomarkTriageRulesStore.handleGet(context).payloadJson!!).jsonObject
    assertTrue(status["fastPathActive"]!!.jsonPrimitive.boolean)
    assertEquals(3, status["learnedPromoSources"]!!.jsonPrimitive.int)
    assertFalse(SomarkTriageRulesStore.handleSet(context, """{"rules":{"version":9}}""").ok)
  }

  @Test
  fun gateFailsOpenAndHoldsOnlyWhatSolenCanJudge() {
    val ordinary = candidate(packageName = "com.news.app", channelId = "daily", title = "Morning brief", text = "Top stories")
    // Off by default.
    pushRules(interestRulesActive = true)
    SomarkNotificationGate.gatewayConnected = { true }
    assertEquals(SomarkNotificationGate.Disposition.Pass, SomarkNotificationGate.decide(context, ordinary, forwarded = true).disposition)
    assertTrue(SomarkNotificationGate.handleSet(context, """{"enabled":true,"holdTimeoutMs":1}""").ok)
    assertEquals(5_000L, SomarkNotificationGate.holdTimeoutMs(context))
    assertEquals(SomarkNotificationGate.Disposition.Hold, SomarkNotificationGate.decide(context, ordinary, forwarded = true).disposition)
    // Not forwarded to Solen, gateway offline, or protected: leave it alone.
    assertEquals(SomarkNotificationGate.Disposition.Pass, SomarkNotificationGate.decide(context, ordinary, forwarded = false).disposition)
    assertEquals(SomarkNotificationGate.Disposition.Pass, SomarkNotificationGate.decide(context, candidate(packageName = "com.whatsapp"), forwarded = true).disposition)
    SomarkNotificationGate.gatewayConnected = { false }
    assertEquals(SomarkNotificationGate.Disposition.Pass, SomarkNotificationGate.decide(context, ordinary, forwarded = true).disposition)
    // The fast path wins once interest rules are clear, even offline.
    pushRules(interestRulesActive = false)
    val promo = SomarkNotificationGate.decide(context, candidate(), forwarded = true)
    assertEquals(SomarkNotificationGate.Disposition.Dismiss, promo.disposition)
    assertEquals(SomarkTriageRules.RULE_KNOWN_PROMO_SOURCE, promo.rule)
  }

  @Test
  fun releaseRepostsApprovedNotificationsAndReportsTheVerdict() {
    val events = mutableListOf<Pair<String, String?>>()
    SomarkNotificationGate.eventSink = { event, payload -> events += event to payload }
    val original =
      Notification
        .Builder(context, "any")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Morning brief")
        .setContentText("Top stories")
        .build()
    SomarkNotificationGate.hold(context, "0|com.news.app|1|null|10001", "com.news.app", original, 1_000L)
    assertTrue(SomarkNotificationGate.isHeld("0|com.news.app|1|null|10001"))

    assertFalse(SomarkNotificationGate.handleRelease(context, """{"key":"0|com.news.app|1|null|10001","verdict":"maybe"}""").ok)
    assertTrue(SomarkNotificationGate.handleRelease(context, """{"key":"0|com.news.app|1|null|10001","verdict":"important"}""").ok)
    assertFalse(SomarkNotificationGate.isHeld("0|com.news.app|1|null|10001"))
    assertFalse(SomarkNotificationGate.handleRelease(context, """{"key":"0|com.news.app|1|null|10001","verdict":"show"}""").ok)

    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    val shown = org.robolectric.Shadows.shadowOf(manager).allNotifications
    assertEquals(1, shown.size)
    val important = SomarkNotificationStyles.style(context, SomarkNotificationStyles.IMPORTANT)!!
    assertEquals(SomarkNotificationStyles.channelId(important), shown.single().channelId)
    assertEquals("Morning brief", shown.single().extras.getCharSequence(Notification.EXTRA_TITLE).toString())

    val released = events.single()
    assertEquals(SomarkNotificationGate.RELEASED_EVENT, released.first)
    val payload = Json.parseToJsonElement(released.second!!).jsonObject
    assertEquals("important", payload["verdict"]!!.jsonPrimitive.content)
    assertEquals("solen", payload["by"]!!.jsonPrimitive.content)
    assertTrue(payload["shown"]!!.jsonPrimitive.boolean)

    // Dismissing by the original key clears Somark's copy.
    assertTrue(SomarkNotificationGate.dismissByOriginalKey(context, "0|com.news.app|1|null|10001"))
    assertEquals(0, org.robolectric.Shadows.shadowOf(manager).allNotifications.size)
  }

  @Test
  fun heldNotificationsAreListedWithAFlagAndLeaveTheListOnRelease() {
    val entry =
      DeviceNotificationEntry(
        key = "k2", packageName = "com.news.app", title = "Brief", text = null, subText = null, category = null,
        channelId = null, postTimeMs = 1L, isOngoing = false, isClearable = true, somarkHeld = true,
      )
    assertTrue(entry.toJsonObject()["somarkHeld"]!!.jsonPrimitive.boolean)
    assertNull(entry.copy(somarkHeld = false).toJsonObject()["somarkHeld"])

    val released = mutableListOf<String>()
    SomarkNotificationGate.onReleased = { released += it }
    val original = Notification.Builder(context, "any").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Brief").build()
    SomarkNotificationGate.hold(context, "k2", "com.news.app", original, 1L)
    assertTrue(SomarkNotificationGate.dismissByOriginalKey(context, "k2"))
    assertEquals(listOf("k2"), released)
  }

  @Test
  fun droppedNotificationsStayGone() {
    val original =
      Notification
        .Builder(context, "any")
        .setSmallIcon(android.R.drawable.ic_dialog_info)
        .setContentTitle("Weekly digest")
        .build()
    SomarkNotificationGate.hold(context, "k1", "com.news.app", original, 1_000L)
    assertTrue(SomarkNotificationGate.handleRelease(context, """{"key":"k1","verdict":"drop"}""").ok)
    val manager = context.getSystemService(android.app.NotificationManager::class.java)
    assertEquals(0, org.robolectric.Shadows.shadowOf(manager).allNotifications.size)
  }
}
