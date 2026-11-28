package ai.openclaw.app.somark

import ai.openclaw.app.GatewayAgentSummary
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SomarkAgentFeedTest {
  private fun entry(
    agent: String,
    session: String,
    at: Long,
    text: String = "update $at",
    title: String? = null,
  ) = SomarkFeedEntry(agentId = agent, sessionKey = session, gatewayId = "gw", title = title, text = text, atMs = at)

  @Test
  fun `clean text drops heartbeats, out-of-scope work and markdown`() {
    assertNull(SomarkAgentFeed.cleanText("HEARTBEAT_OK"))
    assertNull(SomarkAgentFeed.cleanText("  "))
    assertNull(SomarkAgentFeed.cleanText("Revidd standup moved to 4pm"))
    assertEquals(
      "Digest • Zepto order out for delivery (see app)",
      SomarkAgentFeed.cleanText("## Digest\n- **Zepto** order out for delivery ([see app](https://x.test))"),
    )
    assertEquals(280, SomarkAgentFeed.cleanText("a".repeat(400))!!.length)
  }

  @Test
  fun `session titles come from the key only when readable`() {
    assertEquals("Notification digest", SomarkAgentFeed.titleFromSessionKey("agent:solen:notification-digest"))
    assertNull(SomarkAgentFeed.titleFromSessionKey("agent:solen:main"))
    assertNull(SomarkAgentFeed.titleFromSessionKey("agent:solen:node-eafd0dafd4a1"))
    assertNull(SomarkAgentFeed.titleFromSessionKey("agent:main:dashboard:0f3a9b2c11d4"))
  }

  @Test
  fun `merge keeps the newest message per session and keeps an earlier title`() {
    val seeded = listOf(entry("solen", "agent:solen:notification-digest", 100, title = "Digest"))
    val merged = SomarkAgentFeed.merge(seeded, entry("solen", "agent:solen:notification-digest", 200))
    assertEquals(1, merged.size)
    assertEquals(200, merged.single().atMs)
    assertEquals("Digest", merged.single().title)
    assertEquals(merged, SomarkAgentFeed.merge(merged, entry("solen", "agent:solen:notification-digest", 150)))
  }

  @Test
  fun `each agent keeps at most its own share`() {
    var entries = emptyList<SomarkFeedEntry>()
    repeat(10) { i -> entries = SomarkAgentFeed.merge(entries, entry("solen", "agent:solen:s$i", i.toLong())) }
    entries = SomarkAgentFeed.merge(entries, entry("main", "agent:main:x", 1))
    assertEquals(SomarkAgentFeed.MAX_PER_AGENT, entries.count { it.agentId == "solen" })
    assertEquals(1, entries.count { it.agentId == "main" })
  }

  private val agents = listOf(SomarkFeedAgent("solen", "Solen", null, null), SomarkFeedAgent("main", "Eramus", null, null))

  @Test
  fun `sections are one per agent, newest first, without the brief or other gateways`() {
    val state =
      SomarkFeedState(
        gatewayId = "gw",
        agents = agents,
        entries =
          listOf(
            entry("solen", "agent:solen:a", 10),
            entry("main", "agent:main:b", 30),
            entry("solen", "agent:solen:c", 20),
            entry("solen", "agent:solen:widget-summary", 50),
            entry("solen", "agent:solen:d", 40).copy(gatewayId = "other-gateway"),
          ),
      )
    val sections = SomarkAgentFeed.sections(state)
    assertEquals(listOf("solen", "main"), sections.map { it.agent.id })
    assertEquals(listOf(20L, 10L), sections[0].entries.map { it.atMs })
    assertEquals(listOf(30L), sections[1].entries.map { it.atMs })
  }

  @Test
  fun `the summary reads Personal and Work lines from the brief`() {
    val brief =
      SomarkAgentFeed.cleanSummary(
        "**Personal:** Zepto arrives in 8 minutes.\nDentist at 6 pm.\nWork: Steelkraft deploy waits for your OK.\nRevidd standup moved",
      )!!
    val state =
      SomarkFeedState(
        gatewayId = "gw",
        agents = agents,
        entries = listOf(entry("solen", "agent:solen:widget-summary", 50, text = brief), entry("main", "agent:main:b", 60)),
      )
    val summary = SomarkAgentFeed.summary(state)
    assertEquals("Zepto arrives in 8 minutes. Dentist at 6 pm.", summary.personal)
    assertEquals("Steelkraft deploy waits for your OK.", summary.work)
    assertEquals(50L, summary.atMs)
    assertEquals(true, summary.fromBrief)
  }

  @Test
  fun `the summary splits a brief whose lines the gateway joined`() {
    val state =
      SomarkFeedState(
        gatewayId = "gw",
        agents = agents,
        entries =
          listOf(
            entry(
              "solen",
              "agent:solen:widget-summary",
              50,
              text = "Personal: Zepto delivery is arriving; work: the lock code is unchanged. Work: Nothing new.",
            ),
          ),
      )
    val summary = SomarkAgentFeed.summary(state)
    assertEquals("Zepto delivery is arriving; work: the lock code is unchanged.", summary.personal)
    assertEquals("Nothing new.", summary.work)
  }

  @Test
  fun `without a brief the summary falls back to each agent's latest update`() {
    val state =
      SomarkFeedState(
        gatewayId = "gw",
        agents = agents,
        entries = listOf(entry("solen", "agent:solen:a", 10), entry("main", "agent:main:b", 30), entry("main", "agent:main:c", 20)),
      )
    val summary = SomarkAgentFeed.summary(state)
    assertEquals("update 10", summary.personal)
    assertEquals("update 30", summary.work)
    assertEquals(30L, summary.atMs)
    assertEquals(false, summary.fromBrief)
  }

  @Test
  fun `the brief never takes an agent's update slot`() {
    var entries = emptyList<SomarkFeedEntry>()
    repeat(SomarkAgentFeed.MAX_PER_AGENT) { i -> entries = SomarkAgentFeed.merge(entries, entry("solen", "agent:solen:s$i", i.toLong() + 10)) }
    entries = SomarkAgentFeed.merge(entries, entry("solen", "agent:solen:widget-summary", 1))
    assertEquals(SomarkAgentFeed.MAX_PER_AGENT + 1, entries.size)
  }

  @Test
  fun `chat routing sends named agents and work to Eramus, the rest to Solen`() {
    assertEquals("solen" to null, SomarkAgentRouter.route("remind me to call mum", agents)!!.let { it.agent.id to it.matched })
    assertEquals("main" to "Steelkraft", SomarkAgentRouter.route("is the steelkraft deploy done?", agents)!!.let { it.agent.id to it.matched })
    assertEquals("main" to "OC Agents", SomarkAgentRouter.route("OC agents status", agents)!!.let { it.agent.id to it.matched })
    assertEquals("solen" to "Solen", SomarkAgentRouter.route("Solen, what about the Somark bill?", agents)!!.let { it.agent.id to it.matched })
    assertEquals("solen", SomarkAgentRouter.route("Somark", agents.take(1))!!.agent.id)
    assertNull(SomarkAgentRouter.route("hi", emptyList()))
  }

  @Test
  fun `the default agent comes first and names fall back to the id`() {
    val agents =
      listOf(
        GatewayAgentSummary(id = "main", name = "Eramus", emoji = null),
        GatewayAgentSummary(id = "solen", name = null, emoji = "🌞"),
        GatewayAgentSummary(id = "system", name = "System", emoji = null, kind = "system"),
      )
    val ordered = SomarkAgentFeed.orderAgents(agents, "solen") { "agent:$it:node-1" }
    assertEquals(listOf("solen", "main"), ordered.map { it.id })
    assertEquals(listOf("Solen", "Eramus"), ordered.map { it.name })
    assertEquals("agent:solen:node-1", ordered.first().homeSessionKey)
  }

  @Test
  fun `sessions list rows become entries from their last assistant message`() {
    val root =
      Json
        .parseToJsonElement(
          """
          {"sessions":[
            {"key":"agent:solen:notification-digest","agentId":"solen","label":"Notification digest",
             "lastAssistantMessage":{"text":"**3** dismissed","timestamp":1700000000000}},
            {"key":"agent:solen:node-eafd0dafd4a1","agentId":"solen","displayName":"OpenClaw App · Fold · eafd0dafd4a1",
             "lastAssistantMessage":{"text":"Done.","timestamp":1700000001000}},
            {"key":"agent:solen:quiet","agentId":"solen","lastMessagePreview":"user only"},
            {"key":"agent:main:main","agentId":"main","lastAssistantMessage":{"text":"other agent","timestamp":1}}
          ]}
          """.trimIndent(),
        ).jsonObject
    val entries = SomarkAgentFeed.entriesFromSessionsList(root, "gw", "solen")
    assertEquals(2, entries.size)
    assertEquals("Notification digest", entries[0].title)
    assertEquals("3 dismissed", entries[0].text)
    assertEquals(1700000000000, entries[0].atMs)
    assertNull(entries[1].title)
  }

  @Test
  fun `state survives an encode and decode`() {
    val state =
      SomarkFeedState(
        gatewayId = "gw",
        agents = listOf(SomarkFeedAgent("solen", "Solen", "🌞", "agent:solen:node-1")),
        entries = listOf(entry("solen", "agent:solen:a", 10, title = "A")),
      )
    assertEquals(state, SomarkAgentFeed.decode(SomarkAgentFeed.encode(state)))
    assertEquals(SomarkFeedState(null, emptyList(), emptyList()), SomarkAgentFeed.decode("not json"))
  }
}
