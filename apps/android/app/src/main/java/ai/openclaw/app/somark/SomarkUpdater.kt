package ai.openclaw.app.somark

import ai.openclaw.app.BuildConfig
import ai.openclaw.app.NodeForegroundService
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.i18n.nativeString
import ai.openclaw.app.node.nodeInvokeError
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * Somark: the app keeps itself up to date from somark.org/builds, the same signed APKs the web
 * page lists. It checks the build list with the phone's somark.org credential, downloads the
 * newest build, checks its SHA-256, and hands it to Android's PackageInstaller.
 *
 * Android asks "Install update?" the first time (and Somark needs "Install unknown apps" once);
 * after Somark has installed itself once, later updates go through without a prompt. An update is
 * never installed in the middle of a call, because installing restarts the app.
 */
internal object SomarkUpdater {
  const val CHECK_COMMAND = "somark.update.check"
  const val ACTION_INSTALL = "org.somark.app.action.UPDATE_INSTALL"

  private const val TAG = "SomarkUpdater"
  private const val API_BASE = "https://api.somark.org"
  private const val CHANNEL_ID = "somark.updates"
  private const val NOTIFICATION_ID = 7402
  private const val APK_SUFFIX = "-thirdParty-release.apk"
  private const val MAX_APK_BYTES = 200L * 1024 * 1024
  private val SHA256 = Regex("^[0-9a-f]{64}$")

  /** Adds the phone's somark.org credential to a request, or null when the phone has none. */
  fun interface Auth {
    fun apply(builder: Request.Builder): Request.Builder
  }

  internal data class Build(
    val id: String,
    val file: String,
    val sha256: String,
    val size: Long,
    val version: String,
    val commit: String,
    val uploadedAt: String,
  )

  sealed interface Check {
    data object UpToDate : Check

    data class Available(
      val build: Build,
    ) : Check

    data class Failed(
      val reason: String,
    ) : Check
  }

  private val json = Json { ignoreUnknownKeys = true }
  private val installLock = Mutex()
  private val http by lazy {
    OkHttpClient
      .Builder()
      .connectTimeout(20, TimeUnit.SECONDS)
      .readTimeout(120, TimeUnit.SECONDS)
      .build()
  }

  // ------------------------------------------------------------------------------------------
  // Choosing a build (pure, tested)

  internal fun parseBuilds(body: String): List<Build> {
    val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
    val builds = root["builds"] as? JsonArray ?: return emptyList()
    return builds.mapNotNull { element ->
      val item = element as? JsonObject ?: return@mapNotNull null
      fun text(key: String) = (item[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
      Build(
        id = text("id"),
        file = text("file"),
        sha256 = text("sha256").lowercase(),
        size = text("size").toLongOrNull() ?: 0L,
        version = text("version"),
        commit = text("commit").lowercase(),
        uploadedAt = text("uploaded_at"),
      ).takeIf { it.id.isNotEmpty() && it.file.endsWith(APK_SUFFIX) && SHA256.matches(it.sha256) }
    }
  }

  private fun sameCommit(
    a: String,
    b: String,
  ): Boolean {
    val x = a.trim().lowercase()
    val y = b.trim().lowercase()
    if (x.length < 7 || y.length < 7) return false
    return x.startsWith(y) || y.startsWith(x)
  }

  private fun instant(value: String): Instant? = runCatching { Instant.parse(value) }.getOrNull()

  /**
   * The build to install, or null when this app is already the newest. Builds are compared by
   * commit, and a build older than this app's own build time is never offered.
   */
  internal fun pickUpdate(
    builds: List<Build>,
    currentCommit: String,
    currentBuiltAt: String,
  ): Build? {
    val newest = builds.maxByOrNull { instant(it.uploadedAt) ?: Instant.EPOCH } ?: return null
    if (sameCommit(newest.commit, currentCommit)) return null
    val builtAt = instant(currentBuiltAt)
    val uploadedAt = instant(newest.uploadedAt) ?: return null
    if (builtAt != null && !uploadedAt.isAfter(builtAt)) return null
    return newest
  }

  // ------------------------------------------------------------------------------------------
  // Network

  suspend fun checkForUpdate(auth: Auth?): Check =
    withContext(Dispatchers.IO) {
      if (auth == null) return@withContext Check.Failed("no somark.org credential on this phone yet")
      runCatching {
        val request = auth.apply(Request.Builder().url("$API_BASE/api/builds").header("Accept", "application/json")).build()
        http.newCall(request).execute().use { response ->
          if (!response.isSuccessful) return@withContext Check.Failed("build list returned HTTP ${response.code}")
          val update = pickUpdate(parseBuilds(response.body.string()), BuildConfig.GIT_COMMIT, BuildConfig.BUILD_TIMESTAMP)
          if (update == null) Check.UpToDate else Check.Available(update)
        }
      }.getOrElse { Check.Failed(it.message ?: it.javaClass.simpleName) }
    }

  /** Downloads [build] to app storage and checks its SHA-256. Returns the file, or throws. */
  private fun download(
    context: Context,
    auth: Auth,
    build: Build,
  ): File {
    val dir = File(context.noBackupFilesDir, "updates").apply { mkdirs() }
    dir.listFiles()?.forEach { it.delete() }
    val target = File(dir, "somark-update.apk")
    val path = "/api/builds/${Uri.encode(build.id)}/${Uri.encode(build.file)}"
    val request = auth.apply(Request.Builder().url("$API_BASE$path")).build()
    http.newCall(request).execute().use { response ->
      check(response.isSuccessful) { "download returned HTTP ${response.code}" }
      val digest = MessageDigest.getInstance("SHA-256")
      var total = 0L
      response.body.byteStream().use { input ->
        target.outputStream().use { output ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            check(total <= MAX_APK_BYTES) { "download is larger than any Somark build" }
            digest.update(buffer, 0, read)
            output.write(buffer, 0, read)
          }
        }
      }
      val actual = digest.digest().joinToString("") { "%02x".format(it) }
      if (actual != build.sha256) {
        target.delete()
        error("SHA-256 mismatch: expected ${build.sha256}, got $actual")
      }
    }
    return target
  }

  // ------------------------------------------------------------------------------------------
  // Install

  /**
   * Downloads and installs [build]. Returns a short status. Android may still ask the person to
   * confirm; that prompt arrives through [SomarkUpdateReceiver].
   */
  suspend fun install(
    context: Context,
    auth: Auth,
    build: Build,
  ): String =
    installLock.withLock {
      withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
          notifyNeedsPermission(app)
          return@withContext "needs_permission"
        }
        val apk = download(app, auth, build)
        val installer = app.packageManager.packageInstaller
        val params =
          PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            setSize(apk.length())
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
          }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
          session.openWrite("somark.apk", 0, apk.length()).use { out ->
            apk.inputStream().use { it.copyTo(out) }
            session.fsync(out)
          }
          val callback =
            PendingIntent.getBroadcast(
              app,
              sessionId,
              Intent(app, SomarkUpdateReceiver::class.java).putExtra(EXTRA_VERSION, build.version),
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
          session.commit(callback.intentSender)
        }
        "installing"
      }
    }

  internal const val EXTRA_VERSION = "somark.update.version"

  /** Update notices use Jagan's Update style (Notification Styles), never a default sound. */
  private fun ensureChannel(context: Context): String? {
    runCatching { context.getSystemService(NotificationManager::class.java)?.deleteNotificationChannel(CHANNEL_ID) }
    val style = SomarkNotificationStyles.style(context, SomarkNotificationStyles.UPDATE) ?: return null
    return SomarkNotificationStyles.ensureChannel(context, style)
  }

  private fun post(
    context: Context,
    title: String,
    text: String,
    intent: PendingIntent?,
    action: NotificationCompat.Action? = null,
  ) {
    runCatching {
      val channelId = ensureChannel(context) ?: return@runCatching
      val notification =
        NotificationCompat
          .Builder(context, channelId)
          .setSmallIcon(SomarkIcons.smallIcon(context))
          .setContentTitle(title)
          .setContentText(text)
          .setAutoCancel(true)
          .apply { intent?.let(::setContentIntent) }
          .apply { action?.let(::addAction) }
          .build()
      context.getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification)
    }.onFailure { Log.w(TAG, "Could not post update notification", it) }
  }

  private fun notifyNeedsPermission(context: Context) {
    val settings =
      Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    post(
      context,
      nativeString("Allow Somark to update itself"),
      nativeString("Turn on Install unknown apps for Somark, once."),
      PendingIntent.getActivity(context, 50, settings, PendingIntent.FLAG_IMMUTABLE),
    )
  }

  /** Tells the person an update is ready when it cannot install right now (e.g. during a call). */
  fun notifyAvailable(
    context: Context,
    build: Build,
  ) {
    val install =
      PendingIntent.getService(
        context,
        51,
        Intent(context, NodeForegroundService::class.java).setAction(ACTION_INSTALL),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
      )
    post(
      context,
      nativeString("Somark update ready"),
      nativeString("Version \$version is on somark.org.", build.version.ifEmpty { build.commit.take(7) }),
      install,
      NotificationCompat.Action.Builder(0, nativeString("Install"), install).build(),
    )
  }

  internal fun notifyConfirm(
    context: Context,
    confirm: Intent,
    version: String?,
  ) {
    post(
      context,
      nativeString("Tap to finish the Somark update"),
      version?.let { nativeString("Version \$version is downloaded and checked.", it) } ?: nativeString("The update is downloaded and checked."),
      PendingIntent.getActivity(context, 52, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
    )
  }

  internal fun notifyFailed(
    context: Context,
    reason: String,
  ) {
    post(context, nativeString("Somark update failed"), reason, null)
  }

  // ------------------------------------------------------------------------------------------
  // Node command

  /**
   * `somark.update.check {install?: bool}`: reports whether a newer build exists, and with
   * install=true starts installing it (unless a call is in progress).
   */
  suspend fun handleCheck(
    context: Context,
    paramsJson: String?,
    auth: Auth?,
    busy: () -> Boolean,
  ): GatewaySession.InvokeResult {
    val params = runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
    val wantInstall = (params?.get("install") as? JsonPrimitive)?.booleanOrNull == true
    return when (val result = checkForUpdate(auth)) {
      is Check.Failed -> nodeInvokeError("UPDATE_CHECK_FAILED", result.reason)
      Check.UpToDate -> GatewaySession.InvokeResult.ok(status("up_to_date", null).toString())
      is Check.Available -> {
        val state =
          when {
            !wantInstall -> "available"
            busy() -> {
              notifyAvailable(context, result.build)
              "deferred_during_call"
            }
            else -> runCatching { install(context, auth!!, result.build) }.getOrElse { "failed: ${it.message}" }
          }
        GatewaySession.InvokeResult.ok(status(state, result.build).toString())
      }
    }
  }

  private fun status(
    state: String,
    build: Build?,
  ): JsonObject =
    buildJsonObject {
      put("status", state)
      put("currentCommit", BuildConfig.GIT_COMMIT)
      put("currentBuiltAt", BuildConfig.BUILD_TIMESTAMP)
      build?.let {
        put("version", it.version)
        put("commit", it.commit)
        put("uploadedAt", it.uploadedAt)
        put("sha256", it.sha256)
      }
    }
}

/** Receives PackageInstaller results for Somark's own updates. */
class SomarkUpdateReceiver : BroadcastReceiver() {
  override fun onReceive(
    context: Context,
    intent: Intent,
  ) {
    val version = intent.getStringExtra(SomarkUpdater.EXTRA_VERSION)
    when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
      PackageInstaller.STATUS_PENDING_USER_ACTION -> {
        @Suppress("DEPRECATION")
        val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
        // Opening the prompt directly works while Somark is on screen; the notification covers the rest.
        // (If it is refused, Samsung Auto Blocker is on: it blocks installs from outside the Play Store.)
        runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        SomarkUpdater.notifyConfirm(context, confirm, version)
      }
      PackageInstaller.STATUS_SUCCESS -> Unit
      else -> {
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
        Log.w("SomarkUpdater", "Update failed: $message")
        SomarkUpdater.notifyFailed(context, message)
      }
    }
  }
}
