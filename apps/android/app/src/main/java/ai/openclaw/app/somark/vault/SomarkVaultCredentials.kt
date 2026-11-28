package ai.openclaw.app.somark.vault

import ai.openclaw.app.NodeApp
import ai.openclaw.app.SecurePrefs
import ai.openclaw.app.gateway.GatewaySession
import ai.openclaw.app.node.nodeInvokeError
import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Somark: the app reaches somark.org with a Cloudflare Access service token that the paired
 * gateway hands it (`somark.vault.credentials.set`). Being paired is the authorisation, so there
 * is no separate sign-in. The token belongs to the gateway that set it: once that gateway is
 * forgotten on this phone the token is no longer used, and the gateway can clear it at any time.
 * Revoke the phone itself by disabling its `api_clients` row on somark.org.
 */
internal object SomarkVaultCredentials {
  const val SET_COMMAND = "somark.vault.credentials.set"
  const val CLEAR_COMMAND = "somark.vault.credentials.clear"
  const val STATUS_COMMAND = "somark.vault.credentials.status"

  private const val PREF_KEY = "somark.vault.serviceToken"

  // Access service token ids look like "<32 hex>.access". Secrets are opaque and case-sensitive,
  // so only their length and character set are checked.
  private val CLIENT_ID = Regex("^[0-9a-f]{32}\\.access$")
  private val CLIENT_SECRET = Regex("^[A-Za-z0-9._~+/=-]{32,256}$")

  @Serializable
  internal data class Stored(
    val clientId: String,
    val clientSecret: String,
    val gatewayStableId: String?,
    val setAtMs: Long,
  ) {
    override fun toString(): String = "Stored(clientId=$clientId, <secret redacted>)"
  }

  sealed interface State {
    /** No token has been handed over yet. */
    data object Missing : State

    /** A token exists, but the gateway that set it is no longer paired. */
    data object Orphaned : State

    data class Ready(
      val clientId: String,
      val setAtMs: Long,
    ) : State
  }

  private val json = Json { ignoreUnknownKeys = true }
  private val _state = MutableStateFlow<State>(State.Missing)
  val state: StateFlow<State> = _state.asStateFlow()

  private fun prefs(context: Context): SecurePrefs = (context.applicationContext as NodeApp).prefs

  /** The token to send, or null when there is none or its gateway is gone. */
  fun credential(context: Context): SomarkVaultCredential.ServiceToken? {
    val prefs = prefs(context)
    val stored = load(prefs)
    val pairedIds = prefs.gatewayRegistry.entries.value.map { it.stableId }.toSet()
    val next = stateFor(stored, pairedIds)
    _state.value = next
    return if (next is State.Ready && stored != null) SomarkVaultCredential.ServiceToken(stored.clientId, stored.clientSecret) else null
  }

  fun refresh(context: Context) {
    credential(context)
  }

  internal fun stateFor(
    stored: Stored?,
    pairedGatewayIds: Set<String>,
  ): State =
    when {
      stored == null -> State.Missing
      stored.gatewayStableId != null && stored.gatewayStableId !in pairedGatewayIds -> State.Orphaned
      else -> State.Ready(stored.clientId, stored.setAtMs)
    }

  private fun load(prefs: SecurePrefs): Stored? =
    prefs.getString(PREF_KEY)?.let { raw -> runCatching { json.decodeFromString<Stored>(raw) }.getOrNull() }

  /** Validates `{clientId, clientSecret}` from the gateway. Returns the pair or an error message. */
  internal fun parseSet(paramsJson: String?): Result<Pair<String, String>> {
    val params =
      runCatching { paramsJson?.let { json.parseToJsonElement(it).jsonObject } }.getOrNull()
        ?: return Result.failure(IllegalArgumentException("expected {clientId, clientSecret}"))
    val clientId = (params["clientId"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase().orEmpty()
    val clientSecret = (params["clientSecret"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
    if (!CLIENT_ID.matches(clientId)) return Result.failure(IllegalArgumentException("clientId must be a Cloudflare Access service token id (<32 hex>.access)"))
    if (!CLIENT_SECRET.matches(clientSecret)) return Result.failure(IllegalArgumentException("clientSecret must be the Access service token secret (32 to 256 characters, no spaces)"))
    return Result.success(clientId to clientSecret)
  }

  fun handleSet(
    context: Context,
    paramsJson: String?,
  ): GatewaySession.InvokeResult {
    val (clientId, clientSecret) =
      parseSet(paramsJson).getOrElse { return nodeInvokeError("INVALID_REQUEST", it.message ?: "invalid credentials") }
    val prefs = prefs(context)
    val stored = Stored(clientId, clientSecret, prefs.gatewayRegistry.activeStableId.value, System.currentTimeMillis())
    if (!prefs.commitSecureStrings(mapOf(PREF_KEY to json.encodeToString(Stored.serializer(), stored)))) {
      return nodeInvokeError("UNAVAILABLE", "could not save the token; unlock the phone and retry")
    }
    refresh(context)
    return handleStatus(context)
  }

  fun handleClear(context: Context): GatewaySession.InvokeResult {
    prefs(context).commitSecureStrings(mapOf(PREF_KEY to null))
    refresh(context)
    return handleStatus(context)
  }

  fun handleStatus(context: Context): GatewaySession.InvokeResult {
    credential(context)
    val current = _state.value
    return GatewaySession.InvokeResult.ok(
      buildJsonObject {
        put(
          "state",
          when (current) {
            State.Missing -> "missing"
            State.Orphaned -> "orphaned"
            is State.Ready -> "ready"
          },
        )
        if (current is State.Ready) {
          put("clientId", current.clientId)
          put("setAtMs", current.setAtMs)
        }
        put("baseUrl", SomarkVaultApi.DEFAULT_BASE_URL)
      }.toString(),
    )
  }
}
