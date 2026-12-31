package crow.evilo.plugin.copymanga

import crow.evilo.model.MediaKind
import crow.evilo.plugin.api.PluginDescriptor
import crow.evilo.plugin.api.PluginFilterOptionQuery
import crow.evilo.plugin.api.PluginFilterSurface
import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.PluginJson
import crow.evilo.plugin.api.PluginOperation
import crow.evilo.plugin.api.PluginOperationKind
import crow.evilo.plugin.api.PluginStep
import crow.evilo.plugin.api.SourceResponse
import crow.evilo.plugin.api.forFilterSurface
import crow.evilo.plugin.api.validatePluginDescriptorConfiguration
import crow.evilo.plugin.api.validatePluginFilterOptionsResult
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

class CopyMangaCatalogFiltersTest {
    // Exercise the actual signed-descriptor input rather than another hand-built schema.
    private val descriptor = PluginJson.decodeFromJsonElement<PluginDescriptor>(
        PluginJson.parseToJsonElement(File("../evilo-plugin-copymanga/plugin-spec.json").readText())
            .jsonObject.getValue("descriptor"))
    private val plugin = CopyMangaPlugin(descriptor)
    private val catalog = PluginOperation(PluginOperationKind.SEARCH, MediaKind.MANGA,
        filterSurface = PluginFilterSurface.CATALOG)
    private val tags = """{"code":200,"results":{
        "top":[{"name":"全部","path_word":""},{"name":"日本","path_word":"japan"}],
        "theme":[{"name":"科幻","path_word":"sf"},{"name":"奇幻","path_word":"fantasy"}],
        "status":[{"name":"已完结","value":2}]}}"""

    private fun choice(id: String) = PluginFilterValue(choiceIds = listOf(id))
    private fun options(field: String, kind: MediaKind = MediaKind.MANGA, term: String = "") =
        catalog.copy(operation = PluginOperationKind.FILTER_OPTIONS, kind = kind,
            filterOptionQuery = PluginFilterOptionQuery(field, term))
    private fun start(operation: PluginOperation): PluginStep =
        PluginJson.decodeFromString(plugin.start(PluginJson.encodeToString(operation)))
    private fun resume(operation: PluginOperation, step: PluginStep, body: String, status: Int = 200): PluginStep =
        PluginJson.decodeFromString(plugin.resume(PluginJson.encodeToString(operation), step.context,
            PluginJson.encodeToString(SourceResponse(assertNotNull(step.request).url, status, emptyMap(), body))))

    @Test
    fun declaredCatalogOptionsAreScopedAndKeywordSearchKeepsItsOwnRequest() {
        validatePluginDescriptorConfiguration(descriptor)
        val configuration = descriptor.configuration
        assertTrue(configuration.forFilterSurface(null).groups.isEmpty())
        assertTrue(configuration.forFilterSurface(PluginFilterSurface.SEARCH).groups.isEmpty())
        assertEquals(listOf("region", "theme", "status", "sort", "direction"),
            configuration.forFilterSurface(PluginFilterSurface.CATALOG).groups.single().fields.map { it.id })
        assertTrue(start(catalog).request!!.url.endsWith("/api/v3/comics?free_type=1&ordering=-datetime_updated&offset=0&limit=50&platform=1"))
        val search = catalog.copy(query = "A & B", filterSurface = PluginFilterSurface.SEARCH)
        assertTrue(start(search).request!!.url.endsWith("/api/v3/search/comic?q=A%20%26%20B&q_type=&offset=0&limit=30&platform=1"))
        assertFailsWith<IllegalArgumentException> { start(search.copy(filters = mapOf("theme" to choice("sf")))) }
        assertFailsWith<IllegalArgumentException> { start(options("region").copy(filterSurface = PluginFilterSurface.SEARCH)) }
        assertFailsWith<IllegalArgumentException> { start(catalog.copy(filters = mapOf("sort" to choice("fake")))) }
    }

    @Test
    fun tagChoicesShareOneResponseAndSurviveSearchRevalidationAndPagination() {
        val region = options("region")
        val step = start(region)
        assertTrue(step.request!!.url.endsWith("/api/v3/h5/filter/comic/tags?type=1&platform=1"))
        val regions = assertNotNull(resume(region, step, tags).result?.filterOptions)
        assertEquals("japan", regions.options.single().id)
        val query = options("theme", term = "奇").copy(filters = mapOf("theme" to choice("sf")))
        val themes = assertNotNull(start(query).result?.filterOptions)
        validatePluginFilterOptionsResult(query.filterOptionQuery!!, listOf("sf"), themes)
        assertEquals(listOf("科幻", "奇幻"), themes.options.map { it.label.fallback })
        val statusId = start(options("status")).result!!.filterOptions!!.options.single().id
        val operation = catalog.copy(page = 2, filters = mapOf("theme" to choice("sf"), "region" to choice("japan"),
            "status" to choice(statusId), "sort" to choice("popular"), "direction" to choice("asc")))
        val page = start(operation)
        val parameters = "ordering=popular&top=japan&theme=sf&status=2"
        assertTrue(page.request!!.url.contains("$parameters&offset=50&limit=50"))
        val more = resume(operation, page,
            """{"code":200,"results":{"offset":50,"limit":1,"total":70,"list":[{"path_word":"zero","name":"Work"}]}}""")
        assertTrue(more.request!!.url.contains("$parameters&offset=51&limit=49"))
        val retry = resume(operation, more, "", 503)
        assertTrue(retry.request!!.url.contains("$parameters&offset=51&limit=49"))
        assertFailsWith<IllegalArgumentException> { resume(operation.copy(filters = emptyMap()), more, "") }
        assertFailsWith<IllegalArgumentException> { resume(options("theme"), step, tags) }
    }

    @Test
    fun emptyFieldsStayEmptyAndInvalidSelectionsDoNotLeakIntoQueries() {
        val novel = options("theme", MediaKind.NOVEL)
        val step = start(novel)
        assertTrue(step.request!!.url.contains("/h5/filter/book/tags?"))
        val payload = """{"code":"200","results":{"top":[{"name":"Not supported","path_word":"xx"}],
            "theme":[{"name":"A","path_word":"A&B"},{"name":"Duplicate","path_word":"A&B"},null]}}"""
        val id = resume(novel, step, payload).result!!.filterOptions!!.options.single().id
        for (field in listOf("status", "region")) assertTrue(start(options(field, MediaKind.NOVEL))
            .result!!.filterOptions!!.options.isEmpty())
        val filtered = catalog.copy(kind = MediaKind.NOVEL, filters = mapOf("theme" to choice(id)))
        assertTrue(start(filtered).request!!.url.contains("/books?free_type=1&ordering=-datetime_updated&theme=A%26B&"))
        val stale = start(novel.copy(filters = mapOf("theme" to choice("gone")))).result!!.filterOptions!!
        assertEquals(setOf("gone"), stale.unavailableChoiceIds)
        assertFailsWith<IllegalArgumentException> { start(filtered.copy(filters = mapOf("theme" to choice("gone")))) }
        val anime = options("theme", MediaKind.ANIME)
        val animeStep = start(anime)
        assertTrue(animeStep.request!!.url.startsWith(CopyMangaConfig.PRIMARY_LIST_URL + "/api/v3/h5/filter/cartoon/tags?"))
        resume(anime, animeStep, tags)
        val animePage = start(catalog.copy(kind = MediaKind.ANIME, filters = mapOf("theme" to choice("fantasy"))))
        assertTrue(animePage.request!!.url.startsWith(CopyMangaConfig.PRIMARY_CONTENT_URL + "/api/v3/cartoons?free_type=1&ordering=-datetime_updated&theme=fantasy"))
    }

    @Test
    fun optionalStatusAndRegionDoNotBecomeControlsForDescriptiveMetadata() {
        val request = options("status")
        val result = resume(request, start(request),
            """{"code":200,"results":{"status":"serializing","theme":"[{\"name\":\"Stories\",\"path_word\":\"stories\"}]"}}""")
        assertTrue(result.result!!.filterOptions!!.options.isEmpty())
        assertTrue(start(options("region")).result!!.filterOptions!!.options.isEmpty())
        assertEquals("stories", start(options("theme")).result!!.filterOptions!!.options.single().id)
        val byHeat = catalog.copy(filters = mapOf("sort" to choice("popular")))
        assertTrue(start(byHeat).request!!.url.contains("ordering=-popular&"))
    }

    @Test
    fun coldFilteredPageResolvesTagsFirstAndSupportsLargeOptionLists() {
        val op = catalog.copy(filters = mapOf("theme" to choice("t79")))
        val first = start(op)
        val tags = (0..79).joinToString { """{"name":"Topic $it","path_word":"t$it"}""" }
        val page = resume(op, first, """{"code":200,"results":{"theme":[$tags]}}""")
        assertTrue(page.request!!.url.contains("&theme=t79&offset=0"))
        val result = start(options("theme").copy(filters = op.filters)).result!!.filterOptions!!
        assertEquals(64, result.options.size)
        assertTrue(result.options.any { it.id == "t79" })
        assertEquals("t78", start(options("theme", term = "78")).result!!.filterOptions!!.options.single().id)
    }
}
