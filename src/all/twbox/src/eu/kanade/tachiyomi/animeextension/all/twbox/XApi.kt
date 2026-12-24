package eu.kanade.tachiyomi.animeextension.all.twbox

import android.util.Log
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

private const val X_TAG = "TWbox"

internal const val X_BEARER =
    "Bearer AAAAAAAAAAAAAAAAAAAAANRILgAAAAAAnNwIzUejRCOuH5E6I8xnZz4puTs%3D1Zv7ttfk8LF81IUq16cHjhLTvJu4FA33AGWWjCpTnA"
internal const val X_GRAPHQL_BASE = "https://api.x.com/graphql"

// New x-web Relay operations (api.x.com/graphql/<id>/<name>), read from the live x-web bundle.
internal const val X_SEARCH_OP_ID = "b-1UNrJdZPl5U-Z7L1lUdw"
internal const val X_SEARCH_OP_NAME = "SearchByRawQuery"

// providedVariables required by SearchByRawQuery (feature switches from the web client).
private val X_SEARCH_PROVIDED_VARS = listOf(
    "__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider" to true,
    "__relay_internal__pv__xclientsfeaturestweetcomponentssupplementaryframeenabledrelayprovider" to true,
    "__relay_internal__pv__replydownvoteenabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestweetcomponentspostctapostctafetchenabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestweetcomponentsgrokanalyzepostrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestranslationgroktranslatedpostenabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestranslationnoteautotranslationenabledrelayprovider" to false,
    "__relay_internal__pv__brandpartnerlabelenabledrelayprovider" to false,
    "__relay_internal__pv__brandpartnerreviewenabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestweetcomponentsmediavideochaptersfetchenabledrelayprovider" to false,
    "__relay_internal__pv__brandpartnertaggingenabledrelayprovider" to false,
    "__relay_internal__pv__composerv2enabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestweetliveeventpostcontextliveeventpostcontextenabledrelayprovider" to false,
    "__relay_internal__pv__xclientsfeaturestweetsportspostcontextenabledrelayprovider" to false,
    "__relay_internal__pv__timelineuserbioautotranslationrelayprovider" to false,
)

internal data class XSession(val authToken: String, val ct0: String)

internal data class XSearchResult(val statuses: List<FxStatus>, val nextCursor: String?)

internal fun parseCookieString(raw: String): Map<String, String> {
    val out = linkedMapOf<String, String>()
    raw.split(';', '\n').forEach { part ->
        val piece = part.trim()
        if (piece.isEmpty()) return@forEach
        val eq = piece.indexOf('=')
        if (eq <= 0) return@forEach
        val name = piece.substring(0, eq).trim()
        val value = piece.substring(eq + 1).trim().trim('"')
        if (name.isNotEmpty() && value.isNotEmpty()) out[name] = value
    }
    return out
}

internal fun buildXSearchVariables(rawQuery: String, product: String, cursor: String?, isLoggedIn: Boolean = true): String {
    val variables = buildJsonObject {
        put("rawQuery", rawQuery)
        put("product", product)
        put("querySource", "typed_query")
        put("count", 20)
        if (cursor.isNullOrEmpty()) put("cursor", JsonNull) else put("cursor", cursor)
        put("withMediaGridTweet", product == "Media")
        X_SEARCH_PROVIDED_VARS.forEach { (key, defaultValue) ->
            put(key, if (key.endsWith("appviewerisloggedinrelayprovider")) isLoggedIn else defaultValue)
        }
    }
    return variables.toString()
}

internal fun buildXSearchUrl(variablesJson: String): HttpUrl =
    "$X_GRAPHQL_BASE/$X_SEARCH_OP_ID/$X_SEARCH_OP_NAME".toHttpUrl().newBuilder()
        .addQueryParameter("variables", variablesJson)
        .build()

internal fun parseSearchXResponse(body: String): XSearchResult? = runCatching {
    val root = fxJson.parseToJsonElement(body).jsonObject
    val errors = root["errors"] as? JsonArray
    if (errors != null && errors.isNotEmpty()) {
        Log.w(X_TAG, "SearchByRawQuery errors: ${errors.toString().take(240)}")
        return@runCatching null
    }
    val data = root.objectOrNull("data") ?: return@runCatching null
    val timeline = data.objectOrNull("search_by_raw_query")
        ?.objectOrNull("search_timeline")
        ?.objectOrNull("timeline")
        ?: return@runCatching null
    extractTimeline(timeline)
}.onFailure {
    Log.w(X_TAG, "SearchByRawQuery JSON: ${it.message}")
}.getOrNull()

private fun extractTimeline(timeline: JsonObject): XSearchResult {
    val statuses = LinkedHashMap<String, FxStatus>()
    var bottomCursor: String? = null

    fun addResult(result: JsonElement?) {
        val status = tweetResultToStatus(result) ?: return
        statuses.putIfAbsent(status.id, status)
    }

    fun visitContent(content: JsonObject?) {
        if (content == null) return
        val cursorType = content.stringOrNull("cursorType")
        if (cursorType == "Bottom") {
            content.stringOrNull("value")?.takeIf { it.isNotEmpty() }?.let { bottomCursor = it }
        }
        content.objectOrNull("itemContent")?.let { itemContent ->
            addResult(itemContent.objectOrNull("tweet_results")?.get("result"))
            addResult(itemContent.objectOrNull("tweetResult")?.get("result"))
            addResult(itemContent.objectOrNull("tweet_results"))
            itemContent.objectOrNull("tweet")?.let { addResult(it) }
        }
        content.arrayOrNull("items")?.forEach { itemElement ->
            val item = itemElement as? JsonObject ?: return@forEach
            val inner = item.objectOrNull("item") ?: item
            visitContent(inner.objectOrNull("itemContent") ?: inner)
        }
        // Some module items wrap itemContent one level deeper.
        content.objectOrNull("item")?.let { inner ->
            visitContent(inner.objectOrNull("itemContent") ?: inner)
        }
    }

    timeline.arrayOrNull("instructions")?.forEach { instructionElement ->
        val instruction = instructionElement as? JsonObject ?: return@forEach
        instruction.arrayOrNull("entries")?.forEach { entryElement ->
            val entry = entryElement as? JsonObject ?: return@forEach
            visitContent(entry.objectOrNull("content"))
        }
        instruction.arrayOrNull("moduleItems")?.forEach { moduleElement ->
            val module = moduleElement as? JsonObject ?: return@forEach
            val item = module.objectOrNull("item") ?: module
            visitContent(item.objectOrNull("itemContent") ?: item)
        }
        instruction.objectOrNull("entry")?.let { visitContent(it.objectOrNull("content")) }
        instruction.objectOrNull("content")?.let { visitContent(it) }
    }

    if (statuses.isEmpty()) {
        val found = mutableListOf<JsonElement>()
        collectTweetResults(timeline, found)
        found.forEach { addResult(it) }
    }
    if (bottomCursor == null) bottomCursor = findBottomCursor(timeline)
    return XSearchResult(statuses.values.toList(), bottomCursor)
}

private fun collectTweetResults(element: JsonElement, out: MutableList<JsonElement>) {
    when (element) {
        is JsonObject -> {
            element.keys.forEach { key ->
                if (key == "quoted_status_result" || key == "retweeted_status_result" || key == "promotedMetadata") return@forEach
                val value = element[key] ?: return@forEach
                if (key == "tweet_results") {
                    val result = (value as? JsonObject)?.get("result")
                    if (result != null) out += result
                } else {
                    collectTweetResults(value, out)
                }
            }
        }
        is JsonArray -> element.forEach { collectTweetResults(it, out) }
        else -> Unit
    }
}

private fun findBottomCursor(element: JsonElement): String? {
    return when (element) {
        is JsonObject -> {
            if (element.stringOrNull("cursorType") == "Bottom") {
                element.stringOrNull("value")?.takeIf { it.isNotEmpty() }
            } else {
                element.values.firstNotNullOfOrNull { findBottomCursor(it) }
            }
        }
        is JsonArray -> element.firstNotNullOfOrNull { findBottomCursor(it) }
        else -> null
    }
}

private fun tweetResultToStatus(result: JsonElement?): FxStatus? {
    val tweet = unwrapTweet(result) ?: return null
    val legacy = tweet.objectOrNull("legacy") ?: return null

    // Unwrap retweets to the original post so titles/media belong to its author.
    legacy.objectOrNull("retweeted_status_result")?.let { retweet ->
        tweetResultToStatus(retweet.objectOrNull("result") ?: retweet)?.let { return it }
    }

    val id = tweet.stringOrNull("rest_id") ?: legacy.stringOrNull("id_str") ?: return null
    val author = extractAuthor(tweet)
    val media = extractMedia(tweet, id) ?: return null
    val noteText = tweet.objectOrNull("note_tweet")
        ?.objectOrNull("note_tweet_results")
        ?.objectOrNull("result")
        ?.stringOrNull("text")
    val text = noteText ?: legacy.stringOrNull("full_text") ?: legacy.stringOrNull("text") ?: ""
    val createdAt = legacy.stringOrNull("created_at")
    val createdTs = parseTwitterTimestamp(createdAt)
    val views = tweet.objectOrNull("views")?.let { view ->
        view.stringOrNull("count")?.toLongOrNull() ?: view.longOrNull("count")
    }
    val sensitive = legacy.booleanOrNull("possibly_sensitive")
        ?: tweet.booleanOrNull("possibly_sensitive")
        ?: false
    val handle = author?.screen_name?.takeIf { it.isNotBlank() } ?: "i"
    return FxStatus(
        id = id,
        url = "https://x.com/$handle/status/$id",
        text = text,
        author = author,
        replies = legacy.longOrNull("reply_count"),
        reposts = legacy.longOrNull("retweet_count"),
        likes = legacy.longOrNull("favorite_count"),
        bookmarks = legacy.longOrNull("bookmark_count"),
        quotes = legacy.longOrNull("quote_count"),
        views = views,
        created_at = createdAt,
        created_timestamp = createdTs,
        possibly_sensitive = sensitive,
        lang = legacy.stringOrNull("lang"),
        media = media,
    )
}

private fun unwrapTweet(element: JsonElement?): JsonObject? {
    val obj = element as? JsonObject ?: return null
    val nested = obj.objectOrNull("tweet")
    if (nested != null && obj.objectOrNull("legacy") == null) return unwrapTweet(nested)
    if (obj.objectOrNull("legacy") != null) return obj
    obj.objectOrNull("result")?.let { return unwrapTweet(it) }
    return null
}

private fun extractAuthor(tweet: JsonObject): FxAuthor? {
    val core = tweet.objectOrNull("core")
    val candidates = mutableListOf<JsonObject>()
    core?.objectOrNull("user_results")?.objectOrNull("result")?.let { result ->
        unwrapUser(result)?.let { candidates += it }
    }
    tweet.objectOrNull("author")?.let { candidates += it }
    tweet.objectOrNull("user")?.let { candidates += it }
    tweet.objectOrNull("legacy")?.objectOrNull("user")?.let { candidates += it }
    core?.let { candidates += it }

    for (candidate in candidates) {
        val legacy = candidate.objectOrNull("legacy")
        val screenName = legacy?.stringOrNull("screen_name")
            ?: candidate.stringOrNull("screen_name")
            ?: candidate.objectOrNull("core")?.stringOrNull("screen_name")
            ?: candidate.stringOrNull("username")
        val name = legacy?.stringOrNull("name")
            ?: candidate.stringOrNull("name")
            ?: candidate.objectOrNull("core")?.stringOrNull("name")
            ?: screenName
        if (!screenName.isNullOrBlank() || !name.isNullOrBlank()) {
            val avatar = legacy?.stringOrNull("profile_image_url_https")
                ?: candidate.stringOrNull("avatar_url")
                ?: candidate.stringOrNull("profile_image_url_https")
            val id = candidate.stringOrNull("rest_id")
                ?: legacy?.stringOrNull("id_str")
                ?: candidate.stringOrNull("id")
                ?: ""
            return FxAuthor(
                id = id,
                screen_name = screenName.orEmpty(),
                name = name.orEmpty(),
                avatar_url = avatar,
            )
        }
    }
    return null
}

private fun unwrapUser(element: JsonElement?): JsonObject? {
    val obj = element as? JsonObject ?: return null
    if (obj.objectOrNull("legacy") != null || obj.stringOrNull("screen_name") != null) return obj
    obj.objectOrNull("user")?.let { return unwrapUser(it) }
    obj.objectOrNull("result")?.let { return unwrapUser(it) }
    return obj
}

private fun extractMedia(tweet: JsonObject, id: String): FxMedia? {
    val legacy = tweet.objectOrNull("legacy") ?: return null
    val mediaArray = legacy.objectOrNull("extended_entities")?.arrayOrNull("media")
        ?: legacy.objectOrNull("entities")?.arrayOrNull("media")
        ?: return null
    val all = mutableListOf<FxMediaItem>()
    val videos = mutableListOf<FxMediaItem>()
    val photos = mutableListOf<FxMediaItem>()
    mediaArray.forEach { mediaElement ->
        val media = mediaElement as? JsonObject ?: return@forEach
        val type = media.stringOrNull("type").orEmpty()
        val thumb = media.stringOrNull("media_url_https") ?: media.stringOrNull("media_url")
        val width = media.objectOrNull("original_info")?.intOrNull("width")
            ?: media.objectOrNull("sizes")?.objectOrNull("large")?.intOrNull("w")
        val height = media.objectOrNull("original_info")?.intOrNull("height")
            ?: media.objectOrNull("sizes")?.objectOrNull("large")?.intOrNull("h")
        when (type) {
            "video", "animated_gif" -> {
                val variants = media.objectOrNull("video_info")?.arrayOrNull("variants").orEmpty()
                val formats = variants.mapNotNull { variantElement ->
                    val variant = variantElement as? JsonObject ?: return@mapNotNull null
                    val url = variant.stringOrNull("url")?.takeIf { it.startsWith("http") } ?: return@mapNotNull null
                    val contentType = variant.stringOrNull("content_type").orEmpty()
                    val container = when {
                        contentType.contains("mpegurl", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true) -> "m3u8"
                        contentType.contains("mp4", ignoreCase = true) || url.contains(".mp4", ignoreCase = true) -> "mp4"
                        contentType.contains('/') -> contentType.substringAfter('/')
                        else -> ""
                    }
                    FxFormat(
                        url = url,
                        bitrate = variant.longOrNull("bitrate"),
                        container = container,
                    )
                }
                val preferred = formats.filter { it.container == "mp4" }.maxByOrNull { it.bitrate ?: 0L }?.url
                    ?: formats.firstOrNull()?.url
                    ?: "https://x.com/i/status/$id"
                val duration = media.objectOrNull("video_info")?.longOrNull("duration_millis")?.toDouble()
                val item = FxMediaItem(
                    type = if (type == "animated_gif") "gif" else "video",
                    id = media.stringOrNull("id_str").orEmpty(),
                    url = preferred,
                    thumbnail_url = thumb,
                    duration = duration,
                    width = width,
                    height = height,
                    formats = formats,
                )
                all += item
                videos += item
            }
            "photo" -> {
                if (!thumb.isNullOrBlank()) {
                    val item = FxMediaItem(
                        type = "photo",
                        id = media.stringOrNull("id_str").orEmpty(),
                        url = thumb,
                        width = width,
                        height = height,
                    )
                    all += item
                    photos += item
                }
            }
        }
    }
    if (all.isEmpty()) return null
    return FxMedia(all = all, videos = videos, photos = photos)
}

private fun parseTwitterTimestamp(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val formats = listOf(
        "EEE MMM dd HH:mm:ss Z yyyy",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )
    for (pattern in formats) {
        val parsed = runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }.parse(raw)?.time?.div(1000L)
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return null
}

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

internal fun JsonObject.arrayOrNull(key: String): List<JsonElement>? = (this[key] as? JsonArray)?.toList()
