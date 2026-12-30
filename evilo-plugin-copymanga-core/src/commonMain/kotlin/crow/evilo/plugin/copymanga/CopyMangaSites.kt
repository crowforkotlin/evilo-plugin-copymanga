package crow.evilo.plugin.copymanga

import crow.evilo.plugin.api.EviloHostService
import crow.evilo.plugin.api.HostDescriptor
import crow.evilo.plugin.api.PluginJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock

/** The host may answer a failed exchange with `statusCode == 0` instead of aborting it. */
internal const val COPYMANGA_TRANSPORT_FAILURE_CAPABILITY = "http.transport-failure.v1"

/** Host-owned key-value storage used to carry the mirror list across sessions. */
internal const val COPYMANGA_STORAGE_CAPABILITY = "storage.kv.v1"

/** No response was received; the body and headers are empty. */
internal const val COPYMANGA_TRANSPORT_FAILURE_STATUS = 0

internal const val COPYMANGA_NETWORK_PATH = "/api/v3/system/network2"

private const val CONTENT_SITES_KEY = "copymanga.sites.v1"
private const val LIST_SITES_KEY = "$CONTENT_SITES_KEY.list"
private const val REFRESH_SECONDS = 24 * 60 * 60L
private const val ANIME_TOKEN_KEY = "copymanga.anime.guest_token.v1"
private const val SITES_VALUE_LIMIT = 16 * 1024
private const val MAX_SITES = 16

/** `https://host` for a valid provider origin, else null. Accepts bare hosts and full URLs. */
internal fun copyMangaValidOrigin(value: String): String? {
    val host = value.trim().lowercase()
        .removePrefix("https://")
        .removePrefix("http://")
        .substringBefore('/')
        .substringBefore('?')
        .substringBefore('#')
    if (host.length !in 3..253 || copyMangaHostPattern.matches(host).not()) return null
    if (host.substringAfterLast('.').length < 2) return null
    // Host names only: an address literal is not a provider mirror.
    if (host.all { it.isDigit() || it == '.' }) return null
    return "https://$host"
}

private val copyMangaHostPattern = Regex(
    "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+",
)

/** An independent route table per API family. Discovery ranks reviewed origins; it cannot grant new ones. */
internal class CopyMangaSites(
    private val host: () -> EviloHostService?,
    private val clock: Clock,
    private val mirror: Boolean,
    config: CopyMangaConfig,
) {
    private val key = if (mirror) CONTENT_SITES_KEY else LIST_SITES_KEY
    private val allowed = if (mirror) CopyMangaConfig.CONTENT_BASE_URLS else CopyMangaConfig.LIST_BASE_URLS
    private val defaultOrigin = if (mirror) config.contentBaseUrl else config.listBaseUrl
    private val builtIn = (listOf(defaultOrigin) + allowed).distinct()

    @Serializable
    internal data class Snapshot(
        val hosts: List<String> = emptyList(),
        val good: String? = null,
        val fetchedAt: Long = 0,
    )

    private val capabilities: Set<String> by lazy { readCapabilities() }
    private var cached: Snapshot? = null
    private var loaded = false

    private var refreshAttempt: Long? = null
    private val enabled get() = COPYMANGA_TRANSPORT_FAILURE_CAPABILITY in capabilities

    private fun reviewed(value: String): String? = copyMangaValidOrigin(value)?.takeIf { it in allowed }

    fun origin(carried: String? = null): String = carried?.let(::reviewed) ?: availableHosts().first()

    fun availableHosts(): List<String> {
        val current = snapshot() ?: return builtIn
        return (listOfNotNull(current.good) + current.hosts + builtIn).distinct()
    }

    /** Only refresh on a failed request. Never put discovery on the path to a healthy first page. */
    fun beginRefresh(): Boolean {
        if (!enabled) return false
        val now = clock.now().epochSeconds
        val latest = refreshAttempt ?: snapshot()?.fetchedAt ?: 0L
        if (latest > 0 && now - latest in 0L until REFRESH_SECONDS) return false
        refreshAttempt = now
        return true
    }

    /** Parses `results.api`, flattening its host groups. Null means the payload is unusable. */
    fun parse(body: String): List<String>? {
        val routes = try {
            val root = CopyMangaJson.parseToJsonElement(body.removePrefix("\uFEFF")) as? JsonObject ?: return null
            if ((root["code"] as? JsonPrimitive)?.contentOrNull?.trim() != "200") return null
            val results = root["results"]?.let(CopyMangaJson::unpack) as? JsonObject ?: return null
            results["api"]?.let(CopyMangaJson::unpack) as? JsonArray ?: return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val hosts = routes.asSequence().flatMap { group ->
            if (group is JsonArray) group.asSequence() else sequenceOf(group)
        }.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let(::reviewed) }
            .distinct().take(MAX_SITES).toList()
        return hosts.takeIf { it.isNotEmpty() }
    }

    fun record(hosts: List<String>) {
        val valid = hosts.mapNotNull(::reviewed).distinct().take(MAX_SITES)
        if (valid.isEmpty()) return
        write(Snapshot(valid, snapshot()?.good?.takeIf { it in valid }, clock.now().epochSeconds))
    }

    /** A parsed business response, not just a successful discovery request, pins the route. */
    fun markGood(origin: String) {
        if (!enabled || origin !in allowed) return
        val current = snapshot() ?: Snapshot()
        if (current.good != origin) write(current.copy(good = origin))
    }

    fun markDead(origin: String) {
        val current = snapshot() ?: return
        if (origin == current.good || origin in current.hosts) {
            write(current.copy(hosts = current.hosts - origin, good = current.good?.takeUnless { it == origin }))
        }
    }

    private var cachedAnimeToken: String? = null
    private var loadedAnimeToken = false

    fun animeToken(): String? {
        if (!loadedAnimeToken) {
            loadedAnimeToken = true
            cachedAnimeToken = if (COPYMANGA_STORAGE_CAPABILITY in capabilities) {
                runCatching { service()?.readValue(ANIME_TOKEN_KEY) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            } else null
        }
        return cachedAnimeToken
    }

    fun saveAnimeToken(token: String?) {
        val cleaned = token?.trim()?.takeIf { it.isNotEmpty() }
        cachedAnimeToken = cleaned
        loadedAnimeToken = true
        if (COPYMANGA_STORAGE_CAPABILITY !in capabilities) return
        runCatching { service()?.writeValue(ANIME_TOKEN_KEY, cleaned.orEmpty()) }
    }

    private fun snapshot(): Snapshot? {
        if (!loaded) {
            loaded = true
            cached = read()
        }
        return cached
    }

    private fun service(): EviloHostService? = runCatching { host() }.getOrNull()

    private fun readCapabilities(): Set<String> {
        val raw = runCatching { service()?.describeHost() }.getOrNull() ?: return emptySet()
        return runCatching { PluginJson.decodeFromString<HostDescriptor>(raw).capabilities }.getOrDefault(emptySet())
    }

    private fun read(): Snapshot? {
        if (!enabled || COPYMANGA_STORAGE_CAPABILITY !in capabilities) return null
        val value = runCatching { service()?.readValue(key) }.getOrNull()?.takeIf { it.length <= SITES_VALUE_LIMIT } ?: return null
        val stored = runCatching { CopyMangaJson.decodeFromString<Snapshot>(value) }.getOrNull() ?: return null
        val hosts = stored.hosts.mapNotNull(::reviewed).distinct().take(MAX_SITES)
        return Snapshot(hosts, stored.good?.let(::reviewed), stored.fetchedAt.coerceAtLeast(0))
    }

    private fun write(snapshot: Snapshot) {
        cached = snapshot
        if (COPYMANGA_STORAGE_CAPABILITY !in capabilities) return
        val value = CopyMangaJson.encodeToString(Snapshot.serializer(), snapshot)
        if (value.length > SITES_VALUE_LIMIT) return
        runCatching { service()?.writeValue(key, value) }
    }
}
