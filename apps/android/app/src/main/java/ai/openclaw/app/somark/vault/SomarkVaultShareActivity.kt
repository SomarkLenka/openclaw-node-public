package ai.openclaw.app.somark.vault

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.ui.VaultLocalFile
import ai.openclaw.app.ui.design.ClawDesignTheme
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import ai.openclaw.app.ui.readVaultLocalFile
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Somark: "Save to Somark Vault" in Android's share sheet. Shared text becomes a note (a link keeps
 * its URL as the source); a shared file is uploaded as a page holding the attachment.
 */
class SomarkVaultShareActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val shared = parseShare(intent)
    if (shared == null) {
      finish()
      return
    }
    val api = SomarkVaultApi(credential = { SomarkVaultCredentials.credential(applicationContext) })
    val ready = SomarkVaultCredentials.credential(applicationContext) != null
    setContent {
      ClawDesignTheme(dark = isSystemInDarkTheme()) {
        val scope = rememberCoroutineScope()
        var title by remember { mutableStateOf(shared.title) }
        var category by remember { mutableStateOf("Reference") }
        var saving by remember { mutableStateOf(false) }
        var errorText by remember { mutableStateOf(if (ready) null else nativeString("This phone has no somark.org token yet. The paired gateway sends it.")) }
        AlertDialog(
          onDismissRequest = { finish() },
          title = { Text(nativeString("Save to Somark Vault")) },
          text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
              ClawTextField(value = title, onValueChange = { title = it }, placeholder = nativeString("Title"), label = nativeString("Title"))
              Text(text = shared.preview, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted, maxLines = 4)
              FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SomarkVaultSchema.categories.forEach { name -> ClawPill(text = name, selected = category == name, onClick = { category = name }) }
              }
              errorText?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.danger) }
            }
          },
          confirmButton = {
            TextButton(
              enabled = ready && !saving,
              onClick = {
                saving = true
                errorText = null
                scope.launch {
                  try {
                    save(api, shared, title, category)
                    Toast.makeText(this@SomarkVaultShareActivity, nativeString("Saved to the Vault"), Toast.LENGTH_SHORT).show()
                    finish()
                  } catch (error: SomarkVaultException) {
                    errorText = error.message
                  } catch (_: java.io.IOException) {
                    errorText = nativeString("Could not read that file.")
                  } finally {
                    saving = false
                  }
                }
              },
            ) { Text(if (saving) nativeString("Saving") else nativeString("Save")) }
          },
          dismissButton = { TextButton(onClick = { finish() }) { Text(nativeString("Cancel")) } },
        )
      }
    }
  }

  private suspend fun save(
    api: SomarkVaultApi,
    shared: Shared,
    title: String,
    category: String,
  ) {
    val stream = shared.stream
    if (stream != null) {
      val local: VaultLocalFile = withContext(Dispatchers.IO) { readVaultLocalFile(applicationContext, stream) }
      api.upload(local.name, local.mimeType, local.bytes, title = title.ifBlank { local.name }, tags = listOf("shared"))
      return
    }
    val text = shared.text.orEmpty()
    val url = SHARED_URL.find(text)?.value
    val draft =
      SomarkEntryDraft.blank("note").copy(
        title = title.ifBlank { text.lineSequence().firstOrNull()?.take(120).orEmpty().ifBlank { nativeString("Shared note") } },
        content = text,
        category = category,
        tags = listOf("shared"),
      )
    api.createWithSource(draft, url)
  }

  private class Shared(
    val title: String,
    val text: String?,
    val stream: Uri?,
    val preview: String,
  )

  private fun parseShare(intent: Intent?): Shared? {
    if (intent?.action != Intent.ACTION_SEND) return null
    val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.trim().orEmpty()
    val stream =
      if (Build.VERSION.SDK_INT >= 33) {
        intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
      } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_STREAM)
      }
    if (stream != null) return Shared(subject, null, stream, stream.lastPathSegment.orEmpty())
    val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return Shared(subject.ifEmpty { text.lineSequence().first().take(120) }, text, null, text.take(400))
  }

  private companion object {
    val SHARED_URL = Regex("https?://\\S+")
  }
}
