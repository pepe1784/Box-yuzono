package eu.kanade.tachiyomi.animeextension.all.shorts

import android.util.Log
import eu.kanade.tachiyomi.animesource.CarouselAnimeSource
import eu.kanade.tachiyomi.animesource.CarouselConfig
import eu.kanade.tachiyomi.animesource.CarouselExtensionAction
import eu.kanade.tachiyomi.animesource.CarouselFeedItem
import eu.kanade.tachiyomi.animesource.CarouselFollowedProfile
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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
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

    /** Channel metadata already fetched, keyed by channel id. */
    private val channelCache = ConcurrentHashMap<String, ChannelInfo>()

    /** Resolved channel ids for handles/names, keyed by the normalized filter text. */
    private val resolvedChannelIds = ConcurrentHashMap<String, String>()

    /** Browse continuation tokens for channel Shorts pages, keyed `feedKey|page`. */
    private val channelTokens = ConcurrentHashMap<String, String>()

    private fun innertubeHeaders(spec: ClientSpec): Headers = headersBuilder().apply {
        set("User-Agent", spec.userAgent)
        set("Content-Type", "application/json")
        set("Accept", "application/json")
        set("Accept-Language", "en-US,en;q=0.9")
        set("X-YouTube-Client-Name", spec.id)
        set("X-YouTube-Client-Version", InnerTube.versionFor(spec))
        InnerTube.visitorFor(spec)?.let { set("X-Goog-Visitor-Id", it) }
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
        val pageNo = page.coerceAtLeast(1)
        val channel = channelOf(filters)
        if (channel != null) {
            val channelId = resolveChannelId(channel) ?: return CarouselPage(emptyList(), false)
            return loadChannelCarouselPage(channelId, pageNo)
        }
        if (sectionId == "following") return loadFollowingCarouselPage(pageNo)
        val section = sectionId ?: "shorts"
        val query = sectionQuery(section)
        val feedKey = "shorts|$section|${InnerTube.PARAMS_SHORTS}|$query"
        if (pageNo == 1 && section == "shorts") {
            return coroutineScope {
                val base = async { loadCarouselPage(feedKey, pageNo, query, InnerTube.PARAMS_SHORTS) }
                val followed = async { loadFollowedFeedItems(pageNo, FOLLOWED_FEED_PROFILES) }
                val loaded = base.await()
                val extra = followed.await()
                if (extra.isEmpty()) {
                    loaded
                } else {
                    loaded.copy(items = weaveFollowedSuggestions(loaded.items, extra))
                }
            }
        }
        return loadCarouselPage(feedKey, pageNo, query, InnerTube.PARAMS_SHORTS)
    }

    private suspend fun loadFollowedFeedItems(page: Int, limitProfiles: Int): List<CarouselFeedItem> = coroutineScope {
        val profiles = getCarouselFollowedProfiles().take(limitProfiles)
        if (profiles.isEmpty()) return@coroutineScope emptyList()
        profiles.map { profile ->
            async {
                runCatching {
                    val channelId = resolveChannelId(profile.entryUrl) ?: return@runCatching emptyList()
                    withTimeoutOrNull(FOLLOWED_FEED_TIMEOUT_MS) {
                        loadChannelCarouselPage(channelId, page).items.take(FOLLOWED_ITEMS_PER_PROFILE)
                    }.orEmpty()
                }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.feedItemId }.take(MAX_FOLLOWED_SUGGESTIONS)
    }

    /**
     * Mixes a few followed-channel videos into the normal recommendations instead of putting a
     * whole channel at the top: one suggestion after every [FOLLOWED_SUGGESTION_SPACING] items.
     */
    private fun weaveFollowedSuggestions(
        base: List<CarouselFeedItem>,
        suggestions: List<CarouselFeedItem>,
    ): List<CarouselFeedItem> {
        if (suggestions.isEmpty()) return base
        val baseIds = base.mapTo(mutableSetOf()) { it.feedItemId }
        val pending = suggestions.filterNot { it.feedItemId in baseIds }.toMutableList()
        if (pending.isEmpty()) return base
        val result = ArrayList<CarouselFeedItem>(base.size + pending.size)
        base.forEachIndexed { index, item ->
            result += item
            if ((index + 1) % FOLLOWED_SUGGESTION_SPACING == 0 && pending.isNotEmpty()) {
                result += pending.removeAt(0)
            }
        }
        if (pending.isNotEmpty()) result += pending
        return result
    }

    private suspend fun loadFollowingCarouselPage(page: Int): CarouselPage = coroutineScope {
        val profiles = getCarouselFollowedProfiles().take(MAX_FOLLOWING_FEED_PROFILES)
        if (profiles.isEmpty()) return@coroutineScope CarouselPage(emptyList(), false)
        val pages = profiles.map { profile ->
            async {
                runCatching {
                    val channelId = resolveChannelId(profile.entryUrl) ?: return@runCatching null
                    withTimeoutOrNull(FOLLOWED_FEED_TIMEOUT_MS) {
                        loadChannelCarouselPage(channelId, page)
                    }
                }.getOrElse { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    null
                }
            }
        }.awaitAll().filterNotNull()
        CarouselPage(
            items = pages.flatMap { it.items }.distinctBy { it.feedItemId },
            hasNextPage = pages.any { it.hasNextPage },
        )
    }

    override suspend fun searchCarousel(
        query: String,
        sectionIds: Set<String>,
        page: Int,
        filters: AnimeFilterList,
    ): CarouselPage {
        val pageNo = page.coerceAtLeast(1)
        val channel = channelOf(filters)
        if (channel != null) {
            val channelId = resolveChannelId(channel) ?: return CarouselPage(emptyList(), false)
            val loaded = loadChannelCarouselPage(channelId, pageNo)
            val needle = query.trim()
            if (needle.isEmpty()) return loaded
            return loaded.copy(items = loaded.items.filter { it.title.contains(needle, ignoreCase = true) })
        }
        val keywords = sectionIds.mapNotNull { id ->
            when (id) {
                "music" -> "music"
                "gaming" -> "gaming"
                "trending" -> "trending"
                "recent" -> "recent"
                else -> null
            }
        }.distinct()
        val fullQuery = buildString {
            append(query.trim())
            if (keywords.isNotEmpty()) {
                if (isNotEmpty()) append(' ')
                append(keywords.joinToString(" "))
            }
        }.trim().ifEmpty { "shorts" }
        val feedKey = "shorts-search|${InnerTube.PARAMS_SHORTS}|$fullQuery"
        return loadCarouselPage(feedKey, pageNo, fullQuery, InnerTube.PARAMS_SHORTS)
    }

    override suspend fun onCarouselAction(
        item: CarouselFeedItem,
        action: CarouselExtensionAction,
    ): Boolean = when (action) {
        CarouselExtensionAction.Follow -> {
            val profile = CarouselFollowedProfile(
                entryUrl = item.entryUrl,
                title = item.entryTitle.ifBlank { item.title },
                avatarUrl = item.coverUrl,
                description = item.description,
            )
            val followed = !preferences.getBoolean(followKey(item.entryUrl), false)
            withContext(Dispatchers.IO) { saveFollowState(profile, followed) }
            followed
        }
    }

    override suspend fun setCarouselFollow(
        profile: CarouselFollowedProfile,
        following: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        if (profile.entryUrl.isBlank()) return@withContext false
        saveFollowState(profile, following)
        following
    }

    override suspend fun getCarouselFollowedProfiles(): List<CarouselFollowedProfile> = withContext(Dispatchers.IO) {
        val all = preferences.all
        all.keys
            .asSequence()
            .filter { key -> key.startsWith(FOLLOW_KEY_PREFIX) && all[key] == true }
            .map { key ->
                val entryUrl = key.removePrefix(FOLLOW_KEY_PREFIX)
                CarouselFollowedProfile(
                    entryUrl = entryUrl,
                    title = (all["follow_title:$entryUrl"] as? String)?.takeIf { it.isNotBlank() }
                        ?: fallbackProfileTitle(entryUrl),
                    avatarUrl = (all["follow_avatar:$entryUrl"] as? String)?.takeIf { it.isNotBlank() },
                    description = (all["follow_desc:$entryUrl"] as? String)?.takeIf { it.isNotBlank() },
                )
            }
            .sortedWith(compareBy({ it.title.lowercase(Locale.ROOT) }, { it.entryUrl }))
            .toList()
    }

    private fun followKey(entryUrl: String): String = "$FOLLOW_KEY_PREFIX$entryUrl"

    private fun saveFollowState(profile: CarouselFollowedProfile, following: Boolean) {
        val entryUrl = profile.entryUrl
        val editor = preferences.edit().putBoolean(followKey(entryUrl), following)
        if (following) {
            editor.putString("follow_title:$entryUrl", profile.title)
            editor.putString("follow_avatar:$entryUrl", profile.avatarUrl.orEmpty())
            editor.putString("follow_desc:$entryUrl", profile.description.orEmpty())
            editor.putLong("follow_time:$entryUrl", System.currentTimeMillis())
        } else {
            editor.remove("follow_title:$entryUrl")
            editor.remove("follow_avatar:$entryUrl")
            editor.remove("follow_desc:$entryUrl")
            editor.remove("follow_time:$entryUrl")
        }
        editor.apply()
    }

    private fun fallbackProfileTitle(entryUrl: String): String = entryUrl.substringAfterLast('/').substringBefore('?').ifBlank { entryUrl }

    private fun sectionQuery(sectionId: String): String = when (sectionId) {
        "trending" -> "trending"
        "recent" -> "recent"
        "music" -> "music"
        "gaming" -> "gaming"
        else -> "shorts"
    }

    private fun channelOf(filters: AnimeFilterList): String? = filters.filterIsInstance<ChannelFilter>().firstOrNull()?.state?.trim()?.takeIf { it.isNotEmpty() }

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
            val entries = listing.entries.filter { it.kind == InnerTube.Kind.VIDEO && it.isShort }
            val hydrated = hydrateChannels(entries)
            CarouselPage(
                items = hydrated.map { it.toFeedItem() },
                hasNextPage = listing.continuation != null,
            )
        }
    }

    // ============================== Channel feed =========================

    private suspend fun resolveChannelId(input: String): String? = withContext(Dispatchers.IO) {
        val trimmed = input.trim()
        if (trimmed.isEmpty()) return@withContext null
        extractChannelId(trimmed)?.let { return@withContext it }
        val cacheKey = trimmed.lowercase(Locale.ROOT)
        resolvedChannelIds[cacheKey]?.let { return@withContext it }
        val query = channelSearchQuery(trimmed)
        val resolved = runCatching {
            val request = innerTube.searchRequest(query, InnerTube.PARAMS_CHANNELS)
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    innerTube.parseListing(response.body.string().orEmpty())
                        .entries
                        .firstOrNull { it.kind == InnerTube.Kind.CHANNEL }
                        ?.id
                        ?.takeIf { it.isNotBlank() }
                }
            }
        }.getOrNull()
        if (resolved != null) resolvedChannelIds[cacheKey] = resolved
        resolved
    }

    private fun channelSearchQuery(input: String): String {
        val trimmed = input.trim()
        Regex("youtube\\.com/@([^/?#]+)", RegexOption.IGNORE_CASE).find(trimmed)?.let {
            return "@${it.groupValues[1]}"
        }
        Regex("youtube\\.com/(?:c|user)/([^/?#]+)", RegexOption.IGNORE_CASE).find(trimmed)?.let {
            return it.groupValues[1]
        }
        if (trimmed.startsWith("channel:")) return trimmed.removePrefix("channel:").trim()
        return trimmed
    }

    private suspend fun loadChannelCarouselPage(channelId: String, page: Int): CarouselPage = withContext(Dispatchers.IO) {
        val feedKey = "channel|$channelId"
        val listing = fetchChannelListing(channelId, feedKey, page)
        val entries = listing.entries
            .filter { it.kind == InnerTube.Kind.VIDEO && it.isShort }
            .map { it.copy(channelId = channelId) }
        val hydrated = hydrateChannels(entries)
        CarouselPage(
            items = hydrated.map { it.toFeedItem() },
            hasNextPage = listing.continuation != null,
        )
    }

    private fun fetchChannelListing(channelId: String, feedKey: String, page: Int): InnerTube.Listing {
        val pageNo = page.coerceAtLeast(1)
        if (pageNo == 1) {
            val listing = executeListing(innerTube.channelShortsRequest(channelId))
            rememberChannelPage(feedKey, 1, listing.continuation)
            return listing
        }
        val token = ensureChannelToken(channelId, feedKey, pageNo - 1)
        if (token != null) {
            val listing = runCatching { executeListing(innerTube.continuationRequest(token)) }.getOrNull()
            if (listing != null) {
                rememberChannelPage(feedKey, pageNo, listing.continuation)
                return listing
            }
        }
        // The continuation chain was lost or failed: page 1 is still a valid answer.
        val listing = executeListing(innerTube.channelShortsRequest(channelId))
        rememberChannelPage(feedKey, 1, listing.continuation)
        return listing
    }

    private fun ensureChannelToken(channelId: String, feedKey: String, sourcePage: Int): String? {
        if (sourcePage < 1 || sourcePage > MAX_CHANNEL_REBUILD_PAGES) return null
        channelTokens["$feedKey|$sourcePage"]?.let { return it }
        var token: String? = channelTokens["$feedKey|1"]
        var page = 1
        if (token == null) {
            val listing = executeListing(innerTube.channelShortsRequest(channelId))
            token = listing.continuation
            rememberChannelPage(feedKey, 1, token)
            if (sourcePage == 1 || token == null) return token
        }
        while (page < sourcePage) {
            val current = token ?: return null
            val listing = runCatching {
                executeListing(innerTube.continuationRequest(current))
            }.getOrNull() ?: return null
            page += 1
            token = listing.continuation
            rememberChannelPage(feedKey, page, token)
            if (page == sourcePage) return token
            if (token == null) return null
        }
        return token
    }

    private fun rememberChannelPage(feedKey: String, page: Int, continuation: String?) {
        if (continuation.isNullOrBlank()) {
            channelTokens.remove("$feedKey|$page")
        } else {
            channelTokens["$feedKey|$page"] = continuation
        }
    }

    private fun executeListing(request: Request): InnerTube.Listing {
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw Exception("Shorts HTTP ${response.code}")
            return innerTube.parseListing(response.body.string().orEmpty())
        }
    }

    private suspend fun hydrateChannels(entries: List<InnerTube.Entry>): List<InnerTube.Entry> = withContext(Dispatchers.IO) {
        val channelIds = entries.mapNotNull { it.channelId?.takeIf(String::isNotBlank) }.distinct()
        val missing = channelIds.filter { !channelCache.containsKey(it) }
        if (missing.isNotEmpty()) {
            val semaphore = Semaphore(CHANNEL_HYDRATION_PARALLELISM)
            coroutineScope {
                missing.map { channelId ->
                    async {
                        semaphore.withPermit { fetchChannelInfo(channelId) }
                    }
                }.awaitAll()
            }
        }
        entries.map { entry ->
            val channelId = entry.channelId?.takeIf { it.isNotBlank() } ?: return@map entry
            val info = channelCache[channelId] ?: ChannelInfo(channelId, "", "")
            entry.copy(
                author = info.title.ifBlank { channelId },
                authorUrl = InnerTube.channelUrl(channelId),
                authorAvatar = info.avatar.ifBlank { entry.authorAvatar.orEmpty() },
            )
        }
    }

    private fun fetchChannelInfo(channelId: String): ChannelInfo {
        channelCache[channelId]?.let { return it }
        val metadata = runCatching {
            val request = innerTube.channelMetadataRequest(channelId)
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    null
                } else {
                    innerTube.parseMetadata(response.body.string().orEmpty())
                }
            }
        }.getOrNull()
        val info = ChannelInfo(
            title = metadata?.title?.takeIf { it.isNotBlank() } ?: channelId,
            avatar = metadata?.thumbnail.orEmpty().asAbsoluteUrl(),
            description = metadata?.description.orEmpty(),
        )
        return channelCache.putIfAbsent(channelId, info) ?: info
    }

    // ============================== Catalogue ==============================

    override fun popularAnimeRequest(page: Int): Request = innerTube.feedRequest("shorts-popular", page, "shorts", InnerTube.PARAMS_SHORTS)

    override fun popularAnimeParse(response: Response): AnimesPage = parseAnimesPage(response)

    override fun latestUpdatesRequest(page: Int): Request = innerTube.feedRequest("shorts-latest", page, "recent", InnerTube.PARAMS_SHORTS)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseAnimesPage(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val text = query.trim().ifEmpty { "shorts" }
        return innerTube.feedRequest(
            "shorts-search|${InnerTube.PARAMS_SHORTS}|$text",
            page,
            text,
            InnerTube.PARAMS_SHORTS,
        )
    }

    override fun searchAnimeParse(response: Response): AnimesPage = parseAnimesPage(response)

    private fun parseAnimesPage(response: Response): AnimesPage {
        val feed = response.request.header(InnerTube.HEADER_FEED)
        val page = response.request.header(InnerTube.HEADER_PAGE)?.toIntOrNull() ?: 1
        val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
        val listing = innerTube.parseListing(body)
        if (feed != null) innerTube.rememberFeedPage(feed, page, listing.continuation)
        val animes = listing.entries
            .filter { it.kind == InnerTube.Kind.VIDEO && it.isShort }
            .map { it.toSAnime() }
        return AnimesPage(animes, listing.continuation != null)
    }

    // ============================== Details ==============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val channelId = extractChannelId(anime.url)
        if (channelId != null) {
            return innerTube.channelMetadataRequest(channelId)
                .newBuilder()
                .header(HEADER_CHANNEL_ID, channelId)
                .build()
        }
        val videoId = extractVideoId(anime.url) ?: anime.url
        return innerTube.oembedRequest(videoId)
            .newBuilder()
            .header(InnerTube.HEADER_VIDEO_ID, videoId)
            .build()
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val channelId = response.request.header(HEADER_CHANNEL_ID)
        if (channelId != null) {
            val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
            val metadata = innerTube.parseMetadata(body)
            val channelTitle = metadata?.title?.takeIf { it.isNotBlank() } ?: channelId
            val channelAvatar = metadata?.thumbnail.orEmpty().asAbsoluteUrl()
            val channelDescription = metadata?.description.orEmpty()
            channelCache[channelId] = ChannelInfo(channelTitle, channelAvatar, channelDescription)
            return SAnime.create().apply {
                url = InnerTube.channelUrl(channelId)
                title = channelTitle
                author = channelTitle
                thumbnail_url = channelAvatar
                description = channelDescription
                genre = "Shorts"
            }
        }
        val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
        val obj = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
        val videoId = response.request.header(InnerTube.HEADER_VIDEO_ID)
            ?: extractVideoId(response.request.url.toString())
            ?: "short"
        val videoTitle = obj.strOrNull("title")?.takeIf { it.isNotBlank() } ?: videoId
        val videoAuthor = obj.strOrNull("author_name").orEmpty()
        return SAnime.create().apply {
            url = InnerTube.watchUrl(videoId)
            title = videoTitle
            author = videoAuthor
            thumbnail_url = obj.strOrNull("thumbnail_url").orEmpty().asAbsoluteUrl().ifBlank {
                "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
            }
            description = "YouTube Short"
            genre = "Shorts"
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val channelId = extractChannelId(anime.url)
        if (channelId != null) {
            return withContext(Dispatchers.IO) {
                val entries = hydrateChannels(loadAllChannelShorts(channelId))
                entries.mapIndexed { index, entry ->
                    SEpisode.create().apply {
                        url = InnerTube.watchUrl(entry.id)
                        name = entry.title.ifBlank { entry.id }
                        episode_number = (index + 1).toFloat()
                    }
                }
            }
        }
        val videoId = extractVideoId(anime.url) ?: return emptyList()
        return listOf(
            SEpisode.create().apply {
                url = InnerTube.watchUrl(videoId)
                name = anime.title.ifBlank { "Short" }
                episode_number = 1f
            },
        )
    }

    private fun loadAllChannelShorts(channelId: String): List<InnerTube.Entry> {
        val entries = mutableListOf<InnerTube.Entry>()
        fun collect(listing: InnerTube.Listing) {
            listing.entries
                .filter { it.kind == InnerTube.Kind.VIDEO && it.isShort }
                .forEach { entries += it.copy(channelId = channelId) }
        }
        val first = executeListing(innerTube.channelShortsRequest(channelId))
        collect(first)
        var continuation = first.continuation
        var pageNo = 1
        while (continuation != null && pageNo < MAX_CHANNEL_EPISODE_PAGES) {
            val token = continuation
            val next = runCatching { executeListing(innerTube.continuationRequest(token)) }.getOrNull() ?: break
            pageNo++
            collect(next)
            continuation = next.continuation
        }
        return entries.distinctBy { it.id }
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

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(ChannelFilter())

    private class ChannelFilter : AnimeFilter.Text("Canal", "")

    private fun InnerTube.Entry.toFeedItem(): CarouselFeedItem {
        val videoUrl = InnerTube.watchUrl(id)
        val channel = channelId?.takeIf { it.isNotBlank() }
        val entryUrl = authorUrl?.takeIf { it.isNotBlank() }
            ?: channel?.let { InnerTube.channelUrl(it) }
            ?: videoUrl
        val videoThumb = thumbnail.asAbsoluteUrl().ifBlank { "https://i.ytimg.com/vi/$id/hqdefault.jpg" }
        val avatar = authorAvatar.asAbsoluteUrl().ifBlank { videoThumb }
        return CarouselFeedItem(
            feedItemId = "yt:$id",
            entryUrl = entryUrl,
            episodeUrl = videoUrl,
            title = title.ifBlank { id },
            entryTitle = author.ifBlank { "YouTube" },
            coverUrl = avatar,
            episodeNumber = 1f,
            description = description.ifBlank { "YouTube Short" },
            genres = listOf("Shorts"),
            thumbnailUrl = videoThumb,
        )
    }

    private fun InnerTube.Entry.toSAnime(): SAnime = SAnime.create().apply {
        val videoUrl = InnerTube.watchUrl(this@toSAnime.id)
        val videoThumb = this@toSAnime.thumbnail.asAbsoluteUrl()
            .ifBlank { "https://i.ytimg.com/vi/${this@toSAnime.id}/hqdefault.jpg" }
        val channel = this@toSAnime.channelId?.takeIf { it.isNotBlank() }
        val hasChannel = channel != null ||
            this@toSAnime.author.isNotBlank() ||
            !this@toSAnime.authorUrl.isNullOrBlank()
        if (hasChannel) {
            this.url = channel?.let { InnerTube.channelUrl(it) }
                ?: this@toSAnime.authorUrl?.takeIf { it.isNotBlank() }
                ?: videoUrl
            this.title = this@toSAnime.author.ifBlank { this@toSAnime.title }.ifBlank { this@toSAnime.id }
            this.author = this@toSAnime.author
            this.thumbnail_url = this@toSAnime.authorAvatar.asAbsoluteUrl().ifBlank { videoThumb }
        } else {
            this.url = videoUrl
            this.title = this@toSAnime.title.ifBlank { this@toSAnime.id }
            this.author = this@toSAnime.author
            this.thumbnail_url = videoThumb
        }
        this.description = this@toSAnime.description
        this.genre = "Shorts"
    }

    private fun String?.asAbsoluteUrl(): String = when {
        this == null -> ""
        startsWith("//") -> "https:$this"
        else -> this
    }

    private fun JsonObject?.strOrNull(key: String): String? = this?.get(key)?.let { (it as? JsonPrimitive)?.contentOrNull }

    private data class ChannelInfo(
        val title: String,
        val avatar: String,
        val description: String,
    )

    companion object {
        private const val TAG = "Shorts"
        private const val CONSENT_COOKIE = "SOCS=CAESEwgDEgk0ODE3Nzk3NTQaAmVuIAEaBgiA_K-fBg"
        private const val HEADER_CHANNEL_ID = "X-Shorts-Channel-Id"

        private const val CHANNEL_HYDRATION_PARALLELISM = 4
        private const val MAX_CHANNEL_REBUILD_PAGES = 8
        private const val MAX_CHANNEL_EPISODE_PAGES = 4
        private const val FOLLOW_KEY_PREFIX = "follow:"
        private const val FOLLOWED_FEED_PROFILES = 3
        private const val MAX_FOLLOWING_FEED_PROFILES = 12
        private const val FOLLOWED_FEED_TIMEOUT_MS = 3500L
        private const val FOLLOWED_ITEMS_PER_PROFILE = 1
        private const val MAX_FOLLOWED_SUGGESTIONS = 3
        private const val FOLLOWED_SUGGESTION_SPACING = 5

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
