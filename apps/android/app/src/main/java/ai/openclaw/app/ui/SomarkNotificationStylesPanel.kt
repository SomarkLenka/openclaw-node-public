package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.SomarkAlertLevel
import ai.openclaw.app.somark.SomarkNotificationStyle
import ai.openclaw.app.somark.SomarkNotificationStyles
import ai.openclaw.app.somark.SomarkStyleLayout
import ai.openclaw.app.somark.SomarkVibration
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawSecondaryButton
import ai.openclaw.app.ui.design.ClawSegmentedControl
import ai.openclaw.app.ui.design.ClawTheme
import android.app.Activity
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat

private enum class SoundChoice { Default, Chime, Pulse, Soft, None, Custom }

/**
 * Somark: how each kind of OpenClaw notification looks and sounds on this phone. Solen chooses
 * the style per notification; this panel tunes the styles themselves.
 */
@Composable
internal fun SomarkNotificationStylesPanel() {
  val context = LocalContext.current
  val styles by remember(context) { SomarkNotificationStyles.styles(context) }.collectAsState()
  var expandedId by remember { mutableStateOf<String?>(null) }
  var status by remember { mutableStateOf<String?>(null) }
  var pickingFor by remember { mutableStateOf<String?>(null) }

  val soundPicker =
    rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val id = pickingFor
      pickingFor = null
      if (id == null || result.resultCode != Activity.RESULT_OK) return@rememberLauncherForActivityResult
      val picked = result.data?.let { IntentCompat.getParcelableExtra(it, RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java) }
      val style = SomarkNotificationStyles.style(context, id) ?: return@rememberLauncherForActivityResult
      SomarkNotificationStyles.save(context, style.copy(sound = picked?.toString() ?: SomarkNotificationStyles.SOUND_NONE))
    }

  ClawPanel(verticalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs)) {
    Text(text = nativeString("Notification Styles"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    Text(
      text = nativeString("How OpenClaw's own notifications look and sound. Solen picks the style for each one, such as Important or Digest."),
      style = ClawTheme.type.body,
      color = ClawTheme.colors.textMuted,
    )
    styles.forEach { style ->
      val expanded = expandedId == style.id
      Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
          modifier =
            Modifier
              .fillMaxWidth()
              .heightIn(min = ClawTheme.spacing.row)
              .clickable(role = Role.Button) { expandedId = if (expanded) null else style.id }
              .padding(vertical = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(text = SomarkNotificationStyles.displayName(style), style = ClawTheme.type.body, color = ClawTheme.colors.text)
            Text(text = styleSummary(context, style), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
          }
          Text(text = if (expanded) nativeString("Close") else nativeString("Edit"), style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
        }
        if (expanded) {
          StyleEditor(
            style = style,
            onChange = { SomarkNotificationStyles.save(context, it) },
            onPickSound = {
              pickingFor = style.id
              soundPicker.launch(ringtonePickerIntent(style))
            },
            onTest = {
              status =
                if (SomarkNotificationStyles.postTest(context, style)) {
                  null
                } else {
                  nativeString("Notifications for this style are turned off in Android settings.")
                }
            },
            onReset = { SomarkNotificationStyles.reset(context, style.id) },
          )
        }
      }
    }
    status?.let { Text(text = it, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted) }
  }
}

@Composable
private fun StyleEditor(
  style: SomarkNotificationStyle,
  onChange: (SomarkNotificationStyle) -> Unit,
  onPickSound: () -> Unit,
  onTest: () -> Unit,
  onReset: () -> Unit,
) {
  val context = LocalContext.current
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    EditorLabel(nativeString("Alert"))
    ClawSegmentedControl(
      options = SomarkAlertLevel.entries,
      selected = style.alert,
      onSelect = { onChange(style.copy(alert = it)) },
      optionLabel = ::alertLabel,
    )
    EditorLabel(nativeString("Layout"))
    ClawSegmentedControl(
      options = SomarkStyleLayout.entries,
      selected = style.layout,
      onSelect = { onChange(style.copy(layout = it)) },
      optionLabel = ::layoutLabel,
    )
    EditorLabel(nativeString("Sound: \$sound", SomarkNotificationStyles.soundLabel(context, style.sound)))
    ClawSegmentedControl(
      options = SoundChoice.entries,
      selected = soundChoice(style.sound),
      onSelect = { choice ->
        when (choice) {
          SoundChoice.Default -> onChange(style.copy(sound = SomarkNotificationStyles.SOUND_DEFAULT))
          SoundChoice.Chime -> onChange(style.copy(sound = SomarkNotificationStyles.SOUND_CHIME))
          SoundChoice.Pulse -> onChange(style.copy(sound = SomarkNotificationStyles.SOUND_PULSE))
          SoundChoice.Soft -> onChange(style.copy(sound = SomarkNotificationStyles.SOUND_SOFT))
          SoundChoice.None -> onChange(style.copy(sound = SomarkNotificationStyles.SOUND_NONE))
          SoundChoice.Custom -> onPickSound()
        }
      },
      maxOptionsPerRow = 3,
      optionLabel = ::soundChoiceLabel,
    )
    EditorLabel(nativeString("Vibration"))
    ClawSegmentedControl(
      options = SomarkVibration.entries,
      selected = style.vibration,
      onSelect = { onChange(style.copy(vibration = it)) },
      optionLabel = ::vibrationLabel,
    )
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      ClawSecondaryButton(text = nativeString("Test"), onClick = onTest, modifier = Modifier.weight(1f))
      ClawSecondaryButton(
        text = if (style.isBuiltIn) nativeString("Reset") else nativeString("Remove"),
        onClick = onReset,
        modifier = Modifier.weight(1f),
      )
    }
  }
}

@Composable
private fun EditorLabel(text: String) {
  Text(text = text, style = ClawTheme.type.caption, color = ClawTheme.colors.textMuted)
}

private fun styleSummary(
  context: android.content.Context,
  style: SomarkNotificationStyle,
): String = nativeString("\$alert · \$layout · \$sound", alertLabel(style.alert), layoutLabel(style.layout), SomarkNotificationStyles.soundLabel(context, style.sound))

private fun alertLabel(level: SomarkAlertLevel): String =
  when (level) {
    SomarkAlertLevel.Silent -> nativeString("Silent")
    SomarkAlertLevel.Normal -> nativeString("Normal")
    SomarkAlertLevel.Urgent -> nativeString("Pop up")
  }

private fun layoutLabel(layout: SomarkStyleLayout): String =
  when (layout) {
    SomarkStyleLayout.Expanded -> nativeString("Expanded")
    SomarkStyleLayout.List -> nativeString("List")
    SomarkStyleLayout.Compact -> nativeString("Compact")
  }

private fun vibrationLabel(vibration: SomarkVibration): String =
  when (vibration) {
    SomarkVibration.Default -> nativeString("Default")
    SomarkVibration.None -> nativeString("Off")
    SomarkVibration.Short -> nativeString("Short")
    SomarkVibration.Long -> nativeString("Long")
  }

private fun soundChoice(sound: String): SoundChoice =
  when (sound) {
    SomarkNotificationStyles.SOUND_DEFAULT -> SoundChoice.Default
    SomarkNotificationStyles.SOUND_CHIME -> SoundChoice.Chime
    SomarkNotificationStyles.SOUND_PULSE -> SoundChoice.Pulse
    SomarkNotificationStyles.SOUND_SOFT -> SoundChoice.Soft
    SomarkNotificationStyles.SOUND_NONE -> SoundChoice.None
    else -> SoundChoice.Custom
  }

private fun soundChoiceLabel(choice: SoundChoice): String =
  when (choice) {
    SoundChoice.Default -> nativeString("Default")
    SoundChoice.Chime -> nativeString("Chime")
    SoundChoice.Pulse -> nativeString("Pulse")
    SoundChoice.Soft -> nativeString("Soft")
    SoundChoice.None -> nativeString("None")
    SoundChoice.Custom -> nativeString("Pick…")
  }

private fun ringtonePickerIntent(style: SomarkNotificationStyle): Intent =
  Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION or RingtoneManager.TYPE_ALARM)
    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, true)
    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, false)
    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, SomarkNotificationStyles.displayName(style))
    if (soundChoice(style.sound) == SoundChoice.Custom) {
      putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, Uri.parse(style.sound))
    }
  }
