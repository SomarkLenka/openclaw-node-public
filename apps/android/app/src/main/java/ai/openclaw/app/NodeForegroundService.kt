package ai.openclaw.app

import ai.openclaw.app.i18n.nativeLocaleChanges
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.SomarkCalls
import ai.openclaw.app.somark.SomarkIcons
import ai.openclaw.app.somark.somarkAgentLabel
import ai.openclaw.app.somark.somarkTalkShortcutAgents
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Foreground service that keeps the Android node connection and voice capture visible to the OS. */
class NodeForegroundService : Service() {
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
  private var notificationJob: Job? = null
  private var voiceCaptureMode = VoiceCaptureMode.Off
  private var observedRuntime: NodeRuntime? = null
  private var wakeMicrophoneGranted = false

  override fun onCreate() {
    super.onCreate()
    ensureChannel()
    val initial =
      buildNotification(
        title = nativeString("Somark"),
        text = nativeString("Starting…"),
      )
    startForegroundWithTypes(notification = initial)
  }

  private fun observeRuntime(startId: Int) {
    val app = application as NodeApp
    notificationJob?.cancel()
    notificationJob =
      scope.launch {
        val runtime =
          try {
            withContext(Dispatchers.Default) {
              if (!app.nodeServiceStartAllowed) return@withContext null
              app.ensureBackgroundRuntime()
            }
          } catch (err: CancellationException) {
            throw err
          } catch (err: Throwable) {
            Log.e("OpenClawNodeService", "Failed to restore node runtime", err)
            stopSelfResult(startId)
            return@launch
          } ?: return@launch
        observedRuntime = runtime
        if (app.nodeServiceStartAllowed) collectNotificationState(runtime)
      }
  }

  private suspend fun collectNotificationState(runtime: NodeRuntime) {
    // Keep the connection tuple atomic, then split connection and capture work so notification text
    // can update without restarting runtime-owned connection work.
    val notificationStates =
      combine(
        combine(
          runtime.gatewayConnectionDisplay,
          runtime.serverName,
          runtime.voiceCaptureMode,
          runtime.locationMode,
        ) { connection, server, mode, _ ->
          VoiceNotificationBase(
            connection = connection,
            server = server,
            mode = mode,
          )
        },
        combine(
          runtime.micEnabled,
          runtime.micIsListening,
          runtime.talkModeListening,
          runtime.talkModeSpeaking,
          ::VoiceNotificationCapture,
        ),
      ) { base, capture ->
        base to capture
      }
    // Somark: who is on the call and which agents to offer, for the call controls.
    val callStates = combine(runtime.gatewayAgents, runtime.talkAgentId, runtime.talkMicrophoneMuted, ::SomarkCallState)
    refreshNotificationOnLocaleChanges(
      // Visibility changes retry a microphone grant that Android refused while backgrounded.
      // Somark: an icon swap re-posts the notification with the new status-bar icon.
      states =
        combine(notificationStates, callStates, runtime.voiceWakeEnabled, runtime.isForeground, SomarkIcons.state(this)) { state, call, _, _, _ ->
          state to call
        },
      localeChanges = nativeLocaleChanges,
    ).collect { update ->
      ensureChannelForLocaleRevision(update.localeRevision)
      val (states, call) = update.state
      val (state, capture) = states
      voiceCaptureMode = state.mode
      val onCall = state.connection.isConnected && state.mode == VoiceCaptureMode.TalkMode
      val callee = somarkAgentLabel(call.talkAgentId, call.agents)
      val title =
        when {
          onCall && callee != null -> nativeString("On call with \$agent", callee)
          state.connection.isConnected && state.mode == VoiceCaptureMode.TalkMode -> nativeString("Somark · Talk")
          state.connection.isConnected -> nativeString("Somark")
          else -> nativeString("Somark · Offline")
        }
      val displayStatus = gatewayConnectionStatusForDisplay(state.connection.statusText)
      val text =
        (state.server?.let { nativeString("\$status · \$server", displayStatus, it) } ?: displayStatus) +
          voiceNotificationSuffix(
            mode = state.mode,
            manualMicEnabled = capture.micEnabled,
            manualMicListening = capture.micListening,
            talkListening = capture.talkListening,
            talkSpeaking = capture.talkSpeaking,
          )

      startForegroundWithTypes(
        notification =
          buildNotification(
            title = title,
            text = text,
            actions = callActions(state, call),
            onCall = state.connection.isConnected && state.mode == VoiceCaptureMode.TalkMode,
          ),
      )
    }
  }

  /**
   * Somark: the connection notification doubles as a phone line. Expanded, it offers a call to each
   * agent; during a call it offers mute and hang up.
   */
  private fun callActions(
    state: VoiceNotificationBase,
    call: SomarkCallState,
  ): List<NotificationCompat.Action> {
    if (!state.connection.isConnected) return emptyList()
    if (state.mode == VoiceCaptureMode.TalkMode) {
      return listOf(
        serviceAction(
          if (call.muted) nativeString("Unmute") else nativeString("Mute"),
          Intent(this, NodeForegroundService::class.java).setAction(ACTION_TALK_MUTE),
          requestCode = 10,
        ),
        serviceAction(nativeString("Hang up"), Intent(this, NodeForegroundService::class.java).setAction(ACTION_TALK_END), requestCode = 11),
      )
    }
    return somarkTalkShortcutAgents(call.agents).mapIndexed { index, agent ->
      serviceAction(
        nativeString("Call \$agent", somarkAgentLabel(agent.id, call.agents) ?: agent.id),
        Intent(this, NodeForegroundService::class.java).setAction(ACTION_TALK_START).putExtra(EXTRA_AGENT_ID, agent.id),
        requestCode = 20 + index,
      )
    }
  }

  private fun serviceAction(
    label: String,
    intent: Intent,
    requestCode: Int,
  ): NotificationCompat.Action {
    val pending =
      PendingIntent.getService(this, requestCode, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    return NotificationCompat.Action.Builder(0, label, pending).build()
  }

  private fun withRuntime(block: (NodeRuntime) -> Unit) {
    val app = application as NodeApp
    scope.launch {
      val runtime =
        observedRuntime ?: try {
          withContext(Dispatchers.Default) { if (app.nodeServiceStartAllowed) app.ensureBackgroundRuntime() else null }
        } catch (err: CancellationException) {
          throw err
        } catch (err: Throwable) {
          Log.e("OpenClawNodeService", "Call action could not reach the node runtime", err)
          null
        }
      runtime?.let(block)
    }
  }

  private var channelLocaleRevision: Long? = null

  private fun ensureChannelForLocaleRevision(localeRevision: Long) {
    if (channelLocaleRevision == localeRevision) return
    ensureChannel()
    channelLocaleRevision = localeRevision
  }

  override fun onStartCommand(
    intent: Intent?,
    flags: Int,
    startId: Int,
  ): Int {
    val app = application as NodeApp
    when (intent?.action) {
      ACTION_STOP -> {
        notificationJob?.cancel()
        app.updateNodeServiceIntent(allowStart = false) { stopSelfResult(startId) }
        return START_NOT_STICKY
      }

      ACTION_TALK_START -> {
        val agentId = intent.getStringExtra(EXTRA_AGENT_ID)
        if (agentId != null) withRuntime { it.callAgent(agentId) }
      }

      ACTION_TALK_END -> withRuntime { it.setTalkModeEnabled(false) }

      ACTION_TALK_MUTE -> withRuntime { it.setTalkMicrophoneMuted(!it.talkMicrophoneMuted.value) }

      SomarkCalls.ACTION_ANSWER -> withRuntime { SomarkCalls.answer(this) }

      SomarkCalls.ACTION_DECLINE -> SomarkCalls.hangUp()

      ai.openclaw.app.somark.SomarkUpdater.ACTION_INSTALL -> withRuntime { it.installSomarkUpdate() }

      ACTION_SET_VOICE_CAPTURE_MODE -> {
        voiceCaptureMode = intent.getStringExtra(EXTRA_VOICE_CAPTURE_MODE).toVoiceCaptureMode()
        startForegroundWithTypes(
          notification =
            buildNotification(
              title = nativeString("Somark"),
              text =
                if (voiceCaptureMode == VoiceCaptureMode.TalkMode) {
                  nativeString("Talk mode active")
                } else {
                  nativeString("Connected")
                },
              onCall = voiceCaptureMode == VoiceCaptureMode.TalkMode,
            ),
        )
      }
    }
    if (!app.nodeServiceStartAllowed) {
      // A STOP can lose stopSelfResult to a newer queued start. Let the newest
      // start id close the service instead of leaving a disconnected FGS alive.
      stopSelfResult(startId)
      return START_NOT_STICKY
    }
    // START_STICKY recreates the service in a fresh process and calls this with a null intent.
    observeRuntime(startId)
    // Keep running; connection is managed by NodeRuntime (auto-reconnect + manual).
    return START_STICKY
  }

  override fun onDestroy() {
    scope.cancel()
    observedRuntime?.setVoiceWakeBackgroundListeningAllowed(false)
    observedRuntime = null
    super.onDestroy()
  }

  override fun onBind(intent: Intent?) = null

  private fun ensureChannel() {
    val mgr = getSystemService(NotificationManager::class.java)
    // Somark (Jagan, Nov 27): Android needs this notification while the node runs, so it sits on a
    // minimum-importance channel: silent, collapsed in the shade, no status-bar icon. It replaces
    // the old low-importance "connection" channel, which Android would not let us quiet in place.
    mgr.deleteNotificationChannel(LEGACY_CHANNEL_ID)
    val channel =
      NotificationChannel(
        CHANNEL_ID,
        nativeString("Somark running"),
        NotificationManager.IMPORTANCE_MIN,
      ).apply {
        description = nativeString("Keeps Somark connected. Silent; expand it for call buttons.")
        setShowBadge(false)
        setSound(null, null)
        enableVibration(false)
      }
    mgr.createNotificationChannel(channel)
    // Somark (Jagan, Nov 28): calls get their own channel, so turning off "Somark running" hides the
    // always-on notice without losing the mute and hang-up buttons during a call.
    mgr.createNotificationChannel(
      NotificationChannel(
        CALL_CHANNEL_ID,
        nativeString("Somark calls"),
        NotificationManager.IMPORTANCE_LOW,
      ).apply {
        description = nativeString("Shown only during a Talk call, with mute and hang up.")
        setShowBadge(false)
        setSound(null, null)
        enableVibration(false)
      },
    )
  }

  private fun buildNotification(
    title: String,
    text: String,
    actions: List<NotificationCompat.Action> = emptyList(),
    onCall: Boolean = false,
  ): Notification {
    val launchPending = mainActivityPendingIntent(this, requestCode = 1)
    val visibleText = text + backgroundLocationNotificationSuffix(isBackgroundLocationActive())

    val stopIntent = Intent(this, NodeForegroundService::class.java).setAction(ACTION_STOP)
    val stopPending =
      PendingIntent.getService(
        this,
        2,
        stopIntent,
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )

    return NotificationCompat
      .Builder(this, if (onCall) CALL_CHANNEL_ID else CHANNEL_ID)
      .setSmallIcon(SomarkIcons.smallIcon(this))
      .setContentTitle(title)
      .setContentText(visibleText)
      .setContentIntent(launchPending)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setSilent(true)
      .setShowWhen(false)
      .setPriority(NotificationCompat.PRIORITY_MIN)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .apply { actions.forEach(::addAction) }
      .addAction(0, nativeString("Disconnect"), stopPending)
      .build()
  }

  private fun startForegroundWithTypes(notification: Notification) {
    val wakeRequested =
      observedRuntime?.let {
        (application as NodeApp).nodeServiceStartAllowed &&
          it.voiceWakeEnabled.value && it.voiceWakeAvailable.value && hasPermission(Manifest.permission.RECORD_AUDIO) &&
          (it.isForeground.value || wakeMicrophoneGranted)
      } == true
    val baseTypes =
      foregroundServiceTypes(
        voiceMode = voiceCaptureMode,
        backgroundLocationActive = isBackgroundLocationActive(),
      )
    // Somark: a call registered with Telecom keeps the service a phone call, which Android lets
    // run the microphone from the lock screen.
    val callTypes = if (SomarkCalls.line.value != null) ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL else 0
    val serviceTypes =
      (if (wakeRequested) baseTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else baseTypes) or callTypes
    var wakeGranted = wakeRequested
    try {
      // Refresh while-in-use eligibility even if a sticky service was created in the background.
      if (wakeRequested && !wakeMicrophoneGranted) start(this)
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, serviceTypes)
    } catch (err: RuntimeException) {
      if (serviceTypes == baseTypes) throw err
      // A sticky background restart cannot acquire while-in-use microphone permission.
      Log.w("OpenClawNodeService", "Wake microphone service type unavailable", err)
      ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, baseTypes)
      wakeGranted = false
    }
    wakeMicrophoneGranted = wakeGranted
    observedRuntime?.setVoiceWakeBackgroundListeningAllowed(wakeGranted)
  }

  private fun isBackgroundLocationActive(): Boolean {
    if (!SensitiveFeatureConfig.backgroundLocationEnabled) return false
    if ((application as NodeApp).prefs.locationMode.value != LocationMode.Always) return false
    val fineGranted = hasPermission(Manifest.permission.ACCESS_FINE_LOCATION)
    val coarseGranted = hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
    val backgroundGranted = hasPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
    return (fineGranted || coarseGranted) && backgroundGranted
  }

  companion object {
    private const val CHANNEL_ID = "somark.running"
    private const val CALL_CHANNEL_ID = "somark.call"
    private const val LEGACY_CHANNEL_ID = "connection"
    private const val NOTIFICATION_ID = 1

    private const val ACTION_STOP = "ai.openclaw.app.action.STOP"
    private const val ACTION_RESUME = "ai.openclaw.app.action.RESUME"
    private const val ACTION_SET_VOICE_CAPTURE_MODE = "ai.openclaw.app.action.SET_VOICE_CAPTURE_MODE"
    private const val EXTRA_VOICE_CAPTURE_MODE = "ai.openclaw.app.extra.VOICE_CAPTURE_MODE"
    private const val ACTION_TALK_START = "org.somark.app.action.TALK_START"
    private const val ACTION_TALK_END = "org.somark.app.action.TALK_END"
    private const val ACTION_TALK_MUTE = "org.somark.app.action.TALK_MUTE"
    private const val EXTRA_AGENT_ID = "org.somark.app.extra.AGENT_ID"

    fun start(context: Context) {
      if (!(context.applicationContext as NodeApp).nodeServiceStartAllowed) return
      context.startForegroundService(Intent(context, NodeForegroundService::class.java))
    }

    fun stop(context: Context) {
      (context.applicationContext as NodeApp).updateNodeServiceIntent(allowStart = false) {
        context.stopService(Intent(context, NodeForegroundService::class.java))
      }
    }

    internal fun resume(
      context: Context,
      startNow: Boolean,
    ): () -> Boolean =
      (context.applicationContext as NodeApp).updateNodeServiceIntent(allowStart = true) {
        if (startNow) {
          context.startForegroundService(Intent(context, NodeForegroundService::class.java).setAction(ACTION_RESUME))
        }
      }

    fun setVoiceCaptureMode(
      context: Context,
      mode: VoiceCaptureMode,
    ) {
      if (!(context.applicationContext as NodeApp).nodeServiceStartAllowed) return
      val intent =
        Intent(context, NodeForegroundService::class.java)
          .setAction(ACTION_SET_VOICE_CAPTURE_MODE)
          .putExtra(EXTRA_VOICE_CAPTURE_MODE, mode.name)
      if (mode == VoiceCaptureMode.TalkMode) {
        // Microphone foreground service type must be declared before Talk capture starts.
        ContextCompat.startForegroundService(context, intent)
      } else {
        context.startService(intent)
      }
    }
  }
}

internal fun foregroundServiceTypes(
  voiceMode: VoiceCaptureMode,
  backgroundLocationActive: Boolean,
): Int {
  var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
  if (voiceMode != VoiceCaptureMode.Off) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
  if (backgroundLocationActive) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
  return types
}

internal fun backgroundLocationNotificationSuffix(active: Boolean): String =
  if (active) {
    nativeString(" · Location: Always")
  } else {
    ""
  }

internal fun voiceNotificationSuffix(
  mode: VoiceCaptureMode,
  manualMicEnabled: Boolean,
  manualMicListening: Boolean,
  talkListening: Boolean,
  talkSpeaking: Boolean,
): String =
  when (mode) {
    VoiceCaptureMode.TalkMode -> {
      when {
        talkSpeaking -> nativeString(" · Talk: Speaking")
        talkListening -> nativeString(" · Talk: Listening")
        else -> nativeString(" · Talk: On")
      }
    }

    VoiceCaptureMode.ManualMic -> {
      when {
        !manualMicEnabled -> ""
        manualMicListening -> nativeString(" · Mic: Listening")
        else -> nativeString(" · Mic: Pending")
      }
    }

    VoiceCaptureMode.Off -> {
      ""
    }
  }

private fun String?.toVoiceCaptureMode(): VoiceCaptureMode =
  VoiceCaptureMode.entries.firstOrNull {
    it.name == this
  } ?: VoiceCaptureMode.Off

private data class VoiceNotificationBase(
  val connection: GatewayConnectionDisplay,
  val server: String?,
  val mode: VoiceCaptureMode,
)

private data class SomarkCallState(
  val agents: List<GatewayAgentSummary>,
  val talkAgentId: String?,
  val muted: Boolean,
)

private data class VoiceNotificationCapture(
  val micEnabled: Boolean,
  val micListening: Boolean,
  val talkListening: Boolean,
  val talkSpeaking: Boolean,
)

/** Re-emits stable runtime state when app-owned notification copy changes locale. */
internal data class LocaleAwareNotificationState<T>(
  val state: T,
  val localeRevision: Long,
)

internal fun <T> refreshNotificationOnLocaleChanges(
  states: Flow<T>,
  localeChanges: Flow<Long>,
): Flow<LocaleAwareNotificationState<T>> =
  combine(states, localeChanges) { state, localeRevision ->
    LocaleAwareNotificationState(state = state, localeRevision = localeRevision)
  }
