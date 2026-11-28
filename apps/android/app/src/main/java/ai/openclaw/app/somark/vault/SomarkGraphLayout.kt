package ai.openclaw.app.somark.vault

import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/** A node position in layout units, centred near (0, 0). One unit is one dp at zoom 1. */
internal data class SomarkGraphPoint(
  val x: Float,
  val y: Float,
)

/** Node sizes in layout units, shared by the layout (spacing) and the renderer (cards). */
internal object SomarkGraphGeometry {
  const val PAGE_W = 240f
  const val PAGE_H = 136f
  const val IMAGE_W = 200f
  const val IMAGE_H = 176f
  const val FILE_W = 210f
  const val FILE_H = 104f

  /** Half the distance two node centres keep, so cards do not overlap when zoomed in. */
  const val COLLISION_RADIUS = 150f
}

/**
 * Force layout for the vault graph (up to 2,000 nodes from `GET /api/graph`), matching the web
 * view: many-body repulsion through a spatial grid with a cut-off, springs along links, a weak pull
 * to the centre and collision spacing sized for cards. Roughly O(n * neighbours) per iteration.
 *
 * Nodes in [initial] start where they were, so a refresh only moves what changed; the rest start
 * next to a placed neighbour or on a sunflower spiral. Deterministic for a given input. Run it off
 * the main thread.
 */
internal fun somarkGraphLayout(
  nodeIds: List<String>,
  edges: List<Pair<String, String>>,
  initial: Map<String, SomarkGraphPoint> = emptyMap(),
  iterations: Int = 240,
  seed: Int = 7,
): Map<String, SomarkGraphPoint> {
  val n = nodeIds.size
  if (n == 0) return emptyMap()
  if (n == 1) return mapOf(nodeIds[0] to (initial[nodeIds[0]] ?: SomarkGraphPoint(0f, 0f)))
  val index = HashMap<String, Int>(n * 2)
  nodeIds.forEachIndexed { i, id -> index[id] = i }
  val links =
    edges.mapNotNull { (a, b) ->
      val i = index[a]
      val j = index[b]
      if (i == null || j == null || i == j) null else i to j
    }
  val degree = IntArray(n)
  links.forEach { (i, j) ->
    degree[i]++
    degree[j]++
  }
  val random = Random(seed)
  val xs = FloatArray(n)
  val ys = FloatArray(n)
  val placed = BooleanArray(n)
  nodeIds.forEachIndexed { i, id ->
    initial[id]?.let {
      xs[i] = it.x
      ys[i] = it.y
      placed[i] = true
    }
  }
  val fresh = placed.count { !it }
  val neighbour = IntArray(n) { -1 }
  links.forEach { (i, j) ->
    if (neighbour[i] < 0) neighbour[i] = j
    if (neighbour[j] < 0) neighbour[j] = i
  }
  var spiral = n - fresh
  for (i in 0 until n) {
    if (placed[i]) continue
    val anchor = neighbour[i]
    if (anchor >= 0 && placed[anchor]) {
      val angle = random.nextFloat() * 6.2832f
      xs[i] = xs[anchor] + cos(angle) * 320f
      ys[i] = ys[anchor] + sin(angle) * 320f
    } else {
      val r = 190f * sqrt(spiral + 0.5f)
      val a = spiral * 2.39996f
      xs[i] = cos(a) * r
      ys[i] = sin(a) * r
      spiral++
    }
    placed[i] = true
  }
  if (fresh == 0) return nodeIds.withIndex().associate { (i, id) -> id to SomarkGraphPoint(xs[i], ys[i]) }

  val vx = FloatArray(n)
  val vy = FloatArray(n)
  var alpha = if (fresh == n) 1f else min(0.8f, 0.25f + fresh.toFloat() / n)
  val alphaMin = 0.004f
  val decay = 1f - alphaMin.toDouble().pow(1.0 / max(1, iterations)).toFloat()
  val reach = 2
  val cutoff2 = 1400f * 1400f
  val charge = 3200f
  val collide = SomarkGraphGeometry.COLLISION_RADIUS
  val cx = IntArray(n)
  val cy = IntArray(n)
  val next = IntArray(n)

  repeat(iterations) { _ ->
    // Bucket nodes into a dense grid (head/next lists) so neighbours are found without hashing.
    var minX = Float.MAX_VALUE
    var minY = Float.MAX_VALUE
    var maxX = -Float.MAX_VALUE
    var maxY = -Float.MAX_VALUE
    for (i in 0 until n) {
      minX = min(minX, xs[i])
      minY = min(minY, ys[i])
      maxX = max(maxX, xs[i])
      maxY = max(maxY, ys[i])
    }
    val cell = max(700f, max(maxX - minX, maxY - minY) / 1000f)
    val gw = ((maxX - minX) / cell).toInt() + 1
    val gh = ((maxY - minY) / cell).toInt() + 1
    val head = IntArray(gw * gh) { -1 }
    for (i in 0 until n) {
      cx[i] = ((xs[i] - minX) / cell).toInt().coerceIn(0, gw - 1)
      cy[i] = ((ys[i] - minY) / cell).toInt().coerceIn(0, gh - 1)
      val c = cx[i] * gh + cy[i]
      next[i] = head[c]
      head[c] = i
    }
    for (a in 0 until n) {
      for (gx in max(0, cx[a] - reach)..min(gw - 1, cx[a] + reach)) {
        for (gy in max(0, cy[a] - reach)..min(gh - 1, cy[a] + reach)) {
          var b = head[gx * gh + gy]
          while (b >= 0) {
            if (b > a) {
              var dx = xs[a] - xs[b]
              var dy = ys[a] - ys[b]
              var d2 = dx * dx + dy * dy
              if (d2 <= cutoff2) {
                if (d2 < 1f) {
                  dx = random.nextFloat() - 0.5f
                  dy = random.nextFloat() - 0.5f
                  d2 = 1f
                }
                val f = charge * alpha / d2
                vx[a] += dx * f
                vy[a] += dy * f
                vx[b] -= dx * f
                vy[b] -= dy * f
                if (d2 < 4f * collide * collide) {
                  val d = sqrt(d2)
                  val push = (2f * collide - d) / d * 0.35f
                  xs[a] += dx * push
                  ys[a] += dy * push
                  xs[b] -= dx * push
                  ys[b] -= dy * push
                }
              }
            }
            b = next[b]
          }
        }
      }
    }
    for ((s, t) in links) {
      var dx = xs[t] + vx[t] - xs[s] - vx[s]
      var dy = ys[t] + vy[t] - ys[s] - vy[s]
      val d = max(sqrt(dx * dx + dy * dy), 1f)
      val k = (d - 380f) / d * alpha / max(1, min(degree[s], degree[t]))
      dx *= k
      dy *= k
      vx[t] -= dx * 0.5f
      vy[t] -= dy * 0.5f
      vx[s] += dx * 0.5f
      vy[s] += dy * 0.5f
    }
    for (i in 0 until n) {
      vx[i] -= xs[i] * 0.012f * alpha
      vy[i] -= ys[i] * 0.012f * alpha
      vx[i] *= 0.6f
      vy[i] *= 0.6f
      xs[i] += vx[i]
      ys[i] += vy[i]
    }
    alpha -= alpha * decay
  }
  return nodeIds.withIndex().associate { (i, id) -> id to SomarkGraphPoint(xs[i], ys[i]) }
}
