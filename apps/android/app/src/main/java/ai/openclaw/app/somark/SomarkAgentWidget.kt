package ai.openclaw.app.somark

import ai.openclaw.app.ConversationNotificationLaunchActivity
import ai.openclaw.app.ConversationNotificationTarget
import ai.openclaw.app.R
import ai.openclaw.app.conversationNotificationFillInIntent
import ai.openclaw.app.i18n.nativeString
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
import androidx.core.net.toUri

/** Home-screen widget: Solen and Eramus with their recent updates. See [SomarkAgentWidget]. */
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

  override fun onReceive(
    context: Context,
    intent: Intent,
  ) {
    if (intent.action == SomarkAgentWidget.ACTION_SHOW_PAGE) {
      val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
      val page = intent.getIntExtra(SomarkAgentWidget.EXTRA_PAGE, 0)
      if (id != AppWidgetManager.INVALID_APPWIDGET_ID) SomarkAgentWidget.showPage(context, id, page)
      return
    }
    super.onReceive(context, intent)
  }
}

/**
 * Somark (Jagan, Nov 28): a full-width home-screen widget showing each agent with its recent
 * updates. The cards form a stack: everything together first, then one card per agent, so a swipe
 * on the stack moves between "All", Solen and Eramus; the name buttons above jump straight to one.
 * Rows open that conversation in the app.
 *
 * Android widgets have no horizontal pager, so StackView is the swipeable container (a vertical
 * flick moves to the next card). Data refreshes are partial updates that only replace the cards,
 * so they keep whichever card is showing.
 */
internal object SomarkAgentWidget {
  const val ACTION_SHOW_PAGE = "org.somark.app.widget.SHOW_PAGE"
  const val EXTRA_PAGE = "org.somark.app.widget.PAGE"
  private const val TAG = "SomarkWidget"
  private const val MAX_TABS = 5
  private const val HEADER_AVATAR_PX = 96
  private const val ROW_AVATAR_PX = 66

  private val tabIds =
    intArrayOf(
      R.id.somark_widget_tab_0,
      R.id.somark_widget_tab_1,
      R.id.somark_widget_tab_2,
      R.id.somark_widget_tab_3,
      R.id.somark_widget_tab_4,
    )
  private val rowIds =
    intArrayOf(R.id.somark_widget_row_0, R.id.somark_widget_row_1, R.id.somark_widget_row_2, R.id.somark_widget_row_3)
  private val rowSlotIds =
    intArrayOf(R.id.somark_widget_row_slot_0, R.id.somark_widget_row_slot_1, R.id.somark_widget_row_slot_2, R.id.somark_widget_row_slot_3)
  private val rowAvatarIds =
    intArrayOf(R.id.somark_widget_row_avatar_0, R.id.somark_widget_row_avatar_1, R.id.somark_widget_row_avatar_2, R.id.somark_widget_row_avatar_3)
  private val rowFallbackIds =
    intArrayOf(R.id.somark_widget_row_fallback_0, R.id.somark_widget_row_fallback_1, R.id.somark_widget_row_fallback_2, R.id.somark_widget_row_fallback_3)
  private val rowMetaIds =
    intArrayOf(R.id.somark_widget_row_meta_0, R.id.somark_widget_row_meta_1, R.id.somark_widget_row_meta_2, R.id.somark_widget_row_meta_3)
  private val rowTextIds =
    intArrayOf(R.id.somark_widget_row_text_0, R.id.somark_widget_row_text_1, R.id.somark_widget_row_text_2, R.id.somark_widget_row_text_3)

  /** Redraws every placed widget after the feed or the avatars change. Safe to call often. */
  fun refresh(context: Context) {
    runCatching {
      val manager = AppWidgetManager.getInstance(context) ?: return
      val ids = manager.getAppWidgetIds(ComponentName(context, SomarkAgentWidgetProvider::class.java))
      if (ids.isNotEmpty()) render(context, manager, ids, full = false)
    }.onFailure { Log.w(TAG, "widget refresh failed", it) }
  }

  fun render(
    context: Context,
    manager: AppWidgetManager,
    ids: IntArray,
    full: Boolean,
  ) {
    val state = SomarkAgentFeed.state(context)
    val pages = SomarkAgentFeed.pages(state)
    for (id in ids) {
      val rows = rowsFor(manager.getAppWidgetOptions(id))
      val views = RemoteViews(context.packageName, R.layout.somark_agent_widget)
      bindTabs(context, views, id, state, pages)
      bindStack(context, views, state, pages, rows)
      runCatching {
        if (full) manager.updateAppWidget(id, views) else manager.partiallyUpdateAppWidget(id, views)
      }.onFailure { Log.w(TAG, "widget $id update failed", it) }
    }
  }

  fun showPage(
    context: Context,
    id: Int,
    page: Int,
  ) {
    val views = RemoteViews(context.packageName, R.layout.somark_agent_widget)
    views.setDisplayedChild(R.id.somark_widget_stack, page.coerceAtLeast(0))
    runCatching { AppWidgetManager.getInstance(context).partiallyUpdateAppWidget(id, views) }
  }

  /**
   * How many update rows fit in the widget's portrait height: about 130 dp go to the name buttons,
   * the card header and the stack's offset, and a two-line row takes about 56 dp.
   */
  internal fun rowsFor(options: Bundle?): Int {
    val heightDp = options?.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0) ?: 0
    if (heightDp <= 0) return SomarkAgentFeed.ROWS_PER_PAGE
    return ((heightDp - 130) / 56).coerceIn(1, SomarkAgentFeed.ROWS_PER_PAGE)
  }

  private fun bindTabs(
    context: Context,
    views: RemoteViews,
    widgetId: Int,
    state: SomarkFeedState,
    pages: List<SomarkFeedPage>,
  ) {
    tabIds.forEachIndexed { index, tabId ->
      val page = pages.getOrNull(index)
      if (page == null || pages.size < 2) {
        views.setViewVisibility(tabId, View.GONE)
        return@forEachIndexed
      }
      val label = page.agentId?.let { agentId -> agentName(state, agentId) } ?: nativeString("All")
      views.setViewVisibility(tabId, View.VISIBLE)
      views.setTextViewText(tabId, label)
      views.setOnClickPendingIntent(tabId, pageIntent(context, widgetId, index))
    }
  }

  private fun bindStack(
    context: Context,
    views: RemoteViews,
    state: SomarkFeedState,
    pages: List<SomarkFeedPage>,
    rows: Int,
  ) {
    val items =
      RemoteViews.RemoteCollectionItems
        .Builder()
        .setHasStableIds(true)
        .setViewTypeCount(1)
    pages.forEachIndexed { index, page -> items.addItem(index.toLong(), card(context, state, page, rows)) }
    views.setRemoteAdapter(R.id.somark_widget_stack, items.build())
    views.setPendingIntentTemplate(R.id.somark_widget_stack, templateIntent(context))
  }

  private fun card(
    context: Context,
    state: SomarkFeedState,
    page: SomarkFeedPage,
    rows: Int,
  ): RemoteViews {
    val views = RemoteViews(context.packageName, R.layout.somark_agent_widget_card)
    val agent = page.agentId?.let { id -> state.agents.firstOrNull { it.id == id } }
    val combined = page.agentId == null

    // Header: one avatar for an agent's card, the first two agents' avatars for the combined card.
    val headerAgents = if (combined) state.agents.take(2) else listOfNotNull(agent)
    bindAvatar(context, views, R.id.somark_widget_header_avatar_0, R.id.somark_widget_header_fallback_0, headerAgents.getOrNull(0), HEADER_AVATAR_PX)
    views.setViewVisibility(R.id.somark_widget_header_slot_1, if (headerAgents.size > 1) View.VISIBLE else View.GONE)
    headerAgents.getOrNull(1)?.let {
      bindAvatar(context, views, R.id.somark_widget_header_avatar_1, R.id.somark_widget_header_fallback_1, it, HEADER_AVATAR_PX)
    }
    val title =
      when {
        agent != null -> agent.name
        state.agents.isNotEmpty() -> state.agents.joinToString(" & ") { it.name }
        else -> nativeString("Somark")
      }
    views.setTextViewText(R.id.somark_widget_title, title)
    val latest = page.entries.firstOrNull()
    val subtitle =
      when {
        latest != null -> nativeString("Updated %1\$s", timeLabel(context, latest.atMs))
        state.agents.isEmpty() -> nativeString("Open Somark to connect")
        else -> nativeString("No updates yet")
      }
    views.setTextViewText(R.id.somark_widget_subtitle, subtitle)
    views.setOnClickFillInIntent(R.id.somark_widget_card, agentFillIn(state, agent))

    views.setViewVisibility(R.id.somark_widget_empty, if (page.entries.isEmpty()) View.VISIBLE else View.GONE)
    if (page.entries.isEmpty()) {
      views.setTextViewText(
        R.id.somark_widget_empty,
        if (combined) {
          nativeString("Replies and updates from your agents appear here.")
        } else {
          nativeString("Nothing from %1\$s yet.", agent?.name ?: "")
        },
      )
    }

    rowIds.forEachIndexed { index, rowId ->
      val entry = page.entries.getOrNull(index)?.takeIf { index < rows }
      if (entry == null) {
        views.setViewVisibility(rowId, View.GONE)
        return@forEachIndexed
      }
      views.setViewVisibility(rowId, View.VISIBLE)
      val rowAgent = state.agents.firstOrNull { it.id == entry.agentId }
      views.setViewVisibility(rowSlotIds[index], if (combined) View.VISIBLE else View.GONE)
      if (combined) bindAvatar(context, views, rowAvatarIds[index], rowFallbackIds[index], rowAgent, ROW_AVATAR_PX)
      val meta =
        listOfNotNull(
          if (combined) rowAgent?.name ?: entry.agentId else null,
          entry.title,
          timeLabel(context, entry.atMs),
        ).joinToString(" · ")
      views.setTextViewText(rowMetaIds[index], meta)
      views.setTextViewText(rowTextIds[index], entry.text)
      views.setOnClickFillInIntent(rowId, entryFillIn(entry))
    }
    return views
  }

  private fun bindAvatar(
    context: Context,
    views: RemoteViews,
    imageId: Int,
    fallbackId: Int,
    agent: SomarkFeedAgent?,
    sizePx: Int,
  ) {
    val bitmap = agent?.let { SomarkAgentAvatars.circle(context, it.id, sizePx) }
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

  /** A card tap opens that agent's own chat on this phone, or the app for the combined card. */
  private fun agentFillIn(
    state: SomarkFeedState,
    agent: SomarkFeedAgent?,
  ): Intent {
    val gatewayId = state.gatewayId
    val home = agent?.homeSessionKey
    if (agent == null || gatewayId == null || home == null) return somarkOpenAppFillInIntent()
    return conversationNotificationFillInIntent(
      ConversationNotificationTarget(gatewayStableId = gatewayId, agentId = agent.id, sessionKey = home, runId = "widget"),
    )
  }

  private fun templateIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(
      context,
      0,
      Intent(context, ConversationNotificationLaunchActivity::class.java),
      // Mutable so each row's fill-in can name its conversation; the activity re-validates it.
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
    )

  private fun pageIntent(
    context: Context,
    widgetId: Int,
    page: Int,
  ): PendingIntent =
    PendingIntent.getBroadcast(
      context,
      widgetId * MAX_TABS + page,
      Intent(context, SomarkAgentWidgetProvider::class.java)
        .setAction(ACTION_SHOW_PAGE)
        .setData("somark-widget://page/$widgetId/$page".toUri())
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
        .putExtra(EXTRA_PAGE, page),
      PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

  private fun agentName(
    state: SomarkFeedState,
    agentId: String,
  ): String = state.agents.firstOrNull { it.id == agentId }?.name ?: agentId

  private fun timeLabel(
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
