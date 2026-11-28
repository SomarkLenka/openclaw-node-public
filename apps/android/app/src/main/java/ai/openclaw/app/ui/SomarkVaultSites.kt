package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkSite
import ai.openclaw.app.somark.vault.SomarkSiteDetail
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPlainIconButton
import ai.openclaw.app.ui.design.ClawPrimaryButton
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawSegmentedControl
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import android.webkit.WebView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.launch

/** Live sites hosted by somark.org: immutable versions, one published at a time. */
@Composable
internal fun VaultSitesList(
  api: SomarkVaultApi,
  nonce: Int,
  onOpen: (String) -> Unit,
) {
  var sites by remember { mutableStateOf<List<SomarkSite>?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  LaunchedEffect(nonce) {
    errorText = null
    try {
      sites = api.sites()
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    errorText?.let { ClawEmptyState(title = nativeString("Sites unavailable"), body = it) }
    val list = sites
    if (list == null && errorText == null) ClawLoadingState(title = nativeString("Loading sites"))
    if (list != null && list.isEmpty()) ClawEmptyState(title = nativeString("No sites"), body = nativeString("Sites are created from the web app or by an agent."))
    list.orEmpty().forEach { site ->
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(ClawTheme.radii.row))
            .clickable { onOpen(site.slug) }
            .heightIn(min = ClawTheme.spacing.touchTarget)
            .padding(horizontal = 10.dp, vertical = 8.dp),
      ) {
        Text(text = site.title.ifBlank { site.slug }, style = ClawTheme.type.body, color = ClawTheme.colors.text)
        val status =
          if (site.publishedVersionId != null) {
            nativeString("published \$date", site.publishedAt?.take(10).orEmpty())
          } else {
            nativeString("not published")
          }
        Text(
          text = listOfNotNull(site.endpointHost, status, nativeString("\$count versions", site.versionCount)).joinToString(" · "),
          style = ClawTheme.type.caption,
          color = ClawTheme.colors.textMuted,
        )
      }
    }
  }
}

private enum class SiteMode { Versions, Edit, Preview }

@Composable
internal fun VaultSiteScreen(
  api: SomarkVaultApi,
  slug: String,
  onBack: () -> Unit,
) {
  val scope = rememberCoroutineScope()
  var detail by remember(slug) { mutableStateOf<SomarkSiteDetail?>(null) }
  var nonce by remember(slug) { mutableIntStateOf(0) }
  var mode by remember(slug) { mutableStateOf(SiteMode.Versions) }
  var html by remember(slug) { mutableStateOf("") }
  var baseVersion by remember(slug) { mutableStateOf<String?>(null) }
  var message by remember(slug) { mutableStateOf("") }
  var errorText by remember(slug) { mutableStateOf<String?>(null) }
  var busy by remember { mutableStateOf(false) }
  var confirmPublish by remember { mutableStateOf<String?>(null) }
  var confirmSavePublish by remember { mutableStateOf(false) }

  LaunchedEffect(slug, nonce) {
    try {
      val loaded = api.site(slug)
      detail = loaded
      val start = loaded.project.publishedVersionId ?: loaded.versions.firstOrNull()?.id
      if (baseVersion == null && start != null) {
        baseVersion = start
        html = api.siteFileText(slug, start)
      }
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  fun loadVersion(versionId: String) {
    busy = true
    scope.launch {
      try {
        html = api.siteFileText(slug, versionId)
        baseVersion = versionId
        mode = SiteMode.Edit
      } catch (error: SomarkVaultException) {
        errorText = error.message
      } finally {
        busy = false
      }
    }
  }

  fun save(publish: Boolean) {
    busy = true
    errorText = null
    scope.launch {
      try {
        val id = api.saveSiteVersion(slug, html, message.ifBlank { nativeString("Edited on the phone") }, publish)
        baseVersion = id
        message = ""
        nonce += 1
        mode = SiteMode.Versions
      } catch (error: SomarkVaultException) {
        errorText = error.message
      } finally {
        busy = false
      }
    }
  }

  val project = detail?.project
  LazyColumn(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
    item {
      Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ClawPlainIconButton(icon = Icons.AutoMirrored.Filled.ArrowBack, contentDescription = nativeString("Back"), onClick = onBack)
        Column(modifier = Modifier.weight(1f)) {
          Text(text = project?.title ?: slug, style = ClawTheme.type.title, color = ClawTheme.colors.text)
          project?.endpointHost?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted) }
        }
      }
    }
    errorText?.let { problem -> item { Text(text = problem, style = ClawTheme.type.body, color = ClawTheme.colors.danger) } }
    if (detail == null && errorText == null) item { ClawLoadingState(title = nativeString("Loading site")) }
    if (detail != null) {
      item {
        ClawSegmentedControl(
          options = SiteMode.entries,
          selected = mode,
          onSelect = { mode = it },
          optionLabel = {
            when (it) {
              SiteMode.Versions -> nativeString("Versions")
              SiteMode.Edit -> nativeString("Edit HTML")
              SiteMode.Preview -> nativeString("Preview")
            }
          },
        )
      }
      when (mode) {
        SiteMode.Versions ->
          items(detail?.versions.orEmpty(), key = { it.id }) { version ->
            val live = version.id == project?.publishedVersionId
            ClawPanel(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text(
                text = version.message?.takeIf { it.isNotBlank() } ?: nativeString("No description"),
                style = ClawTheme.type.body,
                color = ClawTheme.colors.text,
              )
              Text(
                text =
                  listOfNotNull(
                    version.createdAt?.take(16)?.replace('T', ' '),
                    version.createdBy,
                    nativeString("\$count files", version.fileCount),
                    if (live) nativeString("live") else null,
                  ).joinToString(" · "),
                style = ClawTheme.type.caption,
                color = if (live) ClawTheme.colors.success else ClawTheme.colors.textMuted,
              )
              FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                ClawSecondaryButton(text = nativeString("Edit from here"), enabled = !busy, onClick = { loadVersion(version.id) })
                if (!live) ClawSecondaryButton(text = nativeString("Publish"), enabled = !busy, onClick = { confirmPublish = version.id })
              }
            }
          }

        SiteMode.Edit -> {
          item {
            Text(
              text = nativeString("Saving makes a new immutable version. Multi-file sites keep only index.html when edited here."),
              style = ClawTheme.type.caption,
              color = ClawTheme.colors.textMuted,
            )
          }
          item { ClawTextField(value = html, onValueChange = { html = it }, placeholder = nativeString("<!doctype html>"), label = nativeString("index.html"), minLines = 14) }
          item { ClawTextField(value = message, onValueChange = { message = it }, placeholder = nativeString("What changed"), label = nativeString("Version note")) }
          item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
              ClawSecondaryButton(text = nativeString("Save version"), enabled = !busy && html.isNotBlank(), onClick = { save(publish = false) })
              ClawPrimaryButton(text = nativeString("Save and publish"), enabled = !busy && html.isNotBlank(), loading = busy, onClick = { confirmSavePublish = true })
            }
          }
        }

        SiteMode.Preview ->
          item {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
              Text(
                text = nativeString("Static preview of the text in the editor; scripts and linked files are not loaded."),
                style = ClawTheme.type.caption,
                color = ClawTheme.colors.textMuted,
              )
              AndroidView(
                modifier = Modifier.fillMaxWidth().height(520.dp).clip(RoundedCornerShape(ClawTheme.radii.panel)),
                factory = { ctx ->
                  WebView(ctx).apply {
                    settings.javaScriptEnabled = false
                    settings.blockNetworkLoads = true
                    settings.allowFileAccess = false
                  }
                },
                update = { view -> view.loadDataWithBaseURL(null, html, "text/html", "utf-8", null) },
              )
            }
          }
      }
    }
  }

  confirmPublish?.let { versionId ->
    AlertDialog(
      onDismissRequest = { confirmPublish = null },
      title = { Text(nativeString("Publish this version?")) },
      text = { Text(nativeString("It replaces what visitors see now. Earlier versions stay available for rollback.")) },
      confirmButton = {
        TextButton(onClick = {
          confirmPublish = null
          busy = true
          scope.launch {
            try {
              api.publishSiteVersion(slug, versionId)
              nonce += 1
            } catch (error: SomarkVaultException) {
              errorText = error.message
            } finally {
              busy = false
            }
          }
        }) { Text(nativeString("Publish")) }
      },
      dismissButton = { TextButton(onClick = { confirmPublish = null }) { Text(nativeString("Cancel")) } },
    )
  }
  if (confirmSavePublish) {
    AlertDialog(
      onDismissRequest = { confirmSavePublish = false },
      title = { Text(nativeString("Save and publish?")) },
      text = { Text(nativeString("The new version goes live immediately.")) },
      confirmButton = {
        TextButton(onClick = {
          confirmSavePublish = false
          save(publish = true)
        }) { Text(nativeString("Publish")) }
      },
      dismissButton = { TextButton(onClick = { confirmSavePublish = false }) { Text(nativeString("Cancel")) } },
    )
  }
}
