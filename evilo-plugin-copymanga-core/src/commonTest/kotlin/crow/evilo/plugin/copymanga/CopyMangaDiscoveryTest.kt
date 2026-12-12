package crow.evilo.plugin.copymanga

import crow.evilo.model.MediaChapter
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** Page-entry mirror discovery: the provider's own API is the authority, rotation is lazy. */
class CopyMangaDiscoveryTest {
    private val descriptor = PluginDescriptor(
        id = "crow.evilo.source.copymanga",
        name = "CopyManga",
        version = "1.0.2",
        versionCode = 3,
        kinds = setOf(MediaKind.MANGA),
        languages = listOf("zh"),
    )
    private val clock = MutableClock(1_800_000_000L)
    private val host = FakeHost()
    private val plugin = CopyMangaPlugin(descriptor, clock = clock) { host }
    private val item = MediaItem(MediaId(descriptor.id, MediaKind.MANGA, "example"), "Example", "https://untrusted.invalid/ignored")
    private val chapter = MediaChapter(item.id, "chapter-1", "First", "https://untrusted.invalid/ignored")

    /** The provider advertises a retired batch before the live one, exactly as it does today. */
    private val network2 = """{"code":200,"results":{"static":"s3.mangafunb.fun","api":[
        ["mapi.hotmangasg.com","mapi.hotmangasd.com","mapi.hotmangasf.com"],
        ["mapi.elfgjfghkk.club","mapi.fgjfghkkcenter.club","mapi.fgjfghkk.club"]]}}"""

    @Test
    fun pageEntryAsksTheProviderForItsCurrentMirrorsBeforeTheFirstRequest() {
        val search = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA)
        val discovery = start(search, plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/system/network2", discovery.request?.url)
        assertTrue(discovery.request?.headers?.get("User-Agent").orEmpty().contains("Mozilla"))
        assertEquals("com.manga2020.app", discovery.request?.headers?.get("X-Requested-With"))

        val resumed = resume(search, discovery, network2, plugin = plugin)
        // The page keeps loading normally; discovery only refreshed the mirror table.
        assertTrue(assertNotNull(resumed.request).url.startsWith(CopyMangaConfig.PRIMARY_LIST_URL))
    }

    @Test
    fun discoveredMirrorsSurviveTheSessionAndPreferTheCompiledSeed() {
        val search = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA)
        resume(search, start(search, plugin), network2, plugin = plugin)
        // A content operation now starts on the seed that the provider still advertises.
        val details = start(PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item), plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/comic2/example?platform=1", details.request?.url)

        // A new plugin session reads the same stored list back from the host.
        val restarted = CopyMangaPlugin(descriptor, clock = clock) { host }
        val again = start(PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA), restarted)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/system/network2", again.request?.url)
        assertTrue(host.values.isNotEmpty())
    }

    @Test
    fun aTransportFailureRotatesToTheNextAdvertisedMirrorAndRemembersTheOneThatWorked() {
        val search = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA)
        resume(search, start(search, plugin), network2, plugin = plugin)
        val details = PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item)
        val first = start(details, plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/comic2/example?platform=1", first.request?.url)

        // No response at all: the host resumed with status 0 instead of aborting.
        val retried = resume(details, first, "", plugin, status = COPYMANGA_TRANSPORT_FAILURE_STATUS)
        assertEquals("https://mapi.hotmangasg.com/api/v3/comic2/example?platform=1", retried.request?.url)

        val done = resume(details, retried, """{"code":200,"results":{"comic":{"path_word":"example","name":"Updated"}}}""",
            plugin = plugin)
        assertEquals("Updated", done.result?.details?.title)

        // The origin that answered becomes the starting point for later operations.
        val next = start(PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item), plugin)
        assertEquals("https://mapi.hotmangasg.com/api/v3/comic2/example?platform=1", next.request?.url)
    }

    @Test
    fun aFailedBootstrapTriesTheOtherCompiledMirrorsThenKeepstheOperationAlive() {
        val details = PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item)
        val discovery = start(details, plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/system/network2", discovery.request?.url)
        val second = resume(details, discovery, "", plugin, status = COPYMANGA_TRANSPORT_FAILURE_STATUS)
        assertEquals("https://mapi.fgjfghkkcenter.club/api/v3/system/network2", second.request?.url)
        val third = resume(details, second, "unavailable", plugin, status = COPYMANGA_TRANSPORT_FAILURE_STATUS)
        assertEquals("https://mapi.fgjfghkk.club/api/v3/system/network2", third.request?.url)
        // Out of bootstraps: the operation still runs from the compiled mirror table.
        val operation = resume(details, third, "", plugin, status = COPYMANGA_TRANSPORT_FAILURE_STATUS)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/comic2/example?platform=1", operation.request?.url)
    }

    @Test
    fun unusableDiscoveryPayloadKeepsTheCompiledMirrors() {
        val details = PluginOperation(PluginOperationKind.DETAILS, MediaKind.MANGA, item = item)
        val discovery = start(details, plugin)
        // A live host with an unusable payload costs the remaining bootstraps, then stops.
        var step = resume(details, discovery, "not json", plugin = plugin)
        step = resume(details, step, """{"code":200,"results":{}}""", plugin = plugin)
        step = resume(details, step, """{"code":500,"results":null}""", plugin = plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/comic2/example?platform=1", step.request?.url)
    }

    @Test
    fun hostsWithoutTheTransportCapabilityKeepTheStaticMirrorBehaviour() {
        val staticHost = FakeHost(capabilities = setOf(COPYMANGA_STORAGE_CAPABILITY))
        val legacy = CopyMangaPlugin(descriptor, clock = clock) { staticHost }
        val search = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA)
        val step = start(search, legacy)
        assertEquals(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/comics?free_type=1&ordering=-datetime_updated&offset=0&limit=50&platform=1",
            step.request?.url)
        assertTrue(staticHost.values.isEmpty())
    }

    @Test
    fun aDeadAdvertisedMirrorIsDroppedFromTheStoredList() {
        val sites = CopyMangaSites({ host }, clock)
        sites.record(listOf("https://mapi.example.org", "https://mapi.live.example"))
        sites.markGood("https://mapi.example.org")
        sites.markDead("https://mapi.example.org")
        assertEquals("https://mapi.live.example", sites.contentOrigin())
        // Compiled seeds remain as bootstrap fallbacks for the next session.
        assertTrue("https://mapi.elfgjfghkk.club" in sites.availableHosts())
    }

    @Test
    fun chaptersStillUseTheCachedGroupSnapshotInsteadOfRediscovering() {
        val snapshot = CopyMangaGroupSnapshot("example", CopyMangaConfig.PRIMARY_CONTENT_URL, clock.now().epochSeconds,
            listOf(CopyMangaChapterGroup("default", "Main", 1)))
        val carried = item.copy(extensions = mapOf(COPYMANGA_GROUPS to CopyMangaJson.encodeToString(snapshot)))
        val operation = PluginOperation(PluginOperationKind.CHAPTERS, MediaKind.MANGA, item = carried)
        // Discovery happens first for a new session, then the cached snapshot is used.
        val discovery = start(operation, plugin)
        val step = resume(operation, discovery, network2, plugin = plugin)
        assertEquals("https://mapi.elfgjfghkk.club/api/v3/comic/example/group/default/chapters?limit=500&offset=0&platform=1",
            step.request?.url)
    }

    private fun start(operation: PluginOperation, target: CopyMangaPlugin): PluginStep =
        PluginJson.decodeFromString(target.start(PluginJson.encodeToString(operation)))

    private fun resume(operation: PluginOperation, step: PluginStep, body: String, plugin: CopyMangaPlugin,
        status: Int = 200): PluginStep =
        PluginJson.decodeFromString(plugin.resume(PluginJson.encodeToString(operation), step.context,
            PluginJson.encodeToString(SourceResponse(assertNotNull(step.request).url, status, emptyMap(), body))))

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
