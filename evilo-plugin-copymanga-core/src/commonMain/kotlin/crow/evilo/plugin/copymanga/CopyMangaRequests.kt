package crow.evilo.plugin.copymanga

import crow.evilo.plugin.api.SourceRequest
import kotlin.time.Clock

internal const val COPYMANGA_SEARCH_LIMIT = 30
internal const val COPYMANGA_CATALOG_LIMIT = 50
internal const val COPYMANGA_CHAPTER_LIMIT = 500

/** Reuses immutable headers; only authentication timestamps are per-request. */
internal class CopyMangaRequests(private val clock: Clock) {
    /** [mirror] selects the browser identity the `mapi.*` hosts require; list hosts take COPY's. */
    fun get(url: String, mirror: Boolean, authToken: String? = null): SourceRequest {
        require(url.length <= 4096) { "CopyManga request URL exceeds evilo's 4096-character limit." }
        val base = (if (mirror) MIRROR_HEADERS else LIST_HEADERS) +
            CopyMangaSigner.authHeaders(clock.now().epochSeconds)
        val headers = if (!authToken.isNullOrBlank()) base + ("Authorization" to "Token $authToken") else base
        return SourceRequest(url, headers = headers)
    }

    /** Discovery carries no operation-specific headers or account state. */
    fun discovery(origin: String, mirror: Boolean): SourceRequest {
        val url = copyMangaNetworkUrl(origin, mirror)
        return if (mirror) get(url, mirror = true) else SourceRequest(
            url, headers = mapOf(
                "Accept" to "application/json",
                "source" to "copyApp",
                "platform" to "3",
                "version" to CopyMangaSigner.CLIENT_VERSION,
                "User-Agent" to CopyMangaSigner.USER_AGENT,
            ),
        )
    }

    fun getMediaText(url: String): SourceRequest {
        require(url.length <= 4096) { "CopyManga media URL exceeds evilo's 4096-character limit." }
        return SourceRequest(url, headers = TEXT_HEADERS)
    }

    fun postJson(url: String, body: String): SourceRequest {
        require(url.length <= 4096) { "CopyManga request URL exceeds evilo's 4096-character limit." }
        return SourceRequest(
            url = url,
            method = "POST",
            headers = MIRROR_HEADERS + ("Content-Type" to "application/json") +
                CopyMangaSigner.authHeaders(clock.now().epochSeconds),
            body = body,
        )
    }

    fun postForm(url: String, body: String): SourceRequest {
        require(url.length <= 4096) { "CopyManga request URL exceeds evilo's 4096-character limit." }
        return SourceRequest(
            url = url,
            method = "POST",
            headers = MIRROR_HEADERS + ("Content-Type" to "application/x-www-form-urlencoded") +
                CopyMangaSigner.authHeaders(clock.now().epochSeconds),
            body = body,
        )
    }

    companion object {
        private val TEXT_HEADERS: Map<String, String> = mapOf("User-Agent" to CopyMangaSigner.USER_AGENT)
        val API_HEADER_NAMES: Set<String> = setOf(
            "user-agent", "accept", "platform", "version", "webp", "referer", "umstring",
            "x-requested-with", "x-auth-timestamp", "tapstring", "x-auth-signature",
        )

        private val COMMON_HEADERS = mapOf(
            "Accept" to "*/*",
            "platform" to CopyMangaSigner.PLATFORM,
            "version" to CopyMangaSigner.CLIENT_VERSION,
            "webp" to CopyMangaSigner.WEBP,
        )
        private val LIST_HEADERS = COMMON_HEADERS + mapOf(
            "User-Agent" to CopyMangaSigner.USER_AGENT,
            "referer" to CopyMangaSigner.REFERER,
            "umstring" to CopyMangaSigner.UMSTRING,
        )
        private val MIRROR_HEADERS = COMMON_HEADERS + mapOf(
            "User-Agent" to CopyMangaSigner.MIRROR_USER_AGENT,
            "X-Requested-With" to CopyMangaSigner.REQUESTED_WITH,
        )
    }
}

internal fun copyMangaSearchPath(query: String, offset: Long, limit: Int): String {
    require(offset >= 0 && limit > 0) { "Invalid CopyManga search pagination." }
    val path = if (query.isBlank()) {
        "/api/v3/comics?free_type=1&ordering=-datetime_updated"
    } else {
        "/api/v3/search/comic?q=${encodeCopyMangaComponent(query)}&q_type="
    }
    return "$path&offset=$offset&limit=$limit&platform=${CopyMangaSigner.PLATFORM}"
}

internal fun copyMangaDetailsPath(mangaId: String): String =
    "/api/v3/comic2/${encodeCopyMangaPath(mangaId)}?platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaChaptersPath(context: CopyMangaChapterContext): String =
    "/api/v3/comic/${encodeCopyMangaPath(context.mangaId)}/group/" +
        "${encodeCopyMangaPath(context.groups[context.groupIndex].pathWord)}/chapters" +
        "?limit=$COPYMANGA_CHAPTER_LIMIT&offset=${context.offset}&platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaPagesPath(mangaId: String, chapterId: String): String =
    "/api/v3/comic/${encodeCopyMangaPath(mangaId)}/chapter/${encodeCopyMangaPath(chapterId)}" +
        "?platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaDetailsUrl(origin: String, mangaId: String): String = origin + copyMangaDetailsPath(mangaId)
internal fun copyMangaPagesUrl(origin: String, mangaId: String, chapterId: String): String = origin + copyMangaPagesPath(mangaId, chapterId)

/**
 * Public work reference carried by a [crow.evilo.model.MediaItem]. It must stay free of
 * query parameters: the host's library snapshot rejects `?` in a reopen reference, and
 * the plugin requests details by media ID rather than by this URL.
 */
internal fun copyMangaPublicUrl(origin: String, mangaId: String): String =
    "$origin/api/v3/comic2/${encodeCopyMangaPath(mangaId)}"

internal fun copyMangaNetworkUrl(origin: String, mirror: Boolean): String =
    origin + COPYMANGA_NETWORK_PATH + if (mirror) "" else "?platform=3"

// --- Light Novel paths (served on LIST_BASE_URLS) ---

internal fun copyMangaNovelSearchPath(query: String, offset: Long, limit: Int): String {
    require(offset >= 0 && limit > 0) { "Invalid CopyManga novel pagination." }
    val path = if (query.isBlank()) {
        "/api/v3/books?free_type=1&ordering=-datetime_updated"
    } else {
        "/api/v3/search/books?q=${encodeCopyMangaComponent(query)}"
    }
    return "$path&offset=$offset&limit=$limit&platform=${CopyMangaSigner.PLATFORM}"
}

internal fun copyMangaNovelDetailsPath(bookId: String): String =
    "/api/v3/book/${encodeCopyMangaPath(bookId)}?platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaNovelVolumesPath(bookId: String): String =
    "/api/v3/book/${encodeCopyMangaPath(bookId)}/volumes?platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaNovelVolumeDetailPath(bookId: String, volumeId: String): String =
    "/api/v3/book/${encodeCopyMangaPath(bookId)}/volume/${encodeCopyMangaPath(volumeId)}?platform=${CopyMangaSigner.PLATFORM}"

internal fun copyMangaNovelPublicUrl(origin: String, bookId: String): String =
    "$origin/api/v3/book/${encodeCopyMangaPath(bookId)}"

internal fun copyMangaNovelVolumeUrl(origin: String, bookId: String, volumeId: String): String =
    origin + copyMangaNovelVolumeDetailPath(bookId, volumeId)

// --- Anime paths (served on CONTENT_BASE_URLS / mapi.*) ---

internal fun copyMangaAnimeSearchPath(query: String, offset: Long, limit: Int): String {
    require(offset >= 0 && limit > 0) { "Invalid CopyManga anime pagination." }
    val path = if (query.isBlank()) {
        "/api/v3/cartoons?free_type=1&ordering=-datetime_updated"
    } else {
        "/api/v3/search/cartoon?free_type=1&q=${encodeCopyMangaComponent(query)}"
    }
    return "$path&offset=$offset&limit=$limit&platform=1"
}

internal fun copyMangaAnimeDetailsPath(cartoonId: String): String =
    "/api/v3/cartoon2/${encodeCopyMangaPath(cartoonId)}?platform=1"

internal fun copyMangaAnimeChaptersPath(cartoonId: String): String =
    "/api/v3/cartoon/${encodeCopyMangaPath(cartoonId)}/chapters2?platform=1"

internal fun copyMangaAnimeVideoPath(cartoonId: String, chapterId: String): String =
    "/api/v3/cartoon/${encodeCopyMangaPath(cartoonId)}/chapter/${encodeCopyMangaPath(chapterId)}?platform=1"

internal fun copyMangaAnimePublicUrl(origin: String, cartoonId: String): String =
    "$origin/api/v3/cartoon2/${encodeCopyMangaPath(cartoonId)}"

internal fun copyMangaAnimeVideoUrl(origin: String, cartoonId: String, chapterId: String): String =
    origin + copyMangaAnimeVideoPath(cartoonId, chapterId)

internal const val COPYMANGA_ANIME_REGISTER_PATH = "/api/v3/register"
internal const val COPYMANGA_ANIME_LOGIN_PATH = "/api/v3/login"

internal fun copyMangaVideoStreamUrl(value: String): String {
    val trimmed = value.trim()
    val url = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    check(url.length <= 4096 && (url.startsWith("https://") || url.startsWith("http://")) &&
        url.none { it <= ' ' || it == '\u007f' || it == '\\' || it == '#' }
    ) { "CopyManga returned an invalid anime stream URL." }
    return url
}

internal fun copyMangaImageUrl(value: String): String {
    val trimmed = value.trim()
    val url = if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    check(url.length <= 4096 && url.startsWith("https://") &&
        url.none { it <= ' ' || it == '\u007f' || it == '\\' || it == '#' }
    ) { "CopyManga images require a valid HTTPS URL." }
    val origin = "https://" + url.removePrefix("https://").substringBefore('/').substringBefore('?')
    check(origin in CopyMangaConfig.MEDIA_BASE_URLS) { "CopyManga returned an unapproved image origin: $origin." }
    check(url.startsWith("$origin/") && url.length > origin.length + 1) { "CopyManga returned an image without a path." }
    return url
}

internal fun encodeCopyMangaPath(value: String): String {
    require(value.isNotBlank() && value.length <= 512 && value != "." && value != ".." &&
        value.none { it < ' ' || it == '\u007f' }
    ) { "CopyManga path segments must be non-empty IDs, without control characters or dot segments." }
    return encodeCopyMangaComponent(value)
}

internal fun encodeCopyMangaComponent(value: String): String = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in value.encodeToByteArray()) {
        val code = byte.toInt() and 0xff
        if (code in 'a'.code..'z'.code || code in 'A'.code..'Z'.code || code in '0'.code..'9'.code ||
            code == '-'.code || code == '_'.code || code == '.'.code || code == '~'.code
        ) {
            append(code.toChar())
        } else {
            append('%')
            append(hex[code ushr 4])
            append(hex[code and 0x0f])
        }
    }
}
