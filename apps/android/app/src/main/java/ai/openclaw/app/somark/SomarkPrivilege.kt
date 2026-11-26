package ai.openclaw.app.somark

import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.provider.Settings

/**
 * Somark privilege levels. Each capability declares the lowest level it needs, and an adapter may
 * offer a faster path at a higher level. This build implements L0 to L3. L4 (device owner) and
 * L5 (shell grants) are detected and reported but stay switched off until the final phase, so
 * breaking changes come last. L6 (root) is not supported because of Knox.
 */
enum class SomarkPrivilegeLevel(
  val id: String,
  val title: String,
  val enabledInBuild: Boolean,
) {
  Install("L0", "Normal install", true),
  RuntimePermissions("L1", "Runtime permissions", true),
  SpecialAccess("L2", "Special app access (notification access, battery exemption)", true),
  Accessibility("L3", "Accessibility service", true),
  DeviceOwner("L4", "Device owner", false),
  Shell("L5", "Shell grants (ADB)", false),
}

/** One privilege level's state on this phone. */
data class SomarkPrivilegeState(
  val level: SomarkPrivilegeLevel,
  val granted: Boolean,
  val detail: String,
)

/** Inputs the privilege check cannot read on its own (they live in another source set). */
data class SomarkPrivilegeInputs(
  val accessibilityConnected: Boolean,
)

object SomarkPrivilege {
  fun detect(
    context: Context,
    inputs: SomarkPrivilegeInputs,
  ): List<SomarkPrivilegeState> {
    val notificationAccess =
      Settings.Secure
        .getString(context.contentResolver, "enabled_notification_listeners")
        ?.contains(context.packageName) == true
    val batteryExempt = SomarkBatteryOptimization.isExempt(context)
    val grantedRuntimePermissions = grantedDangerousPermissions(context)
    val deviceOwner =
      runCatching {
        context.getSystemService(DevicePolicyManager::class.java)?.isDeviceOwnerApp(context.packageName) == true
      }.getOrDefault(false)
    return listOf(
      SomarkPrivilegeState(SomarkPrivilegeLevel.Install, true, "installed"),
      SomarkPrivilegeState(
        SomarkPrivilegeLevel.RuntimePermissions,
        grantedRuntimePermissions > 0,
        "$grantedRuntimePermissions runtime permissions granted",
      ),
      SomarkPrivilegeState(
        SomarkPrivilegeLevel.SpecialAccess,
        notificationAccess,
        "notification access ${onOff(notificationAccess)}, battery exemption ${onOff(batteryExempt)}",
      ),
      SomarkPrivilegeState(
        SomarkPrivilegeLevel.Accessibility,
        inputs.accessibilityConnected,
        "accessibility service ${if (inputs.accessibilityConnected) "connected" else "not connected"}",
      ),
      SomarkPrivilegeState(
        SomarkPrivilegeLevel.DeviceOwner,
        deviceOwner,
        if (deviceOwner) "device owner (not used by this build)" else "not device owner",
      ),
      // No shell backend exists yet; the final phase adds one.
      SomarkPrivilegeState(SomarkPrivilegeLevel.Shell, false, "no shell backend in this build"),
    )
  }

  /** The highest level reached without gaps, counting only levels this build uses. */
  fun effectiveLevel(states: List<SomarkPrivilegeState>): SomarkPrivilegeLevel =
    states
      .takeWhile { it.granted && it.level.enabledInBuild }
      .lastOrNull()
      ?.level
      ?: SomarkPrivilegeLevel.Install

  private fun onOff(value: Boolean) = if (value) "on" else "off"

  private fun grantedDangerousPermissions(context: Context): Int =
    runCatching {
      val packageManager = context.packageManager
      // The int overload works on every supported API level (31+).
      @Suppress("DEPRECATION")
      val info = packageManager.getPackageInfo(context.packageName, PackageManager.GET_PERMISSIONS)
      val names = info.requestedPermissions.orEmpty()
      val flags = info.requestedPermissionsFlags ?: IntArray(0)
      names.indices.count { index ->
        val granted = index < flags.size && flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED != 0
        val dangerous =
          runCatching {
            packageManager.getPermissionInfo(names[index], 0).protection == PermissionInfo.PROTECTION_DANGEROUS
          }.getOrDefault(false)
        granted && dangerous
      }
    }.getOrDefault(0)
}
