package ai.openclaw.app.somark

import ai.openclaw.app.R
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Handler
import android.os.Looper
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Somark: keeps notifications out of sight until Solen says they matter.
 *
 * When the gate is on, every notification Solen is allowed to judge is taken off the shade the
 * moment it arrives (it may still buzz or flash once, since Android alerts before listeners hear
 * about it). Solen's event still goes to the gateway with `somark.gate = "held"`. Solen answers
 * with `somark.notifications.gate.release`, and Somark reposts the ones it approves under its own
 * channels: "important" alerts, "show" lands quietly in the shade, "drop" stays gone.
 *
 * It fails open: nothing is held while the gateway is offline, without Solen's rules, or when
 * Somark can't post notifications, and a held notification is reposted quietly if Solen has not
 * answered within the hold timeout. Protected apps (Solen's protected list, calls, messages,
 * alarms, OTPs and the like), blocked apps and ongoing notifications are never held.
 */
object SomarkNotificationGate {
  const val SET_COMMAND = "somark.notifications.gate.set"
  const val GET_COMMAND = "somark.notifications.gate.get"
  const val RELEASE_COMMAND = "somark.notifications.gate.release"
  const val RELEASED_EVENT = "somark.notifications.gate.released"

  const val VERDICT_IMPORTANT = "important"
  const val VERDICT_SHOW = "show"
  const val VERDICT_DROP = "drop"

  const val DEFAULT_HOLD_MS = 30_000L
  private const val MIN_HOLD_MS = 5_000L
  private const val MAX_HOLD_MS = 300_000L
  private const val MAX_HELD = 64
  private const val MAX_REPOSTED = 128
  private const val REPOST_ID = 1

  internal const val CHANNEL_IMPORTANT = "somark_gate_important"
  internal const val CHANNEL_SHOW = "somark_gate_show"

  private const val PREFS = "somark.notification_gate"
  private const val PREF_ENABLED = "enabled"
  private const val PREF_HOLD_MS = "holdTimeoutMs"

  private val json = Json { ignoreUnknownKeys = true }
  private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

  /** Set by the node runtime. The gate only holds while the gateway can hear about it. */
  @Volatile var gatewayConnected: () -> Boolean = { false }

  /** Set together with the notification listener's event sink. */
  @Volatile var eventSink: ((event: String, payloadJson: String?) -> Unit)? = null

  enum class Disposition { Pass, Dismiss, Hold }

  data class Decision(
    val disposition: Disposition,
    val rule: String? = null,
  )

  private class Held(
    val key: String,
    val packageName: String,
    val notification: Notification,
    val postTimeMs: Long,
    val timeout: Runnable,
  )

  private val held = LinkedHashMap<String, Held>()
  private val reposted = LinkedHashMap<String, String>()

  fun isEnabled(context: Context): Boolean = prefs(context).getBoolean(PREF_ENABLED, false)

  fun holdTimeoutMs(context: Context): Long = prefs(context).getLong(PREF_HOLD_MS, DEFAULT_HOLD_MS).coerceIn(MIN_HOLD_MS, MAX_HOLD_MS)

  /**
   * What to do with a notification that has just been posted. [forwarded] is false when the
   * forwarding policy keeps it from the gateway; Somark then leaves it alone, since Solen would
   * never see it.
   */
  fun decide(
    context: Context,
    candidate: SomarkTriageRules.Candidate,
    forwarded: Boolean,
  ): Decision {
    if (!forwarded) return Decision(Disposition.Pass)
    SomarkTriageRulesStore.activeRules(context)?.fastPathDecision(candidate)?.let { rule ->
      return Decision(Disposition.Dismiss, rule)
    }
    if (!isEnabled(context)) return Decision(Disposition.Pass)
    val rules = SomarkTriageRulesStore.loadedRules(context) ?: return Decision(Disposition.Pass)
    if (rules.isProtected(candidate)) return Decision(Disposition.Pass)
    if (!runCatching { gatewayConnected() }.getOrDefault(false)) return Decision(Disposition.Pass)
    if (!canRepost(context)) return Decision(Disposition.Pass)
    return Decision(Disposition.Hold)
  }

  /** Takes ownership of a notification the listener has just cancelled. */
  fun hold(
    context: Context,
    key: String,
    packageName: String,
    notification: Notification,
    postTimeMs: Long,
  ) {
    val appContext = context.applicationContext
    val timeout = Runnable { release(appContext, key, VERDICT_SHOW, by = "timeout") }
    val evicted =
      synchronized(this) {
        held.remove(key)?.let { mainHandler.removeCallbacks(it.timeout) }
        held[key] = Held(key, packageName, notification, postTimeMs, timeout)
        if (held.size > MAX_HELD) held.keys.first() else null
      }
    mainHandler.postDelayed(timeout, holdTimeoutMs(appContext))
    evicted?.let { release(appContext, it, VERDICT_SHOW, by = "overflow") }
  }

  fun isHeld(key: String): Boolean = synchronized(this) { held.containsKey(key) }

  /** Applies a verdict. Returns false when the key is not held (already released, or never held). */
  fun release(
    context: Context,
    key: String,
    verdict: String,
    by: String,
  ): Boolean {
    val entry =
      synchronized(this) {
        held.remove(key)
      } ?: return false
    mainHandler.removeCallbacks(entry.timeout)
    var shown = false
    if (verdict != VERDICT_DROP) {
      shown = repost(context.applicationContext, entry, important = verdict == VERDICT_IMPORTANT)
    }
    emit(
      buildJsonObject {
        put("key", key)
        put("packageName", entry.packageName)
        put("verdict", verdict)
        put("by", by)
        put("shown", shown)
      },
    )
    return true
  }

  /**
   * The gateway dismissing a notification Somark holds or reposted, by the original key.
   * Returns false when Somark has nothing under that key.
   */
  fun dismissByOriginalKey(
    context: Context,
    key: String,
  ): Boolean {
    if (release(context, key, VERDICT_DROP, by = "dismiss")) return true
    val known = synchronized(this) { reposted.remove(key) } ?: return false
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(key, REPOST_ID) }
    return known.isNotEmpty()
  }

  fun handleSet(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {enabled, holdTimeoutMs?}")
    val enabled =
      (params["enabled"] as? JsonPrimitive)?.booleanOrNull
        ?: return nodeInvokeError("INVALID_REQUEST", "enabled must be true or false")
    val holdMs = (params["holdTimeoutMs"] as? JsonPrimitive)?.longOrNull
    prefs(context).edit {
      putBoolean(PREF_ENABLED, enabled)
      if (holdMs != null) putLong(PREF_HOLD_MS, holdMs.coerceIn(MIN_HOLD_MS, MAX_HOLD_MS))
    }
    if (!enabled) releaseAll(context, by = "gate-off")
    return GatewaySession.InvokeResult.ok(statusJson(context).toString())
  }

  fun handleGet(context: Context): GatewaySession.InvokeResult = GatewaySession.InvokeResult.ok(statusJson(context).toString())

  /** `{key, verdict: "important" | "show" | "drop"}` from Solen. */
  fun handleRelease(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {key, verdict}")
    val key = (params["key"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (key.isEmpty()) return nodeInvokeError("INVALID_REQUEST", "key required")
    val verdict = (params["verdict"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
    if (verdict !in setOf(VERDICT_IMPORTANT, VERDICT_SHOW, VERDICT_DROP)) {
      return nodeInvokeError("INVALID_REQUEST", "verdict must be important, show or drop")
    }
    if (!release(context, key, verdict!!, by = "solen")) {
      return nodeInvokeError("NOT_HELD", "notification is not held (already released or never held)")
    }
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put("ok", true)
        put("key", key)
        put("verdict", verdict)
      }.toString(),
    )
  }

  /** Test hook. */
  internal fun resetForTest(context: Context) {
    synchronized(this) {
      held.values.forEach { mainHandler.removeCallbacks(it.timeout) }
      held.clear()
      reposted.clear()
    }
    prefs(context).edit { clear() }
    gatewayConnected = { false }
    eventSink = null
  }

  private fun releaseAll(
    context: Context,
    by: String,
  ) {
    val keys = synchronized(this) { held.keys.toList() }
    keys.forEach { release(context, it, VERDICT_SHOW, by) }
  }

  private fun statusJson(context: Context): JsonObject =
    buildJsonObject {
      put("enabled", isEnabled(context))
      put("holdTimeoutMs", holdTimeoutMs(context))
      put("held", synchronized(this@SomarkNotificationGate) { held.size })
      put("rulesLoaded", SomarkTriageRulesStore.loadedRules(context) != null)
      put("canRepost", canRepost(context))
    }

  private fun emit(payload: JsonObject) {
    runCatching { eventSink?.invoke(RELEASED_EVENT, payload.toString()) }
  }

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun canRepost(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return false
    if (!manager.areNotificationsEnabled()) return false
    ensureChannels(context, manager)
    val channel = manager.getNotificationChannel(CHANNEL_SHOW) ?: return false
    return channel.importance != NotificationManager.IMPORTANCE_NONE
  }

  private fun ensureChannels(
    context: Context,
    manager: NotificationManager,
  ) {
    if (manager.getNotificationChannel(CHANNEL_IMPORTANT) == null) {
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL_IMPORTANT, nativeString("Important (approved by Solen)"), NotificationManager.IMPORTANCE_HIGH),
      )
    }
    if (manager.getNotificationChannel(CHANNEL_SHOW) == null) {
      // The original already alerted once, so approved-but-ordinary ones arrive quietly.
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL_SHOW, nativeString("Approved by Solen"), NotificationManager.IMPORTANCE_LOW),
      )
    }
  }

  private fun repost(
    context: Context,
    entry: Held,
    important: Boolean,
  ): Boolean =
    runCatching {
      val manager = context.getSystemService(NotificationManager::class.java) ?: return false
      ensureChannels(context, manager)
      manager.notify(entry.key, REPOST_ID, buildRepost(context, entry, important))
      synchronized(this) {
        reposted.remove(entry.key)
        reposted[entry.key] = entry.packageName
        while (reposted.size > MAX_REPOSTED) reposted.remove(reposted.keys.first())
      }
      true
    }.getOrDefault(false)

  /**
   * Mirrors the original: title, text, tap target and actions (reply included). Icons come from
   * Somark or bitmaps only: another app's resource icon can make Android reject the post.
   */
  private fun buildRepost(
    context: Context,
    entry: Held,
    important: Boolean,
  ): Notification {
    val original = entry.notification
    val extras = original.extras
    val title = extras?.getCharSequence(Notification.EXTRA_TITLE)
    val text = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras?.getCharSequence(Notification.EXTRA_TEXT)
    val appLabel =
      runCatching {
        val pm = context.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(entry.packageName, 0)).toString()
      }.getOrNull() ?: entry.packageName
    val builder =
      Notification
        .Builder(context, if (important) CHANNEL_IMPORTANT else CHANNEL_SHOW)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(title ?: appLabel)
        .setSubText(appLabel)
        .setWhen(entry.postTimeMs)
        .setShowWhen(true)
        .setAutoCancel(true)
        .setOnlyAlertOnce(true)
        .setGroup("somark-gate:${entry.packageName}")
    text?.let {
      builder.setContentText(it)
      builder.setStyle(Notification.BigTextStyle().bigText(it))
    }
    original.category?.let(builder::setCategory)
    original.contentIntent?.let(builder::setContentIntent)
    largeIconFor(context, original, entry.packageName)?.let(builder::setLargeIcon)
    original.actions?.forEach { action ->
      val intent = action.actionIntent ?: return@forEach
      val copy = Notification.Action.Builder(null as Icon?, action.title, intent)
      action.remoteInputs?.forEach(copy::addRemoteInput)
      copy.setAllowGeneratedReplies(action.allowGeneratedReplies)
      builder.addAction(copy.build())
    }
    builder.extras.putString("somark.originalKey", entry.key)
    builder.extras.putString("somark.originalPackage", entry.packageName)
    return builder.build()
  }

  private fun largeIconFor(
    context: Context,
    original: Notification,
    packageName: String,
  ): Icon? {
    original.getLargeIcon()?.takeIf { it.type == Icon.TYPE_BITMAP || it.type == Icon.TYPE_ADAPTIVE_BITMAP }?.let { return it }
    return runCatching {
      val drawable = context.packageManager.getApplicationIcon(packageName)
      val bitmap =
        (drawable as? BitmapDrawable)?.bitmap
          ?: Bitmap.createBitmap(drawable.intrinsicWidth.coerceIn(1, 192), drawable.intrinsicHeight.coerceIn(1, 192), Bitmap.Config.ARGB_8888).also {
            val canvas = Canvas(it)
            drawable.setBounds(0, 0, canvas.width, canvas.height)
            drawable.draw(canvas)
          }
      Icon.createWithBitmap(bitmap)
    }.getOrNull()
  }
}
