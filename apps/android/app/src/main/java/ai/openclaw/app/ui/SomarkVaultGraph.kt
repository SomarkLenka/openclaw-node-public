package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkConnectivity
import ai.openclaw.app.somark.vault.SomarkDateField
import ai.openclaw.app.somark.vault.SomarkEntry
import ai.openclaw.app.somark.vault.SomarkGraph
import ai.openclaw.app.somark.vault.SomarkGraphFilters
import ai.openclaw.app.somark.vault.SomarkGraphGeometry
import ai.openclaw.app.somark.vault.SomarkGraphPoint
import ai.openclaw.app.somark.vault.SomarkGraphSlice
import ai.openclaw.app.somark.vault.SomarkNodeForm
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.somark.vault.SomarkVaultSchema
import ai.openclaw.app.somark.vault.graphBlurb
import ai.openclaw.app.somark.vault.graphForm
import ai.openclaw.app.somark.vault.somarkFilterGraph
import ai.openclaw.app.somark.vault.somarkGraphLayout
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawPrimaryButton
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import android.graphics.ImageDecoder
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.time.LocalDate
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

// Semantic zoom thresholds, in dp per layout unit (the same values as the somark.org graph).
private const val TIER_CHIP = 0.3f
private const val TIER_CARD = 0.72f
private const val MAX_THUMBS = 150

private val kindAccents =
  mapOf(
    "page" to Color(0xFF6F9A2E),
    "project" to Color(0xFF1F5C46),
    "note" to Color(0xFFC9922C),
    "task" to Color(0xFFE06A2F),
    "decision" to Color(0xFF7D66C9),
    "meeting" to Color(0xFF2F9A92),
    "reference" to Color(0xFF4F83C4),
    "document" to Color(0xFF9A8257),
  )
private val imageAccent = Color(0xFFD0702B)
private val fileAccent = Color(0xFF4F6470)
private val highlight = Color(0xFFE06A2F)

private fun kindAccent(kind: String): Color = kindAccents[kind] ?: Color(0xFF6B7570)

private fun extensionOf(name: String): String =
  Regex("\\.([A-Za-z0-9]{1,6})$")
    .find(name)
    ?.groupValues
    ?.get(1)
    ?.uppercase() ?: "FILE"

private fun extensionColor(ext: String): Color {
  val e = ext.lowercase()
  return when {
    e == "pdf" -> Color(0xFFC4472F)
    e in setOf("doc", "docx", "odt", "rtf", "txt", "md", "pages") -> Color(0xFF3F6FB5)
    e in setOf("xls", "xlsx", "csv", "ods", "numbers", "tsv") -> Color(0xFF2F8A55)
    e in setOf("ppt", "pptx", "odp", "key") -> Color(0xFFD0702B)
    e in setOf("zip", "gz", "tar", "7z", "rar", "apk") -> Color(0xFF6C5F50)
    e in setOf("mp3", "wav", "m4a", "ogg", "flac", "aac") -> Color(0xFF8A4FB5)
    e in setOf("mp4", "mov", "webm", "mkv", "avi") -> Color(0xFFB5446E)
    else -> Color(0xFF6B7570)
  }
}

private fun formatSize(bytes: Long): String =
  when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${(bytes + 512) / 1024} KB"
    else -> String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576.0)
  }

private fun nodeSize(form: SomarkNodeForm): Size =
  when (form) {
    SomarkNodeForm.Page -> Size(SomarkGraphGeometry.PAGE_W, SomarkGraphGeometry.PAGE_H)
    SomarkNodeForm.Image -> Size(SomarkGraphGeometry.IMAGE_W, SomarkGraphGeometry.IMAGE_H)
    SomarkNodeForm.File -> Size(SomarkGraphGeometry.FILE_W, SomarkGraphGeometry.FILE_H)
  }

/** Keeps filters and the layout while the Vault tab switches views or the app is in the background. */
private object VaultGraphMemory {
  var filters = SomarkGraphFilters()
  var positions: Map<String, SomarkGraphPoint> = emptyMap()
  var selected: String? = null
}

/** A node prepared for drawing: entry, centre, size and form. */
private class GraphNode(
  val entry: SomarkEntry,
  val x: Float,
  val y: Float,
  val form: SomarkNodeForm,
  val degree: Int,
) {
  val size = nodeSize(form)
  val left get() = x - size.width / 2f
  val top get() = y - size.height / 2f
}

/**
 * The vault as a graph, the primary Vault view. Zoomed out, entries are dots; mid zoom shows
 * titled tiles; zoomed in, pages are small document cards (title, summary, tags), image entries
 * are thumbnails and other files are file-type tiles. Filters live in a bottom sheet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun VaultGraphView(
  api: SomarkVaultApi,
  nonce: Int,
  onOpen: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  var graph by remember { mutableStateOf<SomarkGraph?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var filters by remember { mutableStateOf(VaultGraphMemory.filters) }
  var positions by remember { mutableStateOf(VaultGraphMemory.positions) }
  var selected by remember { mutableStateOf(VaultGraphMemory.selected) }
  var showFilters by remember { mutableStateOf(false) }
  var zoom by remember { mutableFloatStateOf(0.2f) }
  var pan by remember { mutableStateOf(Offset.Zero) }
  var canvasSize by remember { mutableStateOf(IntSize.Zero) }
  var fitRequest by remember { mutableIntStateOf(0) }
  val thumbs = remember { mutableStateMapOf<String, ImageBitmap>() }
  val thumbOrder = remember { ArrayDeque<String>() }
  val thumbTried = remember { HashSet<String>() }
  val thumbFailed = remember { mutableStateMapOf<String, Boolean>() }
  val textCache = remember { HashMap<String, TextLayoutResult>() }
  val measurer = rememberTextMeasurer(cacheSize = 64)
  val screenDensity = LocalDensity.current.density
  val wantsArchived = filters.wantsArchived

  fun updateFilters(next: SomarkGraphFilters) {
    filters = next
    VaultGraphMemory.filters = next
    fitRequest++
  }

  fun select(id: String?) {
    selected = id
    VaultGraphMemory.selected = id
  }

  LaunchedEffect(nonce, wantsArchived) {
    errorText = null
    try {
      val loaded = api.graph(limit = 2000, includeArchived = wantsArchived)
      val laidOut =
        withContext(Dispatchers.Default) {
          somarkGraphLayout(
            nodeIds = loaded.nodes.map { it.id },
            edges = loaded.edges.mapNotNull { edge -> edge.targetId?.let { edge.sourceId to it } },
            initial = VaultGraphMemory.positions,
          )
        }
      VaultGraphMemory.positions = VaultGraphMemory.positions + laidOut
      positions = laidOut
      textCache.clear()
      graph = loaded
      fitRequest++
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  val data = graph
  val focusKey = if (filters.focus) selected else null
  val slice: SomarkGraphSlice? = remember(data, filters, focusKey) { data?.let { somarkFilterGraph(it, filters, focusKey) } }
  val nodes: List<GraphNode> =
    remember(slice, positions) {
      val s = slice ?: return@remember emptyList()
      s.nodes.mapNotNull { entry ->
        positions[entry.id]?.let { GraphNode(entry, it.x, it.y, entry.graphForm(), s.adjacency[entry.id]?.size ?: 0) }
      }
    }
  val byId = remember(nodes) { nodes.associateBy { it.entry.id } }

  fun fit() {
    if (nodes.isEmpty() || canvasSize == IntSize.Zero) return
    val density = screenDensity
    var x0 = Float.MAX_VALUE
    var y0 = Float.MAX_VALUE
    var x1 = -Float.MAX_VALUE
    var y1 = -Float.MAX_VALUE
    for (n in nodes) {
      x0 = min(x0, n.left)
      y0 = min(y0, n.top)
      x1 = max(x1, n.left + n.size.width)
      y1 = max(y1, n.top + n.size.height)
    }
    val padding = 24f * density
    val scale = min((canvasSize.width - padding * 2) / max(1f, x1 - x0), (canvasSize.height - padding * 2) / max(1f, y1 - y0))
    zoom = (scale / density).coerceIn(0.02f, 1.4f)
    val s = zoom * density
    pan = Offset(canvasSize.width / 2f - (x0 + x1) / 2f * s, canvasSize.height / 2f - (y0 + y1) / 2f * s)
  }

  fun centreOn(node: GraphNode) {
    zoom = max(zoom, 1f)
    val s = zoom * screenDensity
    pan = Offset(canvasSize.width / 2f - node.x * s, canvasSize.height / 2f - node.y * s)
  }

  LaunchedEffect(fitRequest, nodes, canvasSize) { fit() }

  // Thumbnails for image nodes on screen once tiles are big enough to show them.
  LaunchedEffect(nodes) {
    val gate = Semaphore(3)
    snapshotFlow {
      if (zoom < 0.45f || canvasSize == IntSize.Zero) {
        emptyList()
      } else {
        val s = zoom * screenDensity
        nodes
          .filter { it.form == SomarkNodeForm.Image }
          .filter { n ->
            val sx = pan.x + n.x * s
            val sy = pan.y + n.y * s
            sx > -300 && sx < canvasSize.width + 300 && sy > -300 && sy < canvasSize.height + 300
          }.mapNotNull { it.entry.attachments.firstOrNull() }
          .filter { it.size <= 15L * 1024 * 1024 }
          .map { it.objectKey }
      }
    }.distinctUntilChanged().collect { keys ->
      for (key in keys) {
        if (!thumbTried.add(key)) continue
        launch {
          gate.withPermit {
            val bitmap =
              runCatching {
                val bytes = api.file(key)
                withContext(Dispatchers.Default) { decodeThumbnail(bytes) }
              }.getOrNull()
            if (bitmap == null) {
              thumbFailed[key] = true
              return@withPermit
            }
            thumbs[key] = bitmap
            thumbOrder.addLast(key)
            while (thumbOrder.size > MAX_THUMBS) {
              val old = thumbOrder.removeFirst()
              thumbs.remove(old)
              thumbTried.remove(old)
            }
          }
        }
      }
    }
  }

  Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
    errorText?.let { ClawEmptyState(title = nativeString("Graph unavailable"), body = it) }
    if (data == null && errorText == null) ClawLoadingState(title = nativeString("Loading graph"))
    if (data != null && slice != null) {
      ClawTextField(
        value = filters.query,
        onValueChange = { updateFilters(filters.copy(query = it)) },
        placeholder = nativeString("Search titles, summaries, tags and file names"),
      )
      Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        val active = filters.activeCount
        ClawPill(
          text = if (active > 0) nativeString("Filters · \$count", active) else nativeString("Filters"),
          selected = active > 0,
          onClick = { showFilters = true },
        )
        ClawPill(
          text = "−",
          onClick = {
            zoomAround(1 / 1.4f, canvasSize, zoom, pan) { z, p ->
              zoom = z
              pan = p
            }
          },
        )
        ClawPill(text = nativeString("Fit"), onClick = { fit() })
        ClawPill(
          text = "+",
          onClick = {
            zoomAround(1.4f, canvasSize, zoom, pan) { z, p ->
              zoom = z
              pan = p
            }
          },
        )
        Text(
          text = nativeString("\$shown of \$total · \$links links", slice.nodes.size, data.nodes.size, slice.edges.size),
          style = ClawTheme.type.caption,
          color = ClawTheme.colors.textMuted,
          maxLines = 1,
          overflow = TextOverflow.Ellipsis,
        )
      }
      val colors = ClawTheme.colors
      val palette = GraphPalette(colors.surfaceRaised, colors.border, colors.borderStrong, colors.text, colors.textMuted, colors.accent, colors.surface)
      Box(
        modifier =
          Modifier
            .fillMaxWidth()
            .weight(1f)
            .clip(RoundedCornerShape(ClawTheme.radii.panel))
            .background(colors.surface)
            .border(1.dp, colors.border, RoundedCornerShape(ClawTheme.radii.panel)),
      ) {
        Canvas(
          modifier =
            Modifier
              .fillMaxSize()
              .onSizeChanged { canvasSize = it }
              .pointerInput(Unit) {
                detectTransformGestures { centroid, panChange, zoomChange, _ ->
                  val next = (zoom * zoomChange).coerceIn(0.02f, 4f)
                  val f = next / zoom
                  pan = centroid - (centroid - pan) * f + panChange
                  zoom = next
                }
              }.pointerInput(nodes) {
                fun hit(tap: Offset): GraphNode? {
                  val s = zoom * density
                  val wx = (tap.x - pan.x) / s
                  val wy = (tap.y - pan.y) / s
                  return if (zoom < TIER_CHIP) {
                    nodes.minByOrNull { hypot(it.x - wx, it.y - wy) }?.takeIf { hypot((it.x - wx) * s, (it.y - wy) * s) < 24.dp.toPx() }
                  } else {
                    nodes.lastOrNull { kotlin.math.abs(wx - it.x) <= it.size.width / 2 && kotlin.math.abs(wy - it.y) <= it.size.height / 2 }
                  }
                }
                detectTapGestures(
                  onDoubleTap = { tap -> hit(tap)?.let { onOpen(it.entry.id) } },
                  onTap = { tap -> select(hit(tap)?.entry?.id) },
                )
              },
        ) {
          drawGraph(nodes, byId, slice, zoom, pan, selected, thumbs, thumbFailed, measurer, textCache, palette)
        }
        if (slice.nodes.isEmpty()) {
          Text(
            text = if (data.nodes.isEmpty()) nativeString("The vault is empty.") else nativeString("No entries match these filters."),
            modifier = Modifier.align(Alignment.Center).padding(16.dp),
            style = ClawTheme.type.body,
            color = ClawTheme.colors.textMuted,
          )
        }
        val pick = selected?.let { id -> data.nodes.firstOrNull { it.id == id } }
        if (pick != null) {
          GraphInspector(
            entry = pick,
            graph = data,
            visibleLinks = slice.adjacency[pick.id]?.size ?: 0,
            thumb = pick.attachments.firstOrNull()?.let { thumbs[it.objectKey] },
            focus = filters.focus,
            modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp),
            onOpen = { onOpen(pick.id) },
            onClose = { select(null) },
            onFocus = { updateFilters(filters.copy(focus = !filters.focus)) },
            onCentre = { byId[pick.id]?.let(::centreOn) },
            onTag = { tag -> updateFilters(filters.copy(tags = filters.tags + tag)) },
            onGoTo = { id ->
              select(id)
              byId[id]?.let(::centreOn)
            },
          )
        } else {
          Text(
            text = nativeString("Pinch to zoom: dots become titles, then cards. Tap to inspect, double-tap to open."),
            modifier = Modifier.align(Alignment.BottomStart).padding(10.dp),
            style = ClawTheme.type.captionSmall,
            color = ClawTheme.colors.textSubtle,
          )
        }
      }
      if (data.truncated) {
        Text(text = nativeString("Showing the 2,000 most recently updated entries."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle)
      }
    }
  }

  if (showFilters && data != null) {
    ModalBottomSheet(
      onDismissRequest = { showFilters = false },
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
      containerColor = ClawTheme.colors.canvas,
    ) {
      GraphFilterSheet(graph = data, filters = filters, onChange = ::updateFilters)
    }
  }
}

private fun zoomAround(
  factor: Float,
  canvas: IntSize,
  zoom: Float,
  pan: Offset,
  apply: (Float, Offset) -> Unit,
) {
  val next = (zoom * factor).coerceIn(0.02f, 4f)
  val centre = Offset(canvas.width / 2f, canvas.height / 2f)
  apply(next, centre - (centre - pan) * (next / zoom))
}

private fun decodeThumbnail(bytes: ByteArray): ImageBitmap {
  val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
  val bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
      val longest = max(info.size.width, info.size.height).coerceAtLeast(1)
      val scale = min(1f, 420f / longest)
      decoder.setTargetSize(max(1, (info.size.width * scale).toInt()), max(1, (info.size.height * scale).toInt()))
      decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }
  return bitmap.asImageBitmap()
}

private class GraphPalette(
  val card: Color,
  val border: Color,
  val edge: Color,
  val text: Color,
  val muted: Color,
  val accent: Color,
  val placeholder: Color,
)

private fun DrawScope.drawGraph(
  nodes: List<GraphNode>,
  byId: Map<String, GraphNode>,
  slice: SomarkGraphSlice,
  zoom: Float,
  pan: Offset,
  selected: String?,
  thumbs: Map<String, ImageBitmap>,
  thumbFailed: Map<String, Boolean>,
  measurer: TextMeasurer,
  textCache: HashMap<String, TextLayoutResult>,
  palette: GraphPalette,
) {
  val s = zoom * density
  val vx0 = -pan.x / s
  val vy0 = -pan.y / s
  val vx1 = (size.width - pan.x) / s
  val vy1 = (size.height - pan.y) / s
  val margin = 260f
  val tierDot = zoom < TIER_CHIP
  val tierCard = zoom >= TIER_CARD
  val neighbours = selected?.let { slice.adjacency[it]?.toHashSet() }

  fun inView(n: GraphNode) = n.x + n.size.width / 2 > vx0 - margin && n.x - n.size.width / 2 < vx1 + margin && n.y + n.size.height / 2 > vy0 - margin && n.y - n.size.height / 2 < vy1 + margin

  withTransform({
    translate(pan.x, pan.y)
    scale(s, s, Offset.Zero)
  }) {
    // Links first, highlighted ones last so they sit on top.
    val dashed = PathEffect.dashPathEffect(floatArrayOf(6f / zoom, 6f / zoom))
    val later = ArrayList<Pair<GraphNode, GraphNode>>()
    for (edge in slice.edges) {
      val a = byId[edge.sourceId] ?: continue
      val b = byId[edge.targetId ?: continue] ?: continue
      if (max(a.x, b.x) < vx0 || min(a.x, b.x) > vx1 || max(a.y, b.y) < vy0 || min(a.y, b.y) > vy1) continue
      if (selected != null && (edge.sourceId == selected || edge.targetId == selected)) {
        later.add(a to b)
        continue
      }
      val start = if (tierDot) Offset(a.x, a.y) else boxEdge(a, b.x, b.y)
      val end = if (tierDot) Offset(b.x, b.y) else boxEdge(b, a.x, a.y)
      val hierarchy = edge.relation == "contains"
      drawLine(
        color =
          palette.edge.copy(
            alpha =
              if (selected != null) {
                0.25f
              } else if (hierarchy) {
                0.7f
              } else {
                0.55f
              },
          ),
        start = start,
        end = end,
        strokeWidth = (if (hierarchy) 1.6f else 1.2f) / zoom,
        pathEffect = if (edge.relation == "wikilink" && !tierDot) dashed else null,
      )
    }
    for ((a, b) in later) {
      val start = if (tierDot) Offset(a.x, a.y) else boxEdge(a, b.x, b.y)
      val end = if (tierDot) Offset(b.x, b.y) else boxEdge(b, a.x, a.y)
      drawLine(highlight, start, end, strokeWidth = 2.2f / zoom)
      if (!tierDot) {
        val angle = atan2(end.y - start.y, end.x - start.x)
        val l = 10f / zoom
        val head =
          Path().apply {
            moveTo(end.x, end.y)
            lineTo(end.x - l * cos(angle - 0.4f), end.y - l * sin(angle - 0.4f))
            lineTo(end.x - l * cos(angle + 0.4f), end.y - l * sin(angle + 0.4f))
            close()
          }
        drawPath(head, highlight)
      }
    }

    for (n in nodes) {
      if (!inView(n)) continue
      val dim = selected != null && n.entry.id != selected && neighbours?.contains(n.entry.id) != true
      val alpha = if (dim) 0.4f else 1f
      when {
        tierDot -> {
          drawDot(n, zoom, alpha, selected)
        }

        tierCard -> {
          when (n.form) {
            SomarkNodeForm.Image -> drawImageCard(n, zoom, alpha, selected, thumbs, thumbFailed, measurer, textCache, palette)
            SomarkNodeForm.File -> drawFileCard(n, zoom, alpha, selected, measurer, textCache, palette)
            SomarkNodeForm.Page -> drawPageCard(n, zoom, alpha, selected, measurer, textCache, palette)
          }
        }

        else -> {
          drawTile(n, zoom, alpha, selected, thumbs, palette)
        }
      }
    }
  }

  // Mid zoom: tile titles at a fixed on-screen size so they stay readable while the tile is small.
  if (!tierDot && !tierCard) {
    val style = TextStyle(fontSize = 12.dp.toSp(), fontWeight = FontWeight.SemiBold, color = palette.text)
    for (n in nodes) {
      if (!inView(n)) continue
      val width = ((n.size.width - 20f) * s).toInt()
      if (width < 24) continue
      val key = "chip|${n.entry.id}|${width / 8}"
      val layout =
        textCache.getOrPut(key) {
          measurer.measure(
            text = listOf(n.entry.icon, n.entry.title).filter { it.isNotBlank() }.joinToString(" "),
            style = style,
            overflow = TextOverflow.Ellipsis,
            maxLines = 2,
            constraints = Constraints(maxWidth = width),
          )
        }
      val x = pan.x + (n.left + 14f) * s
      val y = pan.y + n.y * s - layout.size.height / 2f
      val dim = selected != null && n.entry.id != selected && neighbours?.contains(n.entry.id) != true
      if (n.form == SomarkNodeForm.Image && n.entry.attachments
          .firstOrNull()
          ?.let { thumbs[it.objectKey] } != null
      ) {
        drawRect(palette.card.copy(alpha = 0.85f), Offset(x - 4f, y - 2f), Size(layout.size.width + 8f, layout.size.height + 4f))
      }
      drawText(layout, topLeft = Offset(x, y), alpha = if (dim) 0.4f else 1f)
    }
  }
}

/** Where the line from a node's centre towards (ox, oy) leaves its box. */
private fun boxEdge(
  n: GraphNode,
  ox: Float,
  oy: Float,
): Offset {
  val dx = ox - n.x
  val dy = oy - n.y
  if (dx == 0f && dy == 0f) return Offset(n.x, n.y)
  val sx = (n.size.width / 2 + 4f) / kotlin.math.abs(if (dx == 0f) 1e-6f else dx)
  val sy = (n.size.height / 2 + 4f) / kotlin.math.abs(if (dy == 0f) 1e-6f else dy)
  val f = min(1f, min(sx, sy))
  return Offset(n.x + dx * f, n.y + dy * f)
}

private fun dotColor(n: GraphNode): Color =
  when (n.form) {
    SomarkNodeForm.Image -> imageAccent
    SomarkNodeForm.File -> fileAccent
    SomarkNodeForm.Page -> kindAccent(n.entry.kind)
  }

private fun DrawScope.selectionRing(
  n: GraphNode,
  zoom: Float,
  selected: String?,
  radius: Float? = null,
) {
  if (n.entry.id != selected) return
  val stroke = Stroke(width = 3f / zoom)
  if (radius != null) {
    drawCircle(highlight, radius + 3f / zoom, Offset(n.x, n.y), style = stroke)
  } else {
    val g = 3f / zoom
    drawRoundRect(highlight, Offset(n.left - g, n.top - g), Size(n.size.width + 2 * g, n.size.height + 2 * g), CornerRadius(14f), style = stroke)
  }
}

private fun DrawScope.drawDot(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  selected: String?,
) {
  val radius = (3.2f + min(6f, sqrt(n.degree.toFloat()) * 1.3f)) / zoom
  drawCircle(dotColor(n), radius, Offset(n.x, n.y), alpha = alpha)
  selectionRing(n, zoom, selected, radius)
}

private fun DrawScope.cardFrame(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  palette: GraphPalette,
) {
  drawRoundRect(Color.Black.copy(alpha = 0.08f * alpha), Offset(n.left + 1f, n.top + 3f), n.size, CornerRadius(12f))
  drawRoundRect(palette.card, Offset(n.left, n.top), n.size, CornerRadius(12f), alpha = alpha)
  drawRoundRect(palette.border, Offset(n.left, n.top), n.size, CornerRadius(12f), style = Stroke(1f / zoom), alpha = alpha)
}

private fun DrawScope.drawTile(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  selected: String?,
  thumbs: Map<String, ImageBitmap>,
  palette: GraphPalette,
) {
  cardFrame(n, zoom, alpha, palette)
  val accent =
    when (n.form) {
      SomarkNodeForm.Image -> {
        imageAccent
      }

      SomarkNodeForm.File -> {
        extensionColor(
          extensionOf(
            n.entry.attachments
              .firstOrNull()
              ?.filename
              .orEmpty(),
          ),
        )
      }

      SomarkNodeForm.Page -> {
        kindAccent(n.entry.kind)
      }
    }
  val thumb =
    if (n.form == SomarkNodeForm.Image) {
      n.entry.attachments
        .firstOrNull()
        ?.let { thumbs[it.objectKey] }
    } else {
      null
    }
  if (thumb != null) {
    clipRect(n.left, n.top, n.left + n.size.width, n.top + n.size.height) { drawCover(thumb, n.left, n.top, n.size.width, n.size.height, alpha) }
  }
  drawRoundRect(accent, Offset(n.left, n.top), Size(8f, n.size.height), CornerRadius(4f), alpha = alpha)
  selectionRing(n, zoom, selected)
}

private fun DrawScope.drawCover(
  image: ImageBitmap,
  x: Float,
  y: Float,
  w: Float,
  h: Float,
  alpha: Float,
) {
  val scale = max(w / image.width, h / image.height)
  val sw = (w / scale).toInt().coerceIn(1, image.width)
  val sh = (h / scale).toInt().coerceIn(1, image.height)
  drawImage(
    image = image,
    srcOffset = IntOffset((image.width - sw) / 2, (image.height - sh) / 2),
    srcSize = IntSize(sw, sh),
    dstOffset = IntOffset(x.toInt(), y.toInt()),
    dstSize = IntSize(w.toInt(), h.toInt()),
    alpha = alpha,
  )
}

private fun DrawScope.cachedText(
  cache: HashMap<String, TextLayoutResult>,
  measurer: TextMeasurer,
  key: String,
  text: String,
  sizeUnits: Float,
  weight: FontWeight,
  color: Color,
  width: Float,
  maxLines: Int,
): TextLayoutResult =
  cache.getOrPut(key) {
    measurer.measure(
      text = text,
      style = TextStyle(fontSize = sizeUnits.toSp(), fontWeight = weight, color = color, lineHeight = (sizeUnits * 1.25f).toSp()),
      overflow = TextOverflow.Ellipsis,
      maxLines = maxLines,
      constraints = Constraints(maxWidth = width.toInt().coerceAtLeast(1)),
      density = this,
    )
  }

private fun DrawScope.drawPageCard(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  selected: String?,
  measurer: TextMeasurer,
  cache: HashMap<String, TextLayoutResult>,
  palette: GraphPalette,
) {
  cardFrame(n, zoom, alpha, palette)
  val e = n.entry
  val pad = 14f
  val width = n.size.width - pad * 2
  drawRect(kindAccent(e.kind), Offset(n.left + pad, n.top + 12f), Size(18f, 3f), alpha = alpha)
  val meta = listOf(e.kind, e.category).filter { it.isNotBlank() }.joinToString(" · ").uppercase()
  val badge =
    buildList {
      if (e.kind == "task" && e.taskStatus.isNotBlank()) add(e.taskStatus + if (e.priority.isNotBlank() && e.priority != "normal") " · " + e.priority else "")
      if (e.status != "published") add(e.status)
      if (e.attachmentCount > 0) add("${e.attachmentCount} files")
    }.joinToString(" · ").uppercase()
  val metaLayout = cachedText(cache, measurer, "m|${e.id}", meta, 9.5f, FontWeight.Bold, palette.muted, width * 0.6f, 1)
  drawText(metaLayout, topLeft = Offset(n.left + pad + 24f, n.top + 8f), alpha = alpha)
  if (badge.isNotEmpty()) {
    val badgeLayout = cachedText(cache, measurer, "bd|${e.id}", badge, 9.5f, FontWeight.Bold, if (e.priority == "urgent" || e.taskStatus == "blocked") Color(0xFFC4472F) else palette.muted, width * 0.45f, 1)
    drawText(badgeLayout, topLeft = Offset(n.left + n.size.width - pad - badgeLayout.size.width, n.top + 8f), alpha = alpha)
  }
  val title = listOf(e.icon, e.title).filter { it.isNotBlank() }.joinToString(" ")
  val titleLayout = cachedText(cache, measurer, "t|${e.id}", title, 16f, FontWeight.SemiBold, palette.text, width, 2)
  drawText(titleLayout, topLeft = Offset(n.left + pad, n.top + 26f), alpha = alpha)
  val tags = e.tags.take(4)
  val bodyTop = n.top + 28f + titleLayout.size.height
  val bodyLines = if (titleLayout.lineCount > 1) (if (tags.isEmpty()) 3 else 2) else (if (tags.isEmpty()) 4 else 3)
  val blurb = e.graphBlurb()
  val bodyLayout =
    cachedText(cache, measurer, "b|${e.id}|$bodyLines", blurb.ifBlank { "No summary yet" }, 12.5f, FontWeight.Normal, if (e.summary.isNotBlank()) palette.text.copy(alpha = 0.8f) else palette.muted, width, bodyLines)
  drawText(bodyLayout, topLeft = Offset(n.left + pad, bodyTop), alpha = alpha)
  if (tags.isNotEmpty()) {
    val tagLayout = cachedText(cache, measurer, "g|${e.id}", tags.joinToString("  ") { "#$it" }, 10.5f, FontWeight.SemiBold, palette.accent, width, 1)
    drawText(tagLayout, topLeft = Offset(n.left + pad, n.top + n.size.height - 12f - tagLayout.size.height), alpha = alpha)
  }
  selectionRing(n, zoom, selected)
}

private fun DrawScope.drawImageCard(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  selected: String?,
  thumbs: Map<String, ImageBitmap>,
  thumbFailed: Map<String, Boolean>,
  measurer: TextMeasurer,
  cache: HashMap<String, TextLayoutResult>,
  palette: GraphPalette,
) {
  cardFrame(n, zoom, alpha, palette)
  val e = n.entry
  val file = e.attachments.firstOrNull()
  val thumbHeight = n.size.height - 40f
  val thumb = file?.let { thumbs[it.objectKey] }
  clipRect(n.left, n.top, n.left + n.size.width, n.top + thumbHeight) {
    if (thumb != null) {
      drawCover(thumb, n.left, n.top, n.size.width, thumbHeight, alpha)
    } else {
      drawRect(palette.placeholder, Offset(n.left, n.top), Size(n.size.width, thumbHeight), alpha = alpha)
      val label =
        when {
          file == null -> "Image"
          file.size > 15L * 1024 * 1024 -> "Large image · ${formatSize(file.size)}"
          thumbFailed[file.objectKey] == true -> "Preview unavailable"
          zoom < 0.45f -> "Image"
          else -> "Loading image…"
        }
      val waiting = cachedText(cache, measurer, "w|${e.id}|$label", label, 11f, FontWeight.Medium, palette.muted, n.size.width - 20f, 1)
      drawText(waiting, topLeft = Offset(n.x - waiting.size.width / 2f, n.top + thumbHeight / 2f - waiting.size.height / 2f), alpha = alpha)
    }
  }
  val title = cachedText(cache, measurer, "it|${e.id}", e.title, 13f, FontWeight.SemiBold, palette.text, n.size.width - 24f, 1)
  drawText(title, topLeft = Offset(n.left + 12f, n.top + thumbHeight + 5f), alpha = alpha)
  if (file != null) {
    val more = if (e.attachmentCount > 1) " · +${e.attachmentCount - 1} more" else ""
    val sub = cachedText(cache, measurer, "is|${e.id}", extensionOf(file.filename) + " · " + formatSize(file.size) + more, 10.5f, FontWeight.Normal, palette.muted, n.size.width - 24f, 1)
    drawText(sub, topLeft = Offset(n.left + 12f, n.top + thumbHeight + 7f + title.size.height), alpha = alpha)
  }
  selectionRing(n, zoom, selected)
}

private fun DrawScope.drawFileCard(
  n: GraphNode,
  zoom: Float,
  alpha: Float,
  selected: String?,
  measurer: TextMeasurer,
  cache: HashMap<String, TextLayoutResult>,
  palette: GraphPalette,
) {
  cardFrame(n, zoom, alpha, palette)
  val e = n.entry
  val file = e.attachments.firstOrNull()
  val ext = extensionOf(file?.filename.orEmpty())
  val bx = n.left + 14f
  val by = n.top + 16f
  val bw = 52f
  val bh = n.size.height - 32f
  val fold = 13f
  val page =
    Path().apply {
      moveTo(bx, by)
      lineTo(bx + bw - fold, by)
      lineTo(bx + bw, by + fold)
      lineTo(bx + bw, by + bh)
      lineTo(bx, by + bh)
      close()
    }
  drawPath(page, extensionColor(ext), alpha = alpha)
  val corner =
    Path().apply {
      moveTo(bx + bw - fold, by)
      lineTo(bx + bw - fold, by + fold)
      lineTo(bx + bw, by + fold)
      close()
    }
  drawPath(corner, Color.White.copy(alpha = 0.45f), alpha = alpha)
  val extLayout = cachedText(cache, measurer, "x|${e.id}", ext, if (ext.length > 4) 10f else 12f, FontWeight.ExtraBold, Color.White, bw, 1)
  drawText(extLayout, topLeft = Offset(bx + bw / 2f - extLayout.size.width / 2f, by + bh - 10f - extLayout.size.height), alpha = alpha)
  val tx = bx + bw + 12f
  val tw = n.left + n.size.width - tx - 12f
  val title = cachedText(cache, measurer, "ft|${e.id}", e.title, 14f, FontWeight.SemiBold, palette.text, tw, 2)
  drawText(title, topLeft = Offset(tx, n.top + 16f), alpha = alpha)
  if (file != null) {
    val files = if (e.attachmentCount > 1) " · ${e.attachmentCount} files" else ""
    val sub = cachedText(cache, measurer, "fs|${e.id}", file.filename + "\n" + formatSize(file.size) + files, 10.5f, FontWeight.Normal, palette.muted, tw, 2)
    drawText(sub, topLeft = Offset(tx, n.top + 20f + title.size.height), alpha = alpha)
  }
  selectionRing(n, zoom, selected)
}

@Composable
private fun GraphInspector(
  entry: SomarkEntry,
  graph: SomarkGraph,
  visibleLinks: Int,
  thumb: ImageBitmap?,
  focus: Boolean,
  modifier: Modifier = Modifier,
  onOpen: () -> Unit,
  onClose: () -> Unit,
  onFocus: () -> Unit,
  onCentre: () -> Unit,
  onTag: (String) -> Unit,
  onGoTo: (String) -> Unit,
) {
  val titles = remember(graph) { graph.nodes.associate { it.id to it.title } }
  val links =
    remember(graph, entry.id) {
      graph.edges.mapNotNull { edge ->
        when {
          edge.sourceId == entry.id && edge.targetId != null -> Triple("→ " + edge.relation.replace('_', ' '), edge.targetId, titles[edge.targetId])
          edge.targetId == entry.id -> Triple("← " + edge.relation.replace('_', ' '), edge.sourceId, titles[edge.sourceId])
          else -> null
        }
      }
    }
  ClawPanel(
    modifier = modifier.heightIn(max = 300.dp),
    verticalArrangement = Arrangement.spacedBy(6.dp),
    color = ClawTheme.colors.surfaceRaised,
  ) {
    Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = listOf(entry.kind, entry.category, entry.status.takeIf { it != "published" }).filterNotNull().joinToString(" · ").uppercase(),
          modifier = Modifier.weight(1f),
          style = ClawTheme.type.captionSmall,
          color = ClawTheme.colors.textMuted,
        )
        ClawPill(text = "✕", onClick = onClose)
      }
      Text(text = listOf(entry.icon, entry.title).filter { it.isNotBlank() }.joinToString(" "), style = ClawTheme.type.section, color = ClawTheme.colors.text)
      val file = entry.attachments.firstOrNull()
      if (thumb != null) {
        Image(
          bitmap = thumb,
          contentDescription = entry.title,
          contentScale = ContentScale.Fit,
          modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp).clip(RoundedCornerShape(10.dp)),
        )
      } else if (file != null && entry.graphForm() == SomarkNodeForm.File) {
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
          val ext = extensionOf(file.filename)
          Box(
            modifier = Modifier.size(40.dp, 48.dp).clip(RoundedCornerShape(6.dp)).background(extensionColor(ext)),
            contentAlignment = Alignment.Center,
          ) { Text(text = ext, style = ClawTheme.type.captionSmall, color = Color.White) }
          Column {
            Text(text = file.filename, style = ClawTheme.type.caption, color = ClawTheme.colors.text)
            Text(text = formatSize(file.size), style = ClawTheme.type.captionSmall, color = ClawTheme.colors.textMuted)
          }
        }
      }
      val blurb = entry.graphBlurb()
      Text(
        text = blurb.ifBlank { nativeString("No summary yet.") },
        style = ClawTheme.type.body,
        color = ClawTheme.colors.textMuted,
        maxLines = 5,
        overflow = TextOverflow.Ellipsis,
      )
      if (entry.tags.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
          entry.tags.forEach { tag -> ClawPill(text = "#$tag", onClick = { onTag(tag) }) }
        }
      }
      val shown = if (visibleLinks != links.size) nativeString(" (\$shown shown)", visibleLinks) else ""
      Text(
        text = nativeString("\$links links", links.size) + shown + (entry.updatedAt?.take(10)?.let { " · " + nativeString("updated \$date", it) } ?: ""),
        style = ClawTheme.type.caption,
        color = ClawTheme.colors.textMuted,
      )
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ClawPrimaryButton(text = nativeString("Open page"), onClick = onOpen)
        ClawSecondaryButton(text = if (focus) nativeString("Show all") else nativeString("Focus here"), onClick = onFocus)
        ClawSecondaryButton(text = nativeString("Centre"), onClick = onCentre)
      }
      links.take(20).forEach { (relation, id, title) ->
        Column(
          modifier =
            Modifier
              .fillMaxWidth()
              .clip(RoundedCornerShape(ClawTheme.radii.row))
              .clickable { onGoTo(id) }
              .heightIn(min = ClawTheme.spacing.touchTarget)
              .padding(horizontal = 6.dp, vertical = 4.dp),
        ) {
          Text(text = relation.uppercase(), style = ClawTheme.type.captionSmall, color = ClawTheme.colors.textSubtle)
          Text(text = title ?: id, style = ClawTheme.type.body, color = ClawTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
      }
    }
  }
}

@Composable
private fun FilterSection(
  title: String,
  content: @Composable () -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Text(text = title.uppercase(), style = ClawTheme.type.captionSmall, color = ClawTheme.colors.textMuted)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
  }
}

private fun <T> Set<T>.toggle(value: T): Set<T> = if (value in this) this - value else this + value

@Composable
private fun GraphFilterSheet(
  graph: SomarkGraph,
  filters: SomarkGraphFilters,
  onChange: (SomarkGraphFilters) -> Unit,
) {
  var tagQuery by remember { mutableStateOf("") }

  fun count(values: List<String>): Map<String, Int> = values.groupingBy { it }.eachCount()
  val formCounts = remember(graph) { graph.nodes.groupingBy { it.graphForm() }.eachCount() }
  val kindCounts = remember(graph) { count(graph.nodes.map { it.kind }) }
  val categoryCounts = remember(graph) { count(graph.nodes.map { it.category }) }
  val statusCounts = remember(graph) { count(graph.nodes.map { it.status }) }
  val tagCounts = remember(graph) { count(graph.nodes.flatMap { it.tags }) }
  val relationCounts = remember(graph) { count(graph.edges.filter { it.targetId != null }.map { it.relation }) }
  val topics =
    remember(graph) {
      val parents = graph.nodes.mapNotNull { it.parentId }.toSet()
      graph.nodes.filter { it.id in parents }.sortedBy { it.title.lowercase() }
    }
  val tasks = remember(graph) { graph.nodes.filter { it.kind == "task" } }

  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(14.dp),
  ) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(text = nativeString("Graph filters"), style = ClawTheme.type.title, color = ClawTheme.colors.text, modifier = Modifier.weight(1f))
      ClawSecondaryButton(text = nativeString("Reset"), onClick = { onChange(SomarkGraphFilters(query = filters.query)) })
    }
    FilterSection(nativeString("Show")) {
      listOf(SomarkNodeForm.Page to nativeString("Pages"), SomarkNodeForm.Image to nativeString("Images"), SomarkNodeForm.File to nativeString("Files")).forEach { (form, label) ->
        ClawPill(text = "$label · ${formCounts[form] ?: 0}", selected = form in filters.forms, onClick = { onChange(filters.copy(forms = filters.forms.toggle(form))) })
      }
    }
    FilterSection(nativeString("Type")) {
      SomarkVaultSchema.kinds.forEach { k ->
        ClawPill(text = "$k · ${kindCounts[k] ?: 0}", selected = k in filters.kinds, onClick = { onChange(filters.copy(kinds = filters.kinds.toggle(k))) })
      }
    }
    FilterSection(nativeString("Category")) {
      SomarkVaultSchema.categories.forEach { c ->
        ClawPill(text = "$c · ${categoryCounts[c] ?: 0}", selected = c in filters.categories, onClick = { onChange(filters.copy(categories = filters.categories.toggle(c))) })
      }
    }
    FilterSection(nativeString("Status")) {
      listOf("published", "draft", "archived").forEach { st ->
        ClawPill(text = "$st · ${statusCounts[st] ?: 0}", selected = st in filters.statuses, onClick = { onChange(filters.copy(statuses = filters.statuses.toggle(st))) })
      }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(text = nativeString("Tags").uppercase(), style = ClawTheme.type.captionSmall, color = ClawTheme.colors.textMuted)
      ClawTextField(value = tagQuery, onValueChange = { tagQuery = it }, placeholder = nativeString("Find a tag"))
      val q = tagQuery.trim().lowercase()
      val list =
        (
          filters.tags.toList() +
            tagCounts.keys
              .filter { q.isEmpty() || it.lowercase().contains(q) }
              .sortedByDescending { tagCounts[it] ?: 0 }
              .take(30)
        ).distinct()
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ClawPill(
          text = if (filters.matchAllTags) nativeString("Match all") else nativeString("Match any"),
          selected = filters.matchAllTags,
          onClick = { onChange(filters.copy(matchAllTags = !filters.matchAllTags)) },
        )
        list.forEach { tag ->
          ClawPill(text = "#$tag · ${tagCounts[tag] ?: 0}", selected = tag in filters.tags, onClick = { onChange(filters.copy(tags = filters.tags.toggle(tag))) })
        }
      }
    }
    if (topics.isNotEmpty()) {
      FilterSection(nativeString("Topic")) {
        ClawPill(text = nativeString("Whole vault"), selected = filters.topicId == null, onClick = { onChange(filters.copy(topicId = null)) })
        topics.take(40).forEach { t ->
          ClawPill(text = t.title, selected = filters.topicId == t.id, onClick = { onChange(filters.copy(topicId = if (filters.topicId == t.id) null else t.id)) })
        }
      }
    }
    FilterSection(nativeString("Date")) {
      listOf(
        SomarkDateField.Updated to nativeString("Updated"),
        SomarkDateField.Created to nativeString("Created"),
        SomarkDateField.Occurred to nativeString("Occurred"),
        SomarkDateField.Due to nativeString("Due"),
      ).forEach { (field, label) ->
        ClawPill(text = label, selected = filters.dateField == field, onClick = { onChange(filters.copy(dateField = field)) })
      }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      val today = LocalDate.now()
      listOf(7L to nativeString("7 days"), 30L to nativeString("30 days"), 90L to nativeString("90 days"), 365L to nativeString("1 year")).forEach { (days, label) ->
        val from = today.minusDays(days).toString()
        ClawPill(text = label, selected = filters.fromDate == from && filters.toDate == null, onClick = { onChange(filters.copy(fromDate = from, toDate = null)) })
      }
      ClawPill(text = nativeString("Any time"), selected = filters.fromDate == null && filters.toDate == null, onClick = { onChange(filters.copy(fromDate = null, toDate = null)) })
    }
    FilterSection(nativeString("Connections")) {
      listOf(SomarkConnectivity.Any to nativeString("All"), SomarkConnectivity.Linked to nativeString("Linked only"), SomarkConnectivity.Orphans to nativeString("Orphans only")).forEach { (c, label) ->
        ClawPill(text = label, selected = filters.connectivity == c, onClick = { onChange(filters.copy(connectivity = c)) })
      }
      listOf(0, 2, 3, 5, 10).forEach { m ->
        ClawPill(
          text = if (m == 0) nativeString("Any number of links") else nativeString("\$count+ links", m),
          selected = filters.minLinks == m,
          onClick = { onChange(filters.copy(minLinks = m)) },
        )
      }
    }
    FilterSection(nativeString("Relationships")) {
      ClawPill(text = nativeString("Topic hierarchy"), selected = filters.showHierarchy, onClick = { onChange(filters.copy(showHierarchy = !filters.showHierarchy)) })
      (listOf("wikilink") + SomarkVaultSchema.relationTypes).forEach { r ->
        ClawPill(text = r.replace('_', ' ') + " · ${relationCounts[r] ?: 0}", selected = r in filters.relations, onClick = { onChange(filters.copy(relations = filters.relations.toggle(r))) })
      }
    }
    if (tasks.isNotEmpty()) {
      FilterSection(nativeString("Tasks")) {
        SomarkVaultSchema.taskStatuses.forEach { st ->
          ClawPill(text = st, selected = st in filters.taskStatuses, onClick = { onChange(filters.copy(taskStatuses = filters.taskStatuses.toggle(st))) })
        }
        SomarkVaultSchema.priorities.forEach { p ->
          ClawPill(text = p, selected = p in filters.priorities, onClick = { onChange(filters.copy(priorities = filters.priorities.toggle(p))) })
        }
      }
    }
    FilterSection(nativeString("Focus")) {
      ClawPill(text = nativeString("Selected entry's neighbourhood"), selected = filters.focus, onClick = { onChange(filters.copy(focus = !filters.focus)) })
      (1..3).forEach { d -> ClawPill(text = nativeString("Depth \$depth", d), selected = filters.depth == d, onClick = { onChange(filters.copy(depth = d)) }) }
      ClawPill(text = nativeString("Search shows linked entries"), selected = filters.searchNeighbours, onClick = { onChange(filters.copy(searchNeighbours = !filters.searchNeighbours)) })
    }
    Spacer(modifier = Modifier.padding(bottom = 24.dp))
  }
}
