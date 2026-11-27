package ai.openclaw.app.somark.vault

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/** A node position in layout units, centred on (0, 0). */
internal data class SomarkGraphPoint(
  val x: Float,
  val y: Float,
)

/**
 * Fruchterman-Reingold force layout for the vault graph (at most 500 nodes from `GET /api/graph`).
 * Deterministic for a given input, so the picture does not jump between refreshes. O(n^2) per
 * iteration; run it off the main thread.
 */
internal fun somarkGraphLayout(
  nodeIds: List<String>,
  edges: List<Pair<String, String>>,
  size: Float = 1000f,
  iterations: Int = 120,
  seed: Int = 7,
): Map<String, SomarkGraphPoint> {
  val n = nodeIds.size
  if (n == 0) return emptyMap()
  if (n == 1) return mapOf(nodeIds[0] to SomarkGraphPoint(0f, 0f))
  val index = nodeIds.withIndex().associate { it.value to it.index }
  val links = edges.mapNotNull { (a, b) -> val i = index[a]; val j = index[b]; if (i == null || j == null || i == j) null else i to j }
  val random = Random(seed)
  val xs = FloatArray(n) { (random.nextFloat() - 0.5f) * size }
  val ys = FloatArray(n) { (random.nextFloat() - 0.5f) * size }
  val k = sqrt(size * size / n)
  val dx = FloatArray(n)
  val dy = FloatArray(n)
  var temperature = size / 10f
  repeat(iterations) {
    dx.fill(0f)
    dy.fill(0f)
    for (i in 0 until n) {
      for (j in i + 1 until n) {
        var ddx = xs[i] - xs[j]
        var ddy = ys[i] - ys[j]
        var dist = sqrt(ddx * ddx + ddy * ddy)
        if (dist < 0.01f) {
          ddx = 0.01f * (i - j)
          ddy = 0.01f
          dist = 0.015f
        }
        val force = k * k / dist
        val fx = ddx / dist * force
        val fy = ddy / dist * force
        dx[i] += fx
        dy[i] += fy
        dx[j] -= fx
        dy[j] -= fy
      }
    }
    for ((i, j) in links) {
      val ddx = xs[i] - xs[j]
      val ddy = ys[i] - ys[j]
      val dist = max(sqrt(ddx * ddx + ddy * ddy), 0.01f)
      val force = dist * dist / k
      val fx = ddx / dist * force
      val fy = ddy / dist * force
      dx[i] -= fx
      dy[i] -= fy
      dx[j] += fx
      dy[j] += fy
    }
    val half = size / 2f
    for (i in 0 until n) {
      // Mild pull to the centre keeps unconnected pages from drifting to the border.
      dx[i] -= xs[i] * 0.05f
      dy[i] -= ys[i] * 0.05f
      val disp = max(sqrt(dx[i] * dx[i] + dy[i] * dy[i]), 0.01f)
      val step = min(disp, temperature)
      xs[i] = (xs[i] + dx[i] / disp * step).coerceIn(-half, half)
      ys[i] = (ys[i] + dy[i] / disp * step).coerceIn(-half, half)
    }
    temperature = max(temperature * 0.95f, 1f)
  }
  return nodeIds.withIndex().associate { (i, id) -> id to SomarkGraphPoint(xs[i], ys[i]) }
}
