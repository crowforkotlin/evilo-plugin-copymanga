package crow.evilo.plugin.copymanga

import crow.evilo.model.MediaId
import crow.evilo.model.MediaItem
import crow.evilo.model.MediaKind
import crow.evilo.plugin.api.EviloHostService
import crow.evilo.plugin.api.HostDescriptor
import crow.evilo.plugin.api.PluginDescriptor
import crow.evilo.plugin.api.PluginJson
import crow.evilo.plugin.api.PluginOperation
import crow.evilo.plugin.api.PluginOperationKind
import crow.evilo.plugin.api.PluginStep
import crow.evilo.plugin.api.SourceResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class CopyMangaDiscoveryTest {
    private val descriptor = PluginDescriptor(
        id = "crow.evilo.source.copymanga",
        name = "CopyManga",
        version = "1.0.4",
        versionCode = 5,
        kinds = setOf(MediaKind.MANGA, MediaKind.NOVEL, MediaKind.ANIME),
        languages = listOf("zh"),
    )
    private val clock = MutableClock(1_800_000_000L)
    private val host = FakeHost()
    private val plugin = CopyMangaPlugin(descriptor, clock = clock) { host }
    private val item = MediaItem(MediaId(descriptor.id, MediaKind.MANGA, "example"), "Example", "https://untrusted.invalid/ignored")
    private val search = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA)
    private val details = PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item)
    private val emptyCatalog = """{"code":200,"results":{"offset":0,"total":0,"list":[]}}"""
    private val missing = """{"code":200,"results":null}"""
    private val routes = """{"code":200,"results":{"api":["unreviewed.invalid","api.copy202601.com",
        ["mapi.fgjfghkk.club","api.copy202601.com","api.copy202602.com"],"127.0.0.1"]}}"""

    @Test
    fun healthyEntryNeverWaitsForAnUnrelatedMirrorOrDiscoveryRequest() {
        val first = start(search)
        assertEquals(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/comics?free_type=1&ordering=-datetime_updated&offset=0&limit=50&platform=1",
            first.request?.url)
        assertNotNull(resume(search, first, emptyCatalog).result)
        assertEquals(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/comic2/example?platform=1", start(details).request?.url)
        assertTrue(start(search.copy(kind = MediaKind.NOVEL)).url.startsWith(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/books"))
        assertTrue(start(search.copy(kind = MediaKind.ANIME)).url.startsWith(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/"))
    }

    @Test
    fun aTransportFailureImmediatelyRotatesAndRemembersSuccessfulOriginsIndependently() {
        val catalog = resume(search, start(search), "", status = 0)
        assertTrue(catalog.url.startsWith(CopyMangaConfig.SECONDARY_LIST_URL + "/api/v3/comics?"))
        resume(search, catalog, emptyCatalog)
        val second = resume(details, start(details), "", status = 0)
        assertEquals(CopyMangaConfig.SECONDARY_CONTENT_URL + "/api/v3/comic2/example?platform=1", second.url)
        val done = resume(details, second, """{"code":200,"results":{"comic":{"path_word":"example","name":"Updated"}}}""")
        assertEquals("Updated", done.result?.details?.title)
        assertEquals(2, host.values.size)
        val restarted = CopyMangaPlugin(descriptor, clock = clock) { host }
        assertEquals(catalog.url, start(search, restarted).url)
        assertTrue(start(search.copy(kind = MediaKind.NOVEL), restarted).url.startsWith(CopyMangaConfig.SECONDARY_LIST_URL))
        assertEquals(second.url, start(details, restarted).url)
    }

    @Test
    fun aListRefreshReordersOnlyReviewedListHostsAndPreservesShortPageProgress() {
        val partial = resume(search, start(search), """{"code":200,"results":{"offset":0,"limit":1,"total":2,
            "list":[{"path_word":"one","name":"One"}]}}""")
        val discovery = resume(search, partial, missing)
        assertEquals(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/system/network2?platform=3", discovery.url)
        assertEquals("3", discovery.request?.headers?.get("platform"))
        val retry = resume(search, discovery, routes)
        assertTrue(retry.url.startsWith("https://api.copy202601.com/api/v3/comics?"))
        assertTrue(retry.url.contains("offset=1&limit=49"))
        assertEquals("1", retry.request?.headers?.get("platform"))
        val result = resume(search, retry, """{"code":200,"results":{"offset":1,"limit":1,"total":2,
            "list":[{"path_word":"two","name":"Two"}]}}""")
        assertEquals(listOf("one", "two"), result.result?.items?.map { it.id.value })
        assertFalse(host.values.values.any { "unreviewed" in it || "mapi." in it || "127.0.0.1" in it })
    }

    @Test
    fun discoveredContentRoutesAreCachedForADayAndBoundToTheExactRequest() {
        val discovery = resume(details, start(details), missing)
        assertEquals(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/system/network2", discovery.url)
        assertTrue(discovery.request?.headers?.get("User-Agent").orEmpty().contains("Mozilla"))
        assertFailsWith<IllegalArgumentException> {
            plugin.resume(PluginJson.encodeToString(details), discovery.context,
                PluginJson.encodeToString(SourceResponse(discovery.url + "?other", 200, emptyMap(), routes)))
        }
        assertTrue(host.values.isEmpty())
        val retry = resume(details, discovery, routes)
        assertTrue(retry.url.startsWith("https://mapi.fgjfghkk.club/api/v3/comic2/"))
        assertFalse(host.values.values.any { "api.copy" in it || "unreviewed" in it })
        val restarted = CopyMangaPlugin(descriptor, clock = clock) { host }
        assertEquals(retry.url, start(details, restarted).url)
        val next = resume(details, start(details, restarted), missing, restarted)
        assertTrue(next.url.contains("/comic2/"))
        clock.seconds += 86_400L
        assertTrue(resume(details, start(details, restarted), missing, restarted).url.endsWith(COPYMANGA_NETWORK_PATH))
    }

    @Test
    fun badDiscoveryNeverRestartsTheRequestOrAdmitsAnUnknownHost() {
        for ((status, body) in listOf(0 to "", 503 to routes, 200 to "not json", 200 to """{"code":200,"results":"invalid"}""",
            200 to """{"code":200,"results":{"api":["unreviewed.invalid","api.copy202601.com"]}}""")) {
            val isolatedHost = FakeHost()
            val isolated = CopyMangaPlugin(descriptor, clock = clock) { isolatedHost }
            val discovery = resume(details, start(details, isolated), missing, isolated)
            val retry = resume(details, discovery, body, isolated, status)
            assertEquals(CopyMangaConfig.SECONDARY_CONTENT_URL + "/api/v3/comic2/example?platform=1", retry.url)
            assertTrue(isolatedHost.values.isEmpty(), "Unusable discovery must not replace cached routes.")
        }
    }

    @Test
    fun exhaustedTransportsReportNoResponseOrAnEarlierRealHttpFailureWithoutRepeatingHosts() {
        for (initial in listOf(0, 503)) {
            var step = start(search)
            val attempted = mutableSetOf<String>()
            val failure = assertFailsWith<CopyMangaApiException> {
                repeat(CopyMangaConfig.LIST_BASE_URLS.size) { index ->
                    assertTrue(attempted.add(step.url.substringBefore("/api/v3/")))
                    step = resume(search, step, "", status = if (index == 0) initial else 0)
                }
            }
            assertEquals(CopyMangaConfig.LIST_BASE_URLS, attempted)
            assertEquals(initial, failure.httpStatusCode)
            assertFalse("HTTP 0" in failure.message.orEmpty())
            assertTrue((if (initial == 0) "未收到服务器响应" else "HTTP 503") in failure.message.orEmpty())
        }
    }

    @Test
    fun hostsWithoutTheTransportCapabilityKeepTheStaticMirrorBehaviour() {
        val staticHost = FakeHost(capabilities = setOf(COPYMANGA_STORAGE_CAPABILITY))
        val legacy = CopyMangaPlugin(descriptor, clock = clock) { staticHost }
        val first = start(search, legacy)
        assertTrue(first.url.startsWith(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/comics?"))
        val next = resume(search, first, missing, legacy)
        assertTrue(next.url.startsWith(CopyMangaConfig.SECONDARY_LIST_URL + "/api/v3/comics?"))
        resume(search, next, emptyCatalog, legacy)
        assertTrue(staticHost.values.isEmpty())
    }

    @Test
    fun aDeadAdvertisedMirrorLosesPriorityButRemainsAReviewedFallback() {
        val sites = CopyMangaSites({ host }, clock, mirror = true, config = CopyMangaConfig())
        sites.record(listOf(CopyMangaConfig.PRIMARY_CONTENT_URL, CopyMangaConfig.SECONDARY_CONTENT_URL))
        sites.markGood(CopyMangaConfig.PRIMARY_CONTENT_URL)
        sites.markDead(CopyMangaConfig.PRIMARY_CONTENT_URL)
        val restarted = CopyMangaSites({ host }, clock, mirror = true, config = CopyMangaConfig())
        assertEquals(CopyMangaConfig.SECONDARY_CONTENT_URL, restarted.origin())
        assertTrue(CopyMangaConfig.PRIMARY_CONTENT_URL in restarted.availableHosts())
    }

    @Test
    fun chaptersUseTheCachedGroupSnapshotOnlyForReviewedContentHosts() {
        val snapshot = CopyMangaGroupSnapshot("example", CopyMangaConfig.PRIMARY_CONTENT_URL, clock.now().epochSeconds,
            listOf(CopyMangaChapterGroup("default", "Main", 1)))
        fun chapters(origin: String): String {
            val carried = item.copy(extensions = mapOf(COPYMANGA_GROUPS to CopyMangaJson.encodeToString(snapshot.copy(origin = origin))))
            return start(PluginOperation(PluginOperationKind.CHAPTERS, MediaKind.MANGA, item = carried)).url
        }
        assertEquals(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/comic/example/group/default/chapters?limit=500&offset=0&platform=1",
            chapters(snapshot.origin))
        assertEquals(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/comic2/example?platform=1", chapters("https://unreviewed.invalid"))
    }

    private val PluginStep.url get() = assertNotNull(request).url

    private fun start(operation: PluginOperation, target: CopyMangaPlugin = plugin): PluginStep =
        PluginJson.decodeFromString(target.start(PluginJson.encodeToString(operation)))

    private fun resume(operation: PluginOperation, step: PluginStep, body: String, target: CopyMangaPlugin = plugin,
        status: Int = 200): PluginStep =
        PluginJson.decodeFromString(target.resume(PluginJson.encodeToString(operation), step.context,
            PluginJson.encodeToString(SourceResponse(step.url, status, emptyMap(), body))))

    private class FakeHost(
        private val capabilities: Set<String> = setOf(COPYMANGA_STORAGE_CAPABILITY, COPYMANGA_TRANSPORT_FAILURE_CAPABILITY),
    ) : EviloHostService {
        val values = mutableMapOf<String, String>()
        override fun describeHost(): String = PluginJson.encodeToString(HostDescriptor("test", 1, capabilities = capabilities))
        override fun readValue(key: String): String? = values[key]
        override fun writeValue(key: String, value: String): Boolean { values[key] = value; return true }
        override fun removeValue(key: String): Boolean = values.remove(key) != null
        override fun listKeys(prefix: String): String = PluginJson.encodeToString(values.keys.filter { it.startsWith(prefix) })
    }

    private class MutableClock(var seconds: Long) : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(seconds)
    }
}
