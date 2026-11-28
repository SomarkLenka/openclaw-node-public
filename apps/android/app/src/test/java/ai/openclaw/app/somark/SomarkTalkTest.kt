package ai.openclaw.app.somark

import ai.openclaw.app.GatewayAgentSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SomarkTalkTest {
  private val agents =
    listOf(
      GatewayAgentSummary(id = "solen", name = "Solen", emoji = null),
      GatewayAgentSummary(id = "main", name = null, emoji = null),
      GatewayAgentSummary(id = "solen", name = "Solen again", emoji = null),
      GatewayAgentSummary(id = "spare", name = "Spare", emoji = null),
    )

  @Test
  fun `agent ids come from agent-scoped session keys only`() {
    assertEquals("solen", somarkAgentIdFromSessionKey("agent:solen:node-eafd0dafd4a1"))
    assertEquals("main", somarkAgentIdFromSessionKey(" agent:main:main "))
    assertNull(somarkAgentIdFromSessionKey("main"))
    assertNull(somarkAgentIdFromSessionKey("agent::x"))
    assertNull(somarkAgentIdFromSessionKey(null))
  }

  @Test
  fun `labels prefer the display name and fall back to the capitalised id`() {
    assertEquals("Solen", somarkAgentLabel("solen", agents))
    assertEquals("Main", somarkAgentLabel("main", agents))
    assertNull(somarkAgentLabel(" ", agents))
  }

  @Test
  fun `the notification offers the first two distinct agents`() {
    assertEquals(listOf("solen", "main"), somarkTalkShortcutAgents(agents).map { it.id })
  }
}
