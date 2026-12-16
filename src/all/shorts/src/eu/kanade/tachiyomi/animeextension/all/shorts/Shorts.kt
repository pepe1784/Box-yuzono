package eu.kanade.tachiyomi.animeextension.all.shorts

import android.util.Log
import eu.kanade.tachiyomi.animesource.CarouselAnimeSource
import eu.kanade.tachiyomi.animesource.CarouselConfig
import eu.kanade.tachiyomi.animesource.CarouselExtensionAction
import eu.kanade.tachiyomi.animesource.CarouselFeedItem
import eu.kanade.tachiyomi.animesource.CarouselPage
import eu.kanade.tachiyomi.animesource.CarouselRailAction
import eu.kanade.tachiyomi.animesource.CarouselSection
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * Shorts: a YouTube Shorts extension that exposes the new CarouselAnimeSource feed so the
 * ExtYomi carousel player can be tested end to end. Playback reuses the InnerTube client
 * from the INbox extension (VISIONOS first, DASH/muxed + subtitle discovery).
 */
class Shorts :
    AnimeHttpSource(),
    CarouselAnimeSource {

    override val name = "Shorts"
    override val lang = "all"
    override val id: Long = 7382549106384725194L
    override val supportsLatest = true
    override var baseUrl: String = InnerTube.BASE_URL

    override val carouselConfig: CarouselConfig = CarouselConfig(
        actions = CarouselRailAction.defaultActions,
        supportsFollow = true,
    )

    private val preferences by getPreferencesLazy()

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    private val innerTube: InnerTube by lazy {
        InnerTube(client) { spec -> innertubeHeaders(spec) }
    }

    private val pagePlayer by lazy { PagePlayer() }
    private val json = Json { ignoreUnknownKeys = true }

    private fun innertubeHeaders(spec: ClientSpec): Headers = headersBuilder().apply {
        set("User-Agent", spec.userAgent)
        set("Content-Type", "application/json")
        set("Accept", "application/json")
        set("Accept-Language", "en-US,en;q=0.9")
        set("X-YouTube-Client-Name", spec.id)
        set("X-YouTube-Client-Version", InnerTube.versionFor(spec))
        InnerTube.visitor()?.let { set("X-Goog-Visitor-Id", it) }
        set("Origin", InnerTube.BASE_URL)
        set("Referer", "${InnerTube.BASE_URL}/")
        add("Cookie", CONSENT_COOKIE)
    }.build()

    // ============================== Carousel ==============================

    override suspend fun getCarouselSections(): List<CarouselSection> = listOf(
        CarouselSection("shorts", "Shorts"),
        CarouselSection("trending", "Tendencias"),
        CarouselSection("recent", "Recientes"),
        CarouselSection("music", "Música"),
        CarouselSection("gaming", "Gaming"),
    )

    override suspend fun getCarouselFeed(
        sectionId: String?,
        page: Int,
        filters: AnimeFilterList,
    ): CarouselPage {
        val section = sectionQuery(sectionId ?: "shorts")
        val params = paramsFor(section.params, filters)
        val feedKey = "shorts|${sectionId.orEmpty()}|$params|${section.query}"
        return loadCarouselPage(feedKey, page.coerceAtLeast(1), section.query, params)
    }

    override suspend fun searchCarousel(
        query: String,
        sectionIds: Set<String>,
        page: Int,
        filters: AnimeFilterList,
    ): CarouselPage {
        val keywords = sectionIds.mapNotNull { id ->
            when (id) {
                "music" -> "music"
                "gaming" -> "gaming"
                "trending" -> "trending"
                "recent" -> "recent"
                else -> null
            }
        }.distinct()
        val params = paramsFor(InnerTube.PARAMS_VIDEOS, filters)
        val fullQuery = buildString {
            append(query.trim())
            if (keywords.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(keywords.joinToString(" "))
            }
            if (!contains("#shorts", ignoreCase = true)) {
                if (isNotEmpty()) append(' ')
                append("#shorts")
            }
        }
        val feedKey = "shorts-search|$params|$fullQuery"
        return loadCarouselPage(feedKey, page.coerceAtLeast(1), fullQuery, params)
    }

    override suspend fun onCarouselAction(
        item: CarouselFeedItem,
        action: CarouselExtensionAction,
    ): Boolean = when (action) {
        CarouselExtensionAction.Follow -> {
            val key = "follow:${item.entryUrl}"
            val followed = !preferences.getBoolean(key, false)
            preferences.edit().putBoolean(key, followed).apply()
            followed
        }
    }

    private fun sectionQuery(sectionId: String): SectionQuery = when (sectionId) {
        "trending" -> SectionQuery("#shorts trending", InnerTube.PARAMS_POPULAR)
        "recent" -> SectionQuery("#shorts", InnerTube.PARAMS_RECENT)
        "music" -> SectionQuery("#shorts music", InnerTube.PARAMS_VIDEOS)
        "gaming" -> SectionQuery("#shorts gaming", InnerTube.PARAMS_VIDEOS)
        else -> SectionQuery("#shorts", InnerTube.PARAMS_VIDEOS)
    }

    private fun paramsFor(baseParams: String, filters: AnimeFilterList): String {
        val sortState = (filters.firstOrNull { it is SortFilter } as? SortFilter)?.state ?: 0
        return when (sortState) {
            1 -> InnerTube.PARAMS_RECENT
            2 -> InnerTube.PARAMS_WEEK
            else -> baseParams
        }
    }

    private suspend fun loadCarouselPage(
        feedKey: String,
        page: Int,
        query: String,
        params: String,
    ): CarouselPage = withContext(Dispatchers.IO) {
        val request = innerTube.feedRequest(feedKey, page, query, params)
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("Shorts HTTP ${response.code}")
            val feed = response.request.header(InnerTube.HEADER_FEED)
            val pageNo = response.request.header(InnerTube.HEADER_PAGE)?.toIntOrNull() ?: page
            val listing = innerTube.parseListing(response.body.string().orEmpty())
            if (feed != null) innerTube.rememberFeedPage(feed, pageNo, listing.continuation)
            CarouselPage(
                items = listing.entries
                    .filter { it.kind == InnerTube.Kind.VIDEO }
                    .map { it.toFeedItem() },
                hasNextPage = listing.continuation != null,
            )
        }
    }

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request {
        val section = sectionQuery("shorts")
        return innerTube.feedRequest("shorts-popular|${section.params}", page, section.query, section.params)
    }

    override fun popularAnimeParse(response: Response): AnimesPage = parseAnimesPage(response)

    override fun latestUpdatesRequest(page: Int): Request {
        val section = sectionQuery("recent")
        return innerTube.feedRequest("shorts-latest|${section.params}", page, section.query, section.params)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage = parseAnimesPage(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val params = paramsFor(InnerTube.PARAMS_VIDEOS, filters)
        val fullQuery = buildString {
            append(query.trim().ifEmpty { "#shorts" })
            if (!contains("#shorts", ignoreCase = true)) append(" #shorts")
        }
        return innerTube.feedRequest("shorts-search|$params|$fullQuery", page, fullQuery, params)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseAnimesPage(response)

    private fun parseAnimesPage(response: Response): AnimesPage {
        val feed = response.request.header(InnerTube.HEADER_FEED)
        val page = response.request.header(InnerTube.HEADER_PAGE)?.toIntOrNull() ?: 1
        val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
        val listing = innerTube.parseListing(body)
        if (feed != null) innerTube.rememberFeedPage(feed, page, listing.continuation)
        val animes = listing.entries
            .filter { it.kind == InnerTube.Kind.VIDEO }
            .map { it.toSAnime() }
        return AnimesPage(animes, listing.continuation != null)
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val videoId = extractVideoId(anime.url) ?: anime.url
        return innerTube.oembedRequest(videoId)
            .newBuilder()
            .header(InnerTube.HEADER_VIDEO_ID, videoId)
            .build()
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val videoId = response.request.header(InnerTube.HEADER_VIDEO_ID)
            ?: extractVideoId(response.request.url.toString())
            ?: "short"
        val title = obj.strOrNull("title")?.takeIf { it.isNotBlank() } ?: videoId
        val author = obj.strOrNull("author_name").orEmpty()
        return SAnime.create().apply {
            url = InnerTube.watchUrl(videoId)
            this.title = title
            this.author = author
            thumbnail_url = obj.strOrNull("thumbnail_url").orEmpty().asAbsoluteUrl().ifBlank {
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            }
            description = listOf(author, "YouTube Short").filter { it.isNotBlank() }.joinToString("\n")
            genre = "Shorts"
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val videoId = extractVideoId(anime.url) ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = InnerTube.watchUrl(videoId)
                name = anime.title.ifBlank { "Short" }
                episode_number = 1f
            },
        )
    }

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    // =============================== Video ================================

    override fun videoListRequest(episode: SEpisode): Request {
        val videoId = extractVideoId(episode.url) ?: episode.url
        return innerTube.playerRequest(videoId, innerTube.orderFor(PREFERRED_CLIENT).first())
    }

    override fun videoListParse(response: Response): List<Video> {
        val videos = innerTube.resolvePlayer(
            response = response,
            includeDash = INCLUDE_DASH,
            includeMuxed = INCLUDE_MUXED,
            fetchSubtitles = FETCH_SUBTITLES,
            preferredAudioLang = PREFERRED_AUDIO_LANG,
            preferredSubtitleLang = PREFERRED_SUBTITLE_LANG,
            preferredQuality = PREFERRED_QUALITY,
            preferredClient = PREFERRED_CLIENT,
            verifyStreams = VERIFY_STREAMS,
            pagePlayer = if (PAGE_DASH) { id -> pagePlayer.streams(id) } else null,
        )
        Log.d(TAG, "Resolved ${videos.size} videos")
        return videos
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(SortFilter())

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Orden",
            arrayOf("Relevancia", "Recientes", "Semana"),
        )

    private data class SectionQuery(val query: String, val params: String)

    private fun InnerTube.Entry.toFeedItem(): CarouselFeedItem {
        val url = InnerTube.watchUrl(id)
        val cleanTitle = title.ifBlank { id }
        return CarouselFeedItem(
            feedItemId = "yt:$id",
            entryUrl = url,
            episodeUrl = url,
            title = cleanTitle,
            entryTitle = cleanTitle,
            coverUrl = thumbnail.asAbsoluteUrl().ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" },
            episodeNumber = 1f,
            description = listOf(author, description)
                .filter { it.isNotBlank() }
                .joinToString("\n")
                .ifBlank { "YouTube Short" },
            genres = listOf("Shorts"),
        )
    }

    private fun InnerTube.Entry.toSAnime(): SAnime = SAnime.create().apply {
        url = InnerTube.watchUrl(id)
        title = this@toSAnime.title.ifBlank { id }
        author = this@toSAnime.author
        thumbnail_url = this@toSAnime.thumbnail.asAbsoluteUrl()
            .ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" }
        description = listOf(this@toSAnime.author, this@toSAnime.description)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        genre = "Shorts"
    }

    private fun String?.asAbsoluteUrl(): String = when {
        this == null -> ""
        startsWith("//") -> "https:$this"
        else -> this
    }

    private fun JsonObject?.strOrNull(key: String): String? = this?.get(key)?.let { (it as? JsonPrimitive)?.contentOrNull }

    companion object {
        private const val TAG = "Shorts"
        private const val CONSENT_COOKIE = "SOCS=CAESEwgDEgk0ODE3Nzk3NTQaAmVuIAEaBgiA_K-fBg"

        private const val PREFERRED_CLIENT = "auto"
        private const val PREFERRED_QUALITY = "1080"
        private const val PREFERRED_AUDIO_LANG = "original"
        private const val PREFERRED_SUBTITLE_LANG = "auto"
        private const val INCLUDE_DASH = true
        private const val INCLUDE_MUXED = true
        private const val FETCH_SUBTITLES = true
        private const val VERIFY_STREAMS = true
        private const val PAGE_DASH = false
    }
}
