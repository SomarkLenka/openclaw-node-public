package ai.openclaw.app.somark

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.util.Log

/**
 * Somark: asks Android to exempt the app from battery optimization. Without the exemption,
 * Doze and Samsung's app sleeping cut the gateway socket while the phone is idle.
 */
object SomarkBatteryOptimization {
  private const val TAG = "SomarkBattery"

  @Volatile private var askedThisProcess = false

  fun isExempt(context: Context): Boolean {
    val power = context.getSystemService(PowerManager::class.java) ?: return false
    return power.isIgnoringBatteryOptimizations(context.packageName)
  }

  /** Shows the system exemption dialog at most once per process while the app is not exempt. */
  @SuppressLint("BatteryLife")
  fun requestIfNeeded(activity: Activity) {
    if (askedThisProcess || isExempt(activity)) return
    askedThisProcess = true
    val intent =
      Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        .setData(Uri.parse("package:${activity.packageName}"))
    runCatching { activity.startActivity(intent) }
      .onFailure { Log.w(TAG, "Battery optimization exemption request unavailable", it) }
  }
}
