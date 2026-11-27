package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkAttachment
import ai.openclaw.app.somark.vault.SomarkEvent
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class EventFilter(
  val type: String?,
  val level: String?,
) {
  All(null, null),
  Vault("vault.*", null),
  Solen("solen.*", null),
  Errors(null, "error"),
}

/** The somark.org event log (`GET /api/events`): what agents, the phone and the vault recorded. */
@Composable
internal fun VaultActivityView(
  api: SomarkVaultApi,
  nonce: Int,
  onOpen: (String) -> Unit,
) {
  var filter by remember { mutableStateOf(EventFilter.All) }
  var query by remember { mutableStateOf("") }
  var events by remember { mutableStateOf<List<SomarkEvent>?>(null) }
  var cursor by remember { mutableStateOf<Long?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var loadingMore by remember { mutableStateOf(false) }
  val scope = rememberCoroutineScope()

  LaunchedEffect(filter, query, nonce) {
    delay(250)
    errorText = null
    try {
      val page = api.events(type = filter.type, level = filter.level, query = query)
      events = page.events
      cursor = page.nextCursor
    } catch (error: SomarkVaultException) {
      errorText = error.message
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
      EventFilter.entries.forEach { option ->
        ClawPill(
          text =
            when (option) {
              EventFilter.All -> nativeString("Everything")
              EventFilter.Vault -> nativeString("Vault edits")
              EventFilter.Solen -> nativeString("Solen")
              EventFilter.Errors -> nativeString("Errors")
            },
          selected = filter == option,
          onClick = { filter = option },
        )
      }
    }
    ClawTextField(value = query, onValueChange = { query = it }, placeholder = nativeString("Search messages"))
    errorText?.let { ClawEmptyState(title = nativeString("Log unavailable"), body = it) }
    val list = events
    if (list == null && errorText == null) ClawLoadingState(title = nativeString("Loading log"))
    if (list != null && list.isEmpty()) ClawEmptyState(title = nativeString("No events"), body = nativeString("Nothing matches this filter."))
    list.orEmpty().forEach { event -> VaultEventRow(event = event, onOpen = onOpen) }
    val next = cursor
    if (next != null && list != null) {
      ClawSecondaryButton(
        text = if (loadingMore) nativeString("Loading") else nativeString("Load older"),
        enabled = !loadingMore,
        onClick = {
          loadingMore = true
          scope.launch {
            try {
              val page = api.events(type = filter.type, level = filter.level, query = query, cursor = next)
              events = list + page.events
              cursor = page.nextCursor
            } catch (error: SomarkVaultException) {
              errorText = error.message
            } finally {
              loadingMore = false
            }
          }
        },
      )
    }
  }
}

@Composable
private fun VaultEventRow(
  event: SomarkEvent,
  onOpen: (String) -> Unit,
) {
  val color =
    when (event.level) {
      "error" -> ClawTheme.colors.danger
      "warn", "warning" -> ClawTheme.colors.warning
      else -> ClawTheme.colors.text
    }
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(ClawTheme.radii.row))
        .then(if (event.entryId != null) Modifier.clickable { onOpen(event.entryId) } else Modifier)
        .heightIn(min = ClawTheme.spacing.touchTarget)
        .padding(horizontal = 10.dp, vertical = 6.dp),
    verticalArrangement = Arrangement.spacedBy(2.dp),
  ) {
    Text(text = event.message.ifBlank { event.type }, style = ClawTheme.type.body, color = color, maxLines = 3)
    Text(
      text = listOfNotNull(event.occurredAt.take(16).replace('T', ' '), event.type, event.source, event.scope).joinToString(" · "),
      style = ClawTheme.type.caption,
      color = ClawTheme.colors.textMuted,
      maxLines = 1,
    )
  }
}

/** A file attached to a page: tap to download and open it in another app. */
@Composable
internal fun VaultAttachmentRow(
  api: SomarkVaultApi,
  file: SomarkAttachment,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var busy by remember(file.id) { mutableStateOf(false) }
  var errorText by remember(file.id) { mutableStateOf<String?>(null) }
  Column(
    modifier =
      Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(ClawTheme.radii.row))
        .clickable(enabled = !busy) {
          busy = true
          errorText = null
          scope.launch {
            try {
              val bytes = api.file(file.objectKey)
              val local = withContext(Dispatchers.IO) { stageVaultFile(context, file.filename, bytes) }
              openVaultFile(context, local, file.contentType.ifBlank { "application/octet-stream" })
            } catch (error: SomarkVaultException) {
              errorText = error.message
            } catch (_: ActivityNotFoundException) {
              errorText = nativeString("No app can open this file.")
            } finally {
              busy = false
            }
          }
        }.heightIn(min = ClawTheme.spacing.touchTarget)
        .padding(horizontal = 10.dp, vertical = 6.dp),
  ) {
    Text(text = file.filename, style = ClawTheme.type.body, color = ClawTheme.colors.text)
    Text(
      text = if (busy) nativeString("Downloading") else nativeString("\${type} · \$size KB", file.contentType, file.size / 1024),
      style = ClawTheme.type.caption,
      color = ClawTheme.colors.textMuted,
    )
    errorText?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.danger) }
  }
}

private fun stageVaultFile(
  context: Context,
  name: String,
  bytes: ByteArray,
): File {
  val dir = File(context.cacheDir, "somark-vault").apply { mkdirs() }
  dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3_600_000L }?.forEach { it.delete() }
  val safe = name.replace(Regex("[^A-Za-z0-9._-]+"), "-").take(120).ifBlank { "file.bin" }
  return File(dir, safe).apply { writeBytes(bytes) }
}

private fun openVaultFile(
  context: Context,
  file: File,
  mimeType: String,
) {
  val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
  val intent =
    Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, mimeType)
      clipData = ClipData.newRawUri(file.name, uri)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
  context.startActivity(intent)
}

/** A picked or shared file, read into memory (the Worker caps uploads at 25 MB). */
internal class VaultLocalFile(
  val name: String,
  val mimeType: String,
  val bytes: ByteArray,
)

internal fun readVaultLocalFile(
  context: Context,
  uri: Uri,
): VaultLocalFile {
  val resolver = context.contentResolver
  var name = uri.lastPathSegment?.substringAfterLast('/') ?: "upload.bin"
  var size = -1L
  resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
    if (cursor.moveToFirst()) {
      cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { index -> cursor.getString(index)?.let { name = it } }
      cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let { index -> size = cursor.getLong(index) }
    }
  }
  if (size > SomarkVaultApi.MAX_UPLOAD_BYTES) {
    throw SomarkVaultException(SomarkVaultException.Kind.Invalid, nativeString("Files can be at most 25 MB."))
  }
  val bytes =
    resolver.openInputStream(uri)?.use { input ->
      val out = java.io.ByteArrayOutputStream()
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        out.write(buffer, 0, read)
        if (out.size() > SomarkVaultApi.MAX_UPLOAD_BYTES) {
          throw SomarkVaultException(SomarkVaultException.Kind.Invalid, nativeString("Files can be at most 25 MB."))
        }
      }
      out.toByteArray()
    } ?: throw SomarkVaultException(SomarkVaultException.Kind.Invalid, nativeString("Could not read that file."))
  return VaultLocalFile(name, resolver.getType(uri) ?: "application/octet-stream", bytes)
}

/** "Attach file" on a page: pick any document and upload it to that page. */
@Composable
internal fun VaultAttachButton(
  api: SomarkVaultApi,
  entryId: String,
  onUploaded: () -> Unit,
  onError: (String) -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  val picker =
    rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
      if (uri == null) return@rememberLauncherForActivityResult
      busy = true
      scope.launch {
        try {
          val local = withContext(Dispatchers.IO) { readVaultLocalFile(context, uri) }
          api.upload(local.name, local.mimeType, local.bytes, entryId = entryId)
          onUploaded()
        } catch (error: SomarkVaultException) {
          onError(error.message ?: nativeString("Upload failed."))
        } catch (_: java.io.IOException) {
          onError(nativeString("Could not read that file."))
        } finally {
          busy = false
        }
      }
    }
  ClawSecondaryButton(
    text = if (busy) nativeString("Uploading") else nativeString("Attach file"),
    icon = Icons.Outlined.AttachFile,
    enabled = !busy,
    onClick = { picker.launch(arrayOf("*/*")) },
  )
}
