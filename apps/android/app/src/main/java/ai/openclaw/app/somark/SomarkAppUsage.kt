package ai.openclaw.app.somark

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import ai.openclaw.app.node.parseJsonInt
import ai.openclaw.app.node.parseJsonParamsObject
import android.app.AppOpsManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * `somark.apps.usage`: how much Jagan uses each launcher app, so Solen can lay out the home
 * screen around real use. Needs Usage Access, which only Jagan can grant (Settings › Apps ›
 * Special access › Usage data access). Without it the command answers USAGE_ACCESS_REQUIRED and
 * posts a silent notice in his Update style that opens that settings page.
 *
 * Per app: foreground minutes over the window, opens (times it came to the foreground, from the
 * event log, which Android keeps for about a week), active days, and when it was last used.
 */
object SomarkAppUsage {
  const val COMMAND = "somark.apps.usage"

  internal const val DEFAULT_DAYS = 30
  internal const val MAX_DAYS = 60
  private const val DAY_MS = 24 * 60 * 60_000L
  private const val NOTIFICATION_TAG = "somark-usage-access"
  private const val NOTIFICATION_ID = 7411
  private const val TAG = "SomarkAppUsage"

  internal data class AppUsage(
    val packageName: String,
    val label: String,
    val foregroundMs: Long,
    val opens: Int,
    val activeDays: Int,
    val lastUsedMs: Long,
  )

  fun hasAccess(context: Context): Boolean =
    runCatching {
      val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
      val mode = appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
      if (mode == AppOpsManager.MODE_DEFAULT) {
        context.checkCallingOrSelfPermission(android.Manifest.permission.PACKAGE_USAGE_STATS) == PackageManager.PERMISSION_GRANTED
      } else {
        mode == AppOpsManager.MODE_ALLOWED
      }
    }.getOrDefault(false)

  fun handleUsage(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val app = context.applicationContext
    if (!hasAccess(app)) {
      notifyNeedsAccess(app)
      return nodeInvokeError("USAGE_ACCESS_REQUIRED", "Jagan needs to allow Usage data access for Somark; a notice on the phone opens the setting")
    }
    cancelNotice(app)
    val days = (parseJsonInt(parseJsonParamsObject(paramsJson), "days") ?: DEFAULT_DAYS).coerceIn(1, MAX_DAYS)
    val end = System.currentTimeMillis()
    val begin = end - days * DAY_MS
    val usage = runCatching { collect(app, begin, end) }.getOrElse {
      Log.w(TAG, "Usage query failed", it)
      return nodeInvokeError("USAGE_QUERY_FAILED", it.message ?: "usage query failed")
    }
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put("days", days)
        put("from", begin)
        put("to", end)
        put("count", usage.size)
        putJsonArray("apps") {
          usage.forEach { entry ->
            addJsonObject {
              put("packageName", entry.packageName)
              put("label", entry.label)
              put("foregroundMinutes", entry.foregroundMs / 60_000)
              put("opens", entry.opens)
              put("activeDays", entry.activeDays)
              if (entry.lastUsedMs > 0) put("lastUsed", entry.lastUsedMs)
            }
          }
        }
      }.toString(),
    )
  }

  private fun collect(
    context: Context,
    begin: Long,
    end: Long,
  ): List<AppUsage> {
    val usm = context.getSystemService(UsageStatsManager::class.java) ?: error("no usage stats service")
    val pm = context.packageManager
    val launchable =
      pm
        .queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), PackageManager.MATCH_ALL)
        .mapNotNull { it.activityInfo?.packageName }
        .toSet()

    val totals = usm.queryAndAggregateUsageStats(begin, end)
    val daily = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, begin, end).orEmpty()
    val activeDays =
      daily
        .filter { it.totalTimeInForeground > 0 }
        .groupBy { it.packageName }
        .mapValues { (_, stats) -> stats.map { it.firstTimeStamp / DAY_MS }.distinct().size }

    val opens = HashMap<String, Int>()
    val events = usm.queryEvents(begin, end)
    val event = UsageEvents.Event()
    var lastForeground: String? = null
    while (events.hasNextEvent()) {
      events.getNextEvent(event)
      if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
        val pkg = event.packageName ?: continue
        // Count an open only when the app comes to the foreground, not for every screen inside it.
        if (pkg != lastForeground) opens[pkg] = (opens[pkg] ?: 0) + 1
        lastForeground = pkg
      }
    }

    return launchable
      .map { pkg ->
        val stats = totals[pkg]
        AppUsage(
          packageName = pkg,
          label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim() }.getOrNull()?.ifEmpty { null } ?: pkg,
          foregroundMs = stats?.totalTimeInForeground ?: 0,
          opens = opens[pkg] ?: 0,
          activeDays = activeDays[pkg] ?: 0,
          lastUsedMs = stats?.lastTimeUsed ?: 0,
        )
      }.sortedWith(rankOrder)
  }

  internal val rankOrder: Comparator<AppUsage> =
    compareByDescending<AppUsage> { it.foregroundMs }.thenByDescending { it.opens }.thenBy { it.label.lowercase() }

  private fun notifyNeedsAccess(context: Context) {
    runCatching {
      val style = SomarkNotificationStyles.style(context, SomarkNotificationStyles.UPDATE) ?: return
      if (!SomarkNotificationStyles.canPost(context, style)) return
      val open =
        PendingIntent.getActivity(
          context,
          74,
          Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      val text = nativeString("Turn on Usage data access for Somark so Solen can arrange your home screen around the apps you use.")
      val builder =
        NotificationCompat
          .Builder(context, SomarkNotificationStyles.ensureChannel(context, style))
          .setSmallIcon(SomarkIcons.smallIcon(context))
          .setContentTitle(nativeString("Allow usage access"))
          .setContentText(text)
          .setStyle(NotificationCompat.BigTextStyle().bigText(text))
          .setContentIntent(open)
          .setAutoCancel(true)
      context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_TAG, NOTIFICATION_ID, builder.build())
    }.onFailure { Log.w(TAG, "Could not post the usage access notice", it) }
  }

  private fun cancelNotice(context: Context) {
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_TAG, NOTIFICATION_ID) }
  }
}
