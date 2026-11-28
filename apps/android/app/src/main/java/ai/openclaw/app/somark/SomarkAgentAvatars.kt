package ai.openclaw.app.somark

import ai.openclaw.app.GatewayAgentSummary
import ai.openclaw.app.ui.design.AgentAvatarSource
import ai.openclaw.app.ui.design.agentAvatarSource
import ai.openclaw.app.ui.image.RemoteImageResult
import ai.openclaw.app.ui.image.decodeRemoteImageBitmap
import ai.openclaw.app.ui.image.safeRemoteImageStore
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.Base64
import android.util.Log
import android.util.LruCache
import androidx.core.content.edit
import androidx.core.graphics.drawable.IconCompat
import java.io.File
import java.security.MessageDigest

/**
 * Somark (Jagan, Nov 28): each agent's gateway avatar (identity.avatar), cached on the phone as a
 * small square PNG so chat notifications and the home-screen widget can show it without the
 * gateway. Refreshed whenever agents.list loads; a changed avatar replaces the cached file.
 */
internal object SomarkAgentAvatars {
  private const val TAG = "SomarkAvatars"
  private const val SIZE_PX = 192
  private const val DECODE_MAX_PX = 512
  private const val MAX_DATA_BYTES = 2 * 1024 * 1024
  private const val PREFS = "somark.agent_avatars"
  private const val DIR = "somark-avatars"

  private val memory = LruCache<String, Bitmap>(8)

  /** Caches every agent's avatar. Returns true when any cached avatar changed. */
  suspend fun refresh(
    context: Context,
    agents: List<GatewayAgentSummary>,
  ): Boolean {
    var changed = false
    for (agent in agents) {
      val source = agentAvatarSource(agent)
      val fingerprint = source?.let(::fingerprint)
      val prefs = prefs(context)
      val stored = prefs.getString(agent.id, null)
      if (fingerprint == stored) continue
      val file = file(context, agent.id)
      if (source == null) {
        file.delete()
        memory.remove(agent.id)
        prefs.edit { remove(agent.id) }
        changed = true
        continue
      }
      val bitmap = runCatching { load(source) }.getOrNull()
      if (bitmap == null) {
        // Keep whatever was cached; a later agents.list retries.
        Log.w(TAG, "avatar for ${agent.id} did not load")
        continue
      }
      val square = square(bitmap, SIZE_PX)
      val saved =
        runCatching {
          file.parentFile?.mkdirs()
          val tmp = File(file.parentFile, file.name + ".tmp")
          tmp.outputStream().use { square.compress(Bitmap.CompressFormat.PNG, 100, it) }
          check(tmp.renameTo(file))
        }.isSuccess
      if (!saved) continue
      memory.put(agent.id, square)
      prefs.edit { putString(agent.id, fingerprint) }
      changed = true
    }
    return changed
  }

  /** The cached square avatar, or null when the agent has none (or it has not loaded yet). */
  fun bitmap(
    context: Context,
    agentId: String,
  ): Bitmap? {
    memory.get(agentId)?.let { return it }
    val file = file(context, agentId)
    if (!file.isFile) return null
    val decoded = runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull() ?: return null
    memory.put(agentId, decoded)
    return decoded
  }

  /** A circular copy of the avatar at [sizePx], for widget rows and notification people. */
  fun circle(
    context: Context,
    agentId: String,
    sizePx: Int,
  ): Bitmap? = bitmap(context, agentId)?.let { circle(it, sizePx) }

  /** The avatar for a MessagingStyle Person. */
  fun personIcon(
    context: Context,
    agentId: String,
  ): IconCompat? = circle(context, agentId, SIZE_PX)?.let(IconCompat::createWithBitmap)

  /**
   * The avatar for a conversation shortcut. Android draws conversation notifications with the
   * shortcut's icon, masked like an adaptive icon, so the avatar sits inside the 72/108 safe zone.
   */
  fun shortcutIcon(
    context: Context,
    agentId: String,
  ): IconCompat? {
    val avatar = bitmap(context, agentId) ?: return null
    val full = 216
    val inner = full * 72 / 108
    val out = Bitmap.createBitmap(full, full, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(edgeColor(avatar))
    val offset = (full - inner) / 2
    canvas.drawBitmap(avatar, null, Rect(offset, offset, offset + inner, offset + inner), Paint(Paint.FILTER_BITMAP_FLAG))
    return IconCompat.createWithAdaptiveBitmap(out)
  }

  private suspend fun load(source: AgentAvatarSource): Bitmap? =
    when (source) {
      is AgentAvatarSource.Remote -> {
        (safeRemoteImageStore.get(source.url) as? RemoteImageResult.Raster)?.bitmap
      }

      is AgentAvatarSource.Data -> {
        if (source.mimeType == "image/svg+xml") {
          null
        } else {
          val bytes =
            runCatching { Base64.decode(source.base64, Base64.DEFAULT) }
              .getOrNull()
              ?.takeIf { it.isNotEmpty() && it.size <= MAX_DATA_BYTES }
          bytes?.let { decodeRemoteImageBitmap(it, DECODE_MAX_PX, source.mimeType) }
        }
      }
    }

  private fun fingerprint(source: AgentAvatarSource): String {
    val raw =
      when (source) {
        is AgentAvatarSource.Remote -> "url:" + source.url
        is AgentAvatarSource.Data -> "data:" + source.mimeType + ":" + source.base64
      }
    return sha256(raw)
  }

  /** Centre-crops to a square of [sizePx]. */
  internal fun square(
    src: Bitmap,
    sizePx: Int,
  ): Bitmap {
    val side = minOf(src.width, src.height)
    val left = (src.width - side) / 2
    val top = (src.height - side) / 2
    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    Canvas(out).drawBitmap(
      src,
      Rect(left, top, left + side, top + side),
      Rect(0, 0, sizePx, sizePx),
      Paint(Paint.FILTER_BITMAP_FLAG),
    )
    return out
  }

  private fun circle(
    src: Bitmap,
    sizePx: Int,
  ): Bitmap {
    val scaled = if (src.width == sizePx && src.height == sizePx) src else square(src, sizePx)
    val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
    val paint =
      Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
      }
    Canvas(out).drawOval(RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()), paint)
    return out
  }

  /** The average colour of the (square) avatar's outer edge, used to pad the shortcut icon. */
  private fun edgeColor(src: Bitmap): Int {
    val last = minOf(src.width, src.height) - 1
    if (last < 0) return Color.DKGRAY
    var r = 0L
    var g = 0L
    var b = 0L
    var n = 0L
    val step = maxOf(1, last / 24)
    for (i in 0..last step step) {
      for (pixel in intArrayOf(src.getPixel(i, 0), src.getPixel(i, last), src.getPixel(0, i), src.getPixel(last, i))) {
        r += Color.red(pixel)
        g += Color.green(pixel)
        b += Color.blue(pixel)
        n++
      }
    }
    return Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
  }

  private fun file(
    context: Context,
    agentId: String,
  ): File = File(File(context.applicationContext.filesDir, DIR), sha256("agent:$agentId").take(24) + ".png")

  private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

  private fun sha256(value: String): String =
    MessageDigest
      .getInstance("SHA-256")
      .digest(value.toByteArray(Charsets.UTF_8))
      .joinToString("") { "%02x".format(it) }
}
