package ai.openclaw.app.somark

import ai.openclaw.app.ConversationNotificationLaunchActivity
import ai.openclaw.app.R
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somarkCallFillInIntent
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.core.net.toUri

/** Home-screen chat widget (4x1). See [SomarkChatWidget]. */
class SomarkChatWidgetProvider : AppWidgetProvider() {
  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    SomarkChatWidget.render(context, appWidgetManager, appWidgetIds)
  }
}

/** Where a message typed into the chat widget goes, and why. */
internal data class SomarkRoute(
  val agent: SomarkFeedAgent,
  /** The work term or agent name that decided it; null for the personal default. */
  val matched: String?,
)

/**
 * Somark (Jagan, Nov 28): routing for the chat widget. A message that names an agent goes to that
 * agent; one that mentions Jagan's work (InfoQuest, Steelkraft, OpenClaw, CorpoCode, Somark,
 * OC Agents) goes to the work agent (Eramus); everything else goes to the personal agent (Solen).
 */
internal object SomarkAgentRouter {
  val workTerms = listOf("InfoQuest", "Steelkraft", "OpenClaw", "CorpoCode", "Somark", "OC Agents")

  fun route(
    text: String,
    agents: List<SomarkFeedAgent>,
  ): SomarkRoute? {
    val personal = agents.getOrNull(0) ?: return null
    val work = agents.getOrNull(1) ?: return SomarkRoute(personal, null)
    val lower = text.lowercase()
    agents
      .firstOrNull { agent -> Regex("\\b${Regex.escape(agent.name.lowercase())}\\b").containsMatchIn(lower) }
      ?.let { return SomarkRoute(it, it.name) }
    val term = workTerms.firstOrNull { lower.contains(it.lowercase()) }
    return if (term != null) SomarkRoute(work, term) else SomarkRoute(personal, null)
  }
}

/**
 * Somark (Jagan, Nov 28): a 4x1 chat widget. The box opens a small compose sheet over the home
 * screen ([SomarkComposeActivity]; widgets cannot hold a text field), the microphone opens it
 * dictating, and each avatar calls that agent.
 */
internal object SomarkChatWidget {
  private const val TAG = "SomarkChatWidget"
  private val callIds = intArrayOf(R.id.somark_chat_call_0, R.id.somark_chat_call_1)
  private val avatarIds = intArrayOf(R.id.somark_chat_avatar_0, R.id.somark_chat_avatar_1)
  private val fallbackIds = intArrayOf(R.id.somark_chat_fallback_0, R.id.somark_chat_fallback_1)

  fun refresh(context: Context) {
    runCatching {
      val manager = AppWidgetManager.getInstance(context) ?: return
      val ids = manager.getAppWidgetIds(ComponentName(context, SomarkChatWidgetProvider::class.java))
      if (ids.isNotEmpty()) render(context, manager, ids)
    }.onFailure { Log.w(TAG, "chat widget refresh failed", it) }
  }

  fun render(
    context: Context,
    manager: AppWidgetManager,
    ids: IntArray,
  ) {
    val agents = SomarkAgentFeed.state(context).agents
    val views = RemoteViews(context.packageName, R.layout.somark_chat_widget)
    views.setTextViewText(
      R.id.somark_chat_hint,
      if (agents.isEmpty()) nativeString("Ask your agents…") else nativeString("Ask %1\$s…", agents.take(2).joinToString(" or ") { it.name }),
    )
    views.setOnClickPendingIntent(R.id.somark_chat_field, composeIntent(context, dictate = false))
    views.setOnClickPendingIntent(R.id.somark_chat_mic, composeIntent(context, dictate = true))
    views.setContentDescription(R.id.somark_chat_mic, nativeString("Dictate a message"))
    callIds.forEachIndexed { index, callId ->
      val agent = agents.getOrNull(index)
      if (agent == null) {
        views.setViewVisibility(callId, View.GONE)
        return@forEachIndexed
      }
      views.setViewVisibility(callId, View.VISIBLE)
      SomarkAgentWidget.bindAvatar(context, views, avatarIds[index], fallbackIds[index], agent)
      views.setContentDescription(callId, nativeString("Call %1\$s", agent.name))
      views.setOnClickPendingIntent(callId, callIntent(context, agent.id, index))
    }
    for (id in ids) {
      runCatching { manager.updateAppWidget(id, views) }.onFailure { Log.w(TAG, "chat widget $id update failed", it) }
    }
  }

  private fun composeIntent(
    context: Context,
    dictate: Boolean,
  ): PendingIntent =
    PendingIntent.getActivity(
      context,
      if (dictate) 2 else 1,
      Intent(context, SomarkComposeActivity::class.java)
        .setData("somark-widget://compose/${if (dictate) "dictate" else "type"}".toUri())
        .putExtra(SomarkComposeActivity.EXTRA_DICTATE, dictate)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

  private fun callIntent(
    context: Context,
    agentId: String,
    index: Int,
  ): PendingIntent =
    PendingIntent.getActivity(
      context,
      10 + index,
      somarkCallFillInIntent(agentId).setClass(context, ConversationNotificationLaunchActivity::class.java),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}
