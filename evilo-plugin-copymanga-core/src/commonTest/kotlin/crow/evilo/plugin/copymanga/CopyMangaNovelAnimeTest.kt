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
import crow.evilo.plugin.api.SourceRequest
import crow.evilo.plugin.api.SourceResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

class CopyMangaNovelAnimeTest {
    private val fixedClock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_760_000_000L)
    }

    private fun multiKindDescriptor(): PluginDescriptor = PluginDescriptor(
        id = "crow.evilo.source.copymanga",
        name = "CopyManga",
        version = "1.0.3",
        versionCode = 4,
        kinds = setOf(MediaKind.MANGA, MediaKind.NOVEL, MediaKind.ANIME),
        languages = listOf("zh"),
    )

    private fun hostWithKv(storage: MutableMap<String, String> = mutableMapOf()): EviloHostService =
        object : EviloHostService {
            override fun describeHost(): String = PluginJson.encodeToString(
                HostDescriptor(
                    appVersion = "1.0.0",
                    appVersionCode = 2,
                    capabilities = setOf(COPYMANGA_STORAGE_CAPABILITY),
                ),
            )

            override fun readValue(key: String): String? = storage[key]
            override fun writeValue(key: String, value: String): Boolean {
                storage[key] = value
                return true
            }

            override fun removeValue(key: String): Boolean = storage.remove(key) != null
            override fun listKeys(prefix: String): String = PluginJson.encodeToString(storage.keys.filter { it.startsWith(prefix) })
        }

    private fun runOperation(
        plugin: CopyMangaPlugin,
        operation: PluginOperation,
        handler: (SourceRequest) -> SourceResponse,
    ): PluginStep {
        val opJson = PluginJson.encodeToString(operation)
        var step = PluginJson.decodeFromString<PluginStep>(plugin.start(opJson))
        while (step.result == null) {
            val req = checkNotNull(step.request) { "Expected a request step." }
            val resp = handler(req)
            step = PluginJson.decodeFromString<PluginStep>(
                plugin.resume(opJson, step.context, PluginJson.encodeToString(resp)),
            )
        }
        return step
    }

    @Test
    fun novelCatalogDetailsChaptersAndTwoStepTextContent() {
        val plugin = CopyMangaPlugin(multiKindDescriptor(), clock = fixedClock)
        val searchStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.SEARCH, MediaKind.NOVEL, query = "", page = 1),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/books?free_type=1"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"total":1,"limit":50,"offset":0,"list":[
                    {"path_word":"duerxineiyadejiari","name":"杜爾西內婭的假日",
                     "cover":"https://s3.mangafunb.fun/book/duerxineiyadejiari/cover/1.jpg",
                     "author":[{"name":"詠坂雄二","path_word":"yongban"}],
                     "popular":113,"datetime_updated":"2026-12-15"}
                ]}}""",
            )
        }
        val items = searchStep.result!!.items
        assertEquals(1, items.size)
        val book = items.single()
        assertEquals(MediaKind.NOVEL, book.id.kind)
        assertEquals("duerxineiyadejiari", book.id.value)
        assertEquals(listOf("詠坂雄二"), book.authors)
        assertFalse(searchStep.result!!.hasNextPage)

        val detailsStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.DETAILS, MediaKind.NOVEL, item = book),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/book/duerxineiyadejiari"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"popular":113,"book":{
                    "path_word":"duerxineiyadejiari","name":"杜爾西內婭的假日",
                    "brief":"推理名手之作","theme":[{"name":"懸疑","path_word":"xuanyi"}],
                    "author":[{"name":"詠坂雄二","path_word":"yongban"}]
                }}}""",
            )
        }
        val detailed = detailsStep.result!!.details!!
        assertEquals("推理名手之作", detailed.description)
        assertEquals(listOf("懸疑"), detailed.tags)

        val chaptersStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.CHAPTERS, MediaKind.NOVEL, item = detailed),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/book/duerxineiyadejiari/volumes"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"total":1,"limit":10000,"offset":0,"list":[
                    {"id":"16054","name":"第一卷","index":0,"sort":10,"count":1,"book_path_word":"duerxineiyadejiari"}
                ]}}""",
            )
        }
        val volume = chaptersStep.result!!.chapters.single()
        assertEquals("16054", volume.id)
        assertEquals("第一卷", volume.title)

        val contentStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.CONTENT, MediaKind.NOVEL, item = detailed, chapter = volume),
        ) { req ->
            if (req.url.contains("/volume/16054")) {
                SourceResponse(
                    req.url,
                    200,
                    emptyMap(),
                    """{"code":200,"message":"ok","results":{"is_lock":false,"volume":{
                        "id":"16054","name":"第一卷",
                        "txt_addr":"https://s3.mangafunb.fun/book/duerxineiyadejiari/vol1.txt",
                        "contents":[
                            {"name":"序","content_type":1,"content":null,"start_lines":1,"end_lines":10},
                            {"name":"插图","content_type":2,"content":"https://s3.mangafunb.fun/book/duerxineiyadejiari/imgs/1.jpg"}
                        ]
                    }}}""",
                )
            } else {
                assertEquals("https://s3.mangafunb.fun/book/duerxineiyadejiari/vol1.txt", req.url)
                assertEquals(mapOf("User-Agent" to CopyMangaSigner.USER_AGENT), req.headers)
                SourceResponse(req.url, 200, emptyMap(), "﻿第一卷 序\r\n正文段落。")
            }
        }
        val content = contentStep.result!!.content!!
        assertEquals("第一卷 序\n正文段落。", content.text)
        assertEquals(1, content.images.size)
        assertTrue(content.images.single().headers.isEmpty())
        assertEquals("https://s3.mangafunb.fun/book/duerxineiyadejiari/imgs/1.jpg", content.images.single().imageUrl)
    }

    @Test
    fun animeCatalogDetailsChaptersAndGuestAuthVideoStream() {
        val kv = mutableMapOf<String, String>()
        val plugin = CopyMangaPlugin(multiKindDescriptor(), clock = fixedClock, host = { hostWithKv(kv) })

        val searchStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.SEARCH, MediaKind.ANIME, query = "Dark", page = 1),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/search/cartoon"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"total":1,"limit":30,"offset":0,"list":[
                    {"path_word":"darkmachine","name":"Dark Machine",
                     "cover":"https://sd.mangafunb.fun/d/darkmachine/cover/1.jpg",
                     "theme":[{"name":"科幻","path_word":"kehuan"}],"popular":224}
                ]}}""",
            )
        }
        val anime = searchStep.result!!.items.single()
        assertEquals(MediaKind.ANIME, anime.id.kind)
        assertEquals("darkmachine", anime.id.value)

        val detailsStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.DETAILS, MediaKind.ANIME, item = anime),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/cartoon2/darkmachine"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"popular":224,"cartoon":{
                    "path_word":"darkmachine","name":"Dark Machine","brief":"科幻番剧简介",
                    "company":{"name":"Production +h.","path_word":"prodh"},
                    "theme":[{"name":"科幻","path_word":"kehuan"}]
                }}}""",
            )
        }
        val detailed = detailsStep.result!!.details!!
        assertEquals("科幻番剧简介", detailed.description)
        assertEquals(listOf("Production +h."), detailed.authors)

        val chaptersStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.CHAPTERS, MediaKind.ANIME, item = detailed),
        ) { req ->
            assertTrue(req.url.contains("/api/v3/cartoon/darkmachine/chapters2"))
            SourceResponse(
                req.url,
                200,
                emptyMap(),
                """{"code":200,"message":"ok","results":{"total":1,"limit":100,"offset":0,"list":[
                    {"uuid":"ep-uuid-1","name":"第01集","count":10}
                ]}}""",
            )
        }
        val episode = chaptersStep.result!!.chapters.single()
        assertEquals("ep-uuid-1", episode.id)
        assertEquals("第01集", episode.title)

        val requestsSeen = mutableListOf<String>()
        val contentStep = runOperation(
            plugin,
            PluginOperation(PluginOperationKind.CONTENT, MediaKind.ANIME, item = detailed, chapter = episode),
        ) { req ->
            requestsSeen += "${req.method} ${req.url}"
            when {
                req.url.endsWith("/api/v3/register") -> {
                    assertEquals("POST", req.method)
                    SourceResponse(req.url, 200, emptyMap(), """{"code":200,"message":"ok","results":{"user_id":"u1"}}""")
                }
                req.url.endsWith("/api/v3/login") -> {
                    assertEquals("POST", req.method)
                    SourceResponse(req.url, 200, emptyMap(), """{"code":200,"message":"ok","results":{"token":"guest-tok-123"}}""")
                }
                else -> {
                    assertEquals("Token guest-tok-123", req.headers["Authorization"])
                    SourceResponse(
                        req.url,
                        200,
                        emptyMap(),
                        """{"code":200,"message":"ok","results":{"is_lock":false,"chapter":{
                            "uuid":"ep-uuid-1","name":"第01集",
                            "video":"https://vd77.fgjfghkkconsulting.xyz/videos/abc/hls.m3u8"
                        }}}""",
                    )
                }
            }
        }
        assertEquals(3, requestsSeen.size)
        assertEquals("guest-tok-123", kv["copymanga.anime.guest_token.v1"])
        val stream = contentStep.result!!.content!!.streams.single()
        assertEquals("https://vd77.fgjfghkkconsulting.xyz/videos/abc/hls.m3u8", stream.url)
        assertNotNull(stream.headers["User-Agent"])
    }
}
