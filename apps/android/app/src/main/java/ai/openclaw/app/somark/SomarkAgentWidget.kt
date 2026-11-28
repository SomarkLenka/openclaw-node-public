package ai.openclaw.app.somark

import ai.openclaw.app.ConversationNotificationLaunchActivity
import ai.openclaw.app.ConversationNotificationTarget
import ai.openclaw.app.R
import ai.openclaw.app.conversationNotificationFillInIntent
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.somarkCallFillInIntent
import ai.openclaw.app.somarkOpenAppFillInIntent
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.format.DateUtils
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import androidx.annotation.DrawableRes

/** Home-screen widget: Solen and Eramus with a summary and their recent updates. See [SomarkAgentWidget]. */
class SomarkAgentWidgetProvider : AppWidgetProvider() {
  override fun onUpdate(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetIds: IntArray,
  ) {
    SomarkAgentWidget.render(context, appWidgetManager, appWidgetIds, full = true)
  }

  override fun onAppWidgetOptionsChanged(
    context: Context,
    appWidgetManager: AppWidgetManager,
    appWidgetId: Int,
    newOptions: Bundle,
  ) {
    SomarkAgentWidget.render(context, appWidgetManager, intArrayOf(appWidgetId), full = true)
  }
}

/** Each agent's colours, taken from its avatar: Solen ivory and gold, Eramus deep navy and silver. */
internal data class SomarkAgentPalette(
  val background: Int,
  val text: Int,
  val secondary: Int,
  val accent: Int,
  val callIcon: Int,
  val buttonIcon: Int,
  @param:DrawableRes val top: Int,
  @param:DrawableRes val middle: Int,
  @param:DrawableRes val bottom: Int,
  @param:DrawableRes val button: Int,
  @param:DrawableRes val call: Int,
  @param:DrawableRes val panel: Int,
) {
  companion object {
    val light =
      SomarkAgentPalette(
        background = 0xFFF3ECE0.toInt(),
        text = 0xFF2B2418.toInt(),
        secondary = 0xFF6A5A40.toInt(),
        accent = 0xFF85621C.toInt(),
        callIcon = 0xFF2B2418.toInt(),
        buttonIcon = 0xFF2B2418.toInt(),
        top = R.drawable.somark_w_top_light,
        middle = R.drawable.somark_w_mid_light,
        bottom = R.drawable.somark_w_bottom_light,
        button = R.drawable.somark_w_btn_light,
        call = R.drawable.somark_w_call_light,
        panel = R.drawable.somark_w_panel_light,
      )
    val dark =
      SomarkAgentPalette(
        background = 0xFF1D2536.toInt(),
        text = 0xFFE8EBF2.toInt(),
        secondary = 0xFF9EAABF.toInt(),
        accent = 0xFFA9C0E6.toInt(),
        callIcon = 0xFFE8EBF2.toInt(),
        buttonIcon = 0xFFE8EBF2.toInt(),
        top = R.drawable.somark_w_top_dark,
        middle = R.drawable.somark_w_mid_dark,
        bottom = R.drawable.somark_w_bottom_dark,
        button = R.drawable.somark_w_btn_dark,
        call = R.drawable.somark_w_call_dark,
        panel = R.drawable.somark_w_panel_dark,
      )

    /** The first (default, personal) agent is Solen's ivory and gold; the others Eramus's navy. */
    fun forIndex(index: Int): SomarkAgentPalette = if (index == 0) light else dark
  }
}

/**
 * Somark (Jagan, Nov 28): the agents widget, redesigned. One scrolling list on a single card: a
 * summary first (Solen's brief, split into Personal and Work), then Solen's updates, then
 * Eramus's, each section in its agent's avatar colours with chat and call buttons. Scrolling down
 * moves from the summary to Solen and on to Eramus.
 */
internal object SomarkAgentWidget {
  private const val TAG = "SomarkWidget"
  private const val AVATAR_PX = 96

  /** Redraws every placed widget (agents and chat) after the feed or the avatars change. */
  fun refresh(context: Context) {
    runCatching {
      val manager = AppWidgetManager.getInstance(context) ?: return
      val ids = manager.getAppWidgetIds(ComponentName(context, SomarkAgentWidgetProvider::class.java))
      if (ids.isNotEmpty()) render(context, manager, ids, full = false)
    }.onFailure { Log.w(TAG, "widget refresh failed", it) }
    SomarkChatWidget.refresh(context)
  }

  fun render(
    context: Context,
    manager: AppWidgetManager,
    ids: IntArray,
    full: Boolean,
  ) {
    val state = SomarkAgentFeed.state(context)
    for (id in ids) {
      val views = RemoteViews(context.packageName, R.layout.somark_agent_widget)
      views.setRemoteAdapter(R.id.somark_widget_list, items(context, state))
      views.setPendingIntentTemplate(R.id.somark_widget_list, templateIntent(context))
      runCatching {
        if (full) manager.updateAppWidget(id, views) else manager.partiallyUpdateAppWidget(id, views)
      }.onFailure { Log.w(TAG, "widget $id update failed", it) }
    }
  }

  private fun items(
    context: Context,
    state: SomarkFeedState,
  ): RemoteViews.RemoteCollectionItems {
    val builder =
      RemoteViews.RemoteCollectionItems
        .Builder()
        .setHasStableIds(true)
        .setViewTypeCount(3)
    builder.addItem(0L, summaryItem(context, state))
    SomarkAgentFeed.sections(state).forEachIndexed { index, section ->
      val palette = SomarkAgentPalette.forIndex(index)
      val base = (index + 1L) * 1000L
      builder.addItem(base, agentItem(context, state, section, palette))
      if (section.entries.isEmpty()) {
        builder.addItem(base + 1, noteItem(context, state, section.agent, palette))
      } else {
        section.entries.forEachIndexed { row, entry ->
          builder.addItem(base + 1 + row, updateItem(context, entry, palette, last = row == section.entries.lastIndex))
        }
      }
    }
    return builder.build()
  }

  private fun summaryItem(
    context: Context,
    state: SomarkFeedState,
  ): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.somark_w_item_summary)
    val agents = state.agents
    bindAvatar(context, views, R.id.somark_w_summary_avatar_0, R.id.somark_w_summary_fallback_0, agents.getOrNull(0))
    views.setViewVisibility(R.id.somark_w_summary_slot_1, if (agents.size > 1) View.VISIBLE else View.GONE)
    agents.getOrNull(1)?.let { bindAvatar(context, views, R.id.somark_w_summary_avatar_1, R.id.somark_w_summary_fallback_1, it) }

    val summary = SomarkAgentFeed.summary(state)
    views.setTextViewText(R.id.somark_w_summary_title, nativeString("Today so far"))
    val subtitle =
      when {
        agents.isEmpty() -> nativeString("Open Somark to connect")
        summary.atMs == null -> nativeString("No updates yet")
        summary.fromBrief -> nativeString("Summarised by %1\$s at %2\$s", agents.first().name, timeLabel(context, summary.atMs))
        else -> nativeString("Latest at %1\$s", timeLabel(context, summary.atMs))
      }
    views.setTextViewText(R.id.somark_w_summary_subtitle, subtitle)

    val personalAgent = agents.getOrNull(0)
    val workAgent = agents.getOrNull(1)
    views.setTextViewText(R.id.somark_w_summary_personal_label, nativeString("Personal"))
    views.setTextViewText(R.id.somark_w_summary_personal_text, summary.personal ?: nativeString("Nothing new."))
    views.setOnClickFillInIntent(R.id.somark_w_summary_personal, agentFillIn(state, personalAgent))
    views.setViewVisibility(R.id.somark_w_summary_work, if (workAgent != null || summary.work != null) View.VISIBLE else View.GONE)
    views.setTextViewText(R.id.somark_w_summary_work_label, nativeString("Work"))
    views.setTextViewText(R.id.somark_w_summary_work_text, summary.work ?: nativeString("Nothing new."))
    views.setOnClickFillInIntent(R.id.somark_w_summary_work, agentFillIn(state, workAgent))
    views.setTextViewText(
      R.id.somark_w_summary_hint,
      if (agents.isEmpty()) "" else nativeString("Scroll for %1\$s", agents.joinToString(" & ") { it.name }),
    )
    return views
  }

  private fun agentItem(
    context: Context,
    state: SomarkFeedState,
    section: SomarkFeedSection,
    palette: SomarkAgentPalette,
  ): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.somark_w_item_agent)
    val agent = section.agent
    views.setInt(R.id.somark_w_agent_box, "setBackgroundResource", palette.top)
    bindAvatar(context, views, R.id.somark_w_agent_avatar, R.id.somark_w_agent_fallback, agent)
    views.setTextViewText(R.id.somark_w_agent_name, agent.name)
    views.setTextColor(R.id.somark_w_agent_name, palette.text)
    val latest = section.entries.firstOrNull()
    views.setTextViewText(
      R.id.somark_w_agent_subtitle,
      latest?.let { nativeString("Updated %1\$s", timeLabel(context, it.atMs)) } ?: nativeString("No updates yet"),
    )
    views.setTextColor(R.id.somark_w_agent_subtitle, palette.accent)
    views.setInt(R.id.somark_w_agent_chat, "setBackgroundResource", palette.button)
    views.setInt(R.id.somark_w_agent_chat, "setColorFilter", palette.buttonIcon)
    views.setContentDescription(R.id.somark_w_agent_chat, nativeString("Chat with %1\$s", agent.name))
    views.setOnClickFillInIntent(R.id.somark_w_agent_chat, agentFillIn(state, agent))
    views.setInt(R.id.somark_w_agent_call, "setBackgroundResource", palette.call)
    views.setInt(R.id.somark_w_agent_call, "setColorFilter", palette.callIcon)
    views.setContentDescription(R.id.somark_w_agent_call, nativeString("Call %1\$s", agent.name))
    views.setOnClickFillInIntent(R.id.somark_w_agent_call, somarkCallFillInIntent(agent.id))
    views.setOnClickFillInIntent(R.id.somark_w_agent_box, agentFillIn(state, agent))
    return views
  }

  private fun updateItem(
    context: Context,
    entry: SomarkFeedEntry,
    palette: SomarkAgentPalette,
    last: Boolean,
  ): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.somark_w_item_update)
    views.setInt(R.id.somark_w_update_box, "setBackgroundResource", if (last) palette.bottom else palette.middle)
    views.setTextViewText(
      R.id.somark_w_update_meta,
      listOfNotNull(entry.title ?: nativeString("Chat"), timeLabel(context, entry.atMs)).joinToString(" · "),
    )
    views.setTextColor(R.id.somark_w_update_meta, palette.accent)
    views.setTextViewText(R.id.somark_w_update_text, entry.text)
    views.setTextColor(R.id.somark_w_update_text, palette.text)
    views.setOnClickFillInIntent(R.id.somark_w_update_box, entryFillIn(entry))
    return views
  }

  private fun noteItem(
    context: Context,
    state: SomarkFeedState,
    agent: SomarkFeedAgent,
    palette: SomarkAgentPalette,
  ): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.somark_w_item_update)
    views.setInt(R.id.somark_w_update_box, "setBackgroundResource", palette.bottom)
    views.setViewVisibility(R.id.somark_w_update_meta, View.GONE)
    views.setTextViewText(R.id.somark_w_update_text, nativeString("Nothing from %1\$s yet.", agent.name))
    views.setTextColor(R.id.somark_w_update_text, palette.secondary)
    views.setOnClickFillInIntent(R.id.somark_w_update_box, agentFillIn(state, agent))
    return views
  }

  internal fun bindAvatar(
    context: Context,
    views: RemoteViews,
    imageId: Int,
    fallbackId: Int,
    agent: SomarkFeedAgent?,
  ) {
    val bitmap = agent?.let { SomarkAgentAvatars.circle(context, it.id, AVATAR_PX) }
    if (bitmap != null) {
      views.setImageViewBitmap(imageId, bitmap)
      views.setViewVisibility(imageId, View.VISIBLE)
      views.setViewVisibility(fallbackId, View.GONE)
    } else {
      views.setViewVisibility(imageId, View.GONE)
      views.setViewVisibility(fallbackId, View.VISIBLE)
      views.setTextViewText(fallbackId, agent?.emoji ?: agent?.name?.take(1)?.uppercase() ?: "S")
    }
  }

  private fun entryFillIn(entry: SomarkFeedEntry): Intent =
    conversationNotificationFillInIntent(
      ConversationNotificationTarget(
        gatewayStableId = entry.gatewayId,
        agentId = entry.agentId,
        sessionKey = entry.sessionKey,
        runId = "widget",
      ),
    )

  /** Opens the phone's own chat with the agent, or the app when that is not known yet. */
  internal fun agentFillIn(
    state: SomarkFeedState,
    agent: SomarkFeedAgent?,
  ): Intent {
    val target = homeTarget(state, agent) ?: return somarkOpenAppFillInIntent()
    return conversationNotificationFillInIntent(target)
  }

  internal fun homeTarget(
    state: SomarkFeedState,
    agent: SomarkFeedAgent?,
    runId: String = "widget",
  ): ConversationNotificationTarget? {
    val gatewayId = state.gatewayId ?: return null
    val home = agent?.homeSessionKey ?: return null
    return ConversationNotificationTarget(gatewayStableId = gatewayId, agentId = agent.id, sessionKey = home, runId = runId)
  }

  private fun templateIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(
      context,
      0,
      Intent(context, ConversationNotificationLaunchActivity::class.java),
      // Mutable so each row's fill-in can name its conversation or call; the activity re-validates it.
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

  internal fun timeLabel(
    context: Context,
    atMs: Long,
  ): String =
    if (DateUtils.isToday(atMs)) {
      android.text.format.DateFormat
        .getTimeFormat(context)
        .format(atMs)
    } else {
      DateUtils.formatDateTime(context, atMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
}
