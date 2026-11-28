package ai.openclaw.app.somark

import ai.openclaw.app.somark.vault.SomarkAttachment
import ai.openclaw.app.somark.vault.SomarkConnectivity
import ai.openclaw.app.somark.vault.SomarkDateField
import ai.openclaw.app.somark.vault.SomarkEntry
import ai.openclaw.app.somark.vault.SomarkGraph
import ai.openclaw.app.somark.vault.SomarkGraphEdge
import ai.openclaw.app.somark.vault.SomarkGraphFilters
import ai.openclaw.app.somark.vault.SomarkNodeForm
import ai.openclaw.app.somark.vault.graphBlurb
import ai.openclaw.app.somark.vault.graphForm
import ai.openclaw.app.somark.vault.somarkFilterGraph
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class SomarkGraphFilterTest {
  private val graph =
    SomarkGraph(
      nodes =
        listOf(
          SomarkEntry(id = "root", title = "Somark", kind = "project", tags = listOf("somark"), updatedAt = "2026-11-20T10:00:00Z"),
          SomarkEntry(id = "plan", title = "Graph plan", parentId = "root", tags = listOf("somark", "ux"), summary = "Cards when zoomed in", updatedAt = "2026-11-27T10:00:00Z"),
          SomarkEntry(
            id = "photo",
            title = "Whiteboard",
            tags = listOf("ux"),
            attachments = listOf(SomarkAttachment(id = "a1", objectKey = "photo/x.png", filename = "x.png", contentType = "image/png", size = 10)),
            attachmentCount = 1,
            updatedAt = "2026-10-01T10:00:00Z",
          ),
          SomarkEntry(
            id = "pdf",
            title = "Report",
            attachments = listOf(SomarkAttachment(id = "a2", objectKey = "pdf/r.pdf", filename = "r.pdf", contentType = "application/pdf", size = 10)),
            attachmentCount = 1,
            updatedAt = "2026-11-28T10:00:00Z",
          ),
          SomarkEntry(id = "task", title = "Ship it", kind = "task", taskStatus = "doing", priority = "urgent", excerpt = "Opening text", updatedAt = "2026-11-28T10:00:00Z"),
          SomarkEntry(id = "lonely", title = "Orphan note", kind = "note", status = "draft", updatedAt = "2026-11-01T10:00:00Z"),
          SomarkEntry(id = "old", title = "Old", status = "archived", updatedAt = "2025-01-01T10:00:00Z"),
        ),
      edges =
        listOf(
          SomarkGraphEdge(id = "h", sourceId = "root", targetId = "plan", relation = "contains"),
          SomarkGraphEdge(id = "r1", sourceId = "plan", targetId = "photo", relation = "references"),
          SomarkGraphEdge(id = "r2", sourceId = "task", targetId = "plan", relation = "implements"),
          SomarkGraphEdge(id = "r3", sourceId = "pdf", targetId = "root", relation = "part_of"),
          SomarkGraphEdge(id = "u", sourceId = "plan", targetId = null, targetRef = "Missing", relation = "wikilink"),
        ),
    )

  private fun ids(
    filters: SomarkGraphFilters,
    selected: String? = null,
  ) = somarkFilterGraph(graph, filters, selected).nodes.map { it.id }.toSet()

  @Test
  fun `entries draw as pages, images or files from their first attachment`() {
    val forms = graph.nodes.associate { it.id to it.graphForm() }
    assertEquals(SomarkNodeForm.Image, forms["photo"])
    assertEquals(SomarkNodeForm.File, forms["pdf"])
    assertEquals(SomarkNodeForm.Page, forms["plan"])
    assertEquals("Cards when zoomed in", graph.nodes.first { it.id == "plan" }.graphBlurb())
    assertEquals("Opening text", graph.nodes.first { it.id == "task" }.graphBlurb())
  }

  @Test
  fun `archived entries stay hidden unless asked for`() {
    assertEquals(setOf("root", "plan", "photo", "pdf", "task", "lonely"), ids(SomarkGraphFilters()))
    assertEquals(setOf("old"), ids(SomarkGraphFilters(statuses = setOf("archived"))))
  }

  @Test
  fun `attribute filters narrow by form, type, tags, topic, tasks and dates`() {
    assertEquals(setOf("photo", "pdf"), ids(SomarkGraphFilters(forms = setOf(SomarkNodeForm.Image, SomarkNodeForm.File))))
    assertEquals(setOf("root", "plan", "photo"), ids(SomarkGraphFilters(tags = setOf("somark", "ux"))))
    assertEquals(setOf("plan"), ids(SomarkGraphFilters(tags = setOf("somark", "ux"), matchAllTags = true)))
    assertEquals(setOf("root", "plan"), ids(SomarkGraphFilters(topicId = "root")))
    assertEquals(setOf("task"), ids(SomarkGraphFilters(priorities = setOf("urgent"))))
    assertEquals(setOf("pdf", "task", "plan"), ids(SomarkGraphFilters(dateField = SomarkDateField.Updated, fromDate = "2026-11-27")))
  }

  @Test
  fun `search can include linked entries and connections find orphans`() {
    assertEquals(setOf("plan"), ids(SomarkGraphFilters(query = "graph plan", searchNeighbours = false)))
    assertEquals(setOf("plan", "root", "photo", "task"), ids(SomarkGraphFilters(query = "graph plan")))
    assertEquals(setOf("photo"), ids(SomarkGraphFilters(query = "x.png", searchNeighbours = false)))
    assertEquals(setOf("lonely"), ids(SomarkGraphFilters(connectivity = SomarkConnectivity.Orphans)))
    assertEquals(setOf("plan", "root"), ids(SomarkGraphFilters(minLinks = 2)))
  }

  @Test
  fun `relationship filters and focus follow the remaining links`() {
    val typedOnly = somarkFilterGraph(graph, SomarkGraphFilters(showHierarchy = false, relations = setOf("references")), null)
    assertEquals(listOf("r1"), typedOnly.edges.map { it.id })
    assertEquals(setOf("task", "plan"), ids(SomarkGraphFilters(focus = true, depth = 1, relations = setOf("implements")), selected = "task"))
    assertEquals(setOf("task", "plan", "root", "photo"), ids(SomarkGraphFilters(focus = true, depth = 2), selected = "task"))
    assertEquals(1, SomarkGraphFilters(focus = true).activeCount)
  }

  @Test
  fun `graph nodes decode excerpt and attachments from the API`() {
    val json = Json { ignoreUnknownKeys = true }
    val decoded =
      json.decodeFromString(
        SomarkGraph.serializer(),
        """{"nodes":[{"id":"n","title":"T","excerpt":"Body","attachment_count":2,"occurred_at":"2026-11-01",""" +
          """"attachments":[{"id":"a","object_key":"n/a.png","filename":"a.png","content_type":"image/png","size":5}]}],"edges":[],"truncated":false}""",
      )
    val node = decoded.nodes.single()
    assertEquals("Body", node.excerpt)
    assertEquals(2, node.attachmentCount)
    assertEquals("2026-11-01", node.occurredAt)
    assertEquals(SomarkNodeForm.Image, node.graphForm())
  }
}
