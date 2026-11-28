package ai.openclaw.app.somark

import ai.openclaw.app.accessibility.DragPoint
import ai.openclaw.app.accessibility.MobileUiAction
import ai.openclaw.app.accessibility.dragStrokes
import ai.openclaw.app.node.parseMobileUiActRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SomarkArrangeDragTest {
  private fun parse(action: String) = parseMobileUiActRequest("""{"snapshotId":"s1","action":$action}""")?.action

  @Test
  fun `a drag picks up, moves and drops with default holds`() {
    assertEquals(
      MobileUiAction.Drag(listOf(DragPoint(10, 20, 800), DragPoint(300, 400, 300)), 400),
      parse("""{"type":"drag","points":[{"x":10,"y":20},{"x":300,"y":400}]}"""),
    )
  }

  @Test
  fun `a drag can hold at a page edge on the way`() {
    assertEquals(
      MobileUiAction.Drag(listOf(DragPoint(10, 20, 1000), DragPoint(1, 400, 1200), DragPoint(200, 400, 500)), 250),
      parse(
        """{"type":"drag","moveMs":250,"points":[{"x":10,"y":20,"holdMs":1000},{"x":1,"y":400,"holdMs":1200},{"x":200,"y":400,"holdMs":500}]}""",
      ),
    )
  }

  @Test
  fun `malformed drags are refused`() {
    assertNull(parse("""{"type":"drag","points":[{"x":10,"y":20}]}"""))
    assertNull(parse("""{"type":"drag","points":[{"x":10},{"x":1,"y":2}]}"""))
    assertNull(parse("""{"type":"drag","points":[{"x":1,"y":2,"holdMs":-1},{"x":1,"y":2}]}"""))
    assertNull(parse("""{"type":"drag","points":[{"x":1,"y":2,"holdMs":9000},{"x":1,"y":2}]}"""))
    assertNull(parse("""{"type":"drag","moveMs":0,"points":[{"x":1,"y":2},{"x":3,"y":4}]}"""))
    val tooMany = (1..9).joinToString(",") { """{"x":$it,"y":$it}""" }
    assertNull(parse("""{"type":"drag","points":[$tooMany]}"""))
  }

  @Test
  fun `the finger stays down until the last stroke`() {
    val strokes = dragStrokes(MobileUiAction.Drag(listOf(DragPoint(10, 20, 800), DragPoint(1, 400, 1200), DragPoint(200, 400, 300)), 400))
    // hold, move, hold, move, hold
    assertEquals(5, strokes.size)
    assertEquals(listOf(800L, 400L, 1200L, 400L, 300L), strokes.map { it.duration })
    strokes.dropLast(1).forEach { assertTrue(it.willContinue()) }
    assertFalse(strokes.last().willContinue())
  }
}
