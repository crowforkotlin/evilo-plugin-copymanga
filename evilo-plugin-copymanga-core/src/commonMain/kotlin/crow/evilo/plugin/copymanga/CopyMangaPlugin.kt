package crow.evilo.plugin.copymanga

import crow.evilo.model.MediaId
import crow.evilo.model.MediaItem
import crow.evilo.model.MediaKind
import crow.evilo.plugin.api.EviloHostService
import crow.evilo.plugin.api.EviloPluginService
import crow.evilo.plugin.api.PluginDescriptor
import crow.evilo.plugin.api.PluginFilterOptionQuery
import crow.evilo.plugin.api.PluginFilterScope
import crow.evilo.plugin.api.PluginFilterSurface
import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.PluginJson
import crow.evilo.plugin.api.PluginOperation
import crow.evilo.plugin.api.PluginOperationKind
import crow.evilo.plugin.api.PluginResult
import crow.evilo.plugin.api.PluginStep
import crow.evilo.plugin.api.SourceResponse
import crow.evilo.plugin.api.forFilterSurface
import crow.evilo.plugin.api.resolvePluginFilterOptionDraft
import crow.evilo.plugin.api.resolvePluginFilters
import kotlinx.serialization.Serializable
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

/** All operation state travels in PluginStep.context, including partially filled search pages. */
@Serializable
internal data class CopyMangaContinuation(
    val operation: PluginOperationKind,
    val query: String,
    val page: Int,
    val mangaId: String?,
    val chapterId: String?,
    val origin: String,
    val attemptedOrigins: List<String>,
    val offset: Long = 0,
    val items: List<MediaItem> = emptyList(),
    val chapters: CopyMangaChapterContext? = null,
    val exchanges: Int = 0,
    val filters: Map<String, PluginFilterValue> = emptyMap(),
    val filterSurface: PluginFilterSurface? = null,
    val filterOptionQuery: PluginFilterOptionQuery? = null,
    val loadingTags: Boolean = false,
    val selections: Map<String, String> = emptyMap(),
    val requestLimit: Int? = null,
    val discoveryOrigin: String? = null,
    val lastHttpFailure: Int? = null,
    val kind: MediaKind = MediaKind.MANGA,
    val novelTxtUrl: String? = null,
    val novelIllustrations: List<String> = emptyList(),
    val novelVolumeName: String? = null,
    val animeAuth: CopyMangaAnimeAuth? = null,
    val animeAuthRetried: Boolean = false,
)

/** Guest registration/login continuation for anime video stream endpoints. */
@Serializable
internal data class CopyMangaAnimeAuth(
    val stage: String,
    val username: String,
    val password: String,
    val salt: String,
)

private const val CATALOG_CHOICES_TTL_SECONDS = 300L
private const val ANIME_AUTH_REGISTER = "register"
private const val ANIME_AUTH_LOGIN = "login"
private val SUPPORTED_KINDS = setOf(MediaKind.MANGA, MediaKind.NOVEL, MediaKind.ANIME)

/**
 * Generic evilo service with no HTTP client and no mutable last-request state; service
 * start/resume calls may be interleaved between works. Supports CopyManga manga,
 * light novels, and anime on the host's mediated transport.
 */
class CopyMangaPlugin(
    private val descriptor: PluginDescriptor,
    private val config: CopyMangaConfig = CopyMangaConfig(),
    private val clock: Clock = Clock.System,
    private val host: () -> EviloHostService? = { null },
) : EviloPluginService {
    private val parser = CopyMangaParser(descriptor.id, config, clock)
    private val requests = CopyMangaRequests(clock)
    private val sites = CopyMangaSites(host, clock, mirror = true, config = config)
    private val listSites = CopyMangaSites(host, clock, mirror = false, config = config)
    private val description = PluginJson.encodeToString(descriptor)
    private val catalogChoices = mutableMapOf<MediaKind, CopyMangaCatalogChoices>()

    init {
        require(
            descriptor.id.isNotBlank() &&
                descriptor.version.isNotBlank() &&
                descriptor.kinds.isNotEmpty() &&
                MediaKind.MANGA in descriptor.kinds &&
                descriptor.kinds.all { it in SUPPORTED_KINDS },
        ) {
            "CopyManga requires a generated release descriptor supporting manga (and optionally novel/anime)."
        }
    }

    override fun describe(): String = description

    override fun start(operationJson: String): String {
        val operation = operation(operationJson)
        val needsTags = operation.operation == PluginOperationKind.FILTER_OPTIONS ||
            operation.operation == PluginOperationKind.SEARCH && operation.query.isBlank() &&
            catalogTagFields.any { !operation.filters[it]?.choiceIds.isNullOrEmpty() }
        if (!needsTags) return startOperation(operation, startContinuation(operation))

        // All fields for one media kind come from one response. No tag request on ordinary
        // startup, and a filter query cannot change the currently displayed catalog.
        val choices = catalogChoices[operation.kind]?.takeIf {
            clock.now().epochSeconds - it.fetchedAt in 0L until CATALOG_CHOICES_TTL_SECONDS
        }
        return if (choices == null) requestStep(startContinuation(operation, loadingTags = true))
            else withChoices(operation, choices)
    }

    private fun withChoices(operation: PluginOperation, choices: CopyMangaCatalogChoices): String {
        val query = operation.filterOptionQuery
        if (query != null) {
            val selected = operation.filters[query.fieldId]?.choiceIds.orEmpty()
            return encode(PluginStep(result = PluginResult(filterOptions = choices.options(query, selected))))
        }
        return requestStep(startContinuation(operation).copy(selections = choices.selections(operation.filters)))
    }

    private fun startContinuation(operation: PluginOperation, loadingTags: Boolean = false): CopyMangaContinuation {
        val origin = if (loadingTags) listSites.origin() else operationOrigin(operation)
        return CopyMangaContinuation(
            operation = operation.operation,
            query = operation.query,
            page = operation.page,
            mangaId = operation.item?.id?.value ?: operation.chapter?.itemId?.value,
            chapterId = operation.chapter?.id,
            origin = origin,
            attemptedOrigins = listOf(origin),
            offset = if (operation.operation == PluginOperationKind.SEARCH) searchOffset(operation) else 0,
            filters = operation.filters.toMap(),
            filterSurface = operation.filterSurface,
            filterOptionQuery = operation.filterOptionQuery,
            loadingTags = loadingTags,
            requestLimit = if (operation.operation == PluginOperationKind.SEARCH) searchLimit(operation) else null,
            kind = operation.kind,
        )
    }

    private fun operationOrigin(operation: PluginOperation): String {
        val carried = if (operation.operation == PluginOperationKind.CONTENT) operation.chapter?.extensions
            else operation.item?.extensions
        return routes(operation.kind, operation.operation).origin(carried?.get(COPYMANGA_ORIGIN))
    }

    private fun routes(kind: MediaKind, operation: PluginOperationKind): CopyMangaSites = when (kind) {
        MediaKind.NOVEL -> listSites
        MediaKind.ANIME -> sites
        else -> if (operation == PluginOperationKind.SEARCH) listSites else sites
    }

    private fun routes(context: CopyMangaContinuation) = if (context.loadingTags) listSites else routes(context.kind, context.operation)

    private fun startOperation(operation: PluginOperation, initial: CopyMangaContinuation): String {
        if (operation.kind == MediaKind.MANGA && operation.operation == PluginOperationKind.CHAPTERS) {
            val snapshot = parser.cachedGroups(requireNotNull(operation.item))
            if (snapshot != null && snapshot.origin in sites.availableHosts()) {
                if (snapshot.groups.isEmpty()) return encode(PluginStep(result = PluginResult()))
                return requestStep(
                    initial.copy(
                        origin = snapshot.origin,
                        attemptedOrigins = listOf(snapshot.origin),
                        chapters = CopyMangaChapterContext(snapshot.mangaId, snapshot.groups),
                    ),
                )
            }
        }
        if (operation.kind == MediaKind.ANIME && operation.operation == PluginOperationKind.CONTENT && sites.animeToken() == null) {
            return startAnimeAuth(initial)
        }
        return requestStep(initial)
    }

    override fun resume(operationJson: String, context: String, responseJson: String): String {
        val operation = operation(operationJson)
        require(context.length <= 128 * 1024) { "CopyManga continuation exceeds 128 KiB." }
        val pending = CopyMangaJson.decodeFromString<CopyMangaContinuation>(context)
        validateContext(operation, pending)
        val response = PluginJson.decodeFromString<SourceResponse>(responseJson)
        pending.discoveryOrigin?.let { return discoveryResume(pending, it, response) }
        // The earlier failure only describes this exchange, not the next page, chapter group or text file.
        val continuation = if (response.statusCode in 200..299) pending.copy(lastHttpFailure = null) else pending
        continuation.animeAuth?.let { auth -> return animeAuthResume(operation, continuation, auth, response) }
        require(response.url == requestUrl(continuation)) { "CopyManga response does not match its continuation request." }

        // Anime video endpoint requires a session token; refresh guest token once on 401.
        if (operation.kind == MediaKind.ANIME && operation.operation == PluginOperationKind.CONTENT &&
            response.statusCode == 401 && !continuation.animeAuthRetried
        ) {
            sites.saveAnimeToken(null)
            return startAnimeAuth(continuation.copy(animeAuthRetried = true))
        }

        val completed = try {
            if (continuation.loadingTags) {
                val choices = parser.catalogChoices(operation.kind, response)
                catalogChoices[operation.kind] = choices
                withChoices(operation, choices)
            } else when (operation.kind) {
                MediaKind.NOVEL -> resumeNovel(operation, continuation, response)
                MediaKind.ANIME -> resumeAnime(operation, continuation, response)
                else -> resumeManga(operation, continuation, response)
            }
        } catch (failure: CopyMangaApiException) {
            if (continuation.novelTxtUrl != null || !failure.retryable) throw failure
            val table = routes(continuation)
            val noResponse = failure.httpStatusCode == COPYMANGA_TRANSPORT_FAILURE_STATUS
            if (noResponse) table.markDead(continuation.origin)
            val next = origins(continuation).firstOrNull { it !in continuation.attemptedOrigins }
            if (next == null) {
                // A timeout on the last candidate must not erase an earlier real HTTP status.
                val received = continuation.lastHttpFailure
                if (noResponse && received != null) {
                    throw CopyMangaApiException(received, null, copyMangaHttpFailure(received), cause = failure)
                }
                throw failure
            }
            val retry = continuation.copy(
                lastHttpFailure = failure.httpStatusCode.takeIf { it in 400..599 } ?: pending.lastHttpFailure,
            )
            // A dead origin cannot supply a route table. Try the next API directly on transport
            // failure; consult network2 only when a reachable API returned unusable data.
            if (failure.httpStatusCode in 200..299 && table.beginRefresh()) {
                return requestStep(retry.copy(discoveryOrigin = continuation.origin))
            }
            return retryAt(retry, next)
        }
        if (continuation.novelTxtUrl == null) routes(continuation).markGood(continuation.origin)
        return completed
    }

    private fun resumeManga(operation: PluginOperation, continuation: CopyMangaContinuation, response: SourceResponse): String =
        when (operation.operation) {
            PluginOperationKind.SEARCH -> search(operation, continuation, response)
            PluginOperationKind.DETAILS -> encode(PluginStep(result = PluginResult(
                details = parser.details(requireNotNull(operation.item), response),
            )))
            PluginOperationKind.CHAPTERS -> chapters(operation, continuation, response)
            PluginOperationKind.CONTENT -> encode(PluginStep(result = PluginResult(
                content = parser.content(requireNotNull(operation.chapter), response),
            )))
            else -> error("Unsupported CopyManga operation: ${operation.operation}")
        }

    private fun resumeNovel(operation: PluginOperation, continuation: CopyMangaContinuation, response: SourceResponse): String =
        when (operation.operation) {
            PluginOperationKind.SEARCH -> search(operation, continuation, response)
            PluginOperationKind.DETAILS -> encode(PluginStep(result = PluginResult(
                details = parser.novelDetails(requireNotNull(operation.item), response),
            )))
            PluginOperationKind.CHAPTERS -> encode(PluginStep(result = PluginResult(
                chapters = parser.novelChapters(requireNotNull(operation.item).id, response),
            )))
            PluginOperationKind.CONTENT -> {
                if (continuation.novelTxtUrl == null) {
                    val payload = parser.novelVolumeDetail(requireNotNull(operation.chapter), response)
                    val txtUrl = payload.txtUrl
                    if (txtUrl != null) {
                        requestStep(
                            continuation.copy(
                                novelTxtUrl = txtUrl,
                                novelIllustrations = payload.illustrationUrls,
                                novelVolumeName = payload.volumeName,
                            ),
                            url = txtUrl,
                            mirror = false,
                        )
                    } else {
                        encode(PluginStep(result = PluginResult(
                            content = parser.novelContent(null, payload.illustrationUrls, payload.volumeName),
                        )))
                    }
                } else {
                    if (response.statusCode !in 200..299) {
                        throw CopyMangaApiException(response.statusCode, null, copyMangaHttpFailure(response.statusCode, "CopyManga novel text"))
                    }
                    encode(PluginStep(result = PluginResult(
                        content = parser.novelContent(response.body, continuation.novelIllustrations, continuation.novelVolumeName),
                    )))
                }
            }
            else -> error("Unsupported CopyManga novel operation: ${operation.operation}")
        }

    private fun resumeAnime(operation: PluginOperation, continuation: CopyMangaContinuation, response: SourceResponse): String =
        when (operation.operation) {
            PluginOperationKind.SEARCH -> search(operation, continuation, response)
            PluginOperationKind.DETAILS -> encode(PluginStep(result = PluginResult(
                details = parser.animeDetails(requireNotNull(operation.item), response),
            )))
            PluginOperationKind.CHAPTERS -> encode(PluginStep(result = PluginResult(
                chapters = parser.animeChapters(requireNotNull(operation.item).id, response),
            )))
            PluginOperationKind.CONTENT -> encode(PluginStep(result = PluginResult(
                content = parser.animeContent(requireNotNull(operation.chapter), response),
            )))
            else -> error("Unsupported CopyManga anime operation: ${operation.operation}")
        }

    private fun startAnimeAuth(context: CopyMangaContinuation): String {
        val nowMs = clock.now().toEpochMilliseconds().coerceAtLeast(1L)
        val suffix = nowMs.toString(16).takeLast(10).padStart(10, '0')
        val username = "ev$suffix"
        val salt = ((nowMs % 9000L) + 1000L).toString()
        val auth = CopyMangaAnimeAuth(ANIME_AUTH_REGISTER, username, username, salt)
        return animeAuthStep(context.copy(animeAuth = auth), auth)
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun animeAuthStep(context: CopyMangaContinuation, auth: CopyMangaAnimeAuth): String {
        require(context.exchanges < 512) { "CopyManga operation exceeds evilo's 512-exchange limit." }
        val next = context.copy(exchanges = context.exchanges + 1, animeAuth = auth)
        val encodedContext = CopyMangaJson.encodeToString(next)
        val request = if (auth.stage == ANIME_AUTH_REGISTER) {
            val nowSec = clock.now().epochSeconds.coerceAtLeast(1L)
            val body = """{"username":"${auth.username}","password":"${auth.password}","question":"$nowSec","answer":"${nowSec shr 1}","source":"Offical","platform":"1","version":"2024.01.01"}"""
            requests.postJson(context.origin + COPYMANGA_ANIME_REGISTER_PATH, body)
        } else {
            val encodedPwd = Base64.encode("${auth.password}-${auth.salt}".encodeToByteArray())
            val body = "username=${encodeCopyMangaComponent(auth.username)}" +
                "&password=${encodeCopyMangaComponent(encodedPwd)}" +
                "&salt=${encodeCopyMangaComponent(auth.salt)}" +
                "&source=Offical&platform=1"
            requests.postForm(context.origin + COPYMANGA_ANIME_LOGIN_PATH, body)
        }
        return encode(PluginStep(request = request, context = encodedContext))
    }

    private fun animeAuthResume(
        operation: PluginOperation,
        context: CopyMangaContinuation,
        auth: CopyMangaAnimeAuth,
        response: SourceResponse,
    ): String {
        if (auth.stage == ANIME_AUTH_REGISTER) {
            if (response.statusCode !in 200..299) {
                val nextOrigin = origins(context).firstOrNull { it !in context.attemptedOrigins }
                if (nextOrigin != null) {
                    return animeAuthStep(
                        context.copy(origin = nextOrigin, attemptedOrigins = context.attemptedOrigins + nextOrigin),
                        auth,
                    )
                }
                throw CopyMangaApiException(response.statusCode, null, copyMangaHttpFailure(response.statusCode, "CopyManga anime registration"))
            }
            val loginAuth = auth.copy(stage = ANIME_AUTH_LOGIN)
            return animeAuthStep(context, loginAuth)
        }
        val token = parser.animeLoginToken(response)
        sites.saveAnimeToken(token)
        return requestStep(context.copy(animeAuth = null, animeAuthRetried = true))
    }

    private fun retryAt(context: CopyMangaContinuation, origin: String): String = requestStep(
        context.copy(origin = origin, attemptedOrigins = context.attemptedOrigins + origin, discoveryOrigin = null),
    )

    private fun discoveryResume(context: CopyMangaContinuation, bootstrap: String, response: SourceResponse): String {
        require(response.url == copyMangaNetworkUrl(bootstrap, usesContentMirror(context))) {
            "CopyManga route response does not match its discovery request."
        }
        val table = routes(context)
        if (response.statusCode in 200..299) table.parse(response.body)?.let(table::record)
        // Do not restart the operation: a short page, chapter batch or previously tried host is still owned by it.
        return retryAt(context, origins(context).first { it !in context.attemptedOrigins })
    }

    private fun search(operation: PluginOperation, context: CopyMangaContinuation, response: SourceResponse): String {
        val limit = searchLimit(operation)
        val parsed = when (operation.kind) {
            MediaKind.NOVEL -> parser.novelCatalog(response, context.offset, limit - context.items.size)
            MediaKind.ANIME -> parser.animeCatalog(response, context.offset, limit - context.items.size)
            else -> parser.catalog(response, context.offset, limit - context.items.size)
        }
        val items = context.items + parsed.items
        check(items.map { it.id }.toSet().size == items.size) { "CopyManga repeated items while filling a search page." }
        if (parsed.hasNextPage && items.size < limit) {
            // API caps may reduce a response. Advance by its actual size, never by the requested limit.
            return requestStep(context.copy(offset = parsed.nextOffset, items = items, attemptedOrigins = listOf(context.origin)))
        }
        val extensions = mutableMapOf(
            "copymanga.offset" to searchOffset(operation).toString(),
            "copymanga.next_offset" to parsed.nextOffset.toString(),
            "copymanga.limit" to limit.toString(),
        )
        parsed.total?.let { extensions["copymanga.total"] = it.toString() }
        return encode(PluginStep(result = PluginResult(items = items, hasNextPage = parsed.hasNextPage, extensions = extensions)))
    }

    private fun chapters(operation: PluginOperation, context: CopyMangaContinuation, response: SourceResponse): String {
        val item = requireNotNull(operation.item)
        val chapterContext = context.chapters
        if (chapterContext == null) {
            val groups = parser.discover(item.id.value, response)
            if (groups.isEmpty()) return encode(PluginStep(result = PluginResult()))
            return requestStep(
                context.copy(
                    chapters = CopyMangaChapterContext(item.id.value, groups),
                    attemptedOrigins = listOf(context.origin),
                ),
            )
        }
        val parsed = parser.chapters(item.id, chapterContext, response)
        val result = PluginResult(chapters = parsed.chapters)
        return if (parsed.nextContext == null) encode(PluginStep(result = result)) else requestStep(
            context.copy(chapters = parsed.nextContext, attemptedOrigins = listOf(context.origin)),
            batch = result,
        )
    }

    private fun requestStep(
        context: CopyMangaContinuation,
        batch: PluginResult? = null,
        url: String = requestUrl(context),
        mirror: Boolean = usesContentMirror(context),
    ): String {
        require(context.exchanges < 512) { "CopyManga operation exceeds evilo's 512-exchange limit." }
        val next = context.copy(exchanges = context.exchanges + 1)
        val encodedContext = CopyMangaJson.encodeToString(next)
        require(encodedContext.encodeToByteArray().size <= 128 * 1024) { "CopyManga continuation exceeds 128 KiB." }
        val request = if (next.discoveryOrigin != null) {
            requests.discovery(next.discoveryOrigin, mirror)
        } else if (next.novelTxtUrl != null && url == next.novelTxtUrl) {
            requests.getMediaText(url)
        } else {
            val token = if (next.kind == MediaKind.ANIME && next.operation == PluginOperationKind.CONTENT) {
                sites.animeToken()
            } else null
            requests.get(url, mirror = mirror, authToken = token)
        }
        return encode(PluginStep(request = request, context = encodedContext, batch = batch))
    }

    private fun requestUrl(context: CopyMangaContinuation): String {
        if (context.loadingTags) return context.origin + copyMangaTagsPath(context.kind)
        if (context.operation == PluginOperationKind.SEARCH) {
            val remaining = requireNotNull(context.requestLimit) - context.items.size
            return context.origin + copyMangaListPath(context.kind, context.query, context.offset, remaining,
                context.filters, context.selections)
        }
        context.novelTxtUrl?.let { return it }
        val path = when (context.kind) {
            MediaKind.NOVEL -> when (context.operation) {
                PluginOperationKind.DETAILS -> copyMangaNovelDetailsPath(requireNotNull(context.mangaId))
                PluginOperationKind.CHAPTERS -> copyMangaNovelVolumesPath(requireNotNull(context.mangaId))
                PluginOperationKind.CONTENT -> copyMangaNovelVolumeDetailPath(requireNotNull(context.mangaId), requireNotNull(context.chapterId))
                else -> error("Unsupported CopyManga novel operation: ${context.operation}")
            }
            MediaKind.ANIME -> when (context.operation) {
                PluginOperationKind.DETAILS -> copyMangaAnimeDetailsPath(requireNotNull(context.mangaId))
                PluginOperationKind.CHAPTERS -> copyMangaAnimeChaptersPath(requireNotNull(context.mangaId))
                PluginOperationKind.CONTENT -> copyMangaAnimeVideoPath(requireNotNull(context.mangaId), requireNotNull(context.chapterId))
                else -> error("Unsupported CopyManga anime operation: ${context.operation}")
            }
            else -> when (context.operation) {
                PluginOperationKind.DETAILS -> copyMangaDetailsPath(requireNotNull(context.mangaId))
                PluginOperationKind.CHAPTERS -> context.chapters?.let(::copyMangaChaptersPath)
                    ?: copyMangaDetailsPath(requireNotNull(context.mangaId))
                PluginOperationKind.CONTENT -> copyMangaPagesPath(requireNotNull(context.mangaId), requireNotNull(context.chapterId))
                else -> error("Unsupported CopyManga manga operation: ${context.operation}")
            }
        }
        return context.origin + path
    }

    private fun usesContentMirror(context: CopyMangaContinuation): Boolean = routes(context) === sites

    private fun operation(encoded: String): PluginOperation = PluginJson.decodeFromString<PluginOperation>(encoded).also {
        require(it.kind in descriptor.kinds && it.page > 0 && it.query.length <= 4096) { "Invalid CopyManga operation." }
        val configuration = descriptor.configuration.forFilterSurface(it.filterSurface)
        val query = it.filterOptionQuery
        require((it.operation == PluginOperationKind.FILTER_OPTIONS) == (query != null)) { "Invalid catalog option request." }
        val resolved = if (query != null) {
            require(it.filterSurface == PluginFilterSurface.CATALOG && query.fieldId in catalogTagFields &&
                it.query.isEmpty() && it.page == 1 && it.item == null && it.chapter == null) { "Invalid catalog option request." }
            resolvePluginFilterOptionDraft(configuration, query, it.filters).also { draft ->
                require(draft == it.filters) { "Unrelated filter option input." }
            }
        } else resolvePluginFilters(configuration, it.filters, PluginFilterScope.PROVIDER)
        require(resolved.keys.all { key -> key in catalogTagFields || key in setOf("sort", "direction", "page-size") }) {
            "Unsupported CopyManga query filter."
        }
        if (query == null && it.kind != MediaKind.MANGA) require(resolved["region"]?.choiceIds.isNullOrEmpty()) {
            "Region applies to comics only."
        }
        if (it.operation == PluginOperationKind.SEARCH && it.query.isNotBlank()) {
            require(catalogTagFields.none { field -> !resolved[field]?.choiceIds.isNullOrEmpty() }) {
                "Catalog tags are unavailable in keyword search."
            }
        }
        resolved["page-size"]?.let { value ->
            val number = value.number
            require(number != null && number in 1.0..20.0 && number % 1.0 == 0.0) { "Invalid CopyManga page size." }
        }
        it.item?.let { item -> requireId(item.id, it.kind) }
        it.chapter?.let { chapter -> requireId(chapter.itemId, it.kind); encodeCopyMangaPath(chapter.id) }
        when (it.operation) {
            PluginOperationKind.DETAILS, PluginOperationKind.CHAPTERS -> {
                requireNotNull(it.item) { "A media item is required." }
                require(it.chapter == null) { "A media operation must not include another chapter." }
            }
            PluginOperationKind.CONTENT -> {
                val chapter = requireNotNull(it.chapter) { "A chapter is required." }
                val itemId = it.item?.id
                require(itemId == null || itemId == chapter.itemId) { "The chapter belongs to another item." }
            }
            PluginOperationKind.SEARCH -> require(it.item == null && it.chapter == null) { "Search does not take an item or chapter." }
            PluginOperationKind.FILTER_OPTIONS -> Unit
            else -> error("Unsupported CopyManga operation: ${it.operation}")
        }
    }

    private fun validateContext(operation: PluginOperation, context: CopyMangaContinuation) {
        require(context.kind == operation.kind) { "CopyManga continuation media kind changed." }
        require(context.filters == operation.filters && context.filterSurface == operation.filterSurface &&
            context.filterOptionQuery == operation.filterOptionQuery &&
            context.requestLimit == (if (operation.operation == PluginOperationKind.SEARCH) searchLimit(operation) else null)) {
            "CopyManga continuation filter snapshot changed."
        }
        if (context.loadingTags) require((operation.operation == PluginOperationKind.FILTER_OPTIONS ||
            operation.operation == PluginOperationKind.SEARCH && operation.query.isBlank()) && context.items.isEmpty() &&
            context.novelTxtUrl == null && context.animeAuth == null && context.selections.isEmpty()) {
            "Invalid CopyManga tag continuation."
        }
        require(
            context.operation == operation.operation && context.query == operation.query && context.page == operation.page &&
                context.mangaId == (operation.item?.id?.value ?: operation.chapter?.itemId?.value) &&
                context.chapterId == operation.chapter?.id,
        ) { "CopyManga continuation belongs to another operation." }
        val origins = origins(context)
        require(
            context.origin in origins && context.attemptedOrigins.isNotEmpty() && context.attemptedOrigins.last() == context.origin &&
                context.attemptedOrigins.all { it in origins } && context.attemptedOrigins.distinct().size == context.attemptedOrigins.size &&
                context.exchanges in 1..512,
        ) { "Invalid CopyManga mirror continuation." }
        if (operation.operation == PluginOperationKind.SEARCH) {
            val selectedFields = catalogTagFields.filterTo(mutableSetOf()) { !operation.filters[it]?.choiceIds.isNullOrEmpty() }
            if (!context.loadingTags) require(context.selections.keys == selectedFields) {
                "CopyManga catalog selection changed."
            }
            require(
                context.chapters == null && context.items.size < searchLimit(operation) &&
                    context.offset == searchOffset(operation) + context.items.size,
            ) { "Invalid CopyManga search continuation." }
            context.items.forEach { requireId(it.id, operation.kind) }
        } else {
            require(context.items.isEmpty()) { "Only search continuations may contain media items." }
        }
        context.chapters?.let {
            require(
                operation.kind == MediaKind.MANGA && operation.operation == PluginOperationKind.CHAPTERS &&
                    it.mangaId == context.mangaId && it.groups.size in 1..MAX_CHAPTER_GROUPS &&
                    it.groupIndex in it.groups.indices && it.offset in 0..20_000,
            ) { "Invalid CopyManga chapter continuation." }
            it.groups.forEach { group -> encodeCopyMangaPath(group.pathWord) }
        }
        require(context.lastHttpFailure == null || context.lastHttpFailure in 400..599)
        context.discoveryOrigin?.let { bootstrap ->
            require(
                bootstrap == context.origin && context.novelTxtUrl == null && context.animeAuth == null &&
                    origins.any { it !in context.attemptedOrigins },
            ) { "Invalid CopyManga discovery continuation." }
        }
    }

    private fun origins(context: CopyMangaContinuation): List<String> = routes(context).availableHosts()

    private fun requireId(id: MediaId, expectedKind: MediaKind) {
        require(id.pluginId == descriptor.id && id.kind == expectedKind) { "Media item belongs to another plugin or media kind." }
        encodeCopyMangaPath(id.value)
    }

    private fun searchLimit(operation: PluginOperation): Int =
        operation.filters["page-size"]?.number?.toInt() ?: if (operation.query.isBlank()) COPYMANGA_CATALOG_LIMIT else COPYMANGA_SEARCH_LIMIT

    private fun searchOffset(operation: PluginOperation): Long = (operation.page.toLong() - 1) * searchLimit(operation)

    private fun encode(step: PluginStep): String = PluginJson.encodeToString(step)
}
