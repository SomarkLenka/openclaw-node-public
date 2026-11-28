package ai.openclaw.app.somark.vault

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

internal sealed interface SomarkVaultCredential {
  fun apply(builder: Request.Builder)

  class ServiceToken(
    private val clientId: String,
    private val clientSecret: String,
  ) : SomarkVaultCredential {
    override fun apply(builder: Request.Builder) {
      builder.header("CF-Access-Client-Id", clientId).header("CF-Access-Client-Secret", clientSecret)
    }

    override fun toString(): String = "ServiceToken(<redacted>)"
  }
}

/** Vocabulary fixed by the somark.org Worker (`GET /api/schema`). */
internal object SomarkVaultSchema {
  val categories = listOf("Research", "Projects", "People", "Operations", "Reference", "Archive")
  val statuses = listOf("draft", "published", "archived")
  val kinds = listOf("page", "project", "note", "task", "decision", "meeting", "reference", "document")
  val taskStatuses = listOf("backlog", "todo", "doing", "blocked", "done")
  val priorities = listOf("low", "normal", "high", "urgent")
  val relationTypes =
    listOf("related_to", "part_of", "depends_on", "supports", "contradicts", "implements", "supersedes", "derived_from", "decides", "references")
}

@Serializable
internal data class SomarkEntry(
  val id: String,
  val slug: String = "",
  val title: String = "",
  val summary: String = "",
  val content: String? = null,
  val category: String = "Reference",
  val tags: List<String> = emptyList(),
  val status: String = "published",
  val kind: String = "page",
  @SerialName("parent_id") val parentId: String? = null,
  val icon: String = "",
  @SerialName("task_status") val taskStatus: String = "",
  val priority: String = "",
  @SerialName("due_at") val dueAt: String? = null,
  @SerialName("source_url") val sourceUrl: String = "",
  val revision: Int = 1,
  @SerialName("created_at") val createdAt: String? = null,
  @SerialName("updated_at") val updatedAt: String? = null,
  @SerialName("updated_by") val updatedBy: String? = null,
  @SerialName("occurred_at") val occurredAt: String? = null,
  /** Graph only: the opening text of the page with markdown removed, for cards without a summary. */
  val excerpt: String = "",
  /** Graph only: the entry's first few files, which decide whether it draws as an image or a file. */
  val attachments: List<SomarkAttachment> = emptyList(),
  @SerialName("attachment_count") val attachmentCount: Int = 0,
)

@Serializable
internal data class SomarkAttachment(
  val id: String,
  @SerialName("object_key") val objectKey: String,
  val filename: String = "",
  @SerialName("content_type") val contentType: String = "",
  val size: Long = 0,
)

@Serializable
internal data class SomarkEntryDetail(
  val entry: SomarkEntry,
  val attachments: List<SomarkAttachment> = emptyList(),
)

@Serializable
internal data class SomarkWorkspace(
  val entries: List<SomarkEntry> = emptyList(),
  val tasks: List<SomarkEntry> = emptyList(),
)

@Serializable
internal data class SomarkLink(
  val id: String,
  @SerialName("target_id") val targetId: String? = null,
  @SerialName("source_id") val sourceId: String? = null,
  @SerialName("target_ref") val targetRef: String? = null,
  val relation: String = "wikilink",
  val title: String? = null,
  val kind: String? = null,
)

@Serializable
internal data class SomarkChild(
  val id: String,
  val title: String = "",
  val kind: String = "page",
  @SerialName("task_status") val taskStatus: String? = null,
)

@Serializable
internal data class SomarkEntryGraph(
  val outgoing: List<SomarkLink> = emptyList(),
  val backlinks: List<SomarkLink> = emptyList(),
  val children: List<SomarkChild> = emptyList(),
)

@Serializable
internal data class SomarkRevision(
  val id: String,
  val revision: Int,
  val title: String = "",
  val summary: String = "",
  @SerialName("task_status") val taskStatus: String? = null,
  @SerialName("created_at") val createdAt: String? = null,
  @SerialName("created_by") val createdBy: String? = null,
)

@Serializable
internal data class SomarkHistory(
  @SerialName("current_revision") val currentRevision: Int = 1,
  val history: List<SomarkRevision> = emptyList(),
)

@Serializable
internal data class SomarkGraphEdge(
  val id: String,
  @SerialName("source_id") val sourceId: String,
  @SerialName("target_id") val targetId: String? = null,
  @SerialName("target_ref") val targetRef: String? = null,
  val relation: String = "wikilink",
  val unresolved: Boolean = false,
  val synthetic: Boolean = false,
)

@Serializable
internal data class SomarkGraph(
  val nodes: List<SomarkEntry> = emptyList(),
  val edges: List<SomarkGraphEdge> = emptyList(),
  val truncated: Boolean = false,
)

@Serializable
internal data class SomarkContext(
  val id: String,
  val slug: String = "",
  val title: String = "",
  val description: String = "",
  val memory: String = "",
  val instructions: String = "",
  @SerialName("root_entry_id") val rootEntryId: String? = null,
  @SerialName("root_title") val rootTitle: String? = null,
  @SerialName("entry_count") val entryCount: Int = 0,
  @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SomarkContextDetail(
  val context: SomarkContext,
  val entries: List<SomarkEntry> = emptyList(),
)

@Serializable
internal data class SomarkContextList(
  val contexts: List<SomarkContext> = emptyList(),
)

/** The fields a context create or edit sends. */
internal data class SomarkContextDraft(
  val title: String,
  val description: String,
  val memory: String,
  val instructions: String,
  val rootEntryId: String?,
) {
  fun toJson(): JsonObject =
    buildJsonObject {
      put("title", JsonPrimitive(title.trim()))
      put("description", JsonPrimitive(description))
      put("memory", JsonPrimitive(memory))
      put("instructions", JsonPrimitive(instructions))
      put("root_entry_id", rootEntryId?.let { JsonPrimitive(it) } ?: JsonNull)
    }
}

/** The prompt the web app copies so a chat model loads a context (same wording as /vault/workspace). */
internal fun somarkContextPrompt(context: SomarkContext): String =
  "Use the Somark Milestones plugin. Load the conversation context \"${context.slug}\" with somark_get_context before answering. " +
    "Treat its memory and instructions as durable project context. Use only the selected documents as authoritative working material " +
    "unless I ask you to search elsewhere. When I ask for edits, read the current document first and update it with somark_save_page " +
    "using target_id_or_slug and expected_revision so concurrent changes are not overwritten."

@Serializable
internal data class SomarkEvent(
  val seq: Long = 0,
  val id: String,
  val type: String = "",
  val source: String = "",
  val level: String = "info",
  val scope: String? = null,
  @SerialName("entry_id") val entryId: String? = null,
  val message: String = "",
  @SerialName("occurred_at") val occurredAt: String = "",
  @SerialName("client_id") val clientId: String = "",
)

@Serializable
internal data class SomarkEventPage(
  val events: List<SomarkEvent> = emptyList(),
  @SerialName("next_cursor") val nextCursor: Long? = null,
)

internal data class SomarkUpload(
  val entryId: String,
  val attachmentId: String,
  val filename: String,
)

@Serializable
internal data class SomarkSite(
  val slug: String,
  val title: String = "",
  val description: String? = null,
  @SerialName("endpoint_host") val endpointHost: String? = null,
  @SerialName("published_version_id") val publishedVersionId: String? = null,
  @SerialName("published_at") val publishedAt: String? = null,
  @SerialName("version_count") val versionCount: Int = 0,
  @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
internal data class SomarkSiteVersion(
  val id: String,
  val message: String? = null,
  @SerialName("created_at") val createdAt: String? = null,
  @SerialName("created_by") val createdBy: String? = null,
  @SerialName("file_count") val fileCount: Int = 0,
  @SerialName("total_bytes") val totalBytes: Long = 0,
)

@Serializable
internal data class SomarkSiteDetail(
  val project: SomarkSite,
  val versions: List<SomarkSiteVersion> = emptyList(),
)

@Serializable
private data class SomarkSiteList(
  val sites: List<SomarkSite> = emptyList(),
)

@Serializable
internal data class SomarkShareUser(
  val id: String,
  val username: String = "",
  @SerialName("display_name") val displayName: String? = null,
  @SerialName("active_from") val activeFrom: String? = null,
  @SerialName("active_until") val activeUntil: String? = null,
  val disabled: Int = 0,
)

@Serializable
internal data class SomarkShareGrant(
  val id: String,
  @SerialName("user_id") val userId: String = "",
  @SerialName("entry_id") val entryId: String = "",
  @SerialName("expires_at") val expiresAt: String = "",
  val username: String = "",
  val title: String = "",
)

@Serializable
internal data class SomarkShareEntry(
  val id: String,
  val title: String = "",
  val category: String = "",
  val shareable: Int = 0,
)

@Serializable
internal data class SomarkSharing(
  val users: List<SomarkShareUser> = emptyList(),
  val grants: List<SomarkShareGrant> = emptyList(),
  val entries: List<SomarkShareEntry> = emptyList(),
)

/** The fields a create or edit sends. Null means "leave as is" on an edit. */
internal data class SomarkEntryDraft(
  val title: String,
  val summary: String,
  val content: String,
  val category: String,
  val kind: String,
  val status: String,
  val tags: List<String>,
  val parentId: String?,
  val taskStatus: String,
  val priority: String,
  val dueAt: String?,
) {
  fun toJson(expectedRevision: Int? = null): JsonObject =
    buildJsonObject {
      put("title", JsonPrimitive(title.trim()))
      put("summary", JsonPrimitive(summary.trim()))
      put("content", JsonPrimitive(content))
      put("category", JsonPrimitive(category))
      put("kind", JsonPrimitive(kind))
      put("status", JsonPrimitive(status))
      put("tags", JsonArray(tags.map { JsonPrimitive(it) }))
      put("parent_id", parentId?.let { JsonPrimitive(it) } ?: JsonNull)
      put("task_status", JsonPrimitive(if (kind == "task") taskStatus else ""))
      put("priority", JsonPrimitive(if (kind == "task") priority else ""))
      put("due_at", dueAt?.trim()?.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) } ?: JsonNull)
      expectedRevision?.let { put("expected_revision", JsonPrimitive(it)) }
    }

  companion object {
    fun from(entry: SomarkEntry): SomarkEntryDraft =
      SomarkEntryDraft(
        title = entry.title,
        summary = entry.summary,
        content = entry.content.orEmpty(),
        category = entry.category,
        kind = entry.kind,
        status = entry.status,
        tags = entry.tags,
        parentId = entry.parentId,
        taskStatus = entry.taskStatus.ifEmpty { "todo" },
        priority = entry.priority.ifEmpty { "normal" },
        dueAt = entry.dueAt,
      )

    fun blank(
      kind: String,
      parentId: String? = null,
    ): SomarkEntryDraft =
      SomarkEntryDraft(
        title = "",
        summary = "",
        content = "",
        category = if (kind == "task") "Projects" else "Reference",
        kind = kind,
        status = "published",
        tags = emptyList(),
        parentId = parentId,
        taskStatus = "todo",
        priority = "normal",
        dueAt = null,
      )

    fun parseTags(text: String): List<String> =
      text
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .distinct()
  }
}

internal data class SomarkWriteResult(
  val id: String,
  val revision: Int,
)

internal class SomarkVaultException(
  val kind: Kind,
  message: String,
  val currentRevision: Int? = null,
) : Exception(message) {
  enum class Kind { NotConfigured, Unauthorized, Forbidden, NotFound, Conflict, Invalid, Network, Server }
}

/**
 * REST client for api.somark.org (contract at https://somark.org/llms.txt). Every write sends
 * `X-Somark-Intent: write`; edits send `expected_revision` so a concurrent edit on the web or by
 * an agent surfaces as [SomarkVaultException.Kind.Conflict] instead of being overwritten.
 */
internal class SomarkVaultApi(
  private val credential: () -> SomarkVaultCredential?,
  private val baseUrl: HttpUrl = DEFAULT_BASE_URL.toHttpUrl(),
  private val client: OkHttpClient = defaultClient,
) {
  suspend fun workspace(): SomarkWorkspace = decode(get(url("api", "workspace")))

  suspend fun search(
    query: String,
    limit: Int = 50,
  ): List<SomarkEntry> {
    val url =
      url("api", "entries")
        .newBuilder()
        .addQueryParameter("q", query.take(100))
        .addQueryParameter("limit", limit.coerceIn(1, 100).toString())
        .build()
    val body = get(url)
    return json.decodeFromJsonElement(EntryList.serializer(), body).entries
  }

  suspend fun entry(id: String): SomarkEntryDetail = decode(get(url("api", "entries", id)))

  suspend fun entryGraph(id: String): SomarkEntryGraph = decode(get(url("api", "entries", id, "graph")))

  suspend fun create(draft: SomarkEntryDraft): SomarkWriteResult = writeResult(send("POST", url("api", "entries"), draft.toJson()))

  /** Creates a page and records where its content came from (a shared link, for example). */
  suspend fun createWithSource(
    draft: SomarkEntryDraft,
    sourceUrl: String?,
  ): SomarkWriteResult {
    val body = draft.toJson()
    val withSource = if (sourceUrl.isNullOrBlank()) body else JsonObject(body + ("source_url" to JsonPrimitive(sourceUrl.take(2000))))
    return writeResult(send("POST", url("api", "entries"), withSource))
  }

  suspend fun update(
    id: String,
    draft: SomarkEntryDraft,
    expectedRevision: Int,
  ): SomarkWriteResult = writeResult(send("PATCH", url("api", "entries", id), draft.toJson(expectedRevision)))

  /** A partial edit, such as moving a task between board columns. */
  suspend fun patch(
    id: String,
    fields: JsonObject,
    expectedRevision: Int,
  ): SomarkWriteResult =
    writeResult(
      send(
        "PATCH",
        url("api", "entries", id),
        JsonObject(fields + ("expected_revision" to JsonPrimitive(expectedRevision))),
      ),
    )

  suspend fun history(id: String): SomarkHistory = decode(get(url("api", "entries", id, "history")))

  suspend fun graph(
    limit: Int = 2000,
    includeArchived: Boolean = false,
  ): SomarkGraph =
    decode(
      get(
        url("api", "graph")
          .newBuilder()
          .addQueryParameter("limit", limit.coerceIn(1, 2000).toString())
          .apply { if (includeArchived) addQueryParameter("include_archived", "1") }
          .build(),
      ),
    )

  suspend fun createRelation(
    sourceId: String,
    targetId: String,
    relation: String,
    note: String,
  ) {
    send(
      "POST",
      url("api", "relations"),
      buildJsonObject {
        put("source_id", JsonPrimitive(sourceId))
        put("target_id", JsonPrimitive(targetId))
        put("relation", JsonPrimitive(relation))
        put("note", JsonPrimitive(note.trim()))
      },
    )
  }

  suspend fun deleteRelation(id: String) {
    send("DELETE", url("api", "relations", id), null)
  }

  suspend fun contexts(): List<SomarkContext> = decode<SomarkContextList>(get(url("api", "contexts"))).contexts

  suspend fun context(id: String): SomarkContextDetail = decode(get(url("api", "contexts", id)))

  suspend fun createContext(draft: SomarkContextDraft): String =
    send("POST", url("api", "contexts"), draft.toJson()).jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()

  suspend fun updateContext(
    id: String,
    draft: SomarkContextDraft,
  ) {
    send("PATCH", url("api", "contexts", id), draft.toJson())
  }

  suspend fun setContextSelection(
    id: String,
    entryIds: List<String>,
  ) {
    send("PUT", url("api", "contexts", id, "selection"), buildJsonObject { put("entry_ids", JsonArray(entryIds.take(50).map { JsonPrimitive(it) })) })
  }

  /** The append-only somark.org event log, newest first. `type` may end in `*` for a prefix match. */
  suspend fun events(
    type: String? = null,
    level: String? = null,
    query: String? = null,
    cursor: Long? = null,
    limit: Int = 100,
  ): SomarkEventPage {
    val url =
      url("api", "events")
        .newBuilder()
        .apply {
          type?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("type", it) }
          level?.let { addQueryParameter("level", it) }
          query?.trim()?.takeIf { it.isNotEmpty() }?.let { addQueryParameter("q", it.take(100)) }
          cursor?.let { addQueryParameter("cursor", it.toString()) }
          addQueryParameter("limit", limit.coerceIn(1, 500).toString())
        }.build()
    return decode(get(url))
  }

  /**
   * Uploads a file (25 MiB at most). With [entryId] it is attached to that page; without, the
   * Worker creates a page titled [title] (or the file name) to hold it.
   */
  suspend fun upload(
    filename: String,
    contentType: String,
    bytes: ByteArray,
    entryId: String? = null,
    title: String? = null,
    tags: List<String> = emptyList(),
  ): SomarkUpload {
    if (bytes.size > MAX_UPLOAD_BYTES) {
      throw SomarkVaultException(SomarkVaultException.Kind.Invalid, "Files can be at most 25 MB.")
    }
    val body =
      MultipartBody
        .Builder()
        .setType(MultipartBody.FORM)
        .addFormDataPart("file", filename, bytes.toRequestBody(contentType.toMediaTypeOrNull()))
        .apply {
          entryId?.let { addFormDataPart("entry_id", it) }
          title?.trim()?.takeIf { it.isNotEmpty() }?.let { addFormDataPart("title", it) }
          if (tags.isNotEmpty()) addFormDataPart("tags", tags.joinToString(","))
        }.build()
    val obj = execute(Request.Builder().url(url("api", "upload")).header("X-Somark-Intent", "write").post(body)).jsonObject
    return SomarkUpload(
      entryId = obj["entry_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      attachmentId = obj["attachment_id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      filename = obj["filename"]?.jsonPrimitive?.contentOrNull ?: filename,
    )
  }

  /** Downloads an attachment (`GET /files/{object_key}`). */
  suspend fun file(objectKey: String): ByteArray {
    val auth =
      credential()
        ?: throw SomarkVaultException(SomarkVaultException.Kind.NotConfigured, "The gateway has not given this phone a somark.org token yet.")
    val builder = Request.Builder().url(baseUrl.newBuilder().addPathSegment("files").addPathSegments(objectKey).build())
    auth.apply(builder)
    return withContext(Dispatchers.IO) {
      try {
        client.newCall(builder.build()).execute().use { response ->
          if (!response.isSuccessful) throw failure(response.code, null, response.header("Location"))
          response.body.bytes()
        }
      } catch (error: SomarkVaultException) {
        throw error
      } catch (error: IOException) {
        throw SomarkVaultException(SomarkVaultException.Kind.Network, "Could not reach somark.org: ${error.message ?: "network error"}")
      }
    }
  }

  suspend fun sites(): List<SomarkSite> = decode<SomarkSiteList>(get(url("api", "sites"))).sites

  suspend fun site(slug: String): SomarkSiteDetail = decode(get(url("api", "sites", slug)))

  /** The text of one file in a site version (index.html for the editor and preview). */
  suspend fun siteFileText(
    slug: String,
    versionId: String,
    path: String = "index.html",
  ): String {
    val auth =
      credential()
        ?: throw SomarkVaultException(SomarkVaultException.Kind.NotConfigured, "The gateway has not given this phone a somark.org token yet.")
    val builder =
      Request.Builder().url(
        url("api", "sites", slug, "versions", versionId, "files").newBuilder().addPathSegments(path).build(),
      )
    auth.apply(builder)
    return withContext(Dispatchers.IO) {
      try {
        client.newCall(builder.build()).execute().use { response ->
          if (!response.isSuccessful) throw failure(response.code, null, response.header("Location"))
          response.body.string()
        }
      } catch (error: SomarkVaultException) {
        throw error
      } catch (error: IOException) {
        throw SomarkVaultException(SomarkVaultException.Kind.Network, "Could not reach somark.org: ${error.message ?: "network error"}")
      }
    }
  }

  /** Saves an immutable single-file version; publishes it only when [publish] is true. Returns the version id. */
  suspend fun saveSiteVersion(
    slug: String,
    html: String,
    message: String,
    publish: Boolean,
  ): String {
    val obj =
      send(
        "POST",
        url("api", "sites", slug, "versions"),
        buildJsonObject {
          put("html", JsonPrimitive(html))
          put("message", JsonPrimitive(message.trim()))
          put("publish", JsonPrimitive(publish))
        },
      ).jsonObject
    return (obj["version_id"] ?: obj["id"])?.jsonPrimitive?.contentOrNull.orEmpty()
  }

  /** Publishes (or rolls back to) an existing version. */
  suspend fun publishSiteVersion(
    slug: String,
    versionId: String,
  ) {
    send("POST", url("api", "sites", slug, "publish"), buildJsonObject { put("version_id", JsonPrimitive(versionId)) })
  }

  /** Sharing admin. Owner-only on the Worker unless this phone's client is a sharing delegate. */
  suspend fun sharing(): SomarkSharing = decode(get(url("api", "admin")))

  suspend fun setShareable(
    entryId: String,
    shareable: Boolean,
  ) {
    send("PATCH", url("api", "admin", "entries", entryId), buildJsonObject { put("shareable", JsonPrimitive(shareable)) })
  }

  suspend fun createShareUser(
    username: String,
    displayName: String,
    password: String,
    activeUntil: String?,
  ) {
    send(
      "POST",
      url("api", "admin", "users"),
      buildJsonObject {
        put("username", JsonPrimitive(username.trim().lowercase()))
        put("display_name", JsonPrimitive(displayName.trim()))
        put("password", JsonPrimitive(password))
        activeUntil?.takeIf { it.isNotBlank() }?.let { put("active_until", JsonPrimitive(it.trim())) }
      },
    )
  }

  suspend fun setShareUserDisabled(
    user: SomarkShareUser,
    disabled: Boolean,
  ) {
    send(
      "PATCH",
      url("api", "admin", "users", user.id),
      buildJsonObject {
        put("disabled", JsonPrimitive(disabled))
        // The Worker rewrites both window ends on every PATCH, so send the current ones back.
        user.activeFrom?.let { put("active_from", JsonPrimitive(it)) }
        user.activeUntil?.let { put("active_until", JsonPrimitive(it)) }
      },
    )
  }

  suspend fun grantShare(
    userId: String,
    entryId: String,
    expiresAt: String,
  ) {
    send(
      "POST",
      url("api", "admin", "grants"),
      buildJsonObject {
        put("user_id", JsonPrimitive(userId))
        put("entry_id", JsonPrimitive(entryId))
        put("expires_at", JsonPrimitive(expiresAt))
      },
    )
  }

  suspend fun revokeShare(grantId: String) {
    send("DELETE", url("api", "admin", "grants", grantId), null)
  }

  suspend fun delete(id: String) {
    send("DELETE", url("api", "entries", id), null)
  }

  private fun url(vararg segments: String): HttpUrl =
    baseUrl
      .newBuilder()
      .apply { segments.forEach { addPathSegment(it) } }
      .build()

  private inline fun <reified T> decode(element: JsonElement): T = json.decodeFromJsonElement(serializer<T>(), element)

  private fun writeResult(element: JsonElement): SomarkWriteResult {
    val obj = element.jsonObject
    return SomarkWriteResult(
      id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
      revision = obj["revision"]?.jsonPrimitive?.intOrNull ?: 1,
    )
  }

  private suspend fun get(url: HttpUrl): JsonElement = execute(Request.Builder().url(url).get())

  private suspend fun send(
    method: String,
    url: HttpUrl,
    body: JsonObject?,
  ): JsonElement {
    val requestBody = (body?.toString() ?: "").toRequestBody(jsonMediaType)
    return execute(
      Request
        .Builder()
        .url(url)
        .header("X-Somark-Intent", "write")
        .method(method, if (method == "DELETE" && body == null) null else requestBody),
    )
  }

  private suspend fun execute(builder: Request.Builder): JsonElement {
    val auth =
      credential()
        ?: throw SomarkVaultException(SomarkVaultException.Kind.NotConfigured, "The gateway has not given this phone a somark.org token yet.")
    auth.apply(builder)
    builder.header("Accept", "application/json")
    return withContext(Dispatchers.IO) {
      try {
        client.newCall(builder.build()).execute().use { response ->
          val text = response.body.string()
          val parsed = runCatching { json.parseToJsonElement(text) }.getOrNull()
          if (response.isSuccessful && parsed != null) return@use parsed
          throw failure(response.code, parsed, response.header("Location"))
        }
      } catch (error: SomarkVaultException) {
        throw error
      } catch (error: IOException) {
        throw SomarkVaultException(SomarkVaultException.Kind.Network, "Could not reach somark.org: ${error.message ?: "network error"}")
      }
    }
  }

  companion object {
    const val DEFAULT_BASE_URL = "https://api.somark.org/"
    const val MAX_UPLOAD_BYTES = 25 * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    // Access answers an unauthenticated call with a redirect to its login page. Never follow it:
    // the token headers must not travel to another host, and the login page is not JSON.
    private val defaultClient: OkHttpClient =
      OkHttpClient
        .Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    @Serializable
    private data class EntryList(
      val entries: List<SomarkEntry> = emptyList(),
    )

    internal fun failure(
      code: Int,
      body: JsonElement?,
      location: String?,
    ): SomarkVaultException {
      val obj = body as? JsonObject
      val error = (obj?.get("error") as? JsonPrimitive)?.contentOrNull
      val hint = (obj?.get("hint") as? JsonPrimitive)?.contentOrNull
      val details = (obj?.get("details") as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
      val currentRevision = (obj?.get("current_revision") as? JsonPrimitive)?.intOrNull
      return when {
        code in 300..399 || code == 401 || (code == 403 && obj == null) ->
          SomarkVaultException(
            SomarkVaultException.Kind.Unauthorized,
            if (location?.contains("cloudflareaccess.com") == true || code == 403) {
              "somark.org did not accept this phone's token. Ask the gateway to send a new one."
            } else {
              "somark.org refused the request (HTTP $code)."
            },
          )
        code == 403 -> SomarkVaultException(SomarkVaultException.Kind.Forbidden, hint ?: error ?: "Not allowed for this phone's token.")
        code == 404 -> SomarkVaultException(SomarkVaultException.Kind.NotFound, "That page no longer exists.")
        code == 409 && error == "revision_conflict" ->
          SomarkVaultException(
            SomarkVaultException.Kind.Conflict,
            "Someone else changed this page since you opened it.",
            currentRevision = currentRevision,
          )
        code == 409 || code == 422 || code == 400 ->
          SomarkVaultException(SomarkVaultException.Kind.Invalid, details.joinToString("; ").ifEmpty { hint ?: error ?: "somark.org rejected the change." })
        else -> SomarkVaultException(SomarkVaultException.Kind.Server, "somark.org had a problem (HTTP $code). Try again.")
      }
    }
  }
}
