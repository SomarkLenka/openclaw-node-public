package ai.openclaw.app.somark

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Somark: apps that OpenClaw must never see or touch.
 *
 * The list lives only on the phone. No gateway command can read the package names or change the
 * list; it is edited in Settings behind the device's biometric or screen-lock check. Every adapter
 * that exposes another app (notifications, installed apps, screen observe/act) asks [isDenied]
 * before it reads or acts, so a denied app is invisible at the lowest level.
 */
object SomarkAppDenylist {
  private const val PREFS_NAME = "somark.app_denylist"
  private const val KEY_PACKAGES = "packages"

  private val lock = Any()
  private var prefs: SharedPreferences? = null

  @Volatile
  private var packages: Set<String> = emptySet()
  private val packagesFlow = MutableStateFlow<Set<String>>(emptySet())

  /** Denied package names, for the Settings screen only. */
  val state: StateFlow<Set<String>> = packagesFlow.asStateFlow()

  /** Loads the list. Called from Application.onCreate, before any service can forward data. */
  fun init(context: Context) {
    synchronized(lock) {
      if (prefs != null) return
      val store = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      prefs = store
      publish(store.getStringSet(KEY_PACKAGES, emptySet()).orEmpty())
    }
  }

  fun isDenied(packageName: String?): Boolean {
    val normalized = normalize(packageName) ?: return false
    return normalized in packages
  }

  val size: Int get() = packages.size

  /** Replaces the list. Only the Settings screen calls this, after the user re-authenticates. */
  fun replace(
    context: Context,
    packageNames: Collection<String>,
  ) {
    synchronized(lock) {
      val store = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
      prefs = store
      val clean = packageNames.mapNotNull(::normalize).toSortedSet()
      store.edit().putStringSet(KEY_PACKAGES, clean).commit()
      publish(clean)
    }
  }

  private fun publish(next: Set<String>) {
    val clean = next.mapNotNull(::normalize).toSet()
    packages = clean
    packagesFlow.value = clean
  }

  private fun normalize(packageName: String?): String? = packageName?.trim()?.takeIf { it.isNotEmpty() && it.length <= 255 }
}
