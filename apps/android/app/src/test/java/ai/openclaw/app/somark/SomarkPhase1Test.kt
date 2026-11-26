package ai.openclaw.app.somark

import ai.openclaw.app.node.isGatewayVisibleNotification
import ai.openclaw.app.protocol.OpenClawDeviceCommand
import ai.openclaw.app.protocol.OpenClawNotificationsCommand
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class SomarkPhase1Test {
  private val context = RuntimeEnvironment.getApplication()

  @After
  fun clearDenylist() {
    SomarkAppDenylist.replace(context, emptyList())
  }

  @Test
  fun blockedAppsStayReadableButAreDenied() {
    SomarkAppDenylist.replace(context, listOf(" com.bank.app ", ""))
    assertTrue(SomarkAppDenylist.isDenied("com.bank.app"))
    assertFalse(SomarkAppDenylist.isDenied("com.whatsapp"))
    // Notifications from blocked apps are still forwarded; only control paths refuse them.
    assertTrue(isGatewayVisibleNotification(context.packageName, "com.bank.app"))
    assertEquals(setOf("com.bank.app"), SomarkAppDenylist.state.value)
  }

  @Test
  fun denylistPersistsInPrivatePrefs() {
    SomarkAppDenylist.replace(context, listOf("com.bank.app", "com.upi.app"))
    val stored = context.getSharedPreferences("somark.app_denylist", 0).getStringSet("packages", emptySet())
    assertEquals(setOf("com.bank.app", "com.upi.app"), stored)
  }

  @Test
  fun capabilityReportMatchesAdvertisedCommandsAndHidesBlockedApps() {
    SomarkAppDenylist.replace(context, listOf("com.secret.bank"))
    val result =
      SomarkCapabilityRegistry.handleInvoke(
        context = context,
        advertisedCommands = listOf(OpenClawDeviceCommand.Status.rawValue, OpenClawNotificationsCommand.List.rawValue),
        inputs = SomarkPrivilegeInputs(accessibilityConnected = false),
      )
    assertTrue(result.ok)
    val raw = result.payloadJson.orEmpty()
    assertFalse("blocked package names must never leave the phone", raw.contains("com.secret.bank"))
    val payload = Json.parseToJsonElement(raw).jsonObject
    assertEquals(1, payload["denylist"]!!.jsonObject["blockedApps"]!!.jsonPrimitive.int)
    val capabilities = payload["capabilities"]!!.jsonArray.associateBy { it.jsonObject["id"]!!.jsonPrimitive.content }
    assertTrue(capabilities["device.status"]!!.jsonObject["available"]!!.jsonPrimitive.boolean)
    assertTrue(capabilities["notifications"]!!.jsonObject["available"]!!.jsonPrimitive.boolean)
    assertFalse(capabilities["screen.control"]!!.jsonObject["available"]!!.jsonPrimitive.boolean)
    assertEquals("L3", capabilities["screen.control"]!!.jsonObject["minLevel"]!!.jsonPrimitive.content)
    val levels = payload["privilege"]!!.jsonObject["levels"]!!.jsonArray.map { it.jsonObject["level"]!!.jsonPrimitive.content }
    assertEquals(listOf("L0", "L1", "L2", "L3", "L4", "L5"), levels)
  }

  @Test
  fun effectiveLevelStopsAtTheFirstMissingLevelAndIgnoresL4L5() {
    val states =
      SomarkPrivilegeLevel.entries.map { level ->
        SomarkPrivilegeState(level, granted = level != SomarkPrivilegeLevel.SpecialAccess, detail = "")
      }
    assertEquals(SomarkPrivilegeLevel.RuntimePermissions, SomarkPrivilege.effectiveLevel(states))
    val all = SomarkPrivilegeLevel.entries.map { SomarkPrivilegeState(it, granted = true, detail = "") }
    assertEquals(SomarkPrivilegeLevel.Accessibility, SomarkPrivilege.effectiveLevel(all))
  }
}
