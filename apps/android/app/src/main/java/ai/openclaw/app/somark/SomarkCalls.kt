package ai.openclaw.app.somark

import ai.openclaw.app.NodeForegroundService
import ai.openclaw.app.R
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.mainActivityPendingIntent
import ai.openclaw.app.node.nodeInvokeError
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.net.Uri
import android.telecom.DisconnectCause
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Somark: Talk calls with an agent are real phone calls to Android. Each one is registered with
 * Telecom as a self-managed call, so it shows on the lock screen and in the status bar, follows
 * Bluetooth headsets and watches, and holds the line against other calls. An agent can also ring
 * the phone ([RING_COMMAND]); answering starts Talk in that agent's chat.
 *
 * If Telecom refuses a call, the caller falls back to plain Talk so a call never fails because of
 * the phone integration.
 */
internal object SomarkCalls {
  const val RING_COMMAND = "somark.call.ring"
  const val END_COMMAND = "somark.call.end"

  const val ACTION_ANSWER = "org.somark.app.action.CALL_ANSWER"
  const val ACTION_DECLINE = "org.somark.app.action.CALL_DECLINE"

  private const val TAG = "SomarkCalls"
  private const val RING_CHANNEL_ID = "somark.calls.ring.chime"
  private const val RING_NOTIFICATION_ID = 7401
  internal const val RING_TIMEOUT_MS = 45_000L
  private const val MAX_REASON_CHARS = 140

  /** What the rest of the app needs to know about the line. */
  data class Line(
    val agentId: String,
    val label: String,
    val incoming: Boolean,
    val connected: Boolean,
  )

  /** The agent's side of a call: what to do when it connects, ends, or the system mutes it. */
  interface Hooks {
    fun onConnected(agentId: String)

    fun onEnded(agentId: String)

    fun onSystemMuteChanged(muted: Boolean)
  }

  private val json = Json { ignoreUnknownKeys = true }
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private val _line = MutableStateFlow<Line?>(null)
  val line: StateFlow<Line?> = _line.asStateFlow()

  private var manager: CallsManager? = null
  private var control: CallControlScope? = null
  private var callJob: Job? = null
  private var ringTimeout: Job? = null
  private var hooks: Hooks? = null
  private var generation = 0L

  private fun managerFor(context: Context): CallsManager? {
    manager?.let { return it }
    return runCatching {
      CallsManager(context.applicationContext).also { it.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
    }.onFailure { Log.w(TAG, "Telecom registration failed; calls fall back to plain Talk", it) }
      .getOrNull()
      ?.also { manager = it }
  }

  /**
   * Places a call to [agentId]. Returns false when no call could be registered, and the caller
   * should start plain Talk itself. On success [Hooks.onConnected] starts Talk once Telecom has
   * given us the line.
   */
  fun placeOutgoing(
    context: Context,
    agentId: String,
    label: String,
    hooks: Hooks,
  ): Boolean {
    if (_line.value?.agentId == agentId) return true
    endNow()
    val calls = managerFor(context) ?: return false
    start(context, calls, Line(agentId, label, incoming = false, connected = false), hooks)
    return true
  }

  /** Rings the phone for [agentId]. Returns false when Telecom is unavailable. */
  fun ringIncoming(
    context: Context,
    agentId: String,
    label: String,
    reason: String?,
    hooks: Hooks,
  ): Boolean {
    val calls = managerFor(context) ?: return false
    start(context, calls, Line(agentId, label, incoming = true, connected = false), hooks)
    postRinging(context, label, reason)
    val ringing = generation
    ringTimeout =
      scope.launch {
        delay(RING_TIMEOUT_MS)
        if (generation == ringing && _line.value?.connected == false) hangUp(DisconnectCause.MISSED)
      }
    return true
  }

  private fun start(
    context: Context,
    calls: CallsManager,
    newLine: Line,
    callHooks: Hooks,
  ) {
    val app = context.applicationContext
    val call = ++generation
    hooks = callHooks
    _line.value = newLine
    val attributes =
      CallAttributesCompat(
        displayName = newLine.label,
        address = Uri.fromParts("somark", newLine.agentId, null),
        direction = if (newLine.incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING,
        callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
      )
    callJob =
      scope.launch {
        try {
          calls.addCall(
            attributes,
            onAnswer = { _ -> if (generation == call) connect(app, call) },
            onDisconnect = { _ -> if (generation == call) finish(app, call) },
            onSetActive = {},
            // A phone call took the line: agent calls are not worth holding, so end ours.
            onSetInactive = { if (generation == call) hangUp() },
          ) {
            if (generation != call) {
              // Hung up before Android finished adding the call: close it straight away.
              launch { disconnect(DisconnectCause(DisconnectCause.LOCAL)) }
              return@addCall
            }
            control = this
            launch {
              isMuted.distinctUntilChanged().drop(1).collect { muted ->
                if (generation == call) hooks?.onSystemMuteChanged(muted)
              }
            }
            if (!newLine.incoming) {
              launch {
                setActive()
                if (generation == call) connect(app, call)
              }
            }
          }
        } catch (err: CancellationException) {
          throw err
        } catch (err: Throwable) {
          Log.w(TAG, "Telecom refused the call", err)
          if (generation == call) {
            // Outgoing: keep the promise that a tap on "Call" always reaches the agent.
            if (!newLine.incoming) callHooks.onConnected(newLine.agentId)
            clear(app)
          }
        }
      }
  }

  private suspend fun connect(
    context: Context,
    call: Long,
  ) {
    val current = _line.value ?: return
    if (current.connected) return
    ringTimeout?.cancel()
    cancelRinging(context)
    if (current.incoming) runCatching { control?.answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) }
    if (generation != call) return
    _line.value = current.copy(connected = true)
    hooks?.onConnected(current.agentId)
  }

  /** Answer from our own ringing notification. */
  fun answer(context: Context) {
    val call = generation
    scope.launch { connect(context.applicationContext, call) }
  }

  /** Ends the line from our side (hang up, decline, missed). Safe to call with no call. */
  fun hangUp(cause: Int = DisconnectCause.LOCAL) {
    val call = generation
    val current = _line.value ?: return
    val callControl = control
    scope.launch {
      runCatching { callControl?.disconnect(DisconnectCause(if (!current.connected && current.incoming && cause == DisconnectCause.LOCAL) DisconnectCause.REJECTED else cause)) }
      if (generation == call) finish(null, call)
    }
  }

  private fun endNow() {
    if (_line.value != null) hangUp()
  }

  private fun finish(
    context: Context?,
    call: Long,
  ) {
    if (generation != call) return
    val ended = _line.value
    clear(context)
    ended?.let { hooks?.onEnded(it.agentId) }
  }

  private fun clear(context: Context?) {
    ringTimeout?.cancel()
    ringTimeout = null
    control = null
    callJob = null
    _line.value = null
    (context ?: appContextForRinging)?.let(::cancelRinging)
  }

  private var appContextForRinging: Context? = null

  private fun ensureRingChannel(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    val channel =
      NotificationChannel(RING_CHANNEL_ID, nativeString("Calls from agents"), NotificationManager.IMPORTANCE_HIGH).apply {
        description = nativeString("Solen or Eramus ringing you")
        // Somark's chime, not the phone's ringtone: an agent call should not be as loud as a person's.
        setSound(
          SomarkNotificationStyles.chimeSoundUri(context),
          AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
        )
        enableVibration(true)
      }
    manager.createNotificationChannel(channel)
  }

  private fun postRinging(
    context: Context,
    label: String,
    reason: String?,
  ) {
    val app = context.applicationContext
    appContextForRinging = app
    runCatching {
      ensureRingChannel(app)
      val caller = Person.Builder().setName(label).setImportant(true).build()
      val answer = serviceIntent(app, ACTION_ANSWER, requestCode = 40)
      val decline = serviceIntent(app, ACTION_DECLINE, requestCode = 41)
      val notification =
        NotificationCompat
          .Builder(app, RING_CHANNEL_ID)
          .setSmallIcon(R.mipmap.ic_launcher)
          .setContentTitle(nativeString("\$agent is calling", label))
          .setContentText(reason ?: nativeString("Somark call"))
          .setCategory(NotificationCompat.CATEGORY_CALL)
          .setPriority(NotificationCompat.PRIORITY_MAX)
          .setOngoing(true)
          .setTimeoutAfter(RING_TIMEOUT_MS)
          .setFullScreenIntent(mainActivityPendingIntent(app, requestCode = 42), true)
          .setStyle(NotificationCompat.CallStyle.forIncomingCall(caller, decline, answer))
          .build()
      app.getSystemService(NotificationManager::class.java)?.notify(RING_NOTIFICATION_ID, notification)
    }.onFailure { Log.w(TAG, "Could not post the ringing notification", it) }
  }

  private fun cancelRinging(context: Context) {
    runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(RING_NOTIFICATION_ID) }
  }

  private fun serviceIntent(
    context: Context,
    action: String,
    requestCode: Int,
  ): PendingIntent =
    PendingIntent.getService(
      context,
      requestCode,
      Intent(context, NodeForegroundService::class.java).setAction(action),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

  /** `{agentId, reason?}` from an agent asking to ring the phone. */
  internal data class RingRequest(
    val agentId: String,
    val reason: String?,
  )

  internal fun parseRing(paramsJson: String?): RingRequest? {
    val params = runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull() ?: return null
    val agentId =
      (params["agentId"] as? JsonPrimitive)
        ?.contentOrNull
        ?.trim()
        ?.lowercase()
        ?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
        ?: return null
    val reason =
      (params["reason"] as? JsonPrimitive)
        ?.contentOrNull
        ?.trim()
        ?.replace(Regex("\\s+"), " ")
        ?.take(MAX_REASON_CHARS)
        ?.takeIf { it.isNotEmpty() }
    return RingRequest(agentId, reason)
  }

  fun handleRing(
    context: Context,
    paramsJson: String?,
    labelFor: (String) -> String,
    hooks: Hooks,
  ): GatewaySession.InvokeResult {
    val request = parseRing(paramsJson) ?: return nodeInvokeError("INVALID_REQUEST", "expected {agentId, reason?}")
    _line.value?.let { busy ->
      return nodeInvokeError("CALL_BUSY", "already on a call with ${busy.agentId}")
    }
    val rang = ringIncoming(context, request.agentId, labelFor(request.agentId), request.reason, hooks)
    if (!rang) return nodeInvokeError("CALL_UNAVAILABLE", "this phone could not register the call with Android")
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put("status", "ringing")
        put("agentId", request.agentId)
        put("timeoutMs", RING_TIMEOUT_MS)
      }.toString(),
    )
  }

  fun handleEnd(): GatewaySession.InvokeResult {
    val current = _line.value
    hangUp()
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put("status", if (current == null) "idle" else "ended")
        current?.let { put("agentId", it.agentId) }
      }.toString(),
    )
  }
}
