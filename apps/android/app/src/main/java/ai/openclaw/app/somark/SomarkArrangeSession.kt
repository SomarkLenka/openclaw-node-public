package ai.openclaw.app.somark

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import ai.openclaw.app.node.parseJsonInt
import ai.openclaw.app.node.parseJsonParamsObject
import ai.openclaw.app.node.parseJsonString
import android.annotation.SuppressLint
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.text.DateFormat
import java.util.Date

/**
 * Arrange sessions: the only time screen control (mobile.ui.act) works on this phone. Observing
 * the screen (mobile.ui.observe) keeps its earlier rules (the gateway allowlist and the denylist).
 *
 * An agent asks with `somark.arrange.start`; Jagan allows it from the notification. For the
 * session's minutes the screen is kept on, and acting is limited to the home app
 * (One UI Home): taps, swipes and drags are refused whenever anything else is in the foreground, so a
 * stray tap that opens an app or the lock screen stops the agent until it presses Home. Global
 * actions (Home, Back) always work inside a session so the agent can recover. The session ends at
 * its time limit, on `somark.arrange.end`, or when Jagan taps Stop.
 */
object SomarkArrangeSession {
  const val START_COMMAND = "somark.arrange.start"
  const val STATUS_COMMAND = "somark.arrange.status"
  const val END_COMMAND = "somark.arrange.end"

  internal const val ACTION_ALLOW = "ai.openclaw.app.somark.ARRANGE_ALLOW"
  internal const val ACTION_DECLINE = "ai.openclaw.app.somark.ARRANGE_DECLINE"
  internal const val ACTION_STOP = "ai.openclaw.app.somark.ARRANGE_STOP"

  internal const val DEFAULT_MINUTES = 30
  internal const val MAX_MINUTES = 60
  private const val ASK_TTL_MS = 15 * 60_000L
  private const val FALLBACK_HOME_PACKAGE = "com.sec.android.app.launcher"
  private const val NOTIFICATION_TAG = "somark-arrange"
  private const val NOTIFICATION_ID = 7410
  private const val TAG = "SomarkArrange"

  internal sealed interface State {
    data object Idle : State

    data class Asked(
      val minutes: Int,
      val reason: String,
      val askedAtMs: Long,
    ) : State

    data class Active(
      val untilMs: Long,
      val untilWallMs: Long,
      val homePackage: String,
      val reason: String,
    ) : State
  }

  private val lock = Any()
  private val main = Handler(Looper.getMainLooper())
  private var expiry: Runnable? = null
  private var wakeLock: PowerManager.WakeLock? = null
  private var lastEnd: String? = null

  @Volatile
  internal var state: State = State.Idle
    private set

  internal var clock: () -> Long = SystemClock::elapsedRealtime

  /** Null when this mobile.ui.act may run now; otherwise the refusal code and message. */
  fun refusal(
    foregroundPackage: String?,
    globalAction: Boolean,
  ): Pair<String, String>? {
    val active = currentActive() ?: return "ARRANGE_SESSION_REQUIRED" to "screen control on this phone works only in an Arrange session; ask with $START_COMMAND"
    if (globalAction) return null
    if (foregroundPackage != active.homePackage) {
      return "NOT_HOME_SCREEN" to "only the home screen can be controlled in an Arrange session (foreground: ${foregroundPackage ?: "unknown"}); press Home"
    }
    return null
  }

  private fun currentActive(): State.Active? {
    val active = state as? State.Active ?: return null
    if (clock() < active.untilMs) return active
    synchronized(lock) { if (state === active) finish(null, "time limit") }
    return null
  }

  fun handleStart(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params = parseJsonParamsObject(paramsJson)
    val minutes = (parseJsonInt(params, "minutes") ?: DEFAULT_MINUTES).coerceIn(1, MAX_MINUTES)
    val reason = parseJsonString(params, "reason")?.trim()?.take(160)?.takeIf { it.isNotEmpty() } ?: nativeString("Arrange your home screen")
    synchronized(lock) {
      if (currentActive() != null) return status()
      state = State.Asked(minutes, reason, clock())
    }
    if (!postAsk(context.applicationContext, minutes, reason)) {
      synchronized(lock) { state = State.Idle }
      return nodeInvokeError("NOTIFICATIONS_BLOCKED", "Somark cannot post the Important notification needed to ask")
    }
    return status()
  }

  fun handleStatus(): GatewaySession.InvokeResult {
    currentActive()
    synchronized(lock) {
      val asked = state as? State.Asked
      if (asked != null && clock() - asked.askedAtMs > ASK_TTL_MS) state = State.Idle
    }
    return status()
  }

  fun handleEnd(context: Context): GatewaySession.InvokeResult {
    synchronized(lock) { finish(context.applicationContext, "ended by agent") }
    return status()
  }

  internal fun allow(context: Context) {
    val app = context.applicationContext
    val until: State.Active
    synchronized(lock) {
      val asked = state as? State.Asked ?: return
      val now = clock()
      until =
        State.Active(
          untilMs = now + asked.minutes * 60_000L,
          untilWallMs = System.currentTimeMillis() + asked.minutes * 60_000L,
          homePackage = homePackage(app),
          reason = asked.reason,
        )
      state = until
      lastEnd = null
      holdScreenOn(app, asked.minutes * 60_000L)
      expiry?.let(main::removeCallbacks)
      expiry = Runnable { synchronized(lock) { if (state === until) finish(app, "time limit") } }.also {
        main.postDelayed(it, asked.minutes * 60_000L)
      }
    }
    postActive(app, until)
  }

  internal fun decline(context: Context) {
    synchronized(lock) {
      if (state is State.Asked) {
        state = State.Idle
        lastEnd = "declined"
      }
    }
    cancelNotice(context.applicationContext)
  }

  internal fun stop(context: Context) {
    synchronized(lock) { finish(context.applicationContext, "stopped by Jagan") }
  }

  /** Caller holds [lock]. Context may be null when only the in-memory state can be reset. */
  private fun finish(
    context: Context?,
    why: String,
  ) {
    val wasActive = state is State.Active
    state = State.Idle
    if (wasActive || lastEnd == null) lastEnd = why
    expiry?.let(main::removeCallbacks)
    expiry = null
    runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
    wakeLock = null
    context?.let(::cancelNotice)
  }

  private fun status(): GatewaySession.InvokeResult {
    val current = state
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        when (current) {
          State.Idle -> put("state", "idle")
          is State.Asked -> {
            put("state", "asked")
            put("minutes", current.minutes)
          }
          is State.Active -> {
            put("state", "active")
            put("homePackage", current.homePackage)
            put("secondsLeft", ((current.untilMs - clock()) / 1000).coerceAtLeast(0))
            put("until", current.untilWallMs)
          }
        }
        lastEnd?.let { put("lastEnded", JsonPrimitive(it)) }
      }.toString(),
    )
  }

  private fun homePackage(context: Context): String =
    runCatching {
      context.packageManager
        .resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo
        ?.packageName
        ?.takeIf { it != "android" }
    }.getOrNull() ?: FALLBACK_HOME_PACKAGE

  @SuppressLint("WakelockTimeout")
  @Suppress("DEPRECATION")
  private fun holdScreenOn(
    context: Context,
    durationMs: Long,
  ) {
    runCatching {
      wakeLock?.takeIf { it.isHeld }?.release()
      val power = context.getSystemService(PowerManager::class.java) ?: return
      // Gestures need an awake, unlocked screen; the timeout makes sure it is always released.
      wakeLock =
        power
          .newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "Somark:arrange")
          .apply {
            setReferenceCounted(false)
            acquire(durationMs)
          }
    }.onFailure { Log.w(TAG, "Could not keep the screen on", it) }
  }

  private fun pending(
    context: Context,
    action: String,
    requestCode: Int,
  ): PendingIntent =
    PendingIntent.getBroadcast(
      context,
      requestCode,
      Intent(context, SomarkArrangeReceiver::class.java).setAction(action),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

  /** The ask uses Jagan's Important style; nothing here changes his styles or channels. */
  private fun postAsk(
    context: Context,
    minutes: Int,
    reason: String,
  ): Boolean =
    runCatching {
      val style = SomarkNotificationStyles.style(context, SomarkNotificationStyles.IMPORTANT) ?: return false
      if (!SomarkNotificationStyles.canPost(context, style)) return false
      val text = nativeString("Allow screen control on the home screen only, for \${minutes} min. Leave the phone unlocked on the charger.", minutes)
      val builder =
        NotificationCompat
          .Builder(context, SomarkNotificationStyles.ensureChannel(context, style))
          .setSmallIcon(SomarkIcons.smallIcon(context))
          .setContentTitle(reason)
          .setContentText(text)
          .setStyle(NotificationCompat.BigTextStyle().bigText(text))
          .setAutoCancel(true)
          .setTimeoutAfter(ASK_TTL_MS)
          .addAction(0, nativeString("Allow"), pending(context, ACTION_ALLOW, 71))
          .addAction(0, nativeString("Not now"), pending(context, ACTION_DECLINE, 72))
      context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_TAG, NOTIFICATION_ID, builder.build())
      true
    }.getOrDefault(false)

  /** The running notice uses Jagan's Update style (silent by his settings). */
  private fun postActive(
    context: Context,
    active: State.Active,
  ) {
    runCatching {
      val style = SomarkNotificationStyles.style(context, SomarkNotificationStyles.UPDATE) ?: return
      val endsAt = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(active.untilWallMs))
      val text = nativeString("Screen control ends at \${endsAt}. Touching the screen can interrupt a move.", endsAt)
      val builder =
        NotificationCompat
          .Builder(context, SomarkNotificationStyles.ensureChannel(context, style))
          .setSmallIcon(SomarkIcons.smallIcon(context))
          .setContentTitle(nativeString("Arranging your home screen"))
          .setContentText(text)
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .addAction(0, nativeString("Stop"), pending(context, ACTION_STOP, 73))
      context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_TAG, NOTIFICATION_ID, builder.build())
    }.onFailure { Log.w(TAG, "Could not post the arrange notice", it) }
  }

  private fun cancelNotice(context: Context) {
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_TAG, NOTIFICATION_ID) }
  }

  internal fun resetForTest() {
    synchronized(lock) {
      state = State.Idle
      lastEnd = null
      expiry?.let(main::removeCallbacks)
      expiry = null
    }
    clock = SystemClock::elapsedRealtime
  }

  internal fun activateForTest(
    homePackage: String,
    durationMs: Long,
  ) {
    synchronized(lock) {
      state = State.Active(clock() + durationMs, System.currentTimeMillis() + durationMs, homePackage, "test")
    }
  }
}

/** Allow / Not now / Stop from the Arrange notifications. */
class SomarkArrangeReceiver : BroadcastReceiver() {
  override fun onReceive(
    context: Context,
    intent: Intent,
  ) {
    when (intent.action) {
      SomarkArrangeSession.ACTION_ALLOW -> SomarkArrangeSession.allow(context)
      SomarkArrangeSession.ACTION_DECLINE -> SomarkArrangeSession.decline(context)
      SomarkArrangeSession.ACTION_STOP -> SomarkArrangeSession.stop(context)
    }
  }
}
