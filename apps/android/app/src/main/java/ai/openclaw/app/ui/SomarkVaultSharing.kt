package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.vault.SomarkSharing
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.ui.design.ClawEmptyState
import ai.openclaw.app.ui.design.ClawLoadingState
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPill
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Switch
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Sharing admin, as on /vault/sharing: mark pages shareable, manage the time-limited share
 * logins, and grant or revoke access per page. The Worker only allows this for the owner or a
 * client named in SHARING_DELEGATE_CLIENTS.
 */
@Composable
internal fun VaultSharingView(
  api: SomarkVaultApi,
  nonce: Int,
) {
  val scope = rememberCoroutineScope()
  var data by remember { mutableStateOf<SomarkSharing?>(null) }
  var errorText by remember { mutableStateOf<String?>(null) }
  var refused by remember { mutableStateOf(false) }
  var reload by remember { mutableIntStateOf(0) }
  var filter by remember { mutableStateOf("") }
  var addingUser by remember { mutableStateOf(false) }
  var grantUserId by remember { mutableStateOf<String?>(null) }
  var grantEntryId by remember { mutableStateOf<String?>(null) }
  var grantDays by remember { mutableIntStateOf(7) }

  LaunchedEffect(nonce, reload) {
    errorText = null
    try {
      data = api.sharing()
      refused = false
    } catch (error: SomarkVaultException) {
      refused = error.kind == SomarkVaultException.Kind.Forbidden
      errorText = error.message
    }
  }

  fun perform(action: suspend () -> Unit) {
    errorText = null
    scope.launch {
      try {
        action()
        reload += 1
      } catch (error: SomarkVaultException) {
        errorText = error.message
      }
    }
  }

  Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
    if (refused) {
      ClawEmptyState(
        title = nativeString("Sharing is owner-only"),
        body = nativeString("somark.org lets only the owner manage sharing. Set SHARING_DELEGATE_CLIENTS = \"somark-phone\" on the Worker to allow this phone."),
      )
      return@Column
    }
    errorText?.let { Text(text = it, style = ClawTheme.type.body, color = ClawTheme.colors.danger) }
    val sharing = data
    if (sharing == null) {
      if (errorText == null) ClawLoadingState(title = nativeString("Loading sharing"))
      return@Column
    }

    Text(text = nativeString("Active grants"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    if (sharing.grants.isEmpty()) Text(text = nativeString("Nothing is shared right now."), style = ClawTheme.type.caption, color = ClawTheme.colors.textSubtle)
    sharing.grants.forEach { grant ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(text = grant.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
          Text(
            text = nativeString("\${user} · until \$date", grant.username, grant.expiresAt.take(16).replace('T', ' ')),
            style = ClawTheme.type.caption,
            color = ClawTheme.colors.textMuted,
          )
        }
        ClawSecondaryButton(text = nativeString("Revoke"), onClick = { perform { api.revokeShare(grant.id) } })
      }
    }

    val activeUsers = sharing.users.filter { it.disabled == 0 }
    val shareable = sharing.entries.filter { it.shareable == 1 }
    ClawPanel(verticalArrangement = Arrangement.spacedBy(6.dp)) {
      Text(text = nativeString("Grant access"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
      Text(text = nativeString("Login"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        activeUsers.forEach { user -> ClawPill(text = user.username, selected = grantUserId == user.id, onClick = { grantUserId = user.id }) }
      }
      Text(text = nativeString("Shareable page"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        shareable.forEach { entry -> ClawPill(text = entry.title, selected = grantEntryId == entry.id, onClick = { grantEntryId = entry.id }) }
      }
      Text(text = nativeString("For"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
      FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(1, 7, 30, 90).forEach { days -> ClawPill(text = nativeString("\$days days", days), selected = grantDays == days, onClick = { grantDays = days }) }
      }
      ClawSecondaryButton(
        text = nativeString("Grant"),
        enabled = grantUserId != null && grantEntryId != null,
        onClick = {
          val user = grantUserId ?: return@ClawSecondaryButton
          val entry = grantEntryId ?: return@ClawSecondaryButton
          val expires = Instant.now().plus(grantDays.toLong(), ChronoUnit.DAYS).toString()
          perform { api.grantShare(user, entry, expires) }
        },
      )
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
      Text(text = nativeString("Share logins"), style = ClawTheme.type.section, color = ClawTheme.colors.text, modifier = Modifier.weight(1f))
      ClawSecondaryButton(text = nativeString("Add login"), onClick = { addingUser = true })
    }
    sharing.users.forEach { user ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
          Text(text = user.displayName?.takeIf { it.isNotBlank() } ?: user.username, style = ClawTheme.type.body, color = ClawTheme.colors.text)
          Text(
            text = listOfNotNull(user.username, user.activeUntil?.take(10)?.let { nativeString("until \$date", it) }).joinToString(" · "),
            style = ClawTheme.type.caption,
            color = ClawTheme.colors.textMuted,
          )
        }
        Switch(checked = user.disabled == 0, onCheckedChange = { on -> perform { api.setShareUserDisabled(user, disabled = !on) } })
      }
    }

    Text(text = nativeString("Pages that may be shared"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    Text(
      text = nativeString("Turning a page private also revokes its grants."),
      style = ClawTheme.type.caption,
      color = ClawTheme.colors.textMuted,
    )
    ClawTextField(value = filter, onValueChange = { filter = it }, placeholder = nativeString("Filter pages"))
    val term = filter.trim().lowercase()
    sharing.entries
      .filter { term.isEmpty() || it.title.lowercase().contains(term) }
      .sortedWith(compareByDescending<ai.openclaw.app.somark.vault.SomarkShareEntry> { it.shareable }.thenBy { it.title.lowercase() })
      .take(if (term.isEmpty()) 40 else 200)
      .forEach { entry ->
        Row(verticalAlignment = Alignment.CenterVertically) {
          Column(modifier = Modifier.weight(1f)) {
            Text(text = entry.title, style = ClawTheme.type.body, color = ClawTheme.colors.text)
            Text(text = entry.category, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
          }
          Switch(checked = entry.shareable == 1, onCheckedChange = { on -> perform { api.setShareable(entry.id, on) } })
        }
      }
  }

  if (addingUser) {
    var username by remember { mutableStateOf("") }
    var displayName by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var until by remember { mutableStateOf("") }
    AlertDialog(
      onDismissRequest = { addingUser = false },
      title = { Text(nativeString("Add share login")) },
      text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
          ClawTextField(value = username, onValueChange = { username = it }, placeholder = nativeString("lowercase, 3 to 80 characters"), label = nativeString("Username"))
          ClawTextField(value = displayName, onValueChange = { displayName = it }, placeholder = nativeString("Shown to you only"), label = nativeString("Name"))
          ClawTextField(value = password, onValueChange = { password = it }, placeholder = nativeString("At least 12 characters"), label = nativeString("Password"), secret = true)
          ClawTextField(value = until, onValueChange = { until = it }, placeholder = nativeString("YYYY-MM-DD (optional)"), label = nativeString("Login expires"))
        }
      },
      confirmButton = {
        TextButton(
          enabled = username.length >= 3 && password.length >= 12,
          onClick = {
            addingUser = false
            val expires = until.trim().takeIf { it.isNotEmpty() }?.let { if (it.length == 10) "${it}T23:59:59Z" else it }
            perform { api.createShareUser(username, displayName, password, expires) }
          },
        ) { Text(nativeString("Add")) }
      },
      dismissButton = { TextButton(onClick = { addingUser = false }) { Text(nativeString("Cancel")) } },
    )
  }
}
