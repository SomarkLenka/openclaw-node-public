package ai.openclaw.app.somark

import ai.openclaw.app.somark.vault.SomarkContext
import ai.openclaw.app.somark.vault.SomarkEntryDraft
import ai.openclaw.app.somark.vault.SomarkGraphPoint
import ai.openclaw.app.somark.vault.SomarkVaultApi
import ai.openclaw.app.somark.vault.SomarkVaultCredential
import ai.openclaw.app.somark.vault.SomarkVaultCredentials
import ai.openclaw.app.somark.vault.SomarkVaultException
import ai.openclaw.app.somark.vault.somarkContextPrompt
import ai.openclaw.app.somark.vault.somarkGraphLayout
import ai.openclaw.app.ui.vaultMarkdown
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import kotlin.math.hypot

class SomarkVaultTest {
  private lateinit var server: MockWebServer
  private val id = "0123456789abcdef0123456789abcdef.access"
  private val secret = "a".repeat(64)

  @Before
  fun start() {
    server = MockWebServer().apply { start() }
  }

  @After
  fun stop() {
    server.shutdown()
  }

  private fun api(token: SomarkVaultCredential? = SomarkVaultCredential.ServiceToken(id, secret)) =
    SomarkVaultApi(credential = { token }, baseUrl = server.url("/"))

  @Test
  fun `the gateway must send a real Access service token`() {
    assertEquals(id to secret, SomarkVaultCredentials.parseSet("""{"clientId":" ${id.uppercase()} ","clientSecret":"$secret"}""").getOrNull())
    assertTrue(SomarkVaultCredentials.parseSet(null).isFailure)
    assertTrue(SomarkVaultCredentials.parseSet("""{"clientId":"eramus","clientSecret":"$secret"}""").isFailure)
    assertTrue(SomarkVaultCredentials.parseSet("""{"clientId":"$id","clientSecret":"short"}""").isFailure)
    val mixedCase = "Ab3-" + "x".repeat(40) + "Z9_="
    assertEquals(id to mixedCase, SomarkVaultCredentials.parseSet("""{"clientId":"$id","clientSecret":" $mixedCase "}""").getOrNull())
  }

  @Test
  fun `a token stops working once its gateway is forgotten`() {
    val stored = SomarkVaultCredentials.Stored(id, secret, "gw-1", 5)
    assertEquals(SomarkVaultCredentials.State.Missing, SomarkVaultCredentials.stateFor(null, setOf("gw-1")))
    assertEquals(SomarkVaultCredentials.State.Ready(id, 5), SomarkVaultCredentials.stateFor(stored, setOf("gw-1")))
    assertEquals(SomarkVaultCredentials.State.Orphaned, SomarkVaultCredentials.stateFor(stored, setOf("gw-2")))
    assertTrue(!stored.toString().contains(secret))
  }

  @Test
  fun `reads send the service token headers`() =
    runBlocking {
      server.enqueue(MockResponse().setBody("""{"entries":[{"id":"e1","title":"Home","kind":"page","revision":3,"properties":{"x":1}}],"tasks":[]}"""))
      val workspace = api().workspace()
      assertEquals("Home", workspace.entries.single().title)
      assertEquals(3, workspace.entries.single().revision)
      val request = server.takeRequest()
      assertEquals("/api/workspace", request.path)
      assertEquals(id, request.getHeader("CF-Access-Client-Id"))
      assertEquals(secret, request.getHeader("CF-Access-Client-Secret"))
      assertNull(request.getHeader("X-Somark-Intent"))
    }

  @Test
  fun `edits declare write intent and the revision they started from`() =
    runBlocking {
      server.enqueue(MockResponse().setBody("""{"ok":true,"id":"e1","revision":4}"""))
      val draft = SomarkEntryDraft.blank("page").copy(title = " Plan ", content = "See [[Roadmap]]", tags = listOf("somark"))
      val result = api().update("e1", draft, expectedRevision = 3)
      assertEquals(4, result.revision)
      val request = server.takeRequest()
      assertEquals("PATCH", request.method)
      assertEquals("write", request.getHeader("X-Somark-Intent"))
      val body = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
      assertEquals(3, body["expected_revision"]!!.jsonPrimitive.int)
      assertEquals("Plan", body["title"]!!.jsonPrimitive.content)
      assertEquals("", body["task_status"]!!.jsonPrimitive.content)
    }

  @Test
  fun `a concurrent edit surfaces as a conflict with the newer revision`() =
    runBlocking {
      server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":"revision_conflict","expected_revision":3,"current_revision":5}"""))
      try {
        api().update("e1", SomarkEntryDraft.blank("page").copy(title = "x"), 3)
        fail("expected a conflict")
      } catch (error: SomarkVaultException) {
        assertEquals(SomarkVaultException.Kind.Conflict, error.kind)
        assertEquals(5, error.currentRevision)
      }
    }

  @Test
  fun `an Access login redirect is not followed`() =
    runBlocking {
      server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://somark-org.cloudflareaccess.com/cdn-cgi/access/login/api.somark.org"))
      try {
        api().workspace()
        fail("expected unauthorized")
      } catch (error: SomarkVaultException) {
        assertEquals(SomarkVaultException.Kind.Unauthorized, error.kind)
      }
      assertEquals(1, server.requestCount)
    }

  @Test
  fun `without a token nothing is sent`() =
    runBlocking {
      try {
        api(token = null).workspace()
        fail("expected not configured")
      } catch (error: SomarkVaultException) {
        assertEquals(SomarkVaultException.Kind.NotConfigured, error.kind)
      }
      assertEquals(0, server.requestCount)
    }

  @Test
  fun `the graph layout is stable and pulls linked pages together`() {
    val ids = (1..12).map { "n$it" }
    val edges = listOf("n1" to "n2", "n2" to "n3", "n3" to "n1")
    val first = somarkGraphLayout(ids, edges)
    assertEquals(first, somarkGraphLayout(ids, edges))
    fun dist(a: String, b: String) = hypot(first.getValue(a).x - first.getValue(b).x, first.getValue(a).y - first.getValue(b).y)
    val linked = listOf(dist("n1", "n2"), dist("n2", "n3"), dist("n1", "n3")).average()
    val unlinked = listOf(dist("n1", "n7"), dist("n4", "n9"), dist("n5", "n11")).average()
    assertTrue("linked $linked should be shorter than unlinked $unlinked", linked < unlinked)
    // Cards are 240 units wide, so centres keep roughly a card's distance apart.
    val closest = ids.flatMap { a -> ids.filter { it > a }.map { b -> dist(a, b) } }.min()
    assertTrue("closest pair $closest should leave room for cards", closest > 200f)
  }

  @Test
  fun `the graph layout keeps known positions when nothing is new`() {
    val ids = listOf("a", "b", "c")
    val known = mapOf("a" to SomarkGraphPoint(10f, 20f), "b" to SomarkGraphPoint(400f, 0f), "c" to SomarkGraphPoint(0f, 500f))
    assertEquals(known, somarkGraphLayout(ids, listOf("a" to "b"), initial = known))
  }

  @Test
  fun `the context prompt names the context by slug`() {
    val prompt = somarkContextPrompt(SomarkContext(id = "c1", slug = "arbiter-strategy", title = "Arbiter"))
    assertTrue(prompt.contains("\"arbiter-strategy\" with somark_get_context"))
  }

  @Test
  fun `wiki links render as their label`() {
    assertEquals("See **Roadmap** and **the plan**.", vaultMarkdown("See [[Roadmap]] and [[Plan 2027|the plan]]."))
  }
}
