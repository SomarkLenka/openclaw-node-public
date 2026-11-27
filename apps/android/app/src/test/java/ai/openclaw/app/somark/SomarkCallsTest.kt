package ai.openclaw.app.somark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SomarkCallsTest {
  @Test
  fun `a ring names the agent and an optional short reason`() {
    assertEquals(
      SomarkCalls.RingRequest("solen", "Your Zomato order is here"),
      SomarkCalls.parseRing("""{"agentId":" Solen ","reason":"  Your Zomato\n order is here "}"""),
    )
    assertEquals(SomarkCalls.RingRequest("main", null), SomarkCalls.parseRing("""{"agentId":"main","reason":"  "}"""))
  }

  @Test
  fun `a ring reason is capped so it fits the call screen`() {
    val reason = SomarkCalls.parseRing("""{"agentId":"solen","reason":"${"a".repeat(500)}"}""")?.reason
    assertEquals(140, reason?.length)
  }

  @Test
  fun `a ring without a usable agent id is refused`() {
    assertNull(SomarkCalls.parseRing(null))
    assertNull(SomarkCalls.parseRing("not json"))
    assertNull(SomarkCalls.parseRing("""{"reason":"hi"}"""))
    assertNull(SomarkCalls.parseRing("""{"agentId":""}"""))
    assertNull(SomarkCalls.parseRing("""{"agentId":"agent:solen:main"}"""))
    assertNull(SomarkCalls.parseRing("""{"agentId":"../x"}"""))
  }
}
