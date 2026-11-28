package ai.openclaw.app.somark

import ai.openclaw.app.GatewayAgentSummary
import android.content.Context
import androidx.core.content.edit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** An agent shown on the home-screen widget, in gateway order with the default agent first. */
internal data class SomarkFeedAgent(
  val id: String,
  val name: String,
  val emoji: String?,
  /** The phone's own chat with this agent, opened when the widget has no update to open. */
  val homeSessionKey: String?,
)

/** The latest assistant message in one session: one row of the widget. */
internal data class SomarkFeedEntry(
  val agentId: String,
  val sessionKey: String,
  val gatewayId: String,
  val title: String?,
  val text: String,
  val atMs: Long,
)

internal data class SomarkFeedState(
  val gatewayId: String?,
  val agents: List<SomarkFeedAgent>,
  val entries: List<SomarkFeedEntry>,
)

/** One agent's section of the widget: its recent updates, newest first. */
internal data class SomarkFeedSection(
  val agent: SomarkFeedAgent,
  val entries: List<SomarkFeedEntry>,
)

/**
 * The summary screen. Made from Solen's latest widget brief (a "widget-summary" session), split
 * into its Personal and Work parts; without a brief, each part is that agent's latest update.
 */
internal data class SomarkFeedSummary(
  val personal: String?,
  val work: String?,
  val atMs: Long?,
  val fromBrief: Boolean,
)

/**
 * Somark (Jagan, Nov 28): recent updates from each agent for the home-screen widget. The feed
 * keeps the latest assistant message of each session (seeded from sessions.list on connect, then
 * kept current from every finalized reply), at most [MAX_PER_AGENT] sessions per agent.
 */
internal object SomarkAgentFeed {
  const val MAX_PER_AGENT = 10
  private const val MAX_TEXT_CHARS = 280
  private const val MAX_SUMMARY_CHARS = 700
  private const val SUMMARY_SESSION_MARK = "widget-summary"
  private const val PREFS = "somark.agent_feed"
  private const val KEY_STATE = "state"

  // Jagan's scope rule (Nov 27): anything outside his work is kept out of every agent surface.
  private val outOfScopeTerms = listOf("revidd")
  private val silentReplies = setOf("HEARTBEAT_OK", "NO_REPLY", "NO_RESPONSE")
  private val markdownLink = Regex("\\[([^\\]]+)]\\([^)]*\\)")
  private val markdownMarks = Regex("(\\*\\*|__|`+|~~)")
  private val headingMarks = Regex("(?m)^\\s{0,3}#{1,6}\\s*")
  private val bulletMarks = Regex("(?m)^\\s*[-*•]\\s+")
  private val whitespace = Regex("\\s+")
  private val summaryLabel = Regex("(?<![\\p{L}])(Personal|Work):")
  private val idLike = Regex("^[0-9a-f]{8,}$", RegexOption.IGNORE_CASE)

  private val json = Json { ignoreUnknownKeys = true }
  private val lock = Any()

  // ---- Pure model (unit tested) ----

  /** Widget text for an assistant message, or null when it should not appear at all. */
  fun cleanText(raw: String?): String? {
    val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
    if (trimmed.uppercase() in silentReplies) return null
    val lowered = trimmed.lowercase()
    if (outOfScopeTerms.any { lowered.contains(it) }) return null
    val plain =
      trimmed
        .replace(markdownLink, "$1")
        .replace(headingMarks, "")
        .replace(bulletMarks, "• ")
        .replace(markdownMarks, "")
        .replace(whitespace, " ")
        .trim()
        .takeIf(String::isNotEmpty) ?: return null
    return if (plain.length <= MAX_TEXT_CHARS) plain else plain.take(MAX_TEXT_CHARS - 1).trimEnd() + "…"
  }

  /** True for the session Solen writes the widget brief into (shown as the summary, never as a row or a chat notification). */
  fun isSummarySession(sessionKey: String?): Boolean = sessionKey?.contains(SUMMARY_SESSION_MARK) == true

  /** Like [cleanText] but keeps one line per line, for the summary brief. */
  fun cleanSummary(raw: String?): String? {
    val lines =
      raw
        ?.lines()
        ?.mapNotNull { line -> cleanText(line) }
        ?.takeIf { it.isNotEmpty() } ?: return null
    val joined = lines.joinToString("\n")
    return if (joined.length <= MAX_SUMMARY_CHARS) joined else joined.take(MAX_SUMMARY_CHARS - 1).trimEnd() + "…"
  }

  /** A readable name for a session key when the gateway gave none: "notification-digest" → "Notification digest". */
  fun titleFromSessionKey(sessionKey: String): String? {
    val parts = sessionKey.split(':')
    if (parts.size < 3 || parts[0] != "agent") return null
    val rest = parts.drop(2).joinToString(":")
    if (rest == "main" || rest.startsWith("node-") || rest.startsWith("talk")) return null
    val last = rest.substringAfterLast(':').trim()
    if (last.isEmpty() || idLike.matches(last)) return null
    val words = last.replace('-', ' ').replace('_', ' ').replace(whitespace, " ").trim()
    return words.replaceFirstChar { it.uppercaseChar() }.takeIf(String::isNotEmpty)
  }

  /** Adds or replaces one session's latest message, keeping the newest [MAX_PER_AGENT] per agent. */
  fun merge(
    entries: List<SomarkFeedEntry>,
    incoming: SomarkFeedEntry,
  ): List<SomarkFeedEntry> {
    val existing = entries.firstOrNull { it.sessionKey == incoming.sessionKey && it.gatewayId == incoming.gatewayId }
    if (existing != null && existing.atMs > incoming.atMs) return entries
    val merged = incoming.copy(title = incoming.title ?: existing?.title)
    return trim(entries.filterNot { it === existing } + merged)
  }

  fun trim(entries: List<SomarkFeedEntry>): List<SomarkFeedEntry> =
    entries
      .sortedByDescending { it.atMs }
      // The summary brief never takes one of an agent's update slots.
      .groupBy { it.agentId to isSummarySession(it.sessionKey) }
      .values
      .flatMap { it.take(MAX_PER_AGENT) }
      .sortedByDescending { it.atMs }

  private fun shownEntries(state: SomarkFeedState): List<SomarkFeedEntry> =
    state.entries
      .filter { entry -> state.gatewayId == null || entry.gatewayId == state.gatewayId }
      .sortedByDescending { it.atMs }

  /** One section per agent, in widget order, without the summary brief. */
  fun sections(state: SomarkFeedState): List<SomarkFeedSection> {
    val shown = shownEntries(state).filterNot { isSummarySession(it.sessionKey) }
    return state.agents.map { agent -> SomarkFeedSection(agent, shown.filter { it.agentId == agent.id }) }
  }

  /**
   * The summary screen. Text after "Personal:" or "Work:" fills that part up to the next label;
   * text before the first label, or a brief without labels, fills Personal. The first
   * agent is the personal one (Solen, the default), the second the work one (Eramus).
   */
  fun summary(state: SomarkFeedState): SomarkFeedSummary {
    val brief = shownEntries(state).firstOrNull { isSummarySession(it.sessionKey) }
    if (brief != null) {
      // Labels can sit mid-line: the gateway's sessions.list preview joins the brief's lines.
      val labels = summaryLabel.findAll(brief.text).toList()
      val parts = mapOf("personal" to mutableListOf<String>(), "work" to mutableListOf<String>())
      val lead = brief.text.substring(0, labels.firstOrNull()?.range?.first ?: brief.text.length)
      parts.getValue("personal").add(lead)
      labels.forEachIndexed { i, label ->
        val end = labels.getOrNull(i + 1)?.range?.first ?: brief.text.length
        parts.getValue(label.groupValues[1].lowercase()).add(brief.text.substring(label.range.last + 1, end))
      }
      fun joined(key: String) =
        parts
          .getValue(key)
          .flatMap { it.lines() }
          .map { it.trim().removePrefix("•").trim() }
          .filter(String::isNotEmpty)
          .joinToString(" ")
          .takeIf(String::isNotEmpty)
      return SomarkFeedSummary(personal = joined("personal"), work = joined("work"), atMs = brief.atMs, fromBrief = true)
    }
    val sections = sections(state)
    val personal = sections.getOrNull(0)?.entries?.firstOrNull()
    val work = sections.getOrNull(1)?.entries?.firstOrNull()
    return SomarkFeedSummary(
      personal = personal?.text,
      work = work?.text,
      atMs = listOfNotNull(personal?.atMs, work?.atMs).maxOrNull(),
      fromBrief = false,
    )
  }

  /** Agents in the order the widget shows them: the gateway's default agent first, then roster order. */
  fun orderAgents(
    agents: List<GatewayAgentSummary>,
    defaultAgentId: String?,
    homeSessionKey: (String) -> String?,
  ): List<SomarkFeedAgent> =
    agents
      .filter { it.id.isNotBlank() && it.kind != "system" }
      .distinctBy { it.id }
      .sortedBy { if (it.id == defaultAgentId) 0 else 1 }
      .take(MAX_AGENTS)
      .map { agent ->
        SomarkFeedAgent(
          id = agent.id,
          name = somarkAgentLabel(agent.id, agents) ?: agent.id,
          emoji = agent.emoji?.trim()?.takeIf(String::isNotEmpty),
          homeSessionKey = homeSessionKey(agent.id),
        )
      }

  /** Rows of a sessions.list response that carry an assistant message, as feed entries. */
  fun entriesFromSessionsList(
    root: JsonObject,
    gatewayId: String,
    agentId: String,
  ): List<SomarkFeedEntry> {
    val rows = root["sessions"] as? JsonArray ?: return emptyList()
    return rows.mapNotNull { element ->
      val row = element as? JsonObject ?: return@mapNotNull null
      val key = row.string("key") ?: return@mapNotNull null
      val rowAgent = row.string("agentId") ?: somarkAgentIdFromSessionKey(key) ?: agentId
      if (rowAgent != agentId) return@mapNotNull null
      if (row.bool("isBackground") == true && row.bool("isMain") != true) return@mapNotNull null
      val assistant = row["lastAssistantMessage"] as? JsonObject ?: return@mapNotNull null
      val raw = assistant.string("text")
      val text = (if (isSummarySession(key)) cleanSummary(raw) else cleanText(raw)) ?: return@mapNotNull null
      val atMs = assistant.number("timestamp") ?: row.number("updatedAt") ?: return@mapNotNull null
      SomarkFeedEntry(
        agentId = agentId,
        sessionKey = key,
        gatewayId = gatewayId,
        title =
          (row.string("label") ?: row.string("displayName") ?: row.string("derivedTitle"))
            ?.takeIf { !it.startsWith("OpenClaw App") }
            ?: titleFromSessionKey(key),
        text = text,
        atMs = atMs,
      )
    }
  }

  fun encode(state: SomarkFeedState): String =
    buildJsonObject {
      state.gatewayId?.let { put("gatewayId", it) }
      put(
        "agents",
        buildJsonArray {
          state.agents.forEach { agent ->
            add(
              buildJsonObject {
                put("id", agent.id)
                put("name", agent.name)
                agent.emoji?.let { put("emoji", it) }
                agent.homeSessionKey?.let { put("home", it) }
              },
            )
          }
        },
      )
      put(
        "entries",
        buildJsonArray {
          state.entries.forEach { entry ->
            add(
              buildJsonObject {
                put("agentId", entry.agentId)
                put("sessionKey", entry.sessionKey)
                put("gatewayId", entry.gatewayId)
                entry.title?.let { put("title", it) }
                put("text", entry.text)
                put("at", entry.atMs)
              },
            )
          }
        },
      )
    }.toString()

  fun decode(raw: String?): SomarkFeedState {
    val empty = SomarkFeedState(gatewayId = null, agents = emptyList(), entries = emptyList())
    val root = raw?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() } ?: return empty
    val agents =
      (root["agents"] as? JsonArray).orEmpty().mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        SomarkFeedAgent(
          id = obj.string("id") ?: return@mapNotNull null,
          name = obj.string("name") ?: return@mapNotNull null,
          emoji = obj.string("emoji"),
          homeSessionKey = obj.string("home"),
        )
      }
    val entries =
      (root["entries"] as? JsonArray).orEmpty().mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        SomarkFeedEntry(
          agentId = obj.string("agentId") ?: return@mapNotNull null,
          sessionKey = obj.string("sessionKey") ?: return@mapNotNull null,
          gatewayId = obj.string("gatewayId") ?: return@mapNotNull null,
          title = obj.string("title"),
          text = obj.string("text") ?: return@mapNotNull null,
          atMs = obj.number("at") ?: return@mapNotNull null,
        )
      }
    return SomarkFeedState(gatewayId = root.string("gatewayId"), agents = agents, entries = entries)
  }

  // ---- Store ----

  fun state(context: Context): SomarkFeedState =
    synchronized(lock) { decode(prefs(context).getString(KEY_STATE, null)) }

  /** Records the roster after agents.list. Returns true when the widget needs redrawing. */
  fun updateAgents(
    context: Context,
    gatewayId: String,
    agents: List<SomarkFeedAgent>,
  ): Boolean =
    mutate(context) { state -> state.copy(gatewayId = gatewayId, agents = agents) }

  /** Records one finalized assistant reply. */
  fun record(
    context: Context,
    gatewayId: String?,
    agentId: String,
    sessionKey: String,
    text: String,
    atMs: Long = System.currentTimeMillis(),
  ) {
    val gateway = gatewayId?.takeIf(String::isNotBlank) ?: return
    val clean = (if (isSummarySession(sessionKey)) cleanSummary(text) else cleanText(text)) ?: return
    val entry =
      SomarkFeedEntry(
        agentId = agentId,
        sessionKey = sessionKey,
        gatewayId = gateway,
        title = titleFromSessionKey(sessionKey),
        text = clean,
        atMs = atMs,
      )
    if (mutate(context) { state -> state.copy(entries = merge(state.entries, entry)) }) {
      SomarkAgentWidget.refresh(context)
    }
  }

  /** Merges a sessions.list seed for one agent. */
  fun seed(
    context: Context,
    seeded: List<SomarkFeedEntry>,
  ) {
    if (seeded.isEmpty()) return
    if (mutate(context) { state -> state.copy(entries = seeded.fold(state.entries, ::merge)) }) {
      SomarkAgentWidget.refresh(context)
    }
  }

  private fun mutate(
    context: Context,
    change: (SomarkFeedState) -> SomarkFeedState,
  ): Boolean =
    synchronized(lock) {
      val store = prefs(context)
      val before = store.getString(KEY_STATE, null)
      val after = encode(change(decode(before)))
      if (after == before) return@synchronized false
      store.edit { putString(KEY_STATE, after) }
      true
    }

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private const val MAX_AGENTS = 4

  private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)

  private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull()

  private fun JsonObject.number(key: String): Long? {
    val primitive = this[key] as? JsonPrimitive ?: return null
    if (primitive.isString) return null
    return primitive.longOrNull ?: primitive.doubleOrNull?.toLong()
  }
}
