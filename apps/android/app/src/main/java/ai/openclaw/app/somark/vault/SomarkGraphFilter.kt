package ai.openclaw.app.somark.vault

import kotlin.math.max

/** How a vault entry draws in the graph: a document card, an image thumbnail or a file tile. */
internal enum class SomarkNodeForm { Page, Image, File }

internal fun SomarkEntry.graphForm(): SomarkNodeForm {
  val first = attachments.firstOrNull() ?: return SomarkNodeForm.Page
  return if (first.contentType.startsWith("image/")) SomarkNodeForm.Image else SomarkNodeForm.File
}

/** Text a card shows under the title: the written summary, else the opening text of the page. */
internal fun SomarkEntry.graphBlurb(): String = summary.ifBlank { excerpt }

internal enum class SomarkConnectivity { Any, Linked, Orphans }

internal enum class SomarkDateField { Updated, Created, Occurred, Due }

/** Graph filters; an empty set means "no restriction". Mirrors the somark.org graph panel. */
internal data class SomarkGraphFilters(
  val query: String = "",
  val searchNeighbours: Boolean = true,
  val forms: Set<SomarkNodeForm> = emptySet(),
  val kinds: Set<String> = emptySet(),
  val categories: Set<String> = emptySet(),
  /** Empty means draft and published; archived entries appear only when chosen here. */
  val statuses: Set<String> = emptySet(),
  val tags: Set<String> = emptySet(),
  val matchAllTags: Boolean = false,
  val topicId: String? = null,
  val dateField: SomarkDateField = SomarkDateField.Updated,
  /** Inclusive ISO dates (yyyy-MM-dd). */
  val fromDate: String? = null,
  val toDate: String? = null,
  val connectivity: SomarkConnectivity = SomarkConnectivity.Any,
  val minLinks: Int = 0,
  val relations: Set<String> = emptySet(),
  val showHierarchy: Boolean = true,
  val taskStatuses: Set<String> = emptySet(),
  val priorities: Set<String> = emptySet(),
  val focus: Boolean = false,
  val depth: Int = 1,
) {
  val wantsArchived: Boolean get() = "archived" in statuses

  /** Panel badge: how many filter groups are narrowing the graph (search is shown separately). */
  val activeCount: Int
    get() =
      listOf(forms, kinds, categories, statuses, tags, relations, taskStatuses, priorities).count { it.isNotEmpty() } +
        (if (topicId != null) 1 else 0) +
        (if (fromDate != null || toDate != null) 1 else 0) +
        (if (connectivity != SomarkConnectivity.Any || minLinks > 0) 1 else 0) +
        (if (!showHierarchy) 1 else 0) +
        (if (focus) 1 else 0)
}

/** What the graph shows after filtering, with adjacency over the visible links. */
internal data class SomarkGraphSlice(
  val nodes: List<SomarkEntry>,
  val edges: List<SomarkGraphEdge>,
  val adjacency: Map<String, List<String>>,
)

private fun SomarkEntry.dateFor(field: SomarkDateField): String? =
  when (field) {
    SomarkDateField.Updated -> updatedAt
    SomarkDateField.Created -> createdAt
    SomarkDateField.Occurred -> occurredAt
    SomarkDateField.Due -> dueAt
  }

private fun adjacencyOf(edges: List<SomarkGraphEdge>): Map<String, List<String>> {
  val out = HashMap<String, MutableList<String>>()
  for (edge in edges) {
    val target = edge.targetId ?: continue
    out.getOrPut(edge.sourceId) { ArrayList() }.add(target)
    out.getOrPut(target) { ArrayList() }.add(edge.sourceId)
  }
  return out
}

/** Text the search box matches against: title, summary, opening text, tags and file names. */
internal fun SomarkEntry.graphSearchText(): String =
  buildString {
    append(title)
      .append(' ')
      .append(summary)
      .append(' ')
      .append(excerpt)
      .append(' ')
    tags.forEach { append(it).append(' ') }
    attachments.forEach { append(it.filename).append(' ') }
  }.lowercase()

/**
 * Applies [filters] in the same order as the web view: entry attributes, then link types, then
 * search (optionally widened to linked entries), then the neighbourhood of [selectedId], then
 * connectivity counted over the links that remain.
 */
internal fun somarkFilterGraph(
  graph: SomarkGraph,
  filters: SomarkGraphFilters,
  selectedId: String?,
): SomarkGraphSlice {
  val byId = graph.nodes.associateBy { it.id }
  val statuses = filters.statuses.ifEmpty { setOf("draft", "published") }

  fun inTopic(entry: SomarkEntry): Boolean {
    var cursor: SomarkEntry? = entry
    var depth = 0
    while (cursor != null && depth < 50) {
      if (cursor.id == filters.topicId) return true
      cursor = cursor.parentId?.let { byId[it] }
      depth++
    }
    return false
  }
  val attributeMatches =
    graph.nodes.filter { entry ->
      when {
        filters.forms.isNotEmpty() && entry.graphForm() !in filters.forms -> {
          false
        }

        filters.kinds.isNotEmpty() && entry.kind !in filters.kinds -> {
          false
        }

        filters.categories.isNotEmpty() && entry.category !in filters.categories -> {
          false
        }

        entry.status !in statuses -> {
          false
        }

        filters.tags.isNotEmpty() && (if (filters.matchAllTags) !entry.tags.containsAll(filters.tags) else entry.tags.none { it in filters.tags }) -> {
          false
        }

        (filters.taskStatuses.isNotEmpty() || filters.priorities.isNotEmpty()) && entry.kind != "task" -> {
          false
        }

        filters.taskStatuses.isNotEmpty() && entry.taskStatus !in filters.taskStatuses -> {
          false
        }

        filters.priorities.isNotEmpty() && entry.priority !in filters.priorities -> {
          false
        }

        filters.topicId != null && !inTopic(entry) -> {
          false
        }

        filters.fromDate != null || filters.toDate != null -> {
          val day = entry.dateFor(filters.dateField)?.take(10)
          day != null && (filters.fromDate == null || day >= filters.fromDate) && (filters.toDate == null || day <= filters.toDate)
        }

        else -> {
          true
        }
      }
    }
  var ids = attributeMatches.mapTo(HashSet()) { it.id }
  var edges =
    graph.edges.filter { edge ->
      val target = edge.targetId
      target != null &&
        target != edge.sourceId &&
        edge.sourceId in ids &&
        target in ids &&
        (if (edge.relation == "contains") filters.showHierarchy else filters.relations.isEmpty() || edge.relation in filters.relations)
    }
  var adjacency = adjacencyOf(edges)

  val terms =
    filters.query
      .trim()
      .lowercase()
      .split(Regex("\\s+"))
      .filter { it.isNotEmpty() }
  if (terms.isNotEmpty()) {
    val hits =
      attributeMatches
        .filter { entry ->
          val text = entry.graphSearchText()
          terms.all { it in text }
        }.mapTo(HashSet()) { it.id }
    if (filters.searchNeighbours) hits.toList().forEach { id -> adjacency[id]?.let(hits::addAll) }
    ids = ids.filterTo(HashSet()) { it in hits }
  }
  if (filters.focus && selectedId != null && selectedId in byId) {
    val near = hashSetOf(selectedId)
    var ring = listOf(selectedId)
    repeat(filters.depth.coerceIn(1, 3)) { _ ->
      val next = ArrayList<String>()
      for (id in ring) for (other in adjacency[id].orEmpty()) if (near.add(other)) next.add(other)
      ring = next
    }
    ids = ids.filterTo(HashSet()) { it in near }
    ids.add(selectedId)
  }
  edges = edges.filter { it.sourceId in ids && it.targetId in ids }
  adjacency = adjacencyOf(edges)
  if (filters.connectivity != SomarkConnectivity.Any || filters.minLinks > 0) {
    val minimum = max(if (filters.connectivity == SomarkConnectivity.Linked) 1 else 0, filters.minLinks)
    ids =
      ids.filterTo(HashSet()) { id ->
        val links = adjacency[id]?.size ?: 0
        if (filters.connectivity == SomarkConnectivity.Orphans) links == 0 else links >= minimum
      }
    edges = edges.filter { it.sourceId in ids && it.targetId in ids }
    adjacency = adjacencyOf(edges)
  }
  return SomarkGraphSlice(nodes = graph.nodes.filter { it.id in ids }, edges = edges, adjacency = adjacency)
}
