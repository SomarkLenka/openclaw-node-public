package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkChild
import ai.openclaw.app.somark.vault.SomarkContext
import ai.openclaw.app.somark.vault.SomarkEntry
import ai.openclaw.app.somark.vault.SomarkEntryDetail
import ai.openclaw.app.somark.vault.SomarkEntryDraft
import ai.openclaw.app.somark.vault.SomarkEntryGraph
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultCredentials
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.somark.vault.SomarkVaultSchema
import ai.openclaw.app.ui.chat.ChatMarkdown
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawPlainIconButton
import ai.openclaw.app.ui.design.ClawPrimaryButton
import ai.openclaw.app.ui.design.ClawScaffold
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawSegmentedControl
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

private enum class VaultView { Graph, Pages, Tasks, Contexts, Sites, Sharing, Log }

/** Where the Vault tab is: the list, one page, or the editor for a new or existing page. */
private sealed interface VaultRoute {
  data object Home : VaultRoute

  data class Page(
    val id: String,
  ) : VaultRoute

  data class Context(
    val id: String?,
  ) : VaultRoute

  data class Site(
    val slug: String,
  ) : VaultRoute

  data class Edit(
    val id: String?,
    val revision: Int?,
    val draft: SomarkEntryDraft,
    val returnTo: VaultRoute,
  ) : VaultRoute
}

/**
 * Somark: somark.org inside the app. Reads and writes the vault through api.somark.org with the
 * token the paired gateway handed this phone (see [SomarkVaultCredentials]); no separate sign-in.
 */
@Composable
internal fun SomarkVaultScreen(
  showSidebarButton: Boolean,
  onOpenSidebar: () -> Unit,
) {
  val context = LocalContext.current
  val credentialState by SomarkVaultCredentials.state.collectAsState()
  val api = remember(context) { SomarkVaultApi(credential = { SomarkVaultCredentials.credential(context) }) }
  var route by remember { mutableStateOf<VaultRoute>(VaultRoute.Home) }
  var workspace by remember { mutableStateOf<List<SomarkEntry>>(emptyList()) }
  var workspaceNonce by remember { mutableIntStateOf(0) }

  LaunchedEffect(Unit) { SomarkVaultCredentials.refresh(context) }

  BackHandler(enabled = route != VaultRoute.Home) {
    route =
      when (val current = route) {
        is VaultRoute.Edit -> current.returnTo
        else -> VaultRoute.Home
      }
  }

  ClawScaffold(contentPadding = PaddingValues(start = 16.dp, top = 10.dp, end = 16.dp, bottom = 4.dp)) {
    when (val current = route) {
      VaultRoute.Home ->
        VaultHome(
          api = api,
          credentialState = credentialState,
          workspace = workspace,
          workspaceNonce = workspaceNonce,
          onWorkspace = { workspace = it },
          showSidebarButton = showSidebarButton,
          onOpenSidebar = onOpenSidebar,
          onOpen = { route = VaultRoute.Page(it) },
          onOpenContext = { route = VaultRoute.Context(it) },
          onOpenSite = { route = VaultRoute.Site(it) },
          onCreate = { kind ->
            route =
              if (kind == "context") VaultRoute.Context(null) else VaultRoute.Edit(null, null, SomarkEntryDraft.blank(kind), VaultRoute.Home)
          },
          onRefresh = { workspaceNonce += 1 },
        )

      is VaultRoute.Page ->
        VaultPage(
          api = api,
          id = current.id,
          workspace = workspace,
          onBack = { route = VaultRoute.Home },
          onOpen = { route = VaultRoute.Page(it) },
          onEdit = { entry -> route = VaultRoute.Edit(entry.id, entry.revision, SomarkEntryDraft.from(entry), current) },
          onAddChild = { parent ->
            route = VaultRoute.Edit(null, null, SomarkEntryDraft.blank("page", parentId = parent.id), current)
          },
          onDeleted = {
            workspaceNonce += 1
            route = VaultRoute.Home
          },
        )

      is VaultRoute.Site -> VaultSiteScreen(api = api, slug = current.slug, onBack = { route = VaultRoute.Home })

      is VaultRoute.Context ->
        VaultContextScreen(
          api = api,
          id = current.id,
          workspace = workspace,
          onBack = { route = VaultRoute.Home },
          onSaved = { route = VaultRoute.Context(it) },
          onOpenPage = { route = VaultRoute.Page(it) },
        )

      is VaultRoute.Edit ->
        VaultEditor(
          api = api,
          route = current,
          workspace = workspace,
          onCancel = { route = current.returnTo },
          onSaved = { id ->
            workspaceNonce += 1
            route = VaultRoute.Page(id)
          },
        )
    }
  }
}

@Composable
private fun VaultHome(
  api: SomarkVaultApi,
  credentialState: SomarkVaultCredentials.State,
  workspace: List<SomarkEntry>,
  workspaceNonce: Int,
  onWorkspace: (List<SomarkEntry>) -> Unit,
  showSidebarButton: Boolean,
  onOpenSidebar: () -> Unit,
  onOpen: (String) -> Unit,
  onOpenContext: (String) -> Unit,
  onOpenSite: (String) -> Unit,
  onCreate: (String) -> Unit,
  onRefresh: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var contexts by remember { mutableStateOf<List<SomarkContext>?>(null) }
  var contextsError by remember { mutableStateOf<String?>(null) }
  var view by rememberSaveable { mutableStateOf(VaultView.Graph) }
  var query by rememberSaveable { mutableStateOf("") }
  var category by rememberSaveable { mutableStateOf<String?>(null) }
  var loading by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var searchResults by remember { mutableStateOf<List<SomarkEntry>?>(null) }
  var moveError by remember { mutableStateOf<String?>(null) }

  LaunchedEffect(workspaceNonce, credentialState) {
    if (credentialState !is SomarkVaultCredentials.State.Ready) return@LaunchedEffect
    loading = true
    errorText = null
    try {
      onWorkspace(api.workspace().entries)
    } catch (error: SomarkVaultException) {
      errorText = error.message
    } finally {
      loading = false
    }
  }

  LaunchedEffect(view, workspaceNonce, credentialState) {
    if (view != VaultView.Contexts || credentialState !is SomarkVaultCredentials.State.Ready) return@LaunchedEffect
    contextsError = null
    contexts =
      try {
        api.contexts()
      } catch (error: SomarkVaultException) {
        contextsError = error.message
        null
      }
  }

  // Server search covers page bodies, which the workspace listing leaves out.
  LaunchedEffect(query, workspaceNonce) {
    val term = query.trim()
    if (term.length < 2) {
      searchResults = null
      return@LaunchedEffect
    }
    delay(300)
    searchResults =
      try {
        api.search(term)
      } catch (error: SomarkVaultException) {
        errorText = error.message
        null
      }
  }

  LazyColumn(
    modifier = Modifier.fillMaxSize(),
    verticalArrangement = Arrangement.spacedBy(8.dp),
    contentPadding = PaddingValues(bottom = 16.dp),
  ) {
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showSidebarButton) ClawPlainIconButton(icon = Icons.Filled.Menu, contentDescription = nativeString("Open sidebar"), onClick = onOpenSidebar)
        Column(modifier = Modifier.weight(1f)) {
          Text(text = nativeString("Vault"), style = ClawTheme.type.display, color = ClawTheme.colors.text)
          Text(text = nativeString("somark.org"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        }
        if (loading) {
          Box(modifier = Modifier.size(ClawTheme.spacing.touchTarget), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
          }
        } else if (credentialState is SomarkVaultCredentials.State.Ready) {
          ClawPlainIconButton(icon = Icons.Outlined.Refresh, contentDescription = nativeString("Refresh"), onClick = onRefresh)
          ClawPlainIconButton(
            icon = Icons.Filled.Add,
            contentDescription =
              when (view) {
                VaultView.Tasks -> nativeString("New task")
                VaultView.Contexts -> nativeString("New chat context")
                else -> nativeString("New page")
              },
            onClick = {
              onCreate(
                when (view) {
                  VaultView.Tasks -> "task"
                  VaultView.Contexts -> "context"
                  else -> "page"
                },
              )
            },
          )
        }
      }
    }

    when (credentialState) {
      SomarkVaultCredentials.State.Missing ->
        item {
          ClawEmptyState(
            title = nativeString("Waiting for the gateway"),
            body = nativeString("The Vault opens once the paired gateway sends this phone its somark.org token. Nothing to do here."),
          )
        }

      SomarkVaultCredentials.State.Orphaned ->
        item {
          ClawEmptyState(
            title = nativeString("Gateway no longer paired"),
            body = nativeString("The somark.org token came from a gateway this phone has forgotten, so it is not used. Pair again and the gateway will resend it."),
          )
        }

      is SomarkVaultCredentials.State.Ready -> {
        item {
          ClawSegmentedControl(
            options = VaultView.entries,
            selected = view,
            onSelect = { view = it },
            maxOptionsPerRow = 4,
            optionLabel = {
              when (it) {
                VaultView.Pages -> nativeString("Pages")
                VaultView.Tasks -> nativeString("Tasks")
                VaultView.Graph -> nativeString("Graph")
                VaultView.Contexts -> nativeString("Contexts")
                VaultView.Sites -> nativeString("Sites")
                VaultView.Sharing -> nativeString("Sharing")
                VaultView.Log -> nativeString("Log")
              }
            },
          )
        }
        errorText?.let { message -> item { ClawEmptyState(title = nativeString("Vault unavailable"), body = message) } }
        moveError?.let { message -> item { Text(text = message, style = ClawTheme.type.caption, color = ClawTheme.colors.danger) } }

        if (view == VaultView.Graph) {
          item { VaultGraphView(api = api, nonce = workspaceNonce, onOpen = onOpen, modifier = Modifier.fillParentMaxHeight(0.92f)) }
        } else if (view == VaultView.Sites) {
          item { VaultSitesList(api = api, nonce = workspaceNonce, onOpen = onOpenSite) }
        } else if (view == VaultView.Sharing) {
          item { VaultSharingView(api = api, nonce = workspaceNonce) }
        } else if (view == VaultView.Log) {
          item { VaultActivityView(api = api, nonce = workspaceNonce, onOpen = onOpen) }
        } else if (view == VaultView.Contexts) {
          item { VaultContextsList(contexts = contexts, errorText = contextsError, onOpen = onOpenContext) }
        } else if (view == VaultView.Pages) {
          item { ClawTextField(value = query, onValueChange = { query = it }, placeholder = nativeString("Search titles, text and tags")) }
          item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
              ClawPill(text = nativeString("All"), selected = category == null, onClick = { category = null })
              SomarkVaultSchema.categories.forEach { name ->
                ClawPill(text = name, selected = category == name, onClick = { category = if (category == name) null else name })
              }
            }
          }
          val pages = vaultPageList(searchResults ?: workspace.filter { it.kind != "task" }, category)
          if (pages.isEmpty() && !loading && errorText == null) {
            item { ClawEmptyState(title = nativeString("Nothing here"), body = nativeString("No pages match.")) }
          }
          val titles = workspace.associate { it.id to it.title }
          items(pages, key = { it.id }) { entry -> VaultEntryRow(entry = entry, parentTitle = entry.parentId?.let(titles::get), onClick = { onOpen(entry.id) }) }
        } else {
          val tasks = workspace.filter { it.kind == "task" }
          SomarkVaultSchema.taskStatuses.forEach { status ->
            val column = tasks.filter { it.taskStatus.ifEmpty { "todo" } == status }.sortedWith(taskOrder)
            item(key = "status-$status") {
              Text(
                text = nativeString("\${label} · \$count", taskStatusLabel(status), column.size),
                style = ClawTheme.type.section,
                color = ClawTheme.colors.text,
                modifier = Modifier.padding(top = 6.dp),
              )
            }
            items(column, key = { it.id }) { task ->
              VaultTaskCard(
                task = task,
                onOpen = { onOpen(task.id) },
                onMove = { next ->
                  moveError = null
                  scope.launch {
                    try {
                      api.patch(task.id, buildJsonObject { put("task_status", JsonPrimitive(next)) }, task.revision)
                      onRefresh()
                    } catch (error: SomarkVaultException) {
                      moveError = error.message
                      if (error.kind == SomarkVaultException.Kind.Conflict) onRefresh()
                    }
                  }
                },
              )
            }
          }
        }
      }
    }
  }
}

private val taskOrder =
  compareBy<SomarkEntry>({ -SomarkVaultSchema.priorities.indexOf(it.priority) }, { it.dueAt ?: "9999" }, { it.title.lowercase() })

internal fun vaultPageList(
  entries: List<SomarkEntry>,
  category: String?,
): List<SomarkEntry> =
  entries
    .filter { category == null || it.category == category }
    .sortedByDescending { it.updatedAt.orEmpty() }

@Composable
private fun VaultEntryRow(
  entry: SomarkEntry,
  parentTitle: String?,
  onClick: () -> Unit,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(ClawTheme.radii.row))
        .clickable(onClick = onClick)
        .heightIn(min = ClawTheme.spacing.touchTarget)
        .padding(horizontal = 10.dp, vertical = 8.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Text(
      text = listOf(entry.icon, entry.title).filter { it.isNotBlank() }.joinToString(" "),
      style = ClawTheme.type.body,
      color = ClawTheme.colors.text,
      maxLines = 2,
      overflow = TextOverflow.Ellipsis,
    )
    val meta = listOfNotNull(entry.kind, entry.category, parentTitle?.let { nativeString("in \$page", it) }, entry.status.takeIf { it != "published" }).joinToString(" · ")
    Text(text = meta, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (entry.summary.isNotBlank()) {
      Text(text = entry.summary, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
  }
}

@Composable
private fun VaultTaskCard(
  task: SomarkEntry,
  onOpen: () -> Unit,
  onMove: (String) -> Unit,
) {
  ClawPanel(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    Column(modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen), verticalArrangement = Arrangement.spacedBy(2.dp)) {
      Text(text = task.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
      val meta = listOfNotNull(task.priority.takeIf { it.isNotEmpty() && it != "normal" }, task.dueAt?.take(10)?.let { nativeString("due \$date", it) }).joinToString(" · ")
      if (meta.isNotEmpty()) Text(text = meta, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      val current = task.taskStatus.ifEmpty { "todo" }
      SomarkVaultSchema.taskStatuses.filter { it != current }.forEach { status ->
        ClawPill(text = nativeString("→ \$status", taskStatusLabel(status)), onClick = { onMove(status) })
      }
    }
  }
}

private fun taskStatusLabel(status: String): String =
  when (status) {
    "backlog" -> nativeString("Backlog")
    "todo" -> nativeString("To do")
    "doing" -> nativeString("Doing")
    "blocked" -> nativeString("Blocked")
    "done" -> nativeString("Done")
    else -> status
  }

/** Wiki links render as emphasis; the Links section below the page makes them navigable. */
internal fun vaultMarkdown(content: String): String =
  Regex("""\[\[([^\]|]+)(?:\|([^\]]+))?\]\]""").replace(content) { match ->
    val label = (match.groupValues[2].ifBlank { match.groupValues[1] }).trim()
    "**$label**"
  }

@Composable
private fun VaultPage(
  api: SomarkVaultApi,
  id: String,
  workspace: List<SomarkEntry>,
  onBack: () -> Unit,
  onOpen: (String) -> Unit,
  onEdit: (SomarkEntry) -> Unit,
  onAddChild: (SomarkEntry) -> Unit,
  onDeleted: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var detail by remember(id) { mutableStateOf<SomarkEntryDetail?>(null) }
  var graph by remember(id) { mutableStateOf<SomarkEntryGraph?>(null) }
  var errorText by remember(id) { mutableStateOf<String?>(null) }
  var confirmDelete by remember(id) { mutableStateOf(false) }
  var showHistory by remember(id) { mutableStateOf(false) }
  var addRelation by remember(id) { mutableStateOf(false) }
  var graphNonce by remember(id) { mutableIntStateOf(0) }
  var detailNonce by remember(id) { mutableIntStateOf(0) }

  LaunchedEffect(detailNonce) {
    if (detailNonce > 0) runCatching { api.entry(id) }.getOrNull()?.let { detail = it }
  }

  LaunchedEffect(graphNonce) {
    if (graphNonce > 0) graph = runCatching { api.entryGraph(id) }.getOrNull()
  }

  LaunchedEffect(id) {
    try {
      detail = api.entry(id)
      graph = runCatching { api.entryGraph(id) }.getOrNull()
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  val entry = detail?.entry
  LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawPlainIconButton(icon = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = nativeString("Back"), onClick = onBack)
        Text(
          text = entry?.let { listOf(it.icon, it.title).filter(String::isNotBlank).joinToString(" ") } ?: "",
          style = ClawTheme.type.title,
          color = ClawTheme.colors.text,
          modifier = Modifier.weight(1f),
        )
        if (entry != null) {
          ClawPlainIconButton(icon = Icons.Outlined.History, contentDescription = nativeString("History"), onClick = { showHistory = true })
          ClawPlainIconButton(icon = Icons.Outlined.Edit, contentDescription = nativeString("Edit"), onClick = { onEdit(entry) })
          ClawPlainIconButton(icon = Icons.Outlined.Delete, contentDescription = nativeString("Delete"), onClick = { confirmDelete = true })
        }
      }
    }
    errorText?.let { message -> item { ClawEmptyState(title = nativeString("Page unavailable"), body = message) } }
    if (entry == null && errorText == null) item { ClawLoadingState(title = nativeString("Loading page")) }
    if (entry != null) {
      item {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          listOfNotNull(
            entry.kind,
            entry.category,
            entry.status,
            entry.taskStatus.takeIf { entry.kind == "task" && it.isNotEmpty() }?.let(::taskStatusLabel),
            entry.priority.takeIf { entry.kind == "task" && it.isNotEmpty() },
            entry.dueAt?.take(10)?.let { nativeString("due \$date", it) },
          ).forEach { ClawPill(text = it) }
          entry.tags.forEach { ClawPill(text = nativeString("#\$tag", it)) }
        }
      }
      if (entry.summary.isNotBlank()) {
        item { Text(text = entry.summary, style = ClawTheme.type.body, color = ClawTheme.colors.textMuted) }
      }
      item {
        val content = entry.content.orEmpty()
        if (content.isBlank()) {
          Text(text = nativeString("This page has no text yet."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle)
        } else {
          ChatMarkdown(text = vaultMarkdown(content), textColor = ClawTheme.colors.text)
        }
      }
      item {
        Row(verticalAlignment = Alignment.CenterVertically) {
          Text(text = nativeString("Attachments"), style = ClawTheme.type.section, color = ClawTheme.colors.text, modifier = Modifier.weight(1f))
          VaultAttachButton(api = api, entryId = entry.id, onUploaded = { detailNonce += 1 }, onError = { errorText = it })
        }
      }
      items(detail?.attachments.orEmpty(), key = { "file-${it.id}" }) { file -> VaultAttachmentRow(api = api, file = file) }
      graph?.let { links ->
        val children = links.children
        val outgoing = links.outgoing.filter { it.targetId != null }
        val unresolved = links.outgoing.filter { it.targetId == null }
        val backlinks = links.backlinks
        item {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = nativeString("Pages inside"), style = ClawTheme.type.section, color = ClawTheme.colors.text, modifier = Modifier.weight(1f))
            ClawSecondaryButton(text = nativeString("Add page"), icon = Icons.Filled.Add, onClick = { onAddChild(entry) })
          }
        }
        items(children, key = { "child-${it.id}" }) { child: SomarkChild ->
          VaultLinkRow(title = child.title, detail = child.kind, onClick = { onOpen(child.id) })
        }
        item {
          Row(verticalAlignment = Alignment.CenterVertically) {
            Text(text = nativeString("Links to"), style = ClawTheme.type.section, color = ClawTheme.colors.text, modifier = Modifier.weight(1f))
            ClawSecondaryButton(text = nativeString("Relate"), icon = Icons.Filled.Add, onClick = { addRelation = true })
          }
        }
        if (outgoing.isNotEmpty() || unresolved.isNotEmpty()) {
          items(outgoing, key = { "out-${it.id}" }) { link ->
            Row(verticalAlignment = Alignment.CenterVertically) {
              Box(modifier = Modifier.weight(1f)) {
                VaultLinkRow(title = link.title ?: link.targetRef.orEmpty(), detail = link.relation.replace('_', ' '), onClick = { onOpen(link.targetId!!) })
              }
              // Wiki links are managed by the page text; only typed relationships can be removed here.
              if (link.relation != "wikilink") {
                ClawPlainIconButton(icon = Icons.Outlined.Close, contentDescription = nativeString("Remove relationship"), onClick = {
                  scope.launch {
                    try {
                      api.deleteRelation(link.id)
                      graphNonce += 1
                    } catch (error: SomarkVaultException) {
                      errorText = error.message
                    }
                  }
                })
              }
            }
          }
          items(unresolved, key = { "missing-${it.id}" }) { link ->
            VaultLinkRow(title = link.targetRef.orEmpty(), detail = nativeString("no page with this title yet"), onClick = null)
          }
        }
        if (backlinks.isNotEmpty()) {
          item { Text(text = nativeString("Linked from"), style = ClawTheme.type.section, color = ClawTheme.colors.text) }
          items(backlinks, key = { "back-${it.id}" }) { link ->
            VaultLinkRow(title = link.title.orEmpty(), detail = link.relation.replace('_', ' '), onClick = { link.sourceId?.let(onOpen) })
          }
        }
      }
      item {
        Text(
          text = listOfNotNull(nativeString("revision \$revision", entry.revision), entry.updatedAt?.take(16)?.replace('T', ' '), entry.updatedBy).joinToString(" · "),
          style = ClawTheme.type.captionSmall,
          color = ClawTheme.colors.textSubtle,
        )
      }
    }
  }

  if (showHistory) VaultHistoryDialog(api = api, id = id, onDismiss = { showHistory = false })
  if (addRelation && entry != null) {
    VaultRelationDialog(
      api = api,
      source = entry,
      workspace = workspace,
      onDone = {
        addRelation = false
        graphNonce += 1
      },
      onDismiss = { addRelation = false },
    )
  }

  if (confirmDelete && entry != null) {
    AlertDialog(
      onDismissRequest = { confirmDelete = false },
      title = { Text(nativeString("Delete this page?")) },
      text = { Text(nativeString("It is removed from somark.org with its history and attachments. Pages inside it move to the top level.")) },
      confirmButton = {
        TextButton(onClick = {
          confirmDelete = false
          scope.launch {
            try {
              api.delete(entry.id)
              onDeleted()
            } catch (error: SomarkVaultException) {
              errorText = error.message
            }
          }
        }) { Text(nativeString("Delete")) }
      },
      dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text(nativeString("Cancel")) } },
    )
  }
}

@Composable
private fun VaultLinkRow(
  title: String,
  detail: String,
  onClick: (() -> Unit)?,
) {
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(ClawTheme.radii.row))
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
        .heightIn(min = ClawTheme.spacing.touchTarget)
        .padding(horizontal = 10.dp, vertical = 6.dp),
  ) {
    Text(text = title, style = ClawTheme.type.body, color = if (onClick != null) ClawTheme.colors.text else ClawTheme.colors.textSubtle)
    Text(text = detail, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
  }
}

@Composable
private fun VaultEditor(
  api: SomarkVaultApi,
  route: VaultRoute.Edit,
  workspace: List<SomarkEntry>,
  onCancel: () -> Unit,
  onSaved: (String) -> Unit,
) {
  val scope = rememberCoroutineScope()
  var title by remember(route) { mutableStateOf(route.draft.title) }
  var summary by remember(route) { mutableStateOf(route.draft.summary) }
  var content by remember(route) { mutableStateOf(route.draft.content) }
  var category by remember(route) { mutableStateOf(route.draft.category) }
  var kind by remember(route) { mutableStateOf(route.draft.kind) }
  var status by remember(route) { mutableStateOf(route.draft.status) }
  var tags by remember(route) { mutableStateOf(route.draft.tags.joinToString(", ")) }
  var parentId by remember(route) { mutableStateOf(route.draft.parentId) }
  var taskStatus by remember(route) { mutableStateOf(route.draft.taskStatus) }
  var priority by remember(route) { mutableStateOf(route.draft.priority) }
  var dueAt by remember(route) { mutableStateOf(route.draft.dueAt?.take(10).orEmpty()) }
  var revision by remember(route) { mutableStateOf(route.revision) }
  var saving by remember { mutableStateOf(false) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var conflictRevision by remember { mutableStateOf<Int?>(null) }
  var pickParent by remember { mutableStateOf(false) }

  fun draft() =
    SomarkEntryDraft(
      title = title,
      summary = summary,
      content = content,
      category = category,
      kind = kind,
      status = status,
      tags = SomarkEntryDraft.parseTags(tags),
      parentId = parentId,
      taskStatus = taskStatus,
      priority = priority,
      dueAt = dueAt.trim().takeIf { it.isNotEmpty() },
    )

  fun save() {
    if (title.isBlank()) {
      errorText = nativeString("A title is required.")
      return
    }
    saving = true
    errorText = null
    scope.launch {
      try {
        val result =
          if (route.id == null) api.create(draft()) else api.update(route.id, draft(), revision ?: 1)
        onSaved(result.id.ifEmpty { route.id.orEmpty() })
      } catch (error: SomarkVaultException) {
        errorText = error.message
        if (error.kind == SomarkVaultException.Kind.Conflict) conflictRevision = error.currentRevision
      } finally {
        saving = false
      }
    }
  }

  LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawPlainIconButton(icon = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = nativeString("Cancel"), onClick = onCancel)
        Text(
          text = if (route.id == null) nativeString("New page") else nativeString("Edit page"),
          style = ClawTheme.type.title,
          color = ClawTheme.colors.text,
          modifier = Modifier.weight(1f),
        )
        ClawPrimaryButton(text = nativeString("Save"), onClick = ::save, enabled = !saving, loading = saving)
      }
    }
    errorText?.let { message ->
      item {
        ClawPanel(verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Text(text = message, style = ClawTheme.type.body, color = ClawTheme.colors.danger)
          conflictRevision?.let { latest ->
            Text(
              text = nativeString("Your text is kept here. Open the page in another window to compare, or save yours over the newer revision."),
              style = ClawTheme.type.caption,
              color = ClawTheme.colors.textMuted,
            )
            ClawSecondaryButton(text = nativeString("Save mine over it"), onClick = {
              revision = latest
              conflictRevision = null
              save()
            })
          }
        }
      }
    }
    item { ClawTextField(value = title, onValueChange = { title = it }, placeholder = nativeString("Title"), label = nativeString("Title")) }
    item { ClawTextField(value = summary, onValueChange = { summary = it }, placeholder = nativeString("One or two sentences"), label = nativeString("Summary"), minLines = 2) }
    item {
      ClawTextField(
        value = content,
        onValueChange = { content = it },
        placeholder = nativeString("Markdown. Link pages with [[Exact page title]]."),
        label = nativeString("Content"),
        minLines = 8,
      )
    }
    item { VaultChoice(label = nativeString("Kind"), options = SomarkVaultSchema.kinds, selected = kind, onSelect = { kind = it }) }
    if (kind == "task") {
      item { VaultChoice(label = nativeString("Task status"), options = SomarkVaultSchema.taskStatuses, selected = taskStatus, onSelect = { taskStatus = it }, label2 = ::taskStatusLabel) }
      item { VaultChoice(label = nativeString("Priority"), options = SomarkVaultSchema.priorities, selected = priority, onSelect = { priority = it }) }
      item { ClawTextField(value = dueAt, onValueChange = { dueAt = it }, placeholder = nativeString("YYYY-MM-DD"), label = nativeString("Due")) }
    }
    item { VaultChoice(label = nativeString("Category"), options = SomarkVaultSchema.categories, selected = category, onSelect = { category = it }) }
    item { VaultChoice(label = nativeString("Status"), options = SomarkVaultSchema.statuses, selected = status, onSelect = { status = it }) }
    item { ClawTextField(value = tags, onValueChange = { tags = it }, placeholder = nativeString("lowercase, comma separated"), label = nativeString("Tags")) }
    item {
      Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(text = nativeString("Inside"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        ClawPill(
          text = parentId?.let { pid -> workspace.firstOrNull { it.id == pid }?.title ?: pid } ?: nativeString("Top level"),
          onClick = { pickParent = true },
        )
      }
    }
  }

  if (pickParent) {
    VaultParentPicker(
      entries = workspace.filter { it.kind != "task" && it.id != route.id },
      onPick = {
        parentId = it
        pickParent = false
      },
      onDismiss = { pickParent = false },
    )
  }
}

@Composable
private fun VaultChoice(
  label: String,
  options: List<String>,
  selected: String,
  onSelect: (String) -> Unit,
  label2: (String) -> String = { it },
) {
  Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(text = label, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      options.forEach { option -> ClawPill(text = label2(option), selected = option == selected, onClick = { onSelect(option) }) }
    }
  }
}

@Composable
private fun VaultParentPicker(
  entries: List<SomarkEntry>,
  onPick: (String?) -> Unit,
  onDismiss: () -> Unit,
) {
  var filter by remember { mutableStateOf("") }
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(nativeString("Place inside")) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawTextField(value = filter, onValueChange = { filter = it }, placeholder = nativeString("Filter pages"))
        LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
          item { VaultLinkRow(title = nativeString("Top level"), detail = nativeString("no parent page"), onClick = { onPick(null) }) }
          val term = filter.trim().lowercase()
          items(entries.filter { term.isEmpty() || it.title.lowercase().contains(term) }.sortedBy { it.title.lowercase() }, key = { it.id }) { entry ->
            VaultLinkRow(title = entry.title, detail = nativeString("\${kind} · \$category", entry.kind, entry.category), onClick = { onPick(entry.id) })
          }
        }
      }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text(nativeString("Close")) } },
  )
}
