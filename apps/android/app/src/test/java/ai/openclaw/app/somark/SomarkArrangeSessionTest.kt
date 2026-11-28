package ai.openclaw.app.somark

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SomarkArrangeSessionTest {
  private var now = 1_000_000L

  @Before
  fun setUp() {
    SomarkArrangeSession.resetForTest()
    SomarkArrangeSession.clock = { now }
  }

  @After
  fun tearDown() = SomarkArrangeSession.resetForTest()

  @Test
  fun `screen control is refused outside an arrange session`() {
    assertEquals("ARRANGE_SESSION_REQUIRED", SomarkArrangeSession.refusal("com.sec.android.app.launcher", globalAction = false)?.first)
    assertEquals("ARRANGE_SESSION_REQUIRED", SomarkArrangeSession.refusal("com.sec.android.app.launcher", globalAction = true)?.first)
  }

  @Test
  fun `a session allows the home screen only, and Home or Back anywhere`() {
    SomarkArrangeSession.activateForTest("com.sec.android.app.launcher", 60_000)
    assertNull(SomarkArrangeSession.refusal("com.sec.android.app.launcher", globalAction = false))
    assertEquals("NOT_HOME_SCREEN", SomarkArrangeSession.refusal("com.whatsapp", globalAction = false)?.first)
    assertEquals("NOT_HOME_SCREEN", SomarkArrangeSession.refusal(null, globalAction = false)?.first)
    assertNull(SomarkArrangeSession.refusal("com.whatsapp", globalAction = true))
  }

  @Test
  fun `a session ends at its time limit`() {
    SomarkArrangeSession.activateForTest("com.sec.android.app.launcher", 60_000)
    now += 60_000
    assertEquals("ARRANGE_SESSION_REQUIRED", SomarkArrangeSession.refusal("com.sec.android.app.launcher", globalAction = false)?.first)
    assertEquals(SomarkArrangeSession.State.Idle, SomarkArrangeSession.state)
  }
}
