package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.SomarkUpdater
import ai.openclaw.app.somark.vault.SomarkVaultCredentials
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawPrimaryButton
import ai.openclaw.app.ui.design.ClawTheme
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Somark: "Check for updates" in About. Looks at somark.org/builds and, when a newer build is
 * there, downloads, verifies and installs it in place (the same path as the automatic check).
 */
@Composable
internal fun SomarkUpdatePanel() {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  var busy by remember { mutableStateOf(false) }
  var status by remember { mutableStateOf<String?>(null) }

  fun openInstallPermission() {
    context.startActivity(
      Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
  }

  fun checkNow() {
    if (busy) return
    busy = true
    status = nativeString("Checking somark.org…")
    scope.launch {
      try {
        val credential = SomarkVaultCredentials.credential(context)
        if (credential == null) {
          status = nativeString("Waiting for the gateway to send this phone's somark.org access.")
          return@launch
        }
        val auth = SomarkUpdater.Auth { builder -> builder.also(credential::apply) }
        when (val result = SomarkUpdater.checkForUpdate(auth)) {
          SomarkUpdater.Check.UpToDate -> status = nativeString("Somark is up to date.")
          is SomarkUpdater.Check.Failed -> status = nativeString("Couldn't check: \$it", result.reason)
          is SomarkUpdater.Check.Available -> {
            if (!context.packageManager.canRequestPackageInstalls()) {
              status = nativeString("Allow Install unknown apps for Somark, then tap again.")
              openInstallPermission()
              return@launch
            }
            status = nativeString("Downloading \$it…", result.build.version)
            status =
              runCatching { SomarkUpdater.install(context, auth, result.build) }
                .fold(
                  onSuccess = { nativeString("\$it is downloaded. Tap the Somark update notification to install it.", result.build.version) },
                  onFailure = { nativeString("Update failed: \$it", it.message ?: it.javaClass.simpleName) },
                )
          }
        }
      } finally {
        busy = false
      }
    }
  }

  ClawPanel(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(text = nativeString("Updates"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    Text(
      text = status ?: nativeString("Somark updates itself from somark.org/builds every few hours."),
      style = ClawTheme.type.body,
      color = ClawTheme.colors.textMuted,
    )
    ClawPrimaryButton(
      text = nativeString("Check for updates"),
      onClick = ::checkNow,
      enabled = !busy,
      loading = busy,
      modifier = Modifier.fillMaxWidth(),
    )
  }
}
