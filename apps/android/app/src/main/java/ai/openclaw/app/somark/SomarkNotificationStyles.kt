package ai.openclaw.app.somark

import ai.openclaw.app.R
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationChannelGroup
import android.app.NotificationManager
import android.content.ContentResolver
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** How loudly a style interrupts. Android fixes this per channel. */
enum class SomarkAlertLevel(
  val id: String,
  val importance: Int,
) {
  Silent("silent", NotificationManager.IMPORTANCE_LOW),
  Normal("normal", NotificationManager.IMPORTANCE_DEFAULT),
  Urgent("urgent", NotificationManager.IMPORTANCE_HIGH),
}

enum class SomarkVibration(
  val id: String,
  val pattern: LongArray?,
) {
  Default("default", null),
  None("none", null),
  Short("short", longArrayOf(0, 120)),
  Long("long", longArrayOf(0, 260, 120, 260, 120, 420)),
}

/** How the text is laid out in the shade. */
enum class SomarkStyleLayout(
  val id: String,
) {
  /** Full text, expandable (Android opens the top notification expanded). */
  Expanded("expanded"),

  /** One row per line of the body, for digests and lists. */
  List("list"),

  /** A single line. */
  Compact("compact"),
}

data class SomarkNotificationStyle(
  val id: String,
  val name: String?,
  val alert: SomarkAlertLevel,
  val sound: String,
  val vibration: SomarkVibration,
  val layout: SomarkStyleLayout,
) {
  val isBuiltIn: Boolean get() = id in SomarkNotificationStyles.BUILT_IN_IDS
}

/**
 * Somark: per-type looks and sounds for the notifications OpenClaw posts on this phone.
 *
 * Solen picks a style per notification (`system.notify` with `style`, and the gate's verdicts);
 * Jagan tunes each style in Settings › Notifications, or Solen changes them with
 * `somark.notifications.styles.set`. Sound, vibration and alert level live on an Android
 * channel per style, so a change replaces that style's channel.
 */
object SomarkNotificationStyles {
  const val GET_COMMAND = "somark.notifications.styles.get"
  const val SET_COMMAND = "somark.notifications.styles.set"

  const val IMPORTANT = "important"
  const val DIGEST = "digest"
  const val DELIVERY = "delivery"
  const val UPDATE = "update"
  const val APPROVED = "approved"

  /** Somark (Jagan, Nov 28): Solen and Eramus chat replies. Never the phone default sound. */
  const val CHAT = "chat"
  val BUILT_IN_IDS = listOf(IMPORTANT, DIGEST, DELIVERY, UPDATE, APPROVED, CHAT)

  const val SOUND_DEFAULT = "default"
  const val SOUND_NONE = "none"
  const val SOUND_CHIME = "somark:chime"
  const val SOUND_PULSE = "somark:pulse"
  const val SOUND_SOFT = "somark:soft"
  private val BUNDLED_SOUNDS = mapOf(SOUND_CHIME to R.raw.somark_chime, SOUND_PULSE to R.raw.somark_pulse, SOUND_SOFT to R.raw.somark_soft)

  private const val PREFS = "somark.notification_styles"
  private const val PREF_STYLES = "styles"
  private const val CHANNEL_PREFIX = "somark.style."
  private const val CHANNEL_GROUP = "somark.styles"
  private const val MAX_STYLES = 24
  private const val MAX_LIST_LINES = 10
  private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")
  private val json = Json { ignoreUnknownKeys = true }

  private val _styles = MutableStateFlow<List<SomarkNotificationStyle>>(emptyList())

  @Volatile private var loaded = false

  fun defaults(): List<SomarkNotificationStyle> =
    listOf(
      SomarkNotificationStyle(IMPORTANT, null, SomarkAlertLevel.Urgent, SOUND_CHIME, SomarkVibration.Long, SomarkStyleLayout.Expanded),
      SomarkNotificationStyle(DIGEST, null, SomarkAlertLevel.Normal, SOUND_SOFT, SomarkVibration.Short, SomarkStyleLayout.Expanded),
      SomarkNotificationStyle(DELIVERY, null, SomarkAlertLevel.Normal, SOUND_PULSE, SomarkVibration.Short, SomarkStyleLayout.Compact),
      SomarkNotificationStyle(UPDATE, null, SomarkAlertLevel.Normal, SOUND_SOFT, SomarkVibration.Short, SomarkStyleLayout.Compact),
      // Notifications the gate approved as ordinary: the original already alerted once.
      SomarkNotificationStyle(APPROVED, null, SomarkAlertLevel.Silent, SOUND_NONE, SomarkVibration.None, SomarkStyleLayout.Compact),
      SomarkNotificationStyle(CHAT, null, SomarkAlertLevel.Normal, SOUND_SOFT, SomarkVibration.Short, SomarkStyleLayout.Expanded),
    )

  fun styles(context: Context): StateFlow<List<SomarkNotificationStyle>> {
    ensureLoaded(context)
    return _styles.asStateFlow()
  }

  fun style(
    context: Context,
    id: String?,
  ): SomarkNotificationStyle? {
    val key = id?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
    ensureLoaded(context)
    return _styles.value.firstOrNull { it.id == key }
  }

  fun displayName(style: SomarkNotificationStyle): String =
    style.name?.takeIf { it.isNotBlank() }
      ?: when (style.id) {
        IMPORTANT -> nativeString("Important")
        DIGEST -> nativeString("Digest")
        DELIVERY -> nativeString("Delivery")
        UPDATE -> nativeString("Update")
        APPROVED -> nativeString("Approved by Solen")
        CHAT -> nativeString("Chat replies")
        else -> style.id
      }

  fun soundLabel(
    context: Context,
    sound: String,
  ): String =
    when (sound) {
      SOUND_DEFAULT -> nativeString("Phone default")
      SOUND_NONE -> nativeString("No sound")
      SOUND_CHIME -> nativeString("Somark chime")
      SOUND_PULSE -> nativeString("Somark pulse")
      SOUND_SOFT -> nativeString("Somark soft")
      else ->
        runCatching { RingtoneManager.getRingtone(context, Uri.parse(sound))?.getTitle(context) }.getOrNull()
          ?: nativeString("Custom sound")
    }

  /** Saves a style (new or changed) and replaces its channel. */
  fun save(
    context: Context,
    style: SomarkNotificationStyle,
  ) {
    ensureLoaded(context)
    synchronized(this) {
      val current = _styles.value
      val updated =
        if (current.any { it.id == style.id }) {
          current.map { if (it.id == style.id) style else it }
        } else {
          current + style
        }
      persist(context, updated)
    }
    runCatching { ensureChannel(context, style) }
  }

  /** Puts a built-in style back to its defaults, or removes a custom one. */
  fun reset(
    context: Context,
    id: String,
  ) {
    ensureLoaded(context)
    synchronized(this) {
      val default = defaults().firstOrNull { it.id == id }
      val updated =
        if (default != null) {
          _styles.value.map { if (it.id == id) default else it }
        } else {
          _styles.value.filterNot { it.id == id }
        }
      persist(context, updated)
    }
    val manager = context.getSystemService(NotificationManager::class.java) ?: return
    style(context, id)?.let { runCatching { ensureChannel(context, it) } } ?: deleteStaleChannels(manager, id, keep = null)
  }

  /** The channel for this style, created (and older versions removed) as needed. */
  fun ensureChannel(
    context: Context,
    style: SomarkNotificationStyle,
  ): String {
    val manager = context.getSystemService(NotificationManager::class.java) ?: error("no notification manager")
    val channelId = channelId(style)
    if (manager.getNotificationChannelGroup(CHANNEL_GROUP) == null) {
      manager.createNotificationChannelGroup(NotificationChannelGroup(CHANNEL_GROUP, nativeString("Somark")))
    }
    if (manager.getNotificationChannel(channelId) == null) {
      val channel =
        NotificationChannel(channelId, displayName(style), style.alert.importance).apply {
          group = CHANNEL_GROUP
          setShowBadge(style.alert != SomarkAlertLevel.Silent)
          when (style.sound) {
            SOUND_NONE -> setSound(null, null)
            SOUND_DEFAULT -> Unit
            else -> soundUri(context, style.sound)?.let { setSound(it, NOTIFICATION_AUDIO) }
          }
          when (style.vibration) {
            SomarkVibration.None -> enableVibration(false)
            SomarkVibration.Default -> enableVibration(true)
            else -> {
              enableVibration(true)
              vibrationPattern = style.vibration.pattern
            }
          }
        }
      manager.createNotificationChannel(channel)
    }
    deleteStaleChannels(manager, style.id, keep = channelId)
    return channelId
  }

  /** True when Android will show notifications in this style (app and channel not blocked). */
  fun canPost(
    context: Context,
    style: SomarkNotificationStyle,
  ): Boolean =
    runCatching {
      val manager = context.getSystemService(NotificationManager::class.java) ?: return false
      if (!manager.areNotificationsEnabled()) return false
      val channel = manager.getNotificationChannel(ensureChannel(context, style)) ?: return false
      channel.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

  fun applyLayout(
    builder: NotificationCompat.Builder,
    style: SomarkNotificationStyle,
    text: CharSequence?,
  ) {
    if (text.isNullOrBlank()) return
    when (style.layout) {
      SomarkStyleLayout.Expanded -> builder.setStyle(NotificationCompat.BigTextStyle().bigText(text))
      SomarkStyleLayout.List -> {
        val inbox = NotificationCompat.InboxStyle()
        listLines(text).forEach { inbox.addLine(it) }
        builder.setStyle(inbox)
      }
      SomarkStyleLayout.Compact -> builder.setStyle(null)
    }
  }

  fun applyLayout(
    builder: Notification.Builder,
    style: SomarkNotificationStyle,
    text: CharSequence?,
  ) {
    if (text.isNullOrBlank()) return
    when (style.layout) {
      SomarkStyleLayout.Expanded -> builder.setStyle(Notification.BigTextStyle().bigText(text))
      SomarkStyleLayout.List -> {
        val inbox = Notification.InboxStyle()
        listLines(text).forEach { inbox.addLine(it) }
        builder.setStyle(inbox)
      }
      SomarkStyleLayout.Compact -> builder.setStyle(null)
    }
  }

  /** Posts a sample in this style so it can be heard and seen. */
  fun postTest(
    context: Context,
    style: SomarkNotificationStyle,
  ): Boolean =
    runCatching {
      val manager = context.getSystemService(NotificationManager::class.java) ?: return false
      if (!canPost(context, style)) return false
      val text =
        when (style.layout) {
          SomarkStyleLayout.List -> nativeString("WhatsApp: 2 messages from family\nZomato: order on the way, ETA 12 min\nCalendar: dentist at 6 PM")
          else -> nativeString("This is how OpenClaw notifications in this style look and sound.")
        }
      val builder =
        NotificationCompat
          .Builder(context, ensureChannel(context, style))
          .setSmallIcon(SomarkIcons.smallIcon(context))
          .setContentTitle(displayName(style))
          .setContentText(text.lineSequence().first())
          .setAutoCancel(true)
      applyLayout(builder, style, text)
      manager.notify("somark-style-test", style.id.hashCode(), builder.build())
      true
    }.getOrDefault(false)

  fun handleGet(context: Context): GatewaySession.InvokeResult {
    ensureLoaded(context)
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put("styles", JsonArray(_styles.value.map(::toJson)))
        put(
          "sounds",
          buildJsonArray {
            listOf(SOUND_DEFAULT, SOUND_NONE, SOUND_CHIME, SOUND_PULSE, SOUND_SOFT).forEach { add(JsonPrimitive(it)) }
          },
        )
      }.toString(),
    )
  }

  /**
   * `{styles: [{id, name?, alert?, sound?, vibration?, layout?}], reset?: [id]}`. Fields left
   * out keep their current value (or the default for a new style). `reset` restores a built-in
   * style or deletes a custom one.
   */
  fun handleSet(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {styles, reset?}")
    ensureLoaded(context)
    val resets = (params["reset"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }.orEmpty()
    val updates = mutableListOf<SomarkNotificationStyle>()
    for (element in (params["styles"] as? JsonArray).orEmpty()) {
      val update = element as? JsonObject ?: return nodeInvokeError("INVALID_REQUEST", "each style must be an object")
      val id = update.string("id")?.lowercase()
      if (id == null || !ID_PATTERN.matches(id)) return nodeInvokeError("INVALID_REQUEST", "style id must be 1-32 of a-z, 0-9, _ or -")
      val base = style(context, id) ?: SomarkNotificationStyle(id, null, SomarkAlertLevel.Normal, SOUND_DEFAULT, SomarkVibration.Default, SomarkStyleLayout.Expanded)
      val merged =
        base.copy(
          name = if (update.containsKey("name")) update.string("name")?.take(40) else base.name,
          alert = update.string("alert")?.let { v -> SomarkAlertLevel.entries.firstOrNull { it.id == v } ?: return invalid("alert", v) } ?: base.alert,
          vibration =
            update.string("vibration")?.let { v -> SomarkVibration.entries.firstOrNull { it.id == v } ?: return invalid("vibration", v) }
              ?: base.vibration,
          layout = update.string("layout")?.let { v -> SomarkStyleLayout.entries.firstOrNull { it.id == v } ?: return invalid("layout", v) } ?: base.layout,
          sound = update.string("sound")?.let { v -> if (isValidSound(v)) v else return invalid("sound", v) } ?: base.sound,
        )
      updates += merged
    }
    val newIds = updates.map { it.id }.filter { id -> _styles.value.none { it.id == id } }.distinct()
    if (_styles.value.size + newIds.size > MAX_STYLES) return nodeInvokeError("INVALID_REQUEST", "at most $MAX_STYLES styles")
    resets.forEach { reset(context, it) }
    updates.forEach { save(context, it) }
    return handleGet(context)
  }

  /** Test hook: forget the in-memory copy so the next call reloads from storage. */
  internal fun reloadForTest() {
    synchronized(this) { loaded = false }
  }

  /** Test hook. */
  internal fun resetForTest(context: Context) {
    synchronized(this) {
      prefs(context).edit { clear() }
      loaded = false
      _styles.value = emptyList()
    }
  }

  internal fun channelId(style: SomarkNotificationStyle): String {
    val fingerprint = "${style.alert.id}|${style.sound}|${style.vibration.id}".hashCode().toUInt().toString(16)
    return "$CHANNEL_PREFIX${style.id}.$fingerprint"
  }

  private val NOTIFICATION_AUDIO: AudioAttributes =
    AudioAttributes
      .Builder()
      .setUsage(AudioAttributes.USAGE_NOTIFICATION)
      .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
      .build()

  private fun soundUri(
    context: Context,
    sound: String,
  ): Uri? {
    BUNDLED_SOUNDS[sound]?.let { res ->
      return Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/$res")
    }
    return runCatching { Uri.parse(sound) }.getOrNull()
  }

  private fun isValidSound(sound: String): Boolean =
    sound == SOUND_DEFAULT ||
      sound == SOUND_NONE ||
      sound in BUNDLED_SOUNDS ||
      sound.startsWith("content://") ||
      sound.startsWith("android.resource://")

  private fun invalid(
    field: String,
    value: String,
  ): GatewaySession.InvokeResult = nodeInvokeError("INVALID_REQUEST", "unknown $field: $value")

  private fun listLines(text: CharSequence): List<CharSequence> =
    text
      .split('\n')
      .map { it.trim() }
      .filter { it.isNotEmpty() }
      .take(MAX_LIST_LINES)

  private fun deleteStaleChannels(
    manager: NotificationManager,
    styleId: String,
    keep: String?,
  ) {
    val prefix = "$CHANNEL_PREFIX$styleId."
    manager.notificationChannels
      .orEmpty()
      .filter { it.id.startsWith(prefix) && it.id != keep }
      .forEach { runCatching { manager.deleteNotificationChannel(it.id) } }
  }

  private fun toJson(style: SomarkNotificationStyle): JsonObject =
    buildJsonObject {
      put("id", style.id)
      style.name?.let { put("name", it) }
      put("alert", style.alert.id)
      put("sound", style.sound)
      put("vibration", style.vibration.id)
      put("layout", style.layout.id)
      put("builtIn", style.isBuiltIn)
    }

  private fun fromJson(element: JsonObject): SomarkNotificationStyle? {
    val id = element.string("id")?.takeIf(ID_PATTERN::matches) ?: return null
    return SomarkNotificationStyle(
      id = id,
      name = element.string("name"),
      alert = SomarkAlertLevel.entries.firstOrNull { it.id == element.string("alert") } ?: return null,
      sound = element.string("sound")?.takeIf(::isValidSound) ?: return null,
      vibration = SomarkVibration.entries.firstOrNull { it.id == element.string("vibration") } ?: return null,
      layout = SomarkStyleLayout.entries.firstOrNull { it.id == element.string("layout") } ?: return null,
    )
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.ifEmpty { null }

  private fun persist(
    context: Context,
    styles: List<SomarkNotificationStyle>,
  ) {
    prefs(context).edit { putString(PREF_STYLES, JsonArray(styles.map(::toJson)).toString()) }
    _styles.value = styles
  }

  private fun ensureLoaded(context: Context) {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      val stored =
        runCatching {
          prefs(context).getString(PREF_STYLES, null)?.let { raw ->
            (json.parseToJsonElement(raw) as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::fromJson) }
          }
        }.getOrNull().orEmpty()
      val storedById = stored.associateBy { it.id }
      val builtIns = defaults().map { storedById[it.id] ?: it }
      _styles.value = builtIns + stored.filter { it.id !in BUILT_IN_IDS }
      loaded = true
    }
  }

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
