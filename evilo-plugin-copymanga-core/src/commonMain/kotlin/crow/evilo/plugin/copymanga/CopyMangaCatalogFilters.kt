package crow.evilo.plugin.copymanga

import crow.evilo.model.MediaKind
import crow.evilo.model.isMediaMetadataText
import crow.evilo.plugin.api.PluginFilterOption
import crow.evilo.plugin.api.PluginFilterOptionQuery
import crow.evilo.plugin.api.PluginFilterOptions
import crow.evilo.plugin.api.PluginFilterValue
import crow.evilo.plugin.api.PluginLabel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

internal val catalogTagFields = setOf("region", "theme", "status")
private val portableId = Regex("[a-z][a-z0-9_.-]{0,63}")
private val unfilteredLabels = setOf("全部", "不限", "all")
private const val MAX_CATALOG_OPTIONS = 64

internal fun copyMangaTagsPath(kind: MediaKind): String {
    val resource = when (kind) {
        MediaKind.MANGA -> "comic"
        MediaKind.NOVEL -> "book"
        MediaKind.ANIME -> "cartoon"
        else -> error("Unsupported CopyManga catalog.")
    }
    return "/api/v3/h5/filter/$resource/tags?type=1&platform=${CopyMangaSigner.PLATFORM}"
}

/** Only use values advertised by the tags API. A work's status text isn't a query option. */
internal class CopyMangaCatalogChoices(kind: MediaKind, results: JsonElement, val fetchedAt: Long) {
    private data class Tag(val id: String, val name: String, val value: String)

    private val fields = buildMap {
        val groups = results as? JsonObject
        if (kind == MediaKind.MANGA) put("region", tags(groups?.get("top")))
        put("theme", tags(groups?.get("theme") ?: (results as? JsonArray)))
        put("status", tags(groups?.get("status"), allowValue = true))
    }

    private fun tags(raw: JsonElement?, allowValue: Boolean = false): List<Tag> {
        val list = when {
            raw is JsonArray -> raw
            raw is JsonPrimitive && raw.isString && raw.content.trimStart().startsWith('[') ->
                CopyMangaJson.unpack(raw) as? JsonArray ?: return emptyList()
            else -> return emptyList()
        }
        return list.asSequence().mapNotNull { element ->
            val tag = element as? JsonObject ?: return@mapNotNull null
            fun text(key: String) = (tag[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            val name = text("name") ?: return@mapNotNull null
            val value = text("path_word") ?: text("value")?.takeIf { allowValue } ?: return@mapNotNull null
            if (!isMediaMetadataText(name, 64) || !isMediaMetadataText(value, 64) ||
                name.lowercase() in unfilteredLabels) return@mapNotNull null
            // SDK IDs are lowercase and start with a letter. Keep numeric and non-ASCII
            // provider values distinct without sending their display names as parameters.
            val id = if (portableId.matches(value) && !value.startsWith("v-")) value else {
                val bytes = value.encodeToByteArray()
                if (bytes.size > 31) return@mapNotNull null
                "v-" + bytes.toHexString()
            }
            Tag(id, name, value)
        }.distinctBy { it.id }.take(1024).toList()
    }

    fun options(query: PluginFilterOptionQuery, selected: List<String>): PluginFilterOptions {
        val tags = fields[query.fieldId].orEmpty()
        val term = query.term.trim()
        val chosen = tags.filter { it.id in selected }
        var remaining = MAX_CATALOG_OPTIONS - chosen.size
        val options = tags.mapNotNull { tag ->
            if (tag.id !in selected) {
                if (remaining == 0 || !tag.name.contains(term, ignoreCase = true) &&
                    !tag.value.contains(term, ignoreCase = true)) return@mapNotNull null
                remaining--
            }
            PluginFilterOption(tag.id, PluginLabel(tag.name))
        }
        return PluginFilterOptions(query.fieldId, options, selected.toSet() - chosen.map { it.id })
    }

    fun selections(filters: Map<String, PluginFilterValue>): Map<String, String> = buildMap {
        for (field in catalogTagFields) {
            val id = filters[field]?.choiceIds?.singleOrNull() ?: continue
            val option = requireNotNull(fields[field]?.firstOrNull { it.id == id }) {
                "This catalog option is no longer available. Reset filters and try again."
            }
            put(field, option.value)
        }
    }
}

internal fun copyMangaCatalogParameters(kind: MediaKind, filters: Map<String, PluginFilterValue>,
    selections: Map<String, String>): String = buildString {
    append("ordering=")
    if (filters["direction"]?.choiceIds?.singleOrNull() != "asc") append('-')
    append(if (filters["sort"]?.choiceIds?.singleOrNull() == "popular") "popular" else "datetime_updated")
    if (kind == MediaKind.MANGA) selections["region"]?.let { append("&top=${encodeCopyMangaComponent(it)}") }
    selections["theme"]?.let { append("&theme=${encodeCopyMangaComponent(it)}") }
    selections["status"]?.let { append("&status=${encodeCopyMangaComponent(it)}") }
}
