package ai.openclaw.app.somark

import ai.openclaw.app.somark.SomarkSolenCleanup.Active
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SomarkSolenCleanupTest {
  private fun push(style: String, id: Int) = Active(tag = null, id = id, channelId = "somark.style.$style.1a2b3c", isRepost = false)

  private fun repost(style: String, key: String) = Active(tag = key, id = 1, channelId = "somark.style.$style.1a2b3c", isRepost = true)

  private val active =
    listOf(
      push("important", 1),
      push("digest", 2),
      push("update", 3),
      push("delivery", 4),
      push("my-custom", 5),
      repost("approved", "0|com.example|7"),
      repost("important", "0|com.bank|9"),
      Active(tag = null, id = 6, channelId = "openclaw.system.notify.active", isRepost = false),
      Active(tag = null, id = 7, channelId = "openclaw.system.notify.timesensitive", isRepost = false),
      Active(tag = null, id = 8, channelId = "openclaw.node.service", isRepost = false),
    )

  private fun ids(list: List<Active>) = list.map { it.tag ?: it.id.toString() }.toSet()

  @Test
  fun `a new digest clears routine pushes and quiet reposts but keeps important and deliveries`() {
    assertEquals(setOf("2", "3", "5", "0|com.example|7", "6"), ids(SomarkSolenCleanup.superseded(active, "digest")))
  }

  @Test
  fun `a new delivery update also replaces the previous delivery update`() {
    assertEquals(setOf("2", "3", "4", "5", "6"), ids(SomarkSolenCleanup.superseded(active, "delivery")))
  }

  @Test
  fun `an important push leaves quiet reposts alone`() {
    assertEquals(setOf("2", "3", "5", "6"), ids(SomarkSolenCleanup.superseded(active, "important")))
  }

  @Test
  fun `unstyled pushes clear routine ones and never touch other app channels`() {
    assertEquals(setOf("2", "3", "5", "6"), ids(SomarkSolenCleanup.superseded(active, null)))
  }

  @Test
  fun `style ids come from Somark and legacy channels only`() {
    assertEquals("digest", SomarkSolenCleanup.styleOf("somark.style.digest.ff00"))
    assertEquals("legacy:passive", SomarkSolenCleanup.styleOf("openclaw.system.notify.passive"))
    assertNull(SomarkSolenCleanup.styleOf("openclaw.node.service"))
    assertNull(SomarkSolenCleanup.styleOf(null))
  }
}
