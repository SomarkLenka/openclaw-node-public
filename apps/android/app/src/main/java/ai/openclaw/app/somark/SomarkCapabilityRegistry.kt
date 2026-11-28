package ai.openclaw.app.somark

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.protocol.OpenClawCalendarCommand
import ai.openclaw.app.protocol.OpenClawCallLogCommand
import ai.openclaw.app.protocol.OpenClawCameraCommand
import ai.openclaw.app.protocol.OpenClawContactsCommand
import ai.openclaw.app.protocol.OpenClawDeviceCommand
import ai.openclaw.app.protocol.OpenClawLocationCommand
import ai.openclaw.app.protocol.OpenClawMobileUiCommand
import ai.openclaw.app.protocol.OpenClawMotionCommand
import ai.openclaw.app.protocol.OpenClawNotificationsCommand
import ai.openclaw.app.protocol.OpenClawPhotosCommand
import ai.openclaw.app.protocol.OpenClawSmsCommand
import ai.openclaw.app.protocol.OpenClawSystemCommand
import ai.openclaw.app.somark.vault.SomarkVaultCredentials
import android.content.Context
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * `somark.capabilities`: what this phone can do for OpenClaw right now, the lowest privilege level
 * each capability needs, any faster path planned at L4/L5, and the current privilege state.
 *
 * Availability comes from the commands the node currently advertises, so it always matches what
 * an agent can really call. The denylist is reported only as a count: agents never learn which
 * apps are blocked.
 */
object SomarkCapabilityRegistry {
  const val COMMAND = "somark.capabilities"

  data class Capability(
    val id: String,
    val title: String,
    val commands: List<String>,
    val minLevel: SomarkPrivilegeLevel,
    val fasterPath: SomarkPrivilegeLevel? = null,
    val fasterPathNote: String? = null,
  )

  val capabilities: List<Capability> =
    listOf(
      Capability("device.status", "Device status and health", listOf(OpenClawDeviceCommand.Status.rawValue, OpenClawDeviceCommand.Info.rawValue, OpenClawDeviceCommand.Health.rawValue, OpenClawDeviceCommand.Permissions.rawValue), SomarkPrivilegeLevel.Install),
      Capability("device.apps", "Installed apps", listOf(OpenClawDeviceCommand.Apps.rawValue), SomarkPrivilegeLevel.Install),
      Capability("apps.usage", "App usage (time and opens per app)", listOf(SomarkAppUsage.COMMAND), SomarkPrivilegeLevel.SpecialAccess),
      Capability("system.notify", "Post a notification", listOf(OpenClawSystemCommand.Notify.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("location", "Location", listOf(OpenClawLocationCommand.Get.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("camera", "Camera", listOf(OpenClawCameraCommand.List.rawValue, OpenClawCameraCommand.Snap.rawValue, OpenClawCameraCommand.Clip.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("photos", "Recent photos", listOf(OpenClawPhotosCommand.Latest.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("contacts", "Contacts", listOf(OpenClawContactsCommand.Search.rawValue, OpenClawContactsCommand.Add.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("calendar", "Calendar", listOf(OpenClawCalendarCommand.Events.rawValue, OpenClawCalendarCommand.Add.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("motion", "Motion and steps", listOf(OpenClawMotionCommand.Activity.rawValue, OpenClawMotionCommand.Pedometer.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("sms", "SMS", listOf(OpenClawSmsCommand.Send.rawValue, OpenClawSmsCommand.Search.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability("calllog", "Call log", listOf(OpenClawCallLogCommand.Search.rawValue), SomarkPrivilegeLevel.RuntimePermissions),
      Capability(
        "notifications",
        "Read and act on notifications",
        listOf(OpenClawNotificationsCommand.List.rawValue, OpenClawNotificationsCommand.Actions.rawValue),
        SomarkPrivilegeLevel.SpecialAccess,
        fasterPath = SomarkPrivilegeLevel.Shell,
        fasterPathNote = "shell grants allow snoozing ongoing notifications Android will not let a listener clear",
      ),
      Capability(
        "screen.control",
        "Observe and control other apps",
        listOf(OpenClawMobileUiCommand.Observe.rawValue, OpenClawMobileUiCommand.Act.rawValue),
        SomarkPrivilegeLevel.Accessibility,
        fasterPath = SomarkPrivilegeLevel.Shell,
        fasterPathNote = "shell input and settings writes skip the accessibility round trip",
      ),
      Capability(
        "device.organisation",
        "Organise apps and home screen",
        listOf(SomarkArrangeSession.START_COMMAND, SomarkArrangeSession.STATUS_COMMAND, SomarkArrangeSession.END_COMMAND),
        SomarkPrivilegeLevel.Accessibility,
        fasterPath = SomarkPrivilegeLevel.DeviceOwner,
        fasterPathNote = "Arrange sessions Jagan allows on the phone unlock screen control on the home screen only; device owner would add app hiding and policy control",
      ),
      Capability("connection.history", "Connection gap history", listOf(SomarkConnectionJournal.HISTORY_COMMAND), SomarkPrivilegeLevel.Install),
      Capability("call", "Ring the phone and hold agent calls", listOf(SomarkCalls.RING_COMMAND, SomarkCalls.END_COMMAND), SomarkPrivilegeLevel.Install),
      Capability(
        "vault",
        "Read and edit somark.org from the app",
        listOf(SomarkVaultCredentials.SET_COMMAND, SomarkVaultCredentials.CLEAR_COMMAND, SomarkVaultCredentials.STATUS_COMMAND),
        SomarkPrivilegeLevel.Install,
      ),
      Capability("update", "Update itself from somark.org builds", listOf(SomarkUpdater.CHECK_COMMAND), SomarkPrivilegeLevel.Install),
    )

  fun handleInvoke(
    context: Context,
    advertisedCommands: List<String>,
    inputs: SomarkPrivilegeInputs,
  ): GatewaySession.InvokeResult {
    val advertised = advertisedCommands.toSet()
    val states = SomarkPrivilege.detect(context, inputs)
    val effective = SomarkPrivilege.effectiveLevel(states)
    val payload =
      buildJsonObject {
        putJsonObject("privilege") {
          put("level", effective.id)
          putJsonArray("levels") {
            states.forEach { state ->
              add(
                buildJsonObject {
                  put("level", state.level.id)
                  put("title", state.level.title)
                  put("granted", state.granted)
                  put("enabledInBuild", state.level.enabledInBuild)
                  put("detail", state.detail)
                },
              )
            }
          }
        }
        putJsonObject("denylist") {
          put("blockedApps", SomarkAppDenylist.size)
          // Blocked apps stay readable (notifications, app list) but cannot be controlled.
          put("enforcedIn", JsonArray(listOf("notifications.actions", "mobile.ui.observe", "mobile.ui.act").map(::JsonPrimitive)))
        }
        putJsonArray("capabilities") {
          capabilities.forEach { capability ->
            val available = capability.commands.isNotEmpty() && capability.commands.any { it in advertised }
            add(
              buildJsonObject {
                put("id", capability.id)
                put("title", capability.title)
                put("available", available)
                put("minLevel", capability.minLevel.id)
                put("commands", JsonArray(capability.commands.filter { it in advertised }.map(::JsonPrimitive)))
                capability.fasterPath?.let { put("fasterPath", it.id) }
                capability.fasterPathNote?.let { put("fasterPathNote", it) }
              },
            )
          }
        }
      }
    return GatewaySession.InvokeResult.ok(payload.toString())
  }
}
