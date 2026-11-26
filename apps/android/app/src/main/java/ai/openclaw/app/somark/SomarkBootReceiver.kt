package ai.openclaw.app.somark

import ai.openclaw.app.NodeApp
import ai.openclaw.app.NodeForegroundService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Somark: restarts the node connection after a reboot or an app update, so the phone
 * reconnects to the gateway without the app being opened first.
 *
 * Only connectedDevice is requested at this point (voice capture is off in a fresh process),
 * which Android 15 still allows from BOOT_COMPLETED.
 */
class SomarkBootReceiver : BroadcastReceiver() {
  override fun onReceive(
    context: Context,
    intent: Intent,
  ) {
    if (intent.action !in handledActions) return
    val app = context.applicationContext as? NodeApp ?: return
    if (!app.prefs.onboardingCompleted.value) return
    runCatching { NodeForegroundService.start(context) }
      .onFailure { Log.w(TAG, "Could not start node service after ${intent.action}", it) }
  }

  private companion object {
    const val TAG = "SomarkBootReceiver"
    val handledActions =
      setOf(
        Intent.ACTION_BOOT_COMPLETED,
        Intent.ACTION_MY_PACKAGE_REPLACED,
      )
  }
}
