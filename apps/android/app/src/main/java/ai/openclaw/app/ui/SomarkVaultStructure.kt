package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkContext
import ai.openclaw.app.somark.vault.SomarkContextDetail
import ai.openclaw.app.somark.vault.SomarkContextDraft
import ai.openclaw.app.somark.vault.SomarkEntry
import ai.openclaw.app.somark.vault.SomarkGraph
import ai.openclaw.app.somark.vault.SomarkGraphPoint
import ai.openclaw.app.somark.vault.SomarkHistory
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.somark.vault.SomarkVaultSchema
import ai.openclaw.app.somark.vault.somarkContextPrompt
import ai.openclaw.app.somark.vault.somarkGraphLayout
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawPlainIconButton
import ai.openclaw.app.ui.design.ClawPrimaryButton
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.hypot

private val kindColors =
  mapOf(
    "page" to Color(0xFFD9FF8F),
    "project" to Color(0xFF1F5C46),
    "note" to Color(0xFFF4C77B),
    "task" to Color(0xFFF07C42),
    "decision" to Color(0xFFC5B5EE),
    "meeting" to Color(0xFF8ED6D0),
    "reference" to Color(0xFFA9C5E8),
    "document" to Color(0xFFD7C7A7),
  )

private fun kindColor(kind: String): Color = kindColors[kind] ?: Color(0xFFD9D4C8)

/** The whole vault as a network, like the web Graph view: tap a node to inspect, pinch and drag to explore. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VaultGraphView(
  api: SomarkVaultApi,
  nonce: Int,
  onOpen: (String) -> Unit,
) {
  var graph by remember { mutableStateOf<SomarkGraph?>(null) }
  var layout by remember { mutableStateOf<Map<String, SomarkGraphPoint>>(emptyMap()) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var kind by remember { mutableStateOf<String?>(null) }
  var selected by remember { mutableStateOf<String?>(null) }
  var scale by remember { mutableFloatStateOf(1f) }
  var pan by remember { mutableStateOf(Offset.Zero) }

  LaunchedEffect(nonce) {
    errorText = null
    try {
      val loaded = api.graph(limit = 300)
      graph = loaded
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  val data = graph
  val nodes = data?.nodes?.filter { kind == null || it.kind == kind }.orEmpty()
  val nodeIds = nodes.map { it.id }.toSet()
  val edges = data?.edges?.filter { it.targetId != null && it.sourceId in nodeIds && it.targetId in nodeIds }.orEmpty()

  LaunchedEffect(data, kind) {
    if (data == null) return@LaunchedEffect
    layout = withContext(Dispatchers.Default) { somarkGraphLayout(nodes.map { it.id }, edges.map { it.sourceId to it.targetId!! }) }
    selected = null
  }

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    errorText?.let { ClawEmptyState(title = nativeString("Graph unavailable"), body = it) }
    if (data == null && errorText == null) ClawLoadingState(title = nativeString("Loading graph"))
    if (data != null) {
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ClawPill(text = nativeString("All kinds"), selected = kind == null, onClick = { kind = null })
        SomarkVaultSchema.kinds.forEach { k -> ClawPill(text = k, selected = kind == k, onClick = { kind = if (kind == k) null else k }) }
      }
      Text(
        text = nativeString("\${nodes} pages · \$links links", nodes.size, edges.size),
        style = ClawTheme.type.caption,
        color = ClawTheme.colors.textMuted,
      )
      val edgeColor = ClawTheme.colors.borderStrong
      val selectedColor = ClawTheme.colors.accent
      Canvas(
        modifier =
          Modifier
            .fillMaxWidth()
            .height(420.dp)
            .clip(RoundedCornerShape(ClawTheme.radii.panel))
            .background(ClawTheme.colors.surface)
            .border(1.dp, ClawTheme.colors.border, RoundedCornerShape(ClawTheme.radii.panel))
            .pointerInput(layout) {
              detectTransformGestures { _, panChange, zoom, _ ->
                scale = (scale * zoom).coerceIn(0.3f, 6f)
                pan += panChange
              }
            }.pointerInput(layout, scale, pan) {
              detectTapGestures { tap ->
                val base = size.width.coerceAtMost(size.height) / 1100f
                val center = Offset(size.width / 2f, size.height / 2f) + pan
                selected =
                  layout.minByOrNull { (_, p) -> hypot(center.x + p.x * base * scale - tap.x, center.y + p.y * base * scale - tap.y) }
                    ?.takeIf { (_, p) -> hypot(center.x + p.x * base * scale - tap.x, center.y + p.y * base * scale - tap.y) < 28.dp.toPx() }
                    ?.key
              }
            },
      ) {
        val base = size.width.coerceAtMost(size.height) / 1100f
        val center = Offset(size.width / 2f, size.height / 2f) + pan
        fun at(id: String): Offset? = layout[id]?.let { center + Offset(it.x * base * scale, it.y * base * scale) }
        edges.forEach { edge ->
          val a = at(edge.sourceId) ?: return@forEach
          val b = at(edge.targetId!!) ?: return@forEach
          val touches = selected != null && (edge.sourceId == selected || edge.targetId == selected)
          drawLine(if (touches) selectedColor else edgeColor, a, b, strokeWidth = if (touches) 3f else 1.2f)
        }
        nodes.forEach { node ->
          val p = at(node.id) ?: return@forEach
          val radius = if (node.id == selected) 11.dp.toPx() else 7.dp.toPx()
          if (node.id == selected) drawCircle(selectedColor, radius + 3.dp.toPx(), p)
          drawCircle(kindColor(node.kind), radius, p)
        }
      }
      val pick = nodes.firstOrNull { it.id == selected }
      if (pick != null) {
        ClawPanel(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(text = pick.title, style = ClawTheme.type.section, color = ClawTheme.colors.text)
          Text(text = nativeString("\${kind} · \$category", pick.kind, pick.category), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
          if (pick.summary.isNotBlank()) Text(text = pick.summary, style = ClawTheme.type.body, color = ClawTheme.colors.textMuted)
          val links = edges.count { it.sourceId == pick.id || it.targetId == pick.id }
          Text(text = nativeString("\$count connections", links), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
          ClawSecondaryButton(text = nativeString("Open page"), onClick = { onOpen(pick.id) })
        }
      } else {
        Text(text = nativeString("Tap a dot to see the page. Pinch to zoom, drag to move."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle)
      }
      if (data.truncated) {
        Text(text = nativeString("Showing the 300 most recently updated pages."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle)
      }
    }
  }
}

/** Chat contexts list: durable memory, instructions and a selected document set for a chat model. */
@Composable
internal fun VaultContextsList(
  contexts: List<SomarkContext>?,
  errorText: String?,
  onOpen: (String) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    errorText?.let { ClawEmptyState(title = nativeString("Contexts unavailable"), body = it) }
    if (contexts == null && errorText == null) ClawLoadingState(title = nativeString("Loading contexts"))
    if (contexts != null && contexts.isEmpty()) {
      ClawEmptyState(title = nativeString("No chat contexts"), body = nativeString("A context gives a chat model memory, instructions and a chosen set of pages."))
    }
    contexts.orEmpty().forEach { context ->
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(ClawTheme.radii.row))
            .clickable { onOpen(context.id) }
            .heightIn(min = ClawTheme.spacing.touchTarget)
            .padding(horizontal = 10.dp, vertical = 8.dp),
      ) {
        Text(text = context.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
        val meta = listOfNotNull(context.rootTitle, nativeString("\$count documents", context.entryCount)).joinToString(" · ")
        Text(text = meta, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        if (context.description.isNotBlank()) Text(text = context.description, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted, maxLines = 2)
      }
    }
  }
}

/** One chat context: edit its memory and instructions, choose its documents, copy the loading prompt. */
@Composable
internal fun VaultContextScreen(
  api: SomarkVaultApi,
  id: String?,
  workspace: List<SomarkEntry>,
  onBack: () -> Unit,
  onSaved: (String) -> Unit,
  onOpenPage: (String) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var detail by remember(id) { mutableStateOf<SomarkContextDetail?>(null) }
  var title by remember(id) { mutableStateOf("") }
  var description by remember(id) { mutableStateOf("") }
  var memory by remember(id) { mutableStateOf("") }
  var instructions by remember(id) { mutableStateOf("") }
  var rootId by remember(id) { mutableStateOf<String?>(null) }
  var selection by remember(id) { mutableStateOf<List<String>>(emptyList()) }
  var errorText by remember(id) { mutableStateOf<String?>(null) }
  var saving by remember { mutableStateOf(false) }
  var picking by remember { mutableStateOf(false) }
  var pickingRoot by remember { mutableStateOf(false) }

  LaunchedEffect(id) {
    if (id == null) return@LaunchedEffect
    try {
      val loaded = api.context(id)
      detail = loaded
      title = loaded.context.title
      description = loaded.context.description
      memory = loaded.context.memory
      instructions = loaded.context.instructions
      rootId = loaded.context.rootEntryId
      selection = loaded.entries.map { it.id }
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  fun save() {
    if (title.isBlank()) {
      errorText = nativeString("A title is required.")
      return
    }
    saving = true
    errorText = null
    scope.launch {
      try {
        val draft = SomarkContextDraft(title, description, memory, instructions, rootId)
        val savedId = if (id == null) api.createContext(draft) else id.also { api.updateContext(it, draft) }
        api.setContextSelection(savedId, selection)
        onSaved(savedId)
      } catch (error: SomarkVaultException) {
        errorText = error.message
      } finally {
        saving = false
      }
    }
  }

  val titles = workspace.associate { it.id to it.title } + detail?.entries.orEmpty().associate { it.id to it.title }
  LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawPlainIconButton(icon = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = nativeString("Back"), onClick = onBack)
        Text(
          text = if (id == null) nativeString("New chat context") else nativeString("Chat context"),
          style = ClawTheme.type.title,
          color = ClawTheme.colors.text,
          modifier = Modifier.weight(1f),
        )
        ClawPrimaryButton(text = nativeString("Save"), onClick = ::save, enabled = !saving, loading = saving)
      }
    }
    errorText?.let { message -> item { Text(text = message, style = ClawTheme.type.body, color = ClawTheme.colors.danger) } }
    if (id != null && detail == null && errorText == null) item { ClawLoadingState(title = nativeString("Loading context")) }
    detail?.context?.let { loaded ->
      item {
        ClawSecondaryButton(
          text = nativeString("Copy chat prompt"),
          onClick = { context.copyTextWithConfirmation(nativeString("Somark context prompt"), somarkContextPrompt(loaded), nativeString("Prompt copied")) },
        )
      }
    }
    item { ClawTextField(value = title, onValueChange = { title = it }, placeholder = nativeString("Title"), label = nativeString("Title")) }
    item { ClawTextField(value = description, onValueChange = { description = it }, placeholder = nativeString("Purpose and boundary"), label = nativeString("Description"), minLines = 2) }
    item { ClawTextField(value = memory, onValueChange = { memory = it }, placeholder = nativeString("Durable facts, decisions, vocabulary, constraints"), label = nativeString("Memory"), minLines = 5) }
    item { ClawTextField(value = instructions, onValueChange = { instructions = it }, placeholder = nativeString("How the model should reason, cite and edit"), label = nativeString("Instructions"), minLines = 4) }
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = nativeString("Root page"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        ClawPill(text = rootId?.let { titles[it] ?: it } ?: nativeString("No root page"), onClick = { pickingRoot = true })
      }
    }
    item {
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
          text = nativeString("Selected documents · \$count of 50", selection.size),
          style = ClawTheme.type.section,
          color = ClawTheme.colors.text,
          modifier = Modifier.weight(1f),
        )
        ClawSecondaryButton(text = nativeString("Choose"), onClick = { picking = true })
      }
    }
    if (selection.isEmpty()) item { Text(text = nativeString("No documents selected."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle) }
    items(selection, key = { "sel-$it" }) { entryId ->
      Text(
        text = titles[entryId] ?: entryId,
        style = ClawTheme.type.body,
        color = ClawTheme.colors.text,
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(ClawTheme.radii.row))
            .clickable { onOpenPage(entryId) }
            .padding(horizontal = 10.dp, vertical = 10.dp),
      )
    }
  }

  if (picking) {
    VaultMultiPicker(
      entries = workspace,
      selected = selection,
      onDone = {
        selection = it
        picking = false
      },
      onDismiss = { picking = false },
    )
  }
  if (pickingRoot) {
    VaultEntryPicker(
      title = nativeString("Root page"),
      entries = workspace.filter { it.kind != "task" },
      noneLabel = nativeString("No root page"),
      onPick = {
        rootId = it
        pickingRoot = false
      },
      onDismiss = { pickingRoot = false },
    )
  }
}

@Composable
private fun VaultMultiPicker(
  entries: List<SomarkEntry>,
  selected: List<String>,
  onDone: (List<String>) -> Unit,
  onDismiss: () -> Unit,
) {
  var chosen by remember { mutableStateOf(selected) }
  var filter by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(nativeString("Choose documents")) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawTextField(value = filter, onValueChange = { filter = it }, placeholder = nativeString("Filter pages"))
        Text(text = nativeString("\$count of 50 selected", chosen.size), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        LazyColumn(modifier = Modifier.heightIn(max = 380.dp)) {
          val term = filter.trim().lowercase()
          items(entries.filter { term.isEmpty() || it.title.lowercase().contains(term) }.sortedBy { it.title.lowercase() }, key = { it.id }) { entry ->
            val on = entry.id in chosen
            Row(
              modifier =
                Modifier.fillMaxWidth().clickable {
                  chosen = if (on) chosen - entry.id else if (chosen.size < 50) chosen + entry.id else chosen
                },
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Checkbox(checked = on, onCheckedChange = null)
              Column {
                Text(text = entry.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
                Text(text = nativeString("\${kind} · \$category", entry.kind, entry.category), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
              }
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = { onDone(chosen) }) { Text(nativeString("Done")) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(nativeString("Cancel")) } },
  )
}

/** Pick one page, or none. */
@Composable
internal fun VaultEntryPicker(
  title: String,
  entries: List<SomarkEntry>,
  noneLabel: String?,
  onPick: (String?) -> Unit,
  onDismiss: () -> Unit,
) {
  var filter by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawTextField(value = filter, onValueChange = { filter = it }, placeholder = nativeString("Filter pages"))
        LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
          if (noneLabel != null) {
            item {
              Text(
                text = noneLabel,
                style = ClawTheme.type.body,
                color = ClawTheme.colors.text,
                modifier = Modifier.fillMaxWidth().clickable { onPick(null) }.padding(vertical = 10.dp),
              )
            }
          }
          val term = filter.trim().lowercase()
          items(entries.filter { term.isEmpty() || it.title.lowercase().contains(term) }.sortedBy { it.title.lowercase() }, key = { it.id }) { entry ->
            Column(modifier = Modifier.fillMaxWidth().clickable { onPick(entry.id) }.padding(vertical = 8.dp)) {
              Text(text = entry.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
              Text(text = nativeString("\${kind} · \$category", entry.kind, entry.category), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(nativeString("Close")) } },
  )
}

/** Add a typed relationship from this page (depends_on, supports, ...). Direction matters. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun VaultRelationDialog(
  api: SomarkVaultApi,
  source: SomarkEntry,
  workspace: List<SomarkEntry>,
  onDone: () -> Unit,
  onDismiss: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var relation by remember { mutableStateOf("related_to") }
  var targetId by remember { mutableStateOf<String?>(null) }
  var note by remember { mutableStateOf("") }
  var picking by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var saving by remember { mutableStateOf(false) }
  val target = workspace.firstOrNull { it.id == targetId }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(nativeString("Add relationship")) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = source.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          SomarkVaultSchema.relationTypes.forEach { type ->
            ClawPill(text = type.replace('_', ' '), selected = relation == type, onClick = { relation = type })
          }
        }
        ClawPill(text = target?.title ?: nativeString("Choose the other page"), onClick = { picking = true })
        ClawTextField(value = note, onValueChange = { note = it }, placeholder = nativeString("Why (optional)"))
        errorText?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.danger) }
      }
    },
    confirmButton = {
      TextButton(
        enabled = targetId != null && !saving,
        onClick = {
          val chosen = targetId ?: return@TextButton
          saving = true
          scope.launch {
            try {
              api.createRelation(source.id, chosen, relation, note)
              onDone()
            } catch (error: SomarkVaultException) {
              errorText = error.message
            } finally {
              saving = false
            }
          }
        },
      ) { Text(nativeString("Add")) }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text(nativeString("Cancel")) } },
  )
  if (picking) {
    VaultEntryPicker(
      title = nativeString("Other page"),
      entries = workspace.filter { it.id != source.id },
      noneLabel = null,
      onPick = {
        targetId = it
        picking = false
      },
      onDismiss = { picking = false },
    )
  }
}

/** Revision history of a page (every edit is an immutable revision on somark.org). */
@Composable
internal fun VaultHistoryDialog(
  api: SomarkVaultApi,
  id: String,
  onDismiss: () -> Unit,
) {
  var history by remember(id) { mutableStateOf<SomarkHistory?>(null) }
  var errorText by remember(id) { mutableStateOf<String?>(null) }
  LaunchedEffect(id) {
    try {
      history = api.history(id)
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(nativeString("History")) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        errorText?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.danger) }
        LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
          items(history?.history.orEmpty(), key = { it.id }) { revision ->
            Column(modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
              Text(text = nativeString("Revision \$number · \$title", revision.revision, revision.title), style = ClawTheme.type.body, color = ClawTheme.colors.text)
              Text(
                text = listOfNotNull(revision.createdAt?.take(16)?.replace('T', ' '), revision.createdBy, revision.taskStatus?.takeIf { it.isNotEmpty() }).joinToString(" · "),
                style = ClawTheme.type.caption,
                color = ClawTheme.colors.textMuted,
              )
            }
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(nativeString("Close")) } },
  )
}
