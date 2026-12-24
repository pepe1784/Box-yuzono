package eu.kanade.tachiyomi.animeextension.all.twbox

import android.util.Log
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException

internal const val FX_API_BASE = "https://api.fxtwitter.com"
internal const val TWBOX_LOCAL_HOST = "twbox.local"
private const val TAG = "TWbox"

internal val fxJson: Json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    isLenient = true
}

@Serializable
internal data class FxStatus(
    val id: String = "",
    val url: String = "",
    val text: String = "",
    val author: FxAuthor? = null,
    val replies: Long? = null,
    val reposts: Long? = null,
    val likes: Long? = null,
    val bookmarks: Long? = null,
    val quotes: Long? = null,
    val views: Long? = null,
    val created_at: String? = null,
    val created_timestamp: Long? = null,
    val possibly_sensitive: Boolean? = null,
    val lang: String? = null,
    val media: FxMedia? = null,
    val quote: FxStatus? = null,
)

@Serializable
internal data class FxAuthor(
    val id: String = "",
    val screen_name: String = "",
    val name: String = "",
    val avatar_url: String? = null,
    val followers: Long? = null,
    val description: String? = null,
)

@Serializable
internal data class FxMedia(
    val all: List<FxMediaItem> = emptyList(),
    val videos: List<FxMediaItem> = emptyList(),
    val photos: List<FxMediaItem> = emptyList(),
)

@Serializable
internal data class FxMediaItem(
    val type: String = "",
    val id: String = "",
    val url: String = "",
    val thumbnail_url: String? = null,
    val duration: Double? = null,
    val width: Int? = null,
    val height: Int? = null,
    val format: String? = null,
    val formats: List<FxFormat> = emptyList(),
    @SerialName("altText")
    val altText: String? = null,
)

@Serializable
internal data class FxFormat(
    val url: String = "",
    val bitrate: Long? = null,
    val container: String? = null,
    val codec: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val size: Long? = null,
)

@Serializable
internal data class FxStatusResponse(
    val code: Int? = null,
    val message: String? = null,
    val status: FxStatus? = null,
)

@Serializable
internal data class FxCursor(
    val top: String? = null,
    val bottom: String? = null,
)

@Serializable
internal data class FxMediaPage(
    val code: Int? = null,
    val message: String? = null,
    val results: List<FxStatus> = emptyList(),
    val cursor: FxCursor? = null,
)

/**
 * Compact catalogue entry persisted to the cache directory. It is what the local text search
 * reads, so that search keeps working even when the app recreates the source instance.
 */
@Serializable
internal data class CachedPost(
    val id: String = "",
    val url: String = "",
    val title: String = "",
    val author: String = "",
    val thumbnail: String = "",
    val description: String = "",
    val genre: String = "",
    val searchText: String = "",
    val created: Long = 0L,
    val likes: Long = 0L,
    val sensitive: Boolean = false,
    val hasVideo: Boolean = false,
    val hasGif: Boolean = false,
    val lang: String = "",
)

/** X/Twitter handle of the author, or an empty string when missing. */
internal val FxStatus.handle: String
    get() = author?.screen_name?.takeIf { it.isNotBlank() } ?: ""

/**
 * Playable media of the post: videos and GIFs (X serves GIFs as short MP4 files).
 * Photos are never returned here, even when the post mixes videos and images.
 */
internal val FxStatus.playableVideos: List<FxMediaItem>
    get() {
        val direct = media?.videos.orEmpty()
        val source = direct.ifEmpty {
            media?.all.orEmpty().filter { it.type == "video" || it.type == "gif" }
        }
        return source.filter { it.type != "photo" && it.hasPlayableUrl() }
    }

/** Image-only media of the post. GIFs are playable and therefore excluded. */
internal val FxStatus.photos: List<FxMediaItem>
    get() {
        val direct = media?.photos.orEmpty()
        val source = direct.ifEmpty { media?.all.orEmpty().filter { it.type == "photo" } }
        return source.filter { it.type == "photo" && it.url.isHttpUrl() }
    }

internal val FxStatus.thumbnail: String?
    get() = playableVideos.firstNotNullOfOrNull { it.thumbnail_url?.takeIf { url -> url.isHttpUrl() } }
        ?: photos.firstOrNull()?.url?.takeIf { it.isHttpUrl() }
        ?: author?.avatar_url?.takeIf { it.isHttpUrl() }

internal fun FxMediaItem.hasPlayableUrl(): Boolean = url.isHttpUrl() || formats.any { it.url.isHttpUrl() }

internal fun String?.isHttpUrl(): Boolean = this != null && (startsWith("http://") || startsWith("https://"))

internal fun fxUrl(vararg path: String, query: Map<String, String?> = emptyMap()): HttpUrl {
    val builder = FX_API_BASE.toHttpUrl().newBuilder()
    path.forEach { builder.addPathSegment(it) }
    query.forEach { (key, value) -> if (!value.isNullOrEmpty()) builder.addQueryParameter(key, value) }
    return builder.build()
}

internal fun fxStatusUrl(id: String): HttpUrl = fxUrl("2", "status", id)

internal fun fxMediaUrl(target: String, cursor: String? = null, count: Int = 100): HttpUrl = fxUrl(
    "2",
    "profile",
    target,
    "media",
    query = mapOf("count" to count.toString(), "cursor" to cursor),
)

internal fun parseFxStatusResponse(body: String): FxStatusResponse? = runCatching {
    fxJson.decodeFromString<FxStatusResponse>(body)
}.onFailure {
    Log.w(TAG, "status JSON: ${it.message}")
}.getOrNull()

internal fun parseFxMediaPage(body: String): FxMediaPage? = runCatching {
    fxJson.decodeFromString<FxMediaPage>(body)
}.onFailure {
    Log.w(TAG, "media JSON: ${it.message}")
}.getOrNull()

@Serializable
internal data class VxStatus(
    @SerialName("tweetID")
    val tweetID: String = "",
    val text: String = "",
    @SerialName("user_name")
    val userName: String? = null,
    @SerialName("user_screen_name")
    val userScreenName: String? = null,
    @SerialName("user_profile_image_url")
    val userProfileImageUrl: String? = null,
    val likes: Long? = null,
    val replies: Long? = null,
    val retweets: Long? = null,
    @SerialName("date_epoch")
    val dateEpoch: Long? = null,
    val lang: String? = null,
    @SerialName("possibly_sensitive")
    val possiblySensitive: Boolean? = null,
    @SerialName("media_extended")
    val mediaExtended: List<VxMedia> = emptyList(),
)

@Serializable
internal data class VxMedia(
    @SerialName("id_str")
    val idStr: String = "",
    val type: String = "",
    val url: String? = null,
    @SerialName("thumbnail_url")
    val thumbnailUrl: String? = null,
    @SerialName("duration_millis")
    val durationMillis: Long? = null,
    val size: VxSize? = null,
)

@Serializable
internal data class VxSize(
    val width: Int? = null,
    val height: Int? = null,
)

/**
 * Legacy vxTwitter JSON -> FxStatus. vxTwitter still returns media for many posts that FxTwitter
 * v2 answers as 404 tombstone (typically adult/age-restricted videos), and its media_extended
 * gives direct MP4 URLs. Responses that are HTML (rate-limit/error page) return null.
 */
internal fun parseVxStatusResponse(body: String, requestedId: String): FxStatus? = runCatching {
    val trimmed = body.trimStart('\uFEFF').trim()
    if (!trimmed.startsWith("{")) return@runCatching null
    val parsed = fxJson.decodeFromString<VxStatus>(trimmed)
    if (parsed.tweetID.isBlank() && parsed.userScreenName.isNullOrBlank() && parsed.mediaExtended.isEmpty()) {
        return@runCatching null
    }
    val id = parsed.tweetID.ifBlank { requestedId }
    if (id.isBlank()) return@runCatching null
    val items = parsed.mediaExtended.mapNotNull { media ->
        val type = when (media.type.lowercase()) {
            "video" -> "video"
            "gif" -> "gif"
            "image", "photo" -> "photo"
            else -> return@mapNotNull null
        }
        val rawUrl = media.url?.takeIf { it.isHttpUrl() }
        val thumb = media.thumbnailUrl?.takeIf { it.isHttpUrl() }
        val width = media.size?.width
        val height = media.size?.height
        if (type == "photo") {
            val url = rawUrl ?: thumb ?: return@mapNotNull null
            FxMediaItem(
                type = "photo",
                id = media.idStr,
                url = url,
                thumbnail_url = thumb,
                width = width,
                height = height,
            )
        } else {
            val url = rawUrl ?: return@mapNotNull null
            val container = when {
                url.contains(".m3u8", ignoreCase = true) -> "m3u8"
                url.contains(".mp4", ignoreCase = true) -> "mp4"
                else -> null
            }
            FxMediaItem(
                type = type,
                id = media.idStr,
                url = url,
                thumbnail_url = thumb,
                duration = media.durationMillis?.toDouble(),
                width = width,
                height = height,
                formats = listOf(FxFormat(url = url, container = container, width = width, height = height)),
            )
        }
    }
    val videos = items.filter { it.type == "video" || it.type == "gif" }
    val photos = items.filter { it.type == "photo" }
    val handle = parsed.userScreenName?.trim().orEmpty()
    FxStatus(
        id = id,
        url = "https://x.com/${handle.ifBlank { "i" }}/status/$id",
        text = parsed.text,
        author = FxAuthor(
            screen_name = handle,
            name = parsed.userName?.trim().orEmpty(),
            avatar_url = parsed.userProfileImageUrl?.takeIf { it.isHttpUrl() },
        ),
        replies = parsed.replies,
        reposts = parsed.retweets,
        likes = parsed.likes,
        created_timestamp = parsed.dateEpoch,
        possibly_sensitive = parsed.possiblySensitive,
        lang = parsed.lang,
        media = if (items.isEmpty()) null else FxMedia(all = items, videos = videos, photos = photos),
    )
}.onFailure {
    Log.w(TAG, "vxTwitter JSON: ${it.message}")
}.getOrNull()

/**
 * r.jina.ai proxies the vxTwitter request and wraps its JSON in `data.content` (a string). This
 * fallback is used when Cloudflare challenges the direct vxTwitter call from OkHttp.
 */
internal fun parseJinaVxStatusResponse(body: String, requestedId: String): FxStatus? = runCatching {
    val trimmed = body.trimStart('\uFEFF').trim()
    if (!trimmed.startsWith("{")) return@runCatching null
    val root = fxJson.parseToJsonElement(trimmed) as? kotlinx.serialization.json.JsonObject
        ?: return@runCatching null
    val content = root.objectOrNull("data")?.stringOrNull("content")
        ?: root.stringOrNull("content")
        ?: return@runCatching null
    parseVxStatusResponse(content, requestedId)
}.onFailure {
    Log.w(TAG, "Jina vx JSON: ${it.message}")
}.getOrNull()

/**
 * Answers the extension's own local markers (`twbox.local`) without touching the network. Guest
 * catalogue and search requests are built with these synthetic URLs; their parsers do the real
 * discovery on the worker thread started by the app.
 */
internal class TwboxLocalInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.url.host != TWBOX_LOCAL_HOST) return chain.proceed(request)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "application/json")
            .body("{\"code\":200}".toResponseBody("application/json".toMediaType()))
            .build()
    }
}

/**
 * FxTwitter answers 404/429/5xx on transient upstream failures, especially for
 * `/2/profile/<handle>` lookups. Retrying a couple of times turns those blips into a
 * normal answer; profile requests by numeric id (`id:...`) do not need the lookup.
 */
internal class FxRetryInterceptor(private val maxRetries: Int = 2) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.method != "GET" || request.url.host != "api.fxtwitter.com") {
            return chain.proceed(request)
        }
        var attempt = 0
        while (true) {
            val response: Response? = try {
                chain.proceed(request)
            } catch (e: IOException) {
                if (attempt >= maxRetries) throw e
                null
            }
            if (response != null) {
                val retryable = response.code == 429 ||
                    response.code >= 500 ||
                    (response.code == 404 && request.url.encodedPath.startsWith("/2/profile/"))
                if (!retryable || attempt >= maxRetries) return response
                val retryAfterMs = if (response.code == 429) {
                    response.header("Retry-After")?.trim()?.toLongOrNull()?.times(1000L)
                } else {
                    null
                }
                response.close()
                attempt++
                // FxTwitter sends Retry-After in seconds on 429; retrying after 300 ms only hits
                // the same rate-limit window and makes the burst worse.
                val delayMs = (retryAfterMs ?: (350L * attempt)).coerceIn(250L, 8_000L)
                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Reintento interrumpido", e)
                }
            } else {
                attempt++
                try {
                    Thread.sleep(350L * attempt)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("Reintento interrumpido", e)
                }
            }
        }
    }
}
