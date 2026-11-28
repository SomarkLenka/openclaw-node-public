package ai.openclaw.app.somark

import ai.openclaw.app.MainActivity
import ai.openclaw.app.NodeApp
import ai.openclaw.app.NodeForegroundService
import ai.openclaw.app.i18n.nativeString
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.UUID

/**
 * Somark (Jagan, Nov 28): the chat widget's compose sheet, shown over the home screen. It routes
 * the message with [SomarkAgentRouter] (the chip shows where and why; tap it to switch) and sends
 * it into the phone's own chat with that agent. The reply arrives as that agent's notification.
 */
class SomarkComposeActivity : ComponentActivity() {
  companion object {
    const val EXTRA_DICTATE = "org.somark.app.extra.COMPOSE_DICTATE"
    private val scrim = Color(0x99000000)
    private val sheet = Color(0xFF1F2025)
    private val field = Color(0xFF2C2D33)
    private val textColor = Color(0xFFF1F1F4)
    private val muted = Color(0xFFA9ABB3)
  }

  private var text by mutableStateOf("")

  private val dictation =
    registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
      val spoken =
        result.data
          ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
          ?.firstOrNull()
          ?.trim()
          .orEmpty()
      if (spoken.isNotEmpty()) text = if (text.isBlank()) spoken else "${text.trimEnd()} $spoken"
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val state = SomarkAgentFeed.state(applicationContext)
    if (state.agents.isEmpty()) {
      openApp()
      return
    }
    if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_DICTATE, false)) dictate()
    setContent { Sheet(state) }
  }

  @Composable
  private fun Sheet(state: SomarkFeedState) {
    var manual by remember { mutableStateOf<String?>(null) }
    val auto = SomarkAgentRouter.route(text, state.agents)
    val agent = state.agents.firstOrNull { it.id == manual } ?: auto?.agent ?: state.agents.first()
    val index = state.agents.indexOf(agent).coerceAtLeast(0)
    val palette = SomarkAgentPalette.forIndex(index)
    val reason =
      when {
        manual != null -> nativeString("your choice")
        auto?.matched != null -> nativeString("mentions %1\$s", auto.matched)
        else -> nativeString("personal")
      }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }

    Box(
      modifier =
        Modifier
          .fillMaxSize()
          .background(scrim)
          .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { finish() },
      contentAlignment = Alignment.BottomCenter,
    ) {
      Column(
        modifier =
          Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
            .padding(12.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(sheet)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
      ) {
        Row(
          modifier =
            Modifier
              .clip(RoundedCornerShape(22.dp))
              .background(Color(palette.background))
              .clickable {
                val others = state.agents.filter { it.id != agent.id }
                manual = others.firstOrNull()?.id ?: agent.id
              }.padding(start = 6.dp, end = 16.dp, top = 6.dp, bottom = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
          horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
          val avatar = remember(agent.id) { SomarkAgentAvatars.circle(applicationContext, agent.id, 96) }
          if (avatar != null) {
            Image(
              bitmap = avatar.asImageBitmap(),
              contentDescription = null,
              contentScale = ContentScale.Crop,
              modifier = Modifier.size(32.dp).clip(CircleShape),
            )
          }
          Text(
            text = nativeString("To %1\$s · %2\$s", agent.name, reason),
            color = Color(palette.text),
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
          )
        }
        BasicTextField(
          value = text,
          onValueChange = { text = it },
          textStyle = TextStyle(color = textColor, fontSize = 17.sp),
          cursorBrush = SolidColor(textColor),
          modifier =
            Modifier
              .fillMaxWidth()
              .heightIn(min = 96.dp)
              .clip(RoundedCornerShape(18.dp))
              .background(field)
              .padding(14.dp)
              .focusRequester(focus),
          decorationBox = { inner ->
            Box {
              if (text.isEmpty()) {
                Text(nativeString("Ask anything. Work goes to Eramus, the rest to Solen."), color = muted, fontSize = 17.sp)
              }
              inner()
            }
          },
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
          Box(
            modifier =
              Modifier
                .clip(RoundedCornerShape(24.dp))
                .background(field)
                .clickable { dictate() }
                .padding(horizontal = 16.dp, vertical = 12.dp),
          ) {
            Text(nativeString("Dictate"), color = textColor, fontSize = 15.sp)
          }
          Spacer(Modifier.weight(1f))
          val ready = text.isNotBlank()
          Box(
            modifier =
              Modifier
                .clip(RoundedCornerShape(24.dp))
                .background(if (ready) Color(palette.accent) else field)
                .clickable(enabled = ready) { send(state, agent, text.trim()) }
                .padding(horizontal = 22.dp, vertical = 12.dp),
          ) {
            Text(
              nativeString("Send"),
              color = if (ready) Color(0xFF15161A) else muted,
              fontSize = 15.sp,
              fontWeight = FontWeight.Bold,
            )
          }
        }
      }
    }
  }

  private fun dictate() {
    val intent =
      Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_PROMPT, nativeString("Speak to your agents"))
    runCatching { dictation.launch(intent) }
      .onFailure { Toast.makeText(this, nativeString("Dictation isn't available on this phone."), Toast.LENGTH_SHORT).show() }
  }

  private fun send(
    state: SomarkFeedState,
    agent: SomarkFeedAgent,
    message: String,
  ) {
    val target = SomarkAgentWidget.homeTarget(state, agent, runId = "widget-" + UUID.randomUUID())
    val app = application as? NodeApp
    if (target == null || app == null) {
      openApp()
      return
    }
    val appContext = applicationContext
    val isCurrent = NodeForegroundService.resume(appContext, startNow = false)
    runCatching { NodeForegroundService.start(appContext) }
    val name = agent.name
    app.launchRuntimeTask {
      val sent =
        runCatching {
          app.ensureBackgroundRuntime().sendConversationNotificationReply(
            target = target,
            reply = message,
            idempotencyKey = "somark-widget-" + UUID.randomUUID(),
            isCurrent = isCurrent,
          )
        }.getOrDefault(false)
      Handler(Looper.getMainLooper()).post {
        val note = if (sent) nativeString("Sent to %1\$s", name) else nativeString("Couldn't reach %1\$s. Open Somark and try again.", name)
        Toast.makeText(appContext, note, Toast.LENGTH_SHORT).show()
      }
    }
    finish()
  }

  private fun openApp() {
    startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    finish()
  }
}
