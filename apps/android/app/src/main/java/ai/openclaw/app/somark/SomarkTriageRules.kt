package ai.openclaw.app.somark

import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.node.nodeInvokeError
import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

/**
 * Somark: Solen's notification triage rules, cached on the phone so known promos are dismissed
 * the moment they arrive instead of after the gateway round trip.
 *
 * The rules come from Solen's controller (notification-rules.json, version 1) through the
 * `somark.notifications.rules.set` command. [fastPathDecision] mirrors the controller's
 * fastPathDecision plus its safeToDismiss gate. Values the export does not carry (protected
 * Android categories, SMS apps, ad words, the learned threshold) are copied from the controller.
 * Anything unclear means "keep": the phone only ever dismisses what Solen would dismiss.
 */
class SomarkTriageRules private constructor(
  val version: Int,
  val updatedAt: String?,
  private val protectedPackages: Regex,
  private val systemPackages: Regex,
  private val hardProtected: Regex,
  private val softFinance: Regex,
  private val marketingChannel: Regex,
  private val learnedPromoSources: Map<String, Int>,
) {
  val learnedSourceCount: Int get() = learnedPromoSources.size

  /** The notification fields the decision reads. */
  data class Candidate(
    val packageName: String,
    val channelId: String?,
    val category: String?,
    val title: String?,
    val text: String?,
    val subText: String?,
    val isClearable: Boolean,
    val isOngoing: Boolean,
  )

  /**
   * True when the phone must never touch this notification: the controller's safeToDismiss gate
   * (not clearable, ongoing, protected or system app, protected Android category, hard-protected
   * text) plus blocked apps and SMS with no text.
   */
  fun isProtected(candidate: Candidate): Boolean {
    if (!candidate.isClearable || candidate.isOngoing) return true
    if (SomarkAppDenylist.isDenied(candidate.packageName)) return true
    val packageName = candidate.packageName.trim().lowercase()
    if (packageName.isEmpty()) return true
    if (protectedPackages.containsMatchIn(packageName)) return true
    if (systemPackages.containsMatchIn(packageName)) return true
    val category = candidate.category.orEmpty().trim().lowercase()
    val smsApp = SMS_PACKAGES.containsMatchIn(packageName)
    if (category in PROTECTED_ANDROID_CATEGORIES && !(smsApp && category == "msg")) return true
    val visible = visibleText(candidate)
    if (smsApp && visible.isEmpty()) return true
    return hardProtected.containsMatchIn(visible)
  }

  /** Returns the rule that dismisses this notification, or null to leave it for Solen. */
  fun fastPathDecision(candidate: Candidate): String? {
    if (isProtected(candidate)) return null
    val visible = visibleText(candidate)
    if (visible.isEmpty()) {
      return if (marketingChannel.containsMatchIn(candidate.channelId.orEmpty())) RULE_MARKETING_PUSH else null
    }
    val learned = learnedPromoSources[sourceKey(candidate.packageName, candidate.channelId)] ?: return null
    if (learned < LEARNED_PROMO_THRESHOLD) return null
    if (softFinance.containsMatchIn(visible) && !AD_WORDS.containsMatchIn(visible)) return null
    return RULE_KNOWN_PROMO_SOURCE
  }

  private fun visibleText(candidate: Candidate): String =
    listOfNotNull(candidate.title, candidate.text, candidate.subText).filter { it.isNotBlank() }.joinToString(" ").trim()

  companion object {
    const val RULE_MARKETING_PUSH = "marketing push"
    const val RULE_KNOWN_PROMO_SOURCE = "known promo source"
    private const val LEARNED_PROMO_THRESHOLD = 3
    private val PROTECTED_ANDROID_CATEGORIES = setOf("call", "msg", "alarm", "reminder", "event", "service", "progress", "email")
    private val SMS_PACKAGES =
      Regex("^(com\\.google\\.android\\.apps\\.messaging|com\\.samsung\\.android\\.messaging|com\\.android\\.mms|org\\.telegram\\.messenger|org\\.telegram\\.messenger\\.web)$")
    private val AD_WORDS = Regex("\\b(offer|cashback|discount|sale|deal|win|prize|reward|coupon|% off|free)\\b", RegexOption.IGNORE_CASE)

    private fun sourceKey(
      packageName: String,
      channelId: String?,
    ): String = "${packageName.trim().take(160)}|${channelId.orEmpty().trim().take(120)}"

    /** Parses the controller's export. Returns null for anything malformed, so nothing is dismissed. */
    fun parse(rules: JsonObject): SomarkTriageRules? =
      runCatching {
        val version = rules["version"]?.jsonPrimitive?.intOrNull
        if (version != 1) return null
        fun pattern(
          key: String,
          ignoreCase: Boolean,
        ): Regex {
          val source = rules[key]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: error("missing $key")
          return if (ignoreCase) Regex(source, RegexOption.IGNORE_CASE) else Regex(source)
        }
        val learned =
          rules["learnedPromoSources"]
            ?.jsonArray
            ?.mapNotNull { element ->
              val source = element.jsonObject
              val packageName = source["packageName"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
              val channelId = source["channelId"]?.jsonPrimitive?.contentOrNull
              val verdicts = source["promoVerdicts"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
              sourceKey(packageName, channelId) to verdicts
            }?.toMap()
            .orEmpty()
        SomarkTriageRules(
          version = version,
          updatedAt = rules["updatedAt"]?.jsonPrimitive?.contentOrNull,
          // The controller tests lower-cased package names without flags, and text/channel patterns with /i.
          protectedPackages = pattern("protectedPackagesPattern", ignoreCase = false),
          systemPackages = pattern("systemPackagesPattern", ignoreCase = false),
          hardProtected = pattern("hardProtectedPattern", ignoreCase = true),
          softFinance = pattern("softFinancePattern", ignoreCase = true),
          marketingChannel = pattern("marketingChannelPattern", ignoreCase = true),
          learnedPromoSources = learned,
        )
      }.getOrNull()
  }
}

/** Holds the current rules, persisted in app-private storage so they survive restarts. */
object SomarkTriageRulesStore {
  const val SET_COMMAND = "somark.notifications.rules.set"
  const val GET_COMMAND = "somark.notifications.rules.get"
  private const val FILE_NAME = "somark-triage-rules.json"
  private val json = Json { ignoreUnknownKeys = true }

  @Volatile
  private var rules: SomarkTriageRules? = null

  @Volatile
  private var interestRulesActive = true

  @Volatile
  private var loaded = false

  /** Rules for the fast path, or null while it must stay off (none received, or interest rules active). */
  fun activeRules(context: Context): SomarkTriageRules? {
    ensureLoaded(context)
    return rules.takeUnless { interestRulesActive }
  }

  /** The last rules Solen sent, whatever the interest rules say. The gate uses them for protection only. */
  fun loadedRules(context: Context): SomarkTriageRules? {
    ensureLoaded(context)
    return rules
  }

  /**
   * `somark.notifications.rules.set` with `{rules: <notification-rules.json>, interestRulesActive: bool}`.
   * Solen's controller sends it whenever the export or the interest rules change. Without an
   * explicit `interestRulesActive: false` the fast path stays off, as on the server.
   */
  fun handleSet(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return nodeInvokeError("INVALID_REQUEST", "expected {rules, interestRulesActive}")
    val rulesObject = params["rules"] as? JsonObject ?: return nodeInvokeError("INVALID_REQUEST", "rules must be the notification-rules.json object")
    val parsed = SomarkTriageRules.parse(rulesObject) ?: return nodeInvokeError("INVALID_RULES", "rules are not a valid version 1 export")
    val interests = (params["interestRulesActive"] as? JsonPrimitive)?.booleanOrNull ?: true
    val stored =
      buildJsonObject {
        put("rules", rulesObject)
        put("interestRulesActive", interests)
      }
    synchronized(this) {
      file(context).writeText(stored.toString())
      rules = parsed
      interestRulesActive = interests
      loaded = true
    }
    return GatewaySession.InvokeResult.ok(statusJson().toString())
  }

  fun handleGet(context: Context): GatewaySession.InvokeResult {
    ensureLoaded(context)
    return GatewaySession.InvokeResult.ok(statusJson().toString())
  }

  private fun statusJson(): JsonObject =
    buildJsonObject {
      val current = rules
      put("loaded", current != null)
      current?.updatedAt?.let { put("updatedAt", it) }
      put("learnedPromoSources", current?.learnedSourceCount ?: 0)
      put("interestRulesActive", interestRulesActive)
      put("fastPathActive", current != null && !interestRulesActive)
    }

  private fun ensureLoaded(context: Context) {
    if (loaded) return
    synchronized(this) {
      if (loaded) return
      val stored =
        runCatching {
          file(context).takeIf(File::exists)?.readText()?.let { json.parseToJsonElement(it).jsonObject }
        }.getOrNull()
      rules = (stored?.get("rules") as? JsonObject)?.let(SomarkTriageRules::parse)
      interestRulesActive = (stored?.get("interestRulesActive") as? JsonPrimitive)?.booleanOrNull ?: true
      loaded = true
    }
  }

  /** Test hook: forget the in-memory copy so the next call reloads from disk. */
  internal fun resetForTest() {
    synchronized(this) {
      rules = null
      interestRulesActive = true
      loaded = false
    }
  }

  private fun file(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)
}
