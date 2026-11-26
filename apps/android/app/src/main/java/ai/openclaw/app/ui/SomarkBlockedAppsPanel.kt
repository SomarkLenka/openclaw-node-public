package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.SomarkAppDenylist
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawSeparatedColumn
import ai.openclaw.app.ui.design.ClawTextBadge
import ai.openclaw.app.ui.design.ClawTextField
import ai.openclaw.app.ui.design.ClawTheme
import ai.openclaw.app.ui.design.badgeInitials
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

private const val BLOCKED_APPS_RESULT_LIMIT = 40

/**
 * Somark: the phone-side list of apps OpenClaw can never control (payments, crypto, passwords, authenticators). Viewing is open; every
 * change needs the device's fingerprint/face or screen lock, so an agent driving the screen
 * cannot edit it.
 */
@Composable
internal fun SomarkBlockedAppsPanel() {
  val context = LocalContext.current
  val blocked by SomarkAppDenylist.state.collectAsState()
  var unlocked by remember { mutableStateOf(false) }
  var authError by remember { mutableStateOf<String?>(null) }
  var search by remember { mutableStateOf("") }
  val installedApps = remember(context, blocked) { queryInstalledApps(context, blocked) }
  val blockedApps = installedApps.filter { it.packageName in blocked }
  val pickerApps =
    remember(installedApps, blocked, search) {
      filterNotificationAppsForPicker(apps = installedApps, selectedPackages = blocked, query = search, showSystemApps = true)
    }
  val visibleApps = pickerApps.take(BLOCKED_APPS_RESULT_LIMIT)

  ClawPanel(verticalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs)) {
    Text(text = nativeString("Blocked Apps"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    Text(
      text = nativeString("OpenClaw can't control these apps: no opening, dismissing or replying to their notifications, and no reading or tapping their screens. Their notifications still reach OpenClaw."),
      style = ClawTheme.type.body,
      color = ClawTheme.colors.textMuted,
    )
    if (blocked.isEmpty()) {
      Text(text = nativeString("No apps blocked."), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
    } else if (!unlocked) {
      ClawSeparatedColumn(items = blockedApps) { app -> BlockedAppRow(app = app, selected = true, enabled = false, onSelectedChange = {}) }
    }
    if (!unlocked) {
      ClawSecondaryButton(
        text = nativeString("Edit Blocked Apps"),
        onClick = {
          authError = null
          requestDeviceAuthentication(
            context = context,
            title = nativeString("Edit blocked apps"),
            onSuccess = { unlocked = true },
            onError = { message -> authError = message },
          )
        },
        modifier = Modifier.fillMaxWidth(),
      )
      authError?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted) }
    } else {
      ClawTextField(value = search, onValueChange = { search = it }, placeholder = nativeString("Search apps"))
      if (visibleApps.isEmpty()) {
        Text(text = nativeString("No matching apps."), style = ClawTheme.type.body, color = ClawTheme.colors.textMuted)
      } else {
        ClawSeparatedColumn(items = visibleApps) { app ->
          BlockedAppRow(
            app = app,
            selected = app.packageName in blocked,
            enabled = true,
            onSelectedChange = { selected ->
              SomarkAppDenylist.replace(context, if (selected) blocked + app.packageName else blocked - app.packageName)
            },
          )
        }
      }
      ClawSecondaryButton(text = nativeString("Done"), onClick = { unlocked = false }, modifier = Modifier.fillMaxWidth())
    }
  }
}

@Composable
private fun BlockedAppRow(
  app: InstalledApp,
  selected: Boolean,
  enabled: Boolean,
  onSelectedChange: (Boolean) -> Unit,
) {
  Row(
    modifier =
      Modifier
        .fillMaxWidth()
        .heightIn(min = ClawTheme.spacing.row)
        .toggleable(value = selected, enabled = enabled, role = Role.Switch, onValueChange = onSelectedChange)
        .padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
    horizontalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs),
  ) {
    ClawTextBadge(text = badgeInitials(app.label.replace('.', ' '), fallback = "A"), modifier = Modifier.clearAndSetSemantics {})
    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
      Text(text = app.label, style = ClawTheme.type.body, color = ClawTheme.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
      Text(text = app.packageName, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    Switch(checked = selected, onCheckedChange = null, enabled = enabled, modifier = Modifier.minimumInteractiveComponentSize())
  }
}

/** Asks for fingerprint/face or the screen lock. Without a screen lock, editing is refused. */
private fun requestDeviceAuthentication(
  context: Context,
  title: String,
  onSuccess: () -> Unit,
  onError: (String) -> Unit,
) {
  val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
  val manager = context.getSystemService(BiometricManager::class.java)
  if (manager == null || manager.canAuthenticate(authenticators) != BiometricManager.BIOMETRIC_SUCCESS) {
    onError(nativeString("Set a screen lock on this phone to change blocked apps."))
    return
  }
  val prompt =
    BiometricPrompt
      .Builder(context)
      .setTitle(title)
      .setAllowedAuthenticators(authenticators)
      .build()
  prompt.authenticate(
    CancellationSignal(),
    context.mainExecutor,
    object : BiometricPrompt.AuthenticationCallback() {
      override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
        onSuccess()
      }

      override fun onAuthenticationError(
        errorCode: Int,
        errString: CharSequence,
      ) {
        onError(errString.toString())
      }
    },
  )
}
