package ai.openclaw.app.ui

import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somark.SomarkIcons
import ai.openclaw.app.ui.design.ClawPanel
import ai.openclaw.app.ui.design.ClawTheme
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap

/**
 * Somark: Jagan's everyday launcher and status-bar icons. Events Solen raises can swap them for a
 * while; this panel says when one is.
 */
@Composable
internal fun SomarkAppIconsPanel() {
  val context = LocalContext.current
  val state by remember(context) { SomarkIcons.state(context) }.collectAsState()
  val current = state ?: return
  val tileShape = RoundedCornerShape(ClawTheme.radii.control)
  val iconPx = with(LocalDensity.current) { 52.dp.roundToPx() }

  ClawPanel(verticalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs)) {
    Text(text = nativeString("App icon"), style = ClawTheme.type.section, color = ClawTheme.colors.text)
    Text(
      text = nativeString("Changes when you leave Somark. One UI Home may move the icon to the end of a home screen page when it changes."),
      style = ClawTheme.type.caption,
      color = ClawTheme.colors.textMuted,
    )
    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs),
      verticalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs),
    ) {
      SomarkIcons.launcherIcons.forEach { icon ->
        val bitmap =
          remember(icon.preview, iconPx) {
            ContextCompat.getDrawable(context, icon.preview)?.toBitmap(iconPx, iconPx)?.asImageBitmap()
          }
        IconTile(
          label = SomarkIcons.label(icon),
          selected = icon.id == current.launcherChoice,
          shape = tileShape,
          onClick = { SomarkIcons.chooseLauncher(context, icon.id) },
        ) {
          bitmap?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.size(52.dp).clip(RoundedCornerShape(14.dp))) }
        }
      }
    }
    Text(
      text = nativeString("Status bar icon"),
      style = ClawTheme.type.section,
      color = ClawTheme.colors.text,
      modifier = Modifier.padding(top = ClawTheme.spacing.xxs),
    )
    Text(
      text = nativeString("Shown on Somark's notifications. Android draws it in one color."),
      style = ClawTheme.type.caption,
      color = ClawTheme.colors.textMuted,
    )
    FlowRow(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs),
      verticalArrangement = Arrangement.spacedBy(ClawTheme.spacing.xxs),
    ) {
      SomarkIcons.statusIcons.forEach { icon ->
        IconTile(
          label = SomarkIcons.label(icon),
          selected = icon.id == current.statusChoice,
          shape = tileShape,
          onClick = { SomarkIcons.chooseStatus(context, icon.id) },
        ) {
          Box(
            modifier = Modifier.size(52.dp).clip(RoundedCornerShape(14.dp)).background(Color(0xFF1F2328)),
            contentAlignment = Alignment.Center,
          ) {
            Icon(painter = painterResource(icon.res), contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
          }
        }
      }
    }
    if (current.active.isNotEmpty()) {
      Text(
        text = nativeString("Swapped for now by: \$events", current.active.keys.sorted().joinToString(", ")),
        style = ClawTheme.type.caption,
        color = ClawTheme.colors.textMuted,
      )
    }
  }
}

@Composable
private fun IconTile(
  label: String,
  selected: Boolean,
  shape: RoundedCornerShape,
  onClick: () -> Unit,
  icon: @Composable () -> Unit,
) {
  Column(
    modifier =
      Modifier
        .width(84.dp)
        .clip(shape)
        .background(if (selected) ClawTheme.colors.surfacePressed else ClawTheme.colors.surface)
        .border(1.dp, if (selected) ClawTheme.colors.primary else ClawTheme.colors.borderStrong, shape)
        .clickable(role = Role.RadioButton, onClick = onClick)
        .padding(vertical = 8.dp, horizontal = 4.dp),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(6.dp),
  ) {
    icon()
    Text(
      text = label,
      style = ClawTheme.type.caption,
      color = if (selected) ClawTheme.colors.text else ClawTheme.colors.textMuted,
      textAlign = TextAlign.Center,
      maxLines = 2,
    )
  }
}
