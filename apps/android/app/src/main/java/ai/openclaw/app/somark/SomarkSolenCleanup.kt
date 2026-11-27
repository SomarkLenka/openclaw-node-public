package ai.openclaw.app.somark

import android.app.NotificationManager
import android.content.Context

/**
 * Somark: keeps Solen's own notifications from piling up. Before Solen posts a new one, the older
 * ones it supersedes are cleared:
 * - Important stays until you open or swipe it.
 * - A delivery update clears the previous delivery update.
 * - Digests, updates and other routine pushes are cleared by any newer Solen push.
 * - Notifications Solen let through quietly (Approved reposts) are cleared by the next digest,
 *   which already lists them.
 */
internal object SomarkSolenCleanup {
  private const val STYLE_CHANNEL_PREFIX = "somark.style."
  private const val LEGACY_CHANNEL_PREFIX = "openclaw.system.notify."
  private const val LEGACY_URGENT = "legacy:timesensitive"
  internal const val ORIGINAL_KEY_EXTRA = "somark.originalKey"

  /** One of Somark's active notifications, as far as cleanup cares. */
  internal data class Active(
    val tag: String?,
    val id: Int,
    val channelId: String?,
    val isRepost: Boolean,
  )

  /** Returns the notifications to clear when Solen posts a new push in [newStyleId]. */
  internal fun superseded(
    active: List<Active>,
    newStyleId: String?,
  ): List<Active> {
    val incoming = newStyleId?.trim()?.lowercase()
    return active.filter { notification ->
      val style = styleOf(notification.channelId) ?: return@filter false
      if (notification.isRepost) {
        style == SomarkNotificationStyles.APPROVED && incoming == SomarkNotificationStyles.DIGEST
      } else {
        when (style) {
          SomarkNotificationStyles.IMPORTANT, LEGACY_URGENT -> false
          SomarkNotificationStyles.DELIVERY -> incoming == SomarkNotificationStyles.DELIVERY
          else -> true
        }
      }
    }
  }

  /** Clears what the new push supersedes. Never throws: cleanup must not block Solen's alert. */
  fun beforePost(
    context: Context,
    newStyleId: String?,
  ): Int =
    runCatching {
      val manager = context.getSystemService(NotificationManager::class.java) ?: return 0
      val active =
        manager.activeNotifications.map { sbn ->
          Active(
            tag = sbn.tag,
            id = sbn.id,
            channelId = sbn.notification.channelId,
            isRepost = sbn.notification.extras?.containsKey(ORIGINAL_KEY_EXTRA) == true,
          )
        }
      val stale = superseded(active, newStyleId)
      stale.forEach { manager.cancel(it.tag, it.id) }
      stale.size
    }.getOrDefault(0)

  /** Style id from a Somark style channel, or a legacy id for OpenClaw's plain system.notify channels. */
  internal fun styleOf(channelId: String?): String? {
    val channel = channelId ?: return null
    return when {
      channel.startsWith(STYLE_CHANNEL_PREFIX) ->
        channel.removePrefix(STYLE_CHANNEL_PREFIX).substringBeforeLast('.', missingDelimiterValue = "").ifEmpty { null }
      channel.startsWith(LEGACY_CHANNEL_PREFIX) -> "legacy:" + channel.removePrefix(LEGACY_CHANNEL_PREFIX)
      else -> null
    }
  }
}
