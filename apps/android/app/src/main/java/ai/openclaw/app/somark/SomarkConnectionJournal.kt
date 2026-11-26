package ai.openclaw.app.somark

import ai.openclaw.app.gateway.GatewaySession
import android.content.Context
import android.content.SharedPreferences
import android.os.PowerManager
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Somark: records every gap in the node's gateway connection so drops can be diagnosed
 * (Doze, Samsung app sleeping, Tailscale, network changes, process death).
 *
 * The journal is persisted, so a gap that spans process death or a reboot is still reported.
 * On reconnect the closed gap is emitted as the `somark.connection.restored` node event, and the
 * last [MAX_ENTRIES] gaps are readable through the `somark.connection.history` command.
 */
class SomarkConnectionJournal(
  private val appContext: Context,
  private val nowMs: () -> Long = System::currentTimeMillis,
) {
  private val prefs: SharedPreferences =
    appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
  private val lock = Any()

  init {
    synchronized(lock) {
      // A connection still marked open at process start means the process died while connected.
      if (prefs.getBoolean(KEY_CONNECTED, false) && !prefs.contains(KEY_OPEN_GAP_STARTED_AT)) {
        prefs
          .edit()
          .putBoolean(KEY_CONNECTED, false)
          .putLong(KEY_OPEN_GAP_STARTED_AT, prefs.getLong(KEY_LAST_CONNECTED_AT, nowMs()))
          .putString(KEY_OPEN_GAP_REASON, REASON_PROCESS_RESTART)
          .putBoolean(KEY_OPEN_GAP_NETWORK, false)
          .apply()
      }
    }
  }

  /** Opens a gap unless one is already open; the first reason is kept because it caused the drop. */
  fun onDisconnected(
    reason: String?,
    isNetworkFailure: Boolean,
  ) {
    synchronized(lock) {
      val editor = prefs.edit().putBoolean(KEY_CONNECTED, false)
      if (!prefs.contains(KEY_OPEN_GAP_STARTED_AT)) {
        editor
          .putLong(KEY_OPEN_GAP_STARTED_AT, nowMs())
          .putString(KEY_OPEN_GAP_REASON, reason?.take(MAX_REASON_LENGTH) ?: "unknown")
          .putBoolean(KEY_OPEN_GAP_NETWORK, isNetworkFailure)
          .putBoolean(KEY_OPEN_GAP_DEVICE_IDLE, isDeviceIdle())
      }
      editor.apply()
    }
  }

  /** Closes the open gap, if any, and returns it as the payload of the restored event. */
  fun onConnected(): JsonObject? =
    synchronized(lock) {
      val now = nowMs()
      val startedAt = prefs.getLong(KEY_OPEN_GAP_STARTED_AT, -1L)
      val editor =
        prefs
          .edit()
          .putBoolean(KEY_CONNECTED, true)
          .putLong(KEY_LAST_CONNECTED_AT, now)
          .remove(KEY_OPEN_GAP_STARTED_AT)
          .remove(KEY_OPEN_GAP_REASON)
          .remove(KEY_OPEN_GAP_NETWORK)
          .remove(KEY_OPEN_GAP_DEVICE_IDLE)
      if (startedAt < 0) {
        editor.apply()
        return@synchronized null
      }
      val gap =
        buildJsonObject {
          put("disconnectedAtMs", startedAt)
          put("reconnectedAtMs", now)
          put("offlineMs", (now - startedAt).coerceAtLeast(0L))
          put("reason", prefs.getString(KEY_OPEN_GAP_REASON, "unknown"))
          put("networkFailure", prefs.getBoolean(KEY_OPEN_GAP_NETWORK, false))
          put("deviceIdleAtDisconnect", prefs.getBoolean(KEY_OPEN_GAP_DEVICE_IDLE, false))
          put("batteryOptimizationExempt", SomarkBatteryOptimization.isExempt(appContext))
        }
      val history = (readHistory() + gap).takeLast(MAX_ENTRIES)
      editor.putString(KEY_HISTORY, JsonArray(history).toString()).apply()
      gap
    }

  fun history(): List<JsonObject> = synchronized(lock) { readHistory() }

  /** `somark.connection.history`: the most recent gaps, oldest first. */
  fun handleHistoryInvoke(): GatewaySession.InvokeResult {
    val payload =
      synchronized(lock) {
        buildJsonObject {
          put("entries", JsonArray(readHistory()))
          put("batteryOptimizationExempt", SomarkBatteryOptimization.isExempt(appContext))
        }
      }
    return GatewaySession.InvokeResult.ok(payload.toString())
  }

  private fun readHistory(): List<JsonObject> {
    val raw = prefs.getString(KEY_HISTORY, null) ?: return emptyList()
    return runCatching { Json.parseToJsonElement(raw) as JsonArray }
      .getOrNull()
      ?.mapNotNull { runCatching { it.jsonObject }.getOrNull() }
      .orEmpty()
  }

  private fun isDeviceIdle(): Boolean = appContext.getSystemService(PowerManager::class.java)?.isDeviceIdleMode == true

  companion object {
    const val RESTORED_EVENT = "somark.connection.restored"
    const val HISTORY_COMMAND = "somark.connection.history"
    const val REASON_PROCESS_RESTART = "process restarted while connected (killed, crashed or rebooted)"

    private const val PREFS_NAME = "somark.connection_journal"
    private const val KEY_CONNECTED = "connected"
    private const val KEY_LAST_CONNECTED_AT = "lastConnectedAt"
    private const val KEY_OPEN_GAP_STARTED_AT = "openGap.startedAt"
    private const val KEY_OPEN_GAP_REASON = "openGap.reason"
    private const val KEY_OPEN_GAP_NETWORK = "openGap.network"
    private const val KEY_OPEN_GAP_DEVICE_IDLE = "openGap.deviceIdle"
    private const val KEY_HISTORY = "history"
    private const val MAX_ENTRIES = 50
    private const val MAX_REASON_LENGTH = 240
  }
}
