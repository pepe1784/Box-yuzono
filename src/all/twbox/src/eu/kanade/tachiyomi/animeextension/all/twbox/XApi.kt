package eu.kanade.tachiyomi.animeextension.all.twbox

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

private const val X_TAG = "TWbox"

internal const val X_BEARER =
    "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"

private val STATUS_URL_IN_TEXT_REGEX = Regex(
    """(?:x|twitter)\.com/([A-Za-z0-9_]{1,15})/status(?:es)?/(\d{10,25})""",
    RegexOption.IGNORE_CASE,
)

/** One X/Twitter result found by guest discovery (DuckDuckGo video search). */
internal data class DdgVideoRef(
    val id: String,
    val user: String,
    val title: String?,
    val description: String?,
    val thumbnail: String?,
)

/**
 * Parses DuckDuckGo's `v.js` video JSON and keeps only results whose content URL is an X status.
 * The body is JSON (no HTML parsing needed); it may start with a UTF-8 BOM.
 */
internal fun parseDdgVideoResults(body: String): List<DdgVideoRef> = runCatching {
    val cleaned = body.trimStart('\uFEFF').trim()
    if (cleaned.isEmpty()) return@runCatching emptyList()
    val root = fxJson.parseToJsonElement(cleaned).jsonObject
    root.arrayOrNull("results").orEmpty().mapNotNull { element ->
        val obj = element as? JsonObject ?: return@mapNotNull null
        val content = obj.stringOrNull("content") ?: obj.stringOrNull("url") ?: return@mapNotNull null
        val match = STATUS_URL_IN_TEXT_REGEX.find(content) ?: return@mapNotNull null
        val images = obj.objectOrNull("images")
        DdgVideoRef(
            id = match.groupValues[2],
            user = match.groupValues[1],
            title = obj.stringOrNull("title"),
            description = obj.stringOrNull("description"),
            thumbnail = images?.stringOrNull("medium")
                ?: images?.stringOrNull("large")
                ?: images?.stringOrNull("small"),
        )
    }.distinctBy { it.id }
}.onFailure {
    Log.w(X_TAG, "DDG JSON: ${it.message}")
}.getOrDefault(emptyList())

private val YAHOO_RESULT_MARK_REGEX = Regex("""id="resitem-\d+"""")
private val YAHOO_ENCODED_URL_REGEX = Regex(
    """RU=(https?%3a%2f%2f(?:x|twitter)\.com(?:%2f|/)[^/&"']+(?:%2f|/)status(?:es)?(?:%2f|/)\d+)""",
    RegexOption.IGNORE_CASE,
)
private val YAHOO_IMAGE_TAG_REGEX = Regex("""<img[^>]*class="[^"]*tile-image[^"]*"[^>]*>""", RegexOption.IGNORE_CASE)
private val YAHOO_TITLE_ATTR_REGEX = Regex("""\btitle="([^"]*)"""", RegexOption.IGNORE_CASE)
private val YAHOO_DESCRIPTION_REGEX = Regex(
    """<p[^>]*class="[^"]*tile-description[^"]*"[^>]*>([\s\S]*?)</p>""",
    RegexOption.IGNORE_CASE,
)
private val HTML_TAG_REGEX = Regex("<[^>]+>")
private val HTML_SPACES_REGEX = Regex("""\s+""")
private val NUMERIC_ENTITY_REGEX = Regex("""&#(?:[xX]([0-9a-fA-F]+)|(\d+));""")
private const val YAHOO_RESULT_BLOCK_MAX = 16_000

/**
 * Yahoo's video search returns server-rendered result cards (`li#resitem-N`) with the X URL
 * wrapped in a `RU=` redirect plus a title/description we can use to pre-filter candidates before
 * spending FxTwitter requests on them.
 */
internal fun parseYahooVideoResults(html: String): List<DdgVideoRef> {
    if (html.isEmpty()) return emptyList()
    val starts = YAHOO_RESULT_MARK_REGEX.findAll(html).map { it.range.first }.toList()
    if (starts.isEmpty()) {
        return parseXStatusIdsFromHtml(html).map { DdgVideoRef(it, "", null, null, null) }
    }
    val out = LinkedHashMap<String, DdgVideoRef>()
    for (index in starts.indices) {
        val start = starts[index]
        val end = if (index + 1 < starts.size) {
            starts[index + 1]
        } else {
            minOf(html.length, start + YAHOO_RESULT_BLOCK_MAX)
        }
        val block = html.substring(start, end)
        val match = YAHOO_ENCODED_URL_REGEX.find(block)
            ?.groupValues?.get(1)
            ?.replace("%3a", ":", ignoreCase = true)
            ?.replace("%2f", "/", ignoreCase = true)
            ?.let { STATUS_URL_IN_TEXT_REGEX.find(it) }
            ?: STATUS_URL_IN_TEXT_REGEX.find(block)
            ?: continue
        val id = match.groupValues[2]
        if (out.containsKey(id)) continue
        val imageTag = YAHOO_IMAGE_TAG_REGEX.find(block)?.value
        val title = imageTag
            ?.let { YAHOO_TITLE_ATTR_REGEX.find(it)?.groupValues?.get(1) }
            ?.let(::decodeHtmlEntities)
            ?.let(::plainHtmlText)
            ?.takeIf { it.isNotEmpty() }
        val description = YAHOO_DESCRIPTION_REGEX.find(block)
            ?.groupValues?.get(1)
            ?.let(::decodeHtmlEntities)
            ?.let(::plainHtmlText)
            ?.takeIf { it.isNotEmpty() }
        out[id] = DdgVideoRef(
            id = id,
            user = match.groupValues[1],
            title = title,
            description = description,
            thumbnail = null,
        )
    }
    return out.values.toList()
}

private fun decodeHtmlEntities(raw: String): String {
    var s = raw
        .replace("&quot;", "\"")
        .replace("&#34;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
    if (s.contains("&#")) {
        s = NUMERIC_ENTITY_REGEX.replace(s) { match ->
            val hex = match.groupValues[1]
            val dec = match.groupValues[2]
            val code = if (hex.isNotEmpty()) hex.toIntOrNull(16) else dec.toIntOrNull(10)
            if (code != null && code > 0) String(Character.toChars(code)) else match.value
        }
    }
    return s
}

private fun plainHtmlText(raw: String): String = raw.replace(HTML_TAG_REGEX, " ").replace(HTML_SPACES_REGEX, " ").trim()

/**
 * Extracts X status references (ID + author handle) from Discovery HTML (Bing video results, etc.).
 * Bing escapes links inside `mmeta`/JSON blobs and sometimes percent-encodes the slashes, so
 * normalise before matching. The author handle is used to pull the account's media timeline from
 * FxTwitter when the individual status endpoint tombstones adult posts.
 */
internal fun parseXStatusRefsFromHtml(html: String): List<DdgVideoRef> {
    if (html.isEmpty()) return emptyList()
    val norm = html
        .replace("&quot;", "\"")
        .replace("&amp;", "&")
        .replace("\\u002f", "/", ignoreCase = true)
        .replace("\\/", "/")
        .replace("%2f", "/", ignoreCase = true)
        .replace("%3a", ":", ignoreCase = true)
    val out = LinkedHashMap<String, DdgVideoRef>()
    for (match in STATUS_URL_IN_TEXT_REGEX.findAll(norm)) {
        val id = match.groupValues[2]
        if (!out.containsKey(id)) {
            out[id] = DdgVideoRef(
                id = id,
                user = match.groupValues[1],
                title = null,
                description = null,
                thumbnail = null,
            )
        }
    }
    return out.values.toList()
}

internal fun parseXStatusIdsFromHtml(html: String): List<String> = parseXStatusRefsFromHtml(html).map { it.id }

internal fun parseTrendsPlace(body: String): List<String> = runCatching {
    val root = fxJson.parseToJsonElement(body) as? JsonArray ?: return@runCatching emptyList()
    val first = root.firstOrNull() as? JsonObject ?: return@runCatching emptyList()
    first.arrayOrNull("trends").orEmpty().mapNotNull { trend ->
        (trend as? JsonObject)?.stringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
    }
}.getOrDefault(emptyList())

internal fun parseFxTrends(body: String): List<String> = runCatching {
    val root = fxJson.parseToJsonElement(body).jsonObject
    root.arrayOrNull("trends").orEmpty().mapNotNull { trend ->
        (trend as? JsonObject)?.stringOrNull("name")?.trim()?.takeIf { it.isNotEmpty() }
    }
}.getOrDefault(emptyList())

internal fun JsonObject.stringOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.longOrNull(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.booleanOrNull(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.objectOrNull(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arrayOrNull(key: String): List<kotlinx.serialization.json.JsonElement>? = (this[key] as? JsonArray)?.toList()
