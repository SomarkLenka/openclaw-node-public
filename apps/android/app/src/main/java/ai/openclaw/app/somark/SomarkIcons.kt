package ai.openclaw.app.somark

import ai.openclaw.app.R
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.annotation.DrawableRes
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** A launcher icon: one `activity-alias` of MainActivity in the manifest. */
data class SomarkLauncherIcon(
  val id: String,
  val alias: String,
  @param:DrawableRes val preview: Int,
)

/** A status-bar (notification small) icon: white on transparent, 24 dp. */
data class SomarkStatusIcon(
  val id: String,
  @param:DrawableRes val res: Int,
)

/**
 * An event's icons. Raising the event shows them until it is cleared or [ttlSeconds] pass. With
 * several events up, the highest [priority] wins (the latest raised on a tie), for each of the
 * launcher and status icons separately.
 */
data class SomarkIconRule(
  val event: String,
  val launcher: String?,
  val status: String?,
  val priority: Int,
  val ttlSeconds: Long?,
)

data class SomarkIconState(
  val launcherChoice: String,
  val statusChoice: String,
  val rules: List<SomarkIconRule>,
  /** Raised events: name to (raised at, expires at or 0), both epoch millis. */
  val active: Map<String, Pair<Long, Long>>,
  val launcher: String,
  val status: String,
  /** The launcher icon Android shows now; differs from [launcher] while Somark is on screen. */
  val appliedLauncher: String?,
) {
  @get:DrawableRes val statusRes: Int get() = SomarkIcons.statusIcon(status).res
}

/**
 * Somark: which icon the launcher and the status bar show.
 *
 * Jagan picks the everyday icons in Settings › Appearance. Events (raised in the app with [raise],
 * or by Solen with `somark.icons.event`) swap them for a while, following rules Solen sets with
 * `somark.icons.rules.set`. Jagan's own choice is not settable from the gateway.
 *
 * The launcher icon is swapped by enabling one `activity-alias` and disabling the rest. Android
 * and One UI Home may drop the icon from the home screen and re-add it (sometimes at the end of a
 * page) on a swap, and disabling the alias of a running task can close it, so launcher swaps are
 * held until no Somark screen is visible.
 */
object SomarkIcons {
  const val GET_COMMAND = "somark.icons.get"
  const val RULES_SET_COMMAND = "somark.icons.rules.set"
  const val EVENT_COMMAND = "somark.icons.event"

  const val DEFAULT_LAUNCHER = "glacier"
  const val DEFAULT_STATUS = "reactor"

  private const val ALIAS_PACKAGE = "ai.openclaw.app.launcher."
  val launcherIcons: List<SomarkLauncherIcon> =
    listOf(
      SomarkLauncherIcon("glacier", "${ALIAS_PACKAGE}Glacier", R.mipmap.somark_icon_glacier),
      SomarkLauncherIcon("ceramic", "${ALIAS_PACKAGE}Ceramic", R.mipmap.somark_icon_ceramic),
      SomarkLauncherIcon("glacier_alloy", "${ALIAS_PACKAGE}GlacierAlloy", R.mipmap.somark_icon_glacier_alloy),
      SomarkLauncherIcon("glacier_radiant", "${ALIAS_PACKAGE}GlacierRadiant", R.mipmap.somark_icon_glacier_radiant),
      SomarkLauncherIcon("ceramic_alloy", "${ALIAS_PACKAGE}CeramicAlloy", R.mipmap.somark_icon_ceramic_alloy),
      SomarkLauncherIcon("ceramic_radiant", "${ALIAS_PACKAGE}CeramicRadiant", R.mipmap.somark_icon_ceramic_radiant),
      SomarkLauncherIcon("champagne_alloy", "${ALIAS_PACKAGE}ChampagneAlloy", R.mipmap.somark_icon_champagne_alloy),
      SomarkLauncherIcon("champagne_radiant", "${ALIAS_PACKAGE}ChampagneRadiant", R.mipmap.somark_icon_champagne_radiant),
      SomarkLauncherIcon("classic", "${ALIAS_PACKAGE}Classic", R.mipmap.ic_launcher),
    )
  val statusIcons: List<SomarkStatusIcon> =
    listOf(
      SomarkStatusIcon("reactor", R.drawable.somark_status_reactor),
      SomarkStatusIcon("core", R.drawable.somark_status_core),
    )

  private const val PREFS = "somark.icons"
  private const val PREF_LAUNCHER = "launcher"
  private const val PREF_STATUS = "status"
  private const val PREF_RULES = "rules"
  private const val PREF_ACTIVE = "active"
  private const val PREF_APPLIED = "applied_launcher"
  private const val MAX_RULES = 32
  private const val MAX_TTL_SECONDS = 7L * 24 * 3600
  private val EVENT_PATTERN = Regex("^[a-z0-9][a-z0-9_.:-]{0,63}$")
  private val json = Json { ignoreUnknownKeys = true }
  private val main = Handler(Looper.getMainLooper())

  private val _state = MutableStateFlow<SomarkIconState?>(null)
  private var appContext: Context? = null
  @Volatile private var startedActivities = 0

  /** Test hook: the wall clock used for event expiry. */
  internal var clock: () -> Long = System::currentTimeMillis
  private val expiryCheck = Runnable { appContext?.let(::refresh) }

  fun label(icon: SomarkLauncherIcon): String =
    when (icon.id) {
      "glacier" -> nativeString("Glacier")
      "ceramic" -> nativeString("Ceramic")
      "glacier_alloy" -> nativeString("Glacier Alloy")
      "glacier_radiant" -> nativeString("Glacier Radiant")
      "ceramic_alloy" -> nativeString("Ceramic Alloy")
      "ceramic_radiant" -> nativeString("Ceramic Radiant")
      "champagne_alloy" -> nativeString("Champagne Alloy")
      "champagne_radiant" -> nativeString("Champagne Radiant")
      "classic" -> nativeString("OpenClaw classic")
      else -> icon.id
    }

  fun label(icon: SomarkStatusIcon): String =
    when (icon.id) {
      "reactor" -> nativeString("Reactor")
      "core" -> nativeString("Reactor core")
      else -> icon.id
    }

  fun launcherIcon(id: String?): SomarkLauncherIcon = launcherIcons.firstOrNull { it.id == id } ?: launcherIcons.first { it.id == DEFAULT_LAUNCHER }

  fun statusIcon(id: String?): SomarkStatusIcon = statusIcons.firstOrNull { it.id == id } ?: statusIcons.first { it.id == DEFAULT_STATUS }

  /** Called once from [ai.openclaw.app.NodeApp.onCreate]: tracks visibility and reconciles the launcher alias. */
  fun install(app: Application) {
    appContext = app.applicationContext
    app.registerActivityLifecycleCallbacks(
      object : Application.ActivityLifecycleCallbacks {
        override fun onActivityStarted(activity: Activity) {
          startedActivities++
        }

        override fun onActivityStopped(activity: Activity) {
          startedActivities = (startedActivities - 1).coerceAtLeast(0)
          if (startedActivities == 0 && !activity.isChangingConfigurations) applyLauncher(app)
        }

        override fun onActivityCreated(
          activity: Activity,
          savedInstanceState: Bundle?,
        ) = Unit

        override fun onActivityResumed(activity: Activity) = Unit

        override fun onActivityPaused(activity: Activity) = Unit

        override fun onActivitySaveInstanceState(
          activity: Activity,
          outState: Bundle,
        ) = Unit

        override fun onActivityDestroyed(activity: Activity) = Unit
      },
    )
    refresh(app)
  }

  fun state(context: Context): StateFlow<SomarkIconState?> {
    if (_state.value == null) refresh(context)
    return _state.asStateFlow()
  }

  /** The status-bar icon to use for a notification posted now. */
  @DrawableRes
  fun smallIcon(context: Context): Int = (_state.value ?: refresh(context)).statusRes

  /** Jagan's everyday launcher icon (Settings only). */
  fun chooseLauncher(
    context: Context,
    id: String,
  ) {
    prefs(context).edit { putString(PREF_LAUNCHER, launcherIcon(id).id) }
    refresh(context)
  }

  /** Jagan's everyday status-bar icon (Settings only). */
  fun chooseStatus(
    context: Context,
    id: String,
  ) {
    prefs(context).edit { putString(PREF_STATUS, statusIcon(id).id) }
    refresh(context)
  }

  /**
   * Raises [event]. Without a rule for it nothing changes (and false is returned), so app code can
   * raise events before any rule exists. [ttlSeconds] overrides the rule's own.
   */
  fun raise(
    context: Context,
    event: String,
    ttlSeconds: Long? = null,
  ): Boolean {
    val rule = rules(context).firstOrNull { it.event == event } ?: return false
    val now = clock()
    val ttl = (ttlSeconds ?: rule.ttlSeconds)?.coerceIn(1, MAX_TTL_SECONDS)
    val active = active(context) + (event to (now to (ttl?.let { now + it * 1000 } ?: 0L)))
    synchronized(this) { prefs(context).edit { putString(PREF_ACTIVE, activeJson(active).toString()) } }
    refresh(context)
    return true
  }

  fun clear(
    context: Context,
    event: String,
  ) {
    val active = active(context)
    if (event !in active) return
    synchronized(this) { prefs(context).edit { putString(PREF_ACTIVE, activeJson(active - event).toString()) } }
    refresh(context)
  }

  fun handleGet(context: Context): GatewaySession.InvokeResult {
    val state = refresh(context)
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put(
          "launcher",
          buildJsonObject {
            put("choice", state.launcherChoice)
            put("showing", state.launcher)
            state.appliedLauncher?.let { put("applied", it) }
            put("options", buildJsonArray { launcherIcons.forEach { add(JsonPrimitive(it.id)) } })
          },
        )
        put(
          "status",
          buildJsonObject {
            put("choice", state.statusChoice)
            put("showing", state.status)
            put("options", buildJsonArray { statusIcons.forEach { add(JsonPrimitive(it.id)) } })
          },
        )
        put("rules", JsonArray(state.rules.map(::ruleJson)))
        put(
          "active",
          buildJsonArray {
            state.active.forEach { (event, times) ->
              add(
                buildJsonObject {
                  put("event", event)
                  put("raisedAt", times.first)
                  if (times.second > 0) put("expiresAt", times.second)
                },
              )
            }
          },
        )
      }.toString(),
    )
  }

  /**
   * `{rules: [{event, launcher?, status?, priority?, ttlSeconds?}], remove?: [event]}`. A rule
   * replaces any rule for the same event. Removing a rule also clears its event.
   */
  fun handleRulesSet(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {rules, remove?}")
    val remove = (params["remove"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase() }.orEmpty().toSet()
    val updates = mutableListOf<SomarkIconRule>()
    for (element in (params["rules"] as? JsonArray).orEmpty()) {
      val rule = (element as? JsonObject)?.let(::ruleFrom) ?: return nodeInvokeError("INVALID_REQUEST", "each rule needs a valid event (a-z, 0-9, . _ : -)")
      if (rule.launcher != null && launcherIcons.none { it.id == rule.launcher }) return nodeInvokeError("INVALID_REQUEST", "unknown launcher icon: ${rule.launcher}")
      if (rule.status != null && statusIcons.none { it.id == rule.status }) return nodeInvokeError("INVALID_REQUEST", "unknown status icon: ${rule.status}")
      if (rule.launcher == null && rule.status == null) return nodeInvokeError("INVALID_REQUEST", "rule ${rule.event} sets no icon")
      updates += rule
    }
    val updatedEvents = updates.map { it.event }.toSet()
    val rules = rules(context).filterNot { it.event in remove || it.event in updatedEvents } + updates
    if (rules.size > MAX_RULES) return nodeInvokeError("INVALID_REQUEST", "at most $MAX_RULES rules")
    synchronized(this) {
      prefs(context).edit {
        putString(PREF_RULES, JsonArray(rules.map(::ruleJson)).toString())
        putString(PREF_ACTIVE, activeJson(active(context) - remove).toString())
      }
    }
    return handleGet(context)
  }

  /** `{event, active?: true, ttlSeconds?}`: raises (or with active false, clears) an event. */
  fun handleEvent(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {event, active?, ttlSeconds?}")
    val event = (params["event"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
    if (event == null || !EVENT_PATTERN.matches(event)) return nodeInvokeError("INVALID_REQUEST", "event must be 1-64 of a-z, 0-9, . _ : -")
    if ((params["active"] as? JsonPrimitive)?.booleanOrNull == false) {
      clear(context, event)
    } else if (!raise(context, event, (params["ttlSeconds"] as? JsonPrimitive)?.longOrNull)) {
      return nodeInvokeError("INVALID_REQUEST", "no icon rule for event $event; add one with $RULES_SET_COMMAND")
    }
    return handleGet(context)
  }

  /** Recomputes what to show, applies the launcher alias when nothing is on screen, and re-arms expiry. */
  private fun refresh(context: Context): SomarkIconState {
    val now = clock()
    val rules = rules(context)
    val stored = active(context)
    val active = stored.filter { (event, times) -> (times.second == 0L || times.second > now) && rules.any { it.event == event } }
    if (active.size != stored.size) synchronized(this) { prefs(context).edit { putString(PREF_ACTIVE, activeJson(active).toString()) } }
    val prefs = prefs(context)
    val launcherChoice = launcherIcon(prefs.getString(PREF_LAUNCHER, null)).id
    val statusChoice = statusIcon(prefs.getString(PREF_STATUS, null)).id
    val winning =
      active.entries
        .mapNotNull { (event, times) -> rules.firstOrNull { it.event == event }?.let { it to times.first } }
        .sortedWith(compareByDescending<Pair<SomarkIconRule, Long>> { it.first.priority }.thenByDescending { it.second })
        .map { it.first }
    val state =
      SomarkIconState(
        launcherChoice = launcherChoice,
        statusChoice = statusChoice,
        rules = rules,
        active = active,
        launcher = winning.firstNotNullOfOrNull { it.launcher } ?: launcherChoice,
        status = winning.firstNotNullOfOrNull { it.status } ?: statusChoice,
        appliedLauncher = prefs.getString(PREF_APPLIED, null),
      )
    _state.value = state
    main.removeCallbacks(expiryCheck)
    active.values
      .map { it.second }
      .filter { it > 0 }
      .minOrNull()
      ?.let { main.postDelayed(expiryCheck, (it - now).coerceAtLeast(1000)) }
    if (startedActivities == 0) main.post { applyLauncher(context.applicationContext) }
    return state
  }

  /** Enables the wanted alias before disabling the others, so a launcher entry always exists. */
  private fun applyLauncher(context: Context) {
    val state = _state.value ?: return
    if (startedActivities > 0) return
    val target = launcherIcon(state.launcher)
    val pm = context.packageManager
    val component = { icon: SomarkLauncherIcon -> ComponentName(context.packageName, icon.alias) }
    val current = { icon: SomarkLauncherIcon -> runCatching { pm.getComponentEnabledSetting(component(icon)) }.getOrNull() }
    val wantOn = current(target) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED
    val othersOn = launcherIcons.filter { it != target && current(it) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED }
    if (!wantOn && othersOn.isEmpty() && state.appliedLauncher == target.id) return
    runCatching {
      pm.setComponentEnabledSetting(component(target), PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
      othersOn.forEach {
        pm.setComponentEnabledSetting(component(it), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
      }
      prefs(context).edit { putString(PREF_APPLIED, target.id) }
      _state.value = state.copy(appliedLauncher = target.id)
    }
  }

  private fun rules(context: Context): List<SomarkIconRule> =
    runCatching {
      prefs(context).getString(PREF_RULES, null)?.let { raw ->
        (json.parseToJsonElement(raw) as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(::ruleFrom) }
      }
    }.getOrNull().orEmpty()

  private fun active(context: Context): Map<String, Pair<Long, Long>> =
    runCatching {
      prefs(context).getString(PREF_ACTIVE, null)?.let { raw ->
        (json.parseToJsonElement(raw) as? JsonObject)?.mapNotNull { (event, value) ->
          val times = value as? JsonArray ?: return@mapNotNull null
          val raisedAt = (times.getOrNull(0) as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
          val expiresAt = (times.getOrNull(1) as? JsonPrimitive)?.longOrNull ?: 0L
          event to (raisedAt to expiresAt)
        }?.toMap()
      }
    }.getOrNull().orEmpty()

  private fun activeJson(active: Map<String, Pair<Long, Long>>): JsonObject =
    JsonObject(active.mapValues { (_, times) -> JsonArray(listOf(JsonPrimitive(times.first), JsonPrimitive(times.second))) })

  private fun ruleFrom(element: JsonObject): SomarkIconRule? {
    val string = { key: String -> (element[key] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.ifEmpty { null } }
    val event = string("event")?.takeIf(EVENT_PATTERN::matches) ?: return null
    return SomarkIconRule(
      event = event,
      launcher = string("launcher"),
      status = string("status"),
      priority = (element["priority"] as? JsonPrimitive)?.intOrNull ?: 0,
      ttlSeconds = (element["ttlSeconds"] as? JsonPrimitive)?.longOrNull?.coerceIn(1, MAX_TTL_SECONDS),
    )
  }

  private fun ruleJson(rule: SomarkIconRule): JsonObject =
    buildJsonObject {
      put("event", rule.event)
      rule.launcher?.let { put("launcher", it) }
      rule.status?.let { put("status", it) }
      put("priority", rule.priority)
      rule.ttlSeconds?.let { put("ttlSeconds", it) }
    }

  /** Test hook. */
  internal fun resetForTest(context: Context) {
    clock = System::currentTimeMillis
    prefs(context).edit { clear() }
    _state.value = null
    startedActivities = 0
  }

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
