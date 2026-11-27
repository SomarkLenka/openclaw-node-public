package ai.openclaw.app.somark

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SomarkUpdaterTest {
  private val sha = "a".repeat(64)

  private fun build(
    commit: String,
    uploadedAt: String,
    file: String = "openclaw-2026.11.27-thirdParty-release.apk",
  ) = SomarkUpdater.Build("id-$commit", file, sha, 18L, "2026.11.27", commit, uploadedAt)

  @Test
  fun `the build list keeps signed thirdParty APKs with a valid checksum`() {
    val body =
      """
      {"builds":[
        {"id":"20261127-140000Z-abcdef1","file":"openclaw-2026.11.27-thirdParty-release.apk","size":18874368,"sha256":"${sha.uppercase()}","version":"2026.11.27","commit":"ABCDEF1234567","uploaded_at":"2026-11-27T14:00:00.000Z"},
        {"id":"x","file":"openclaw-2026.11.27-play-release.apk","sha256":"$sha","uploaded_at":"2026-11-27T14:00:00.000Z"},
        {"id":"y","file":"openclaw-2026.11.27-thirdParty-release.apk","sha256":"short","uploaded_at":"2026-11-27T14:00:00.000Z"},
        "junk"
      ]}
      """.trimIndent()
    val builds = SomarkUpdater.parseBuilds(body)
    assertEquals(1, builds.size)
    assertEquals("abcdef1234567", builds[0].commit)
    assertEquals(sha, builds[0].sha256)
    assertEquals(18874368L, builds[0].size)
    assertEquals(emptyList<SomarkUpdater.Build>(), SomarkUpdater.parseBuilds("not json"))
  }

  @Test
  fun `the newest build is offered only when it is a different, later commit`() {
    val older = build("1111111aaaa", "2026-11-27T10:00:00.000Z")
    val newer = build("2222222bbbb", "2026-11-27T14:00:00.000Z")
    val builds = listOf(older, newer)

    assertEquals(newer, SomarkUpdater.pickUpdate(builds, "1111111aaaabbbbcccc", "2026-11-27T09:55:00.000Z"))
    assertNull("same commit (short vs full sha)", SomarkUpdater.pickUpdate(builds, "2222222bbbbcccc", "2026-11-27T13:55:00.000Z"))
    assertNull("never offer a build older than this app", SomarkUpdater.pickUpdate(builds, "3333333", "2026-11-27T15:00:00.000Z"))
    assertEquals("unknown build time still updates", newer, SomarkUpdater.pickUpdate(builds, "unknown", "unknown"))
    assertNull(SomarkUpdater.pickUpdate(emptyList(), "1111111", "2026-11-27T09:55:00.000Z"))
  }
}
