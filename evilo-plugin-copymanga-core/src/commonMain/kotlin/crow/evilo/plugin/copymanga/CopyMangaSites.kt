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

private const val SITES_KEY = "copymanga.sites.v1"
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

/**
 * Provider-published detail mirrors.
 *
 * `GET /api/v3/system/network2` returns the provider's current `mapi.*` route groups in
 * `results.api`. The groups are ordered by infrastructure batch, not by liveness, so a
 * retired family can stay in the payload. This cache keeps every advertised candidate
 * plus the last origin that answered, and the operation rotates through that list when
 * an exchange fails.
 */
internal class CopyMangaSites(
    private val host: () -> EviloHostService?,
    private val clock: Clock,
    private val builtIn: List<String> = CopyMangaConfig.CONTENT_BASE_URLS.toList(),
) {
    @Serializable
    internal data class Snapshot(
        val hosts: List<String> = emptyList(),
        val good: String? = null,
        val fetchedAt: Long = 0,
    )

    private val capabilities: Set<String> by lazy { readCapabilities() }
    private var cached: Snapshot? = null
    private var loaded = false

    /** One discovery exchange per plugin session; the first operation is the page entry. */
    private var refreshed = false

    fun supportsTransportFailure(): Boolean = COPYMANGA_TRANSPORT_FAILURE_CAPABILITY in capabilities

    /** The host that last answered, else the first advertised or compiled host. */
    fun contentOrigin(): String =
        snapshot()?.good?.let(::copyMangaValidOrigin)
            ?: snapshot()?.hosts?.firstOrNull()?.let(::copyMangaValidOrigin)
            ?: builtIn.first()

    /** Origins worth trying for content requests: advertised first, compiled seeds next. */
    fun availableHosts(): List<String> =
        (snapshot()?.hosts.orEmpty() + builtIn).mapNotNull(::copyMangaValidOrigin).distinct()

    fun knownOrigin(value: String): String? = copyMangaValidOrigin(value)

    /** The bootstrap for this session's discovery exchange, or null when none is due. */
    fun beginRefresh(): String? {
        if (!supportsTransportFailure() || refreshed) return null
        refreshed = true
        return bootstraps().firstOrNull()
    }

    fun nextBootstrap(attempted: List<String>): String? =
        bootstraps().firstOrNull { it !in attempted }

    private fun bootstraps(): List<String> =
        (listOfNotNull(snapshot()?.good?.let(::copyMangaValidOrigin)) + builtIn)
            .mapNotNull(::copyMangaValidOrigin).distinct()

    /** Parses `results.api`, flattening its host groups. Null means the payload is unusable. */
    fun parse(body: String): List<String>? {
        val root = runCatching { CopyMangaJson.parseToJsonElement(body.removePrefix("﻿")) }
            .getOrNull() as? JsonObject ?: return null
        if ((root["code"] as? JsonPrimitive)?.contentOrNull?.trim() != "200") return null
        // Some routes JSON-encode `results` inside a string; unwrap it before reading `api`.
        val results = root["results"]?.let(CopyMangaJson::unpack) as? JsonObject ?: return null
        val groups = results["api"]?.let(CopyMangaJson::unpack) as? JsonArray ?: return null
        val hosts = groups.flatMap { group ->
            (group as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
        }.mapNotNull(::copyMangaValidOrigin).distinct().take(MAX_SITES)
        return hosts.takeIf { it.isNotEmpty() }
    }

    /** Replaces the advertised list; keeps the previous working host when still advertised. */
    fun record(hosts: List<String>) {
        if (hosts.isEmpty()) return
        val previous = snapshot()
        // Prefer what already answered, then a compiled seed: the provider payload can
        // list a retired batch before the live one, so its order alone is no signal.
        val good = previous?.good?.takeIf { it in hosts }
            ?: builtIn.firstOrNull { it in hosts }
            ?: previous?.hosts?.firstOrNull { it in hosts }
            ?: hosts.first()
        val next = Snapshot(hosts, good, clock.now().epochSeconds)
        cached = next
        write(next)
    }

    /** Remembers the origin that just answered, so the next operation starts there. */
    fun markGood(origin: String) {
        val valid = copyMangaValidOrigin(origin) ?: return
        val current = snapshot() ?: Snapshot()
        if (current.good == valid) return
        val next = current.copy(good = valid)
        cached = next
        write(next)
    }

    /** Drops an advertised origin that did not answer, so later sessions stop trying it. */
    fun markDead(origin: String) {
        val valid = copyMangaValidOrigin(origin) ?: return
        val current = snapshot() ?: return
        if (valid !in current.hosts) return
        val hosts = current.hosts - valid
        val next = current.copy(hosts = hosts,
            good = current.good?.takeIf { it != valid } ?: hosts.firstOrNull())
        cached = next
        write(next)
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
        return cached?.takeIf { it.hosts.isNotEmpty() || it.good != null }
    }

    private fun service(): EviloHostService? = runCatching { host() }.getOrNull()

    private fun readCapabilities(): Set<String> {
        val raw = runCatching { service()?.describeHost() }.getOrNull() ?: return emptySet()
        return runCatching { PluginJson.decodeFromString<HostDescriptor>(raw).capabilities }.getOrDefault(emptySet())
    }

    private fun read(): Snapshot? {
        if (COPYMANGA_STORAGE_CAPABILITY !in capabilities) return null
        val value = runCatching { service()?.readValue(SITES_KEY) }.getOrNull()?.takeIf { it.length <= SITES_VALUE_LIMIT } ?: return null
        val stored = runCatching { CopyMangaJson.decodeFromString<Snapshot>(value) }.getOrNull() ?: return null
        val hosts = stored.hosts.mapNotNull(::copyMangaValidOrigin).distinct().take(MAX_SITES)
        val good = stored.good?.let(::copyMangaValidOrigin)?.takeIf { it in hosts }
        if (hosts.isEmpty() && good == null) return null
        return Snapshot(hosts, good, stored.fetchedAt.coerceAtLeast(0))
    }

    private fun write(snapshot: Snapshot) {
        if (COPYMANGA_STORAGE_CAPABILITY !in capabilities) return
        val hosts = snapshot.hosts.mapNotNull(::copyMangaValidOrigin).distinct().take(MAX_SITES)
        val good = snapshot.good?.let(::copyMangaValidOrigin)
        if (hosts.isEmpty() && good == null) return
        val value = CopyMangaJson.encodeToString(Snapshot.serializer(), Snapshot(hosts, good, snapshot.fetchedAt))
        if (value.length > SITES_VALUE_LIMIT) return
        runCatching { service()?.writeValue(SITES_KEY, value) }
    }
}
