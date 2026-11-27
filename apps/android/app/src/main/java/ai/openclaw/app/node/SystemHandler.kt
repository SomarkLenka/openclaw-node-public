package ai.openclaw.app.node

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.mainActivityPendingIntent
import ai.openclaw.app.somark.SomarkAlertLevel
import ai.openclaw.app.somark.SomarkNotificationStyle
import ai.openclaw.app.somark.SomarkNotificationStyles
import ai.openclaw.app.somark.SomarkSolenCleanup
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

private const val NOTIFICATION_CHANNEL_BASE_ID = "openclaw.system.notify"
private const val NOTIFICATION_CONTENT_REQUEST_CODE = 3

internal data class SystemNotifyRequest(
  val title: String,
  val body: String,
  val sound: String?,
  val priority: String?,
  // Somark: a notification style id (important, digest, delivery, update, or a custom one).
  val style: String? = null,
)

/** Notification posting seam used by production Android and unit tests. */
internal interface SystemNotificationPoster {
  fun post(request: SystemNotifyRequest)
}

private class AndroidSystemNotificationPoster(
  private val appContext: Context,
) : SystemNotificationPoster {
  /** Posts through a priority-specific channel so Android's immutable channel importance is respected. */
  override fun post(request: SystemNotifyRequest) {
    // Android lint must see the platform check before notify().
    if (
      Build.VERSION.SDK_INT >= 33 &&
      ContextCompat.checkSelfPermission(appContext, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) {
      throw SecurityException("notifications permission missing")
    }
    if (!NotificationManagerCompat.from(appContext).areNotificationsEnabled()) {
      throw SecurityException("notifications disabled")
    }
    // Somark: every push goes through a Somark style, so its sound is one Jagan tuned. A push
    // without a style takes the one its priority maps to instead of Android's default sound.
    val named = SomarkNotificationStyles.style(appContext, request.style)
    val style = named ?: SomarkNotificationStyles.style(appContext, somarkStyleForPriority(request.priority))
    val notification =
      when {
        style == null -> buildSystemNotification(appContext, ensureChannel(request.priority), request)
        !SomarkNotificationStyles.canPost(appContext, style) -> throw SecurityException("notification channel disabled")
        named != null -> buildStyledSystemNotification(appContext, style, request)
        // Unstyled: OpenClaw's own layout, on the sound and alert level of the mapped style.
        else -> buildSystemNotification(appContext, SomarkNotificationStyles.ensureChannel(appContext, style), request)
      }
    // Somark: a new Solen push clears the older ones it supersedes (Important stays).
    SomarkSolenCleanup.beforePost(appContext, style?.id)
    NotificationManagerCompat.from(appContext).notify((System.currentTimeMillis() and 0x7FFFFFFF).toInt(), notification)
  }

  private fun ensureChannel(priority: String?): String {
    val normalizedPriority = priority.orEmpty().trim().lowercase()
    // Android channel importance is immutable after creation, so priority maps
    // to stable channel ids instead of mutating one shared channel.
    val (suffix, importance, name) =
      when (normalizedPriority) {
        "passive" -> {
          Triple("passive", NotificationManager.IMPORTANCE_LOW, nativeString("OpenClaw Passive"))
        }

        "timesensitive" -> {
          Triple(
            "timesensitive",
            NotificationManager.IMPORTANCE_HIGH,
            nativeString("OpenClaw Time Sensitive"),
          )
        }

        else -> {
          Triple("active", NotificationManager.IMPORTANCE_DEFAULT, nativeString("OpenClaw Active"))
        }
      }
    val channelId = "$NOTIFICATION_CHANNEL_BASE_ID.$suffix"
    val manager = appContext.getSystemService(NotificationManager::class.java)
    val existing = manager.getNotificationChannel(channelId)
    // notify() silently drops blocked channels; report the user's existing choice before posting.
    if (existing?.importance == NotificationManager.IMPORTANCE_NONE) {
      throw SecurityException("notification channel disabled")
    }
    if (existing == null) {
      manager.createNotificationChannel(NotificationChannel(channelId, name, importance))
    }
    return channelId
  }
}

/** The Somark style for a push that names only an OpenClaw priority. */
internal fun somarkStyleForPriority(priority: String?): String =
  when (priority.orEmpty().trim().lowercase()) {
    "timesensitive" -> SomarkNotificationStyles.IMPORTANT
    "passive" -> SomarkNotificationStyles.APPROVED
    else -> SomarkNotificationStyles.UPDATE
  }

private fun isSilentSound(sound: String?): Boolean {
  val normalized = sound?.trim()?.lowercase() ?: return false
  return normalized in setOf("none", "silent", "off", "false", "0")
}

internal fun buildSystemNotification(
  appContext: Context,
  channelId: String,
  request: SystemNotifyRequest,
): Notification =
  NotificationCompat
    .Builder(appContext, channelId)
    .setSmallIcon(ai.openclaw.app.somark.SomarkIcons.smallIcon(appContext))
    .setContentTitle(request.title)
    .setContentText(request.body)
    .setStyle(NotificationCompat.BigTextStyle().bigText(request.body))
    .setContentIntent(mainActivityPendingIntent(appContext, NOTIFICATION_CONTENT_REQUEST_CODE))
    .setAutoCancel(true)
    .setOnlyAlertOnce(true)
    .setSilent(isSilentSound(request.sound))
    .build()

/** Somark: posts in a user-tuned style. Sound, vibration and alert level come from the style's channel. */
internal fun buildStyledSystemNotification(
  appContext: Context,
  style: SomarkNotificationStyle,
  request: SystemNotifyRequest,
): Notification {
  val builder =
    NotificationCompat
      .Builder(appContext, SomarkNotificationStyles.ensureChannel(appContext, style))
      .setSmallIcon(ai.openclaw.app.somark.SomarkIcons.smallIcon(appContext))
      .setContentTitle(request.title)
      .setContentText(request.body.lineSequence().firstOrNull { it.isNotBlank() } ?: request.body)
      .setContentIntent(mainActivityPendingIntent(appContext, NOTIFICATION_CONTENT_REQUEST_CODE))
      .setAutoCancel(true)
      .setOnlyAlertOnce(true)
      .setSilent(isSilentSound(request.sound))
  SomarkNotificationStyles.applyLayout(builder, style, request.body)
  if (style.alert == SomarkAlertLevel.Urgent) builder.setPriority(NotificationCompat.PRIORITY_HIGH)
  return builder.build()
}

class SystemHandler internal constructor(
  private val poster: SystemNotificationPoster,
) {
  constructor(appContext: Context) : this(poster = AndroidSystemNotificationPoster(appContext))

  fun handleSystemNotify(paramsJson: String?): GatewaySession.InvokeResult {
    val params =
      parseNotifyRequest(paramsJson)
        ?: return nodeInvokeError("INVALID_REQUEST", "expected JSON object with title/body")
    if (params.title.isEmpty() && params.body.isEmpty()) {
      return nodeInvokeError("INVALID_REQUEST", "empty notification")
    }
    return try {
      poster.post(params)
      GatewaySession.InvokeResult.ok(null)
    } catch (_: SecurityException) {
      nodeInvokeError("NOT_AUTHORIZED", "enable OpenClaw notifications and the selected priority in Android Settings")
    } catch (err: Throwable) {
      GatewaySession.InvokeResult.error(
        code = "UNAVAILABLE",
        message = "NOTIFICATION_FAILED: ${err.message ?: "notification post failed"}",
      )
    }
  }

  private fun parseNotifyRequest(paramsJson: String?): SystemNotifyRequest? {
    val params = parseJsonParamsObject(paramsJson) ?: return null
    // title/body are required by the gateway contract; optional fields only
    // influence Android channel/silence behavior.
    return SystemNotifyRequest(
      title = parseJsonString(params, "title")?.trim() ?: return null,
      body = parseJsonString(params, "body")?.trim() ?: return null,
      sound = parseJsonString(params, "sound")?.trim()?.ifEmpty { null },
      priority = parseJsonString(params, "priority")?.trim()?.ifEmpty { null },
      style = parseJsonString(params, "style")?.trim()?.ifEmpty { null },
    )
  }
}
