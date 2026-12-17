package eu.kanade.tachiyomi.animeextension.all.inbox

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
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
import kotlinx.serialization.json.jsonObject
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.concurrent.TimeUnit

/**
 * INbox: YouTube as an Aniyomi source, talking to the InnerTube API directly.
 *
 * A search hit can be a video, a playlist or a channel:
 * - videos are one series with a single episode;
 * - playlists and channels expand into one episode per video;
 * - every episode exposes muxed formats plus DASH (separate video + audio).
 */
class InBox :
    AnimeHttpSource(),
    ConfigurableAnimeSource {

    override val name = "INbox"
    override val lang = "all"
    override val id: Long = 4883267520314558307L
    override val supportsLatest = true
    override var baseUrl: String = InnerTube.BASE_URL

    private val preferences by getPreferencesLazy()

    private val includeMuxed: Boolean
        get() = preferences.getBoolean(PREF_MUXED_KEY, PREF_MUXED_DEFAULT)

    private val includeDash: Boolean
        get() = preferences.getBoolean(PREF_DASH_KEY, PREF_DASH_DEFAULT)

    private val fetchSubtitles: Boolean
        get() = preferences.getBoolean(PREF_SUBTITLES_KEY, PREF_SUBTITLES_DEFAULT)

    private val verifyStreams: Boolean
        get() = preferences.getBoolean(PREF_VERIFY_KEY, PREF_VERIFY_DEFAULT)

    private val preferredQuality: String
        get() = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

    private val preferredAudioLang: String
        get() = preferences.getString(PREF_AUDIO_LANG_KEY, PREF_AUDIO_LANG_DEFAULT) ?: PREF_AUDIO_LANG_DEFAULT

    private val preferredSubtitleLang: String
        get() = preferences.getString(PREF_SUBTITLE_LANG_KEY, PREF_SUBTITLE_LANG_DEFAULT)
            ?: PREF_SUBTITLE_LANG_DEFAULT

    private val preferredClient: String
        get() = preferences.getString(PREF_CLIENT_KEY, PREF_CLIENT_DEFAULT) ?: PREF_CLIENT_DEFAULT

    private val pageDash: Boolean
        get() = preferences.getBoolean(PREF_PAGE_DASH_KEY, PREF_PAGE_DASH_DEFAULT)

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
        // Must repeat the visitor the player body announces: the token's on the web
        // clients, the watch page's on VISIONOS, and none on IOS_PRODUCER/app clients.
        innerTube.visitorFor(spec)?.let { set("X-Goog-Visitor-Id", it) }
        set("Origin", InnerTube.BASE_URL)
        set("Referer", "${InnerTube.BASE_URL}/")
        add("Cookie", CONSENT_COOKIE)
    }.build()

    // ============================ Catalog ============================

    /**
     * Most watched videos of the year, in the person's language and country.
     *
     * Searching the word "trending" (what this used to do) answered with whatever
     * went viral in English, Arabic or Hindi, because that is what that word finds
     * from any region. YouTube's own Trending page is closed to logged-out clients
     * now, so the feed is built from the last thing the person searched for. Before
     * the first search it falls back to the music of the device's language, which
     * is what "popular" means to most people anyway.
     */
    override fun popularAnimeRequest(page: Int): Request = innerTube.feedRequest(FEED_POPULAR, page, popularQuery(), InnerTube.PARAMS_POPULAR)

    override fun popularAnimeParse(response: Response): AnimesPage = parseListing(response)

    /** What was uploaded this week for the same topic, so the list changes every day. */
    override fun latestUpdatesRequest(page: Int): Request = innerTube.feedRequest(FEED_LATEST, page, popularQuery(), InnerTube.PARAMS_WEEK)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseListing(response)

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val trimmed = query.trim()

        // Pasted links resolve straight to the matching series/video.
        extractPlaylistId(trimmed)?.let {
            return tagged(innerTube.playlistRequest(it), InnerTube.Kind.PLAYLIST, it)
        }
        extractChannelId(trimmed)?.let {
            return tagged(innerTube.channelVideosRequest(it), InnerTube.Kind.CHANNEL, it)
        }
        extractVideoId(trimmed)?.let { return innerTube.oembedRequest(it) }

        val filterList = if (filters.isNotEmpty()) filters else getFilterList()
        val typeState = (filterList.find { it is TypeFilter } as? TypeFilter)?.state ?: 0
        val sortState = (filterList.find { it is SortFilter } as? SortFilter)?.state ?: 0

        val params = when (typeState) {
            1 -> InnerTube.PARAMS_CHANNELS
            2 -> InnerTube.PARAMS_PLAYLISTS
            else -> when (sortState) {
                1 -> InnerTube.PARAMS_RECENT
                2 -> InnerTube.PARAMS_WEEK
                3 -> InnerTube.sortParams(2)
                else -> InnerTube.PARAMS_VIDEOS
            }
        }
        val text = trimmed.ifEmpty { InnerTube.defaultFeedQuery() }
        // Feeds the "Populares" tab: what the person looks for is a better guide
        // than the word "trending" ever was.
        if (trimmed.isNotEmpty()) rememberSearch(trimmed)
        return innerTube.feedRequest("search|$params|$text", page, text, params)
    }

    private fun popularQuery(): String {
        val last = preferences.getString(PREF_RECENT_SEARCHES, "")
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
        return last ?: InnerTube.defaultFeedQuery()
    }

    /** Keeps the latest searches, newest first, so "Populares" follows the person. */
    private fun rememberSearch(query: String) {
        val text = query.trim().take(MAX_REMEMBERED_SEARCH)
        if (text.length < 2) return
        val previous = preferences.getString(PREF_RECENT_SEARCHES, "")
            .orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(text, ignoreCase = true) }
            .toMutableList()
        previous.add(0, text)
        preferences.edit()
            .putString(PREF_RECENT_SEARCHES, previous.take(MAX_RECENT_SEARCHES).joinToString("\n"))
            .apply()
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        // A pasted playlist/channel becomes a single series instead of a grid of its videos.
        val kind = response.request.header(InnerTube.HEADER_TARGET)
        if (kind != null) {
            val targetUrl = response.request.header(InnerTube.HEADER_TARGET_URL).orEmpty()
            val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
            return AnimesPage(listOf(animeFromBody(kind, targetUrl, body)), false)
        }
        return parseListing(response)
    }

    /** Marks a request as belonging to one series so the parsers know what they are reading. */
    private fun tagged(request: Request, kind: InnerTube.Kind, id: String): Request = request.newBuilder()
        .header(InnerTube.HEADER_TARGET, kind.name)
        .header(InnerTube.HEADER_TARGET_URL, InnerTube.Target(kind, id).encode())
        .build()

    private fun parseListing(response: Response): AnimesPage {
        if (response.request.url.encodedPath.contains("/oembed")) {
            return AnimesPage(listOf(parseOembed(response)), false)
        }
        val feed = response.request.header(InnerTube.HEADER_FEED)
        val page = response.request.header(InnerTube.HEADER_PAGE)?.toIntOrNull() ?: 1
        val body = try {
            response.use { it.body.string() }.orEmpty()
        } catch (e: Exception) {
            Log.e(TAG, "Listing body failed", e)
            ""
        }
        val listing = innerTube.parseListing(body)
        if (listing.entries.isEmpty()) Log.d(TAG, "No entries in ${response.request.url.encodedPath}")
        // The continuation is the only way to ask for the rest of the list, so it is
        // kept here and the catalogue is told to keep scrolling.
        if (feed != null) innerTube.rememberFeedPage(feed, page, listing.continuation)
        return AnimesPage(listing.entries.map { it.toSAnime() }, feed != null && listing.continuation != null)
    }

    // ============================= Details =============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val target = decodeTarget(anime.url)
        val request = when (target.kind) {
            InnerTube.Kind.PLAYLIST -> innerTube.playlistRequest(target.id)
            InnerTube.Kind.CHANNEL -> innerTube.channelVideosRequest(target.id)
            // The real watch page, not the oEmbed JSON: the client's WebView button
            // opens this request, and nobody wants a page full of JSON.
            InnerTube.Kind.VIDEO -> innerTube.watchPageRequest(target.id)
        }
        return tagged(request, target.kind, target.id)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val kind = response.request.header(InnerTube.HEADER_TARGET)
        val targetUrl = response.request.header(InnerTube.HEADER_TARGET_URL).orEmpty()
        val body = response.use { runCatching { it.body.string() }.getOrNull() }.orEmpty()
        if (kind == null || kind == InnerTube.Kind.VIDEO.name) {
            return parseWatchPage(body, decodeTarget(targetUrl).id.ifBlank { response.request.url.toString() })
        }
        return animeFromBody(kind, targetUrl, body)
    }

    private fun animeFromBody(kind: String, targetUrl: String, body: String): SAnime {
        val metadata = innerTube.parseMetadata(body)
        val fallback = decodeTarget(targetUrl).id
        return SAnime.create().apply {
            url = targetUrl
            title = metadata?.title?.takeIf { it.isNotBlank() } ?: fallback
            author = metadata?.author.orEmpty()
            thumbnail_url = metadata?.thumbnail.asAbsoluteUrl()
            description = metadata?.description.orEmpty()
            genre = if (kind == InnerTube.Kind.CHANNEL.name) "YouTube channel" else "YouTube playlist"
        }
    }

    /** Pulls the fields we care about out of the watch page's Open Graph tags. */
    private fun parseWatchPage(body: String, fallbackVideoId: String): SAnime {
        val videoId = extractVideoId(fallbackVideoId) ?: fallbackVideoId
        val title = metaContent(body, "og:title")
            ?: Regex("<title>([^<]+)</title>").find(body)?.groupValues?.get(1)?.removeSuffix(" - YouTube")
            ?: videoId
        val thumbnail = metaContent(body, "og:image")
            ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        val description = metaContent(body, "og:description").orEmpty()
        val author = Regex("\"author\"\\s*:\\s*\"([^\"]+)\"").find(body)?.groupValues?.get(1).orEmpty()
        return SAnime.create().apply {
            url = InnerTube.watchUrl(videoId)
            this.title = title.htmlUnescape()
            this.author = author.htmlUnescape()
            thumbnail_url = thumbnail.asAbsoluteUrl()
            this.description = description.htmlUnescape()
            genre = "YouTube"
        }
    }

    private fun metaContent(html: String, property: String): String? = Regex(
        "<meta[^>]+(?:property|name)=[\"']" + Regex.escape(property) + "[\"'][^>]+content=[\"']([^\"']*)[\"']",
    ).find(html)?.groupValues?.get(1)
        ?: Regex(
            "<meta[^>]+content=[\"']([^\"']*)[\"'][^>]+(?:property|name)=[\"']" + Regex.escape(property) + "[\"']",
        ).find(html)?.groupValues?.get(1)

    private fun String.htmlUnescape(): String = replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")

    private fun parseOembed(response: Response): SAnime {
        val watchUrl = response.request.url.queryParameter("url").orEmpty()
        val videoId = extractVideoId(watchUrl)
            ?: extractVideoId(response.request.url.toString())
            ?: response.request.url.toString()
        val body = response.use { it.body.string() }.orEmpty()
        val obj = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            Log.e(TAG, "oEmbed parse failed for $videoId", e)
            JsonObject(emptyMap())
        }
        val title = obj.str("title") ?: videoId
        return SAnime.create().apply {
            url = InnerTube.watchUrl(videoId)
            this.title = title
            author = obj.str("author_name").orEmpty()
            thumbnail_url = obj.str("thumbnail_url").asAbsoluteUrl().ifBlank { "https://i.ytimg.com/vi/$videoId/hqdefault.jpg" }
            description = "YouTube video"
            genre = "YouTube"
        }
    }

    // ============================ Episodes =============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val target = decodeTarget(anime.url)
        return withContext(Dispatchers.IO) {
            when (target.kind) {
                InnerTube.Kind.VIDEO -> listOf(singleEpisode(anime, target.id))
                InnerTube.Kind.PLAYLIST -> collectEpisodes(innerTube.playlistRequest(target.id))
                InnerTube.Kind.CHANNEL -> collectEpisodes(innerTube.channelVideosRequest(target.id))
            }
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    private fun singleEpisode(anime: SAnime, videoId: String): SEpisode = SEpisode.create().apply {
        url = InnerTube.watchUrl(videoId)
        val title = anime.title.ifBlank { "Video" }
        // The app strips the series title from the episode name, so a name equal to
        // the title comes out empty and every download of a single video lands as
        // "(invalid)". The uploader keeps it apart and names the file after them.
        val author = anime.author.orEmpty().trim()
        name = if (author.isEmpty() || author.equals(title, ignoreCase = true)) videoId else author
        episode_number = 1F
    }

    /** Walks the browse continuations so playlists and channels expose their full listing. */
    private fun collectEpisodes(firstRequest: Request): List<SEpisode> {
        val seen = mutableSetOf<String>()
        val episodes = mutableListOf<SEpisode>()
        var request: Request? = firstRequest
        var pages = 0
        // A channel with thousands of videos would otherwise open on a blank screen for
        // minutes: past this budget the list is shown with whatever was read.
        val deadline = System.currentTimeMillis() + EPISODE_BUDGET_MS

        while (request != null && pages < MAX_PAGES && episodes.size < MAX_EPISODES &&
            System.currentTimeMillis() < deadline
        ) {
            val listing = try {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.e(TAG, "Episode page HTTP ${response.code}")
                        null
                    } else {
                        innerTube.parseListing(response.body.string().orEmpty())
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Episode page failed", e)
                null
            } ?: break

            for (entry in listing.entries) {
                if (entry.kind != InnerTube.Kind.VIDEO) continue
                if (!seen.add(entry.id)) continue
                episodes += SEpisode.create().apply {
                    url = InnerTube.watchUrl(entry.id)
                    name = entry.title.ifBlank { entry.id }
                    episode_number = episodes.size + 1F
                }
                if (episodes.size >= MAX_EPISODES) break
            }
            request = listing.continuation?.let { innerTube.continuationRequest(it) }
            pages++
        }
        Log.d(TAG, "Loaded ${episodes.size} episodes from $pages page(s)")
        return episodes
    }

    // ============================== Video ==============================

    override fun videoListRequest(episode: SEpisode): Request {
        val videoId = extractVideoId(episode.url) ?: episode.url
        return innerTube.playerRequest(videoId, innerTube.orderFor(preferredClient).first())
    }

    override fun videoListParse(response: Response): List<Video> {
        val videos = innerTube.resolvePlayer(
            response = response,
            includeDash = includeDash,
            includeMuxed = includeMuxed,
            fetchSubtitles = fetchSubtitles,
            preferredAudioLang = preferredAudioLang,
            preferredSubtitleLang = preferredSubtitleLang,
            preferredQuality = preferredQuality,
            preferredClient = preferredClient,
            verifyStreams = verifyStreams,
            pagePlayer = if (pageDash) { id -> pagePlayer.streams(id) } else null,
        )
        Log.d(TAG, "Resolved ${videos.size} videos")
        return videos
    }

    // ============================ Settings =============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // Plain preference widgets: the keiyoushi helpers render an empty screen
        // on some clients, and a settings page with no controls is worse than
        // a few extra lines here.
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_CLIENT_KEY
                title = "Preferred server/client"
                entries = PREF_CLIENT_ENTRIES
                entryValues = PREF_CLIENT_VALUES
                setDefaultValue(PREF_CLIENT_DEFAULT)
                summary = "%s"
            },
        )
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_QUALITY_KEY
                title = "Preferred quality"
                entries = PREF_QUALITY_ENTRIES
                entryValues = PREF_QUALITY_VALUES
                setDefaultValue(PREF_QUALITY_DEFAULT)
                summary = "%s"
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_MUXED_KEY
                title = "Show muxed streams (video + audio)"
                summary = "Already combined. Lower resolution, but the most compatible option."
                setDefaultValue(PREF_MUXED_DEFAULT)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_DASH_KEY
                title = "Show DASH (separate video + audio)"
                summary = "Up to 2160p with selectable audio, plus one audio-only entry per track to download songs without video."
                setDefaultValue(PREF_DASH_DEFAULT)
            },
        )
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_AUDIO_LANG_KEY
                title = "Audio language"
                entries = PREF_AUDIO_LANG_ENTRIES
                entryValues = PREF_AUDIO_LANG_VALUES
                setDefaultValue(PREF_AUDIO_LANG_DEFAULT)
                summary = "%s"
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_PAGE_DASH_KEY
                title = "Try the video page first (experimental)"
                summary = "Loads the watch page in a hidden WebView looking for links with a " +
                    "poToken. Usually slower and often empty; the local relay is used otherwise."
                setDefaultValue(PREF_PAGE_DASH_DEFAULT)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_VERIFY_KEY
                title = "Check streams before playing"
                summary = "Drops the YouTube links the device cannot play (HTTP 403) " +
                    "and falls back to muxed when everything else fails."
                setDefaultValue(PREF_VERIFY_DEFAULT)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_SUBTITLES_KEY
                title = "Fetch subtitles/CC"
                summary = "Load YouTube caption tracks when available."
                setDefaultValue(PREF_SUBTITLES_DEFAULT)
            },
        )
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_SUBTITLE_LANG_KEY
                title = "Subtitle language"
                entries = PREF_SUBTITLE_LANG_ENTRIES
                entryValues = PREF_SUBTITLE_LANG_VALUES
                setDefaultValue(PREF_SUBTITLE_LANG_DEFAULT)
                summary = "%s"
            },
        )
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_DIAG_KEY
                title = "DASH test: video ID or URL"
                summary = "%s"
                setDefaultValue("")
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_DIAG_RUN_KEY
                title = "Run the DASH test"
                summary = "Shows what the app and the hidden page get for that video"
                setDefaultValue(false)
                setOnPreferenceClickListener {
                    runDashTest(screen.context)
                    // Consume the click so the switch itself never flips.
                    true
                }
            },
        )
    }

    private fun runDashTest(context: android.content.Context) {
        val raw = preferences.getString(PREF_DIAG_KEY, "").orEmpty().trim()
        val videoId = extractVideoId(raw).orEmpty().ifBlank { raw }
        if (videoId.isBlank()) {
            AlertDialog.Builder(context)
                .setMessage("Escribe un ID o una URL de YouTube primero.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        Thread {
            val report = innerTube.diagnose(
                videoId = videoId,
                includeDash = includeDash,
                includeMuxed = includeMuxed,
                preferredAudioLang = preferredAudioLang,
                preferredQuality = preferredQuality,
                preferredClient = preferredClient,
                fetchSubtitles = fetchSubtitles,
                preferredSubtitleLang = preferredSubtitleLang,
                pagePlayer = if (pageDash) { id -> pagePlayer.streams(id) } else null,
            )
            Log.d("INbox", "DASH test\n$report")
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    AlertDialog.Builder(context)
                        .setTitle("DASH")
                        .setMessage(report)
                        .setPositiveButton("OK", null)
                        .setNeutralButton("Copiar") { _, _ -> copyReport(context, report) }
                        .setNegativeButton("Compartir") { _, _ -> shareReport(context, report) }
                        .show()
                }.onFailure {
                    // Some hosts hand the preference screen a context without a window.
                    Toast.makeText(context, report, Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    /** Puts the whole test in the clipboard: the report is too long to retype by hand. */
    private fun copyReport(context: Context, report: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            Toast.makeText(context, "No hay portapapeles", Toast.LENGTH_SHORT).show()
            return
        }
        clipboard.setPrimaryClip(ClipData.newPlainText("INbox DASH", report))
        Toast.makeText(context, "Informe copiado", Toast.LENGTH_SHORT).show()
    }

    /** Hands the report to any app that takes text (chat, notes, mail). */
    private fun shareReport(context: Context, report: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "INbox DASH")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        runCatching {
            context.startActivity(Intent.createChooser(intent, "Compartir informe"))
        }.onFailure {
            Toast.makeText(context, "No se pudo compartir", Toast.LENGTH_SHORT).show()
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        SortFilter(),
    )

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Search type",
            arrayOf("Videos", "Channels", "Playlists"),
        )

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Sort by",
            // YouTube ignores the "sortBy" field now, but the upload-date filter still
            // works: those two entries are what the "Recientes" tab uses.
            arrayOf("Relevance", "Uploaded today", "Uploaded this week", "View count"),
        )

    /** Some YouTube payloads use protocol-relative URLs, which Coil will not load. */
    private fun String?.asAbsoluteUrl(): String = when {
        this == null -> ""
        startsWith("//") -> "https:$this"
        else -> this
    }

    private fun InnerTube.Entry.toSAnime(): SAnime {
        val prefix = when (kind) {
            InnerTube.Kind.PLAYLIST -> "YouTube playlist"
            InnerTube.Kind.CHANNEL -> "YouTube channel"
            InnerTube.Kind.VIDEO -> "YouTube video"
        }
        val summary = buildString {
            append(prefix)
            if (description.isNotBlank()) append(" · ").append(description)
            if (author.isNotBlank()) append("\n").append(author)
        }
        return SAnime.create().apply {
            // Real watch URLs: the client's WebView button then opens the actual page.
            url = if (kind == InnerTube.Kind.VIDEO) InnerTube.watchUrl(id) else InnerTube.Target(kind, id).encode()
            title = this@toSAnime.title
            author = this@toSAnime.author
            thumbnail_url = this@toSAnime.thumbnail.asAbsoluteUrl()
            description = summary
            genre = "YouTube"
        }
    }

    companion object {
        private const val TAG = "INbox"

        private const val MAX_PAGES = 80
        private const val MAX_EPISODES = 2400

        /** How long a channel/playlist is walked before showing what was read. */
        private const val EPISODE_BUDGET_MS = 40_000L

        private const val FEED_POPULAR = "popular"
        private const val FEED_LATEST = "latest"

        /** Last searches, one per line, newest first. Feeds the "Populares" tab. */
        private const val PREF_RECENT_SEARCHES = "pref_recent_searches"
        private const val MAX_RECENT_SEARCHES = 5
        private const val MAX_REMEMBERED_SEARCH = 80

        private const val PREF_CLIENT_KEY = "pref_client"
        private const val PREF_CLIENT_DEFAULT = "auto"
        private val PREF_CLIENT_ENTRIES = arrayOf(
            "Auto (VISIONOS first)",
            "VISIONOS",
            "IOS_PRODUCER",
            "ANDROID",
            "IOS",
            "ANDROID_VR",
            "TVHTML5",
            "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            "WEB_EMBEDDED_PLAYER",
            "MWEB",
            "WEB",
        )
        private val PREF_CLIENT_VALUES = arrayOf(
            "auto",
            "VISIONOS",
            "IOS_PRODUCER",
            "ANDROID",
            "IOS",
            "ANDROID_VR",
            "TVHTML5",
            "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
            "WEB_EMBEDDED_PLAYER",
            "MWEB",
            "WEB",
        )

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf(
            "Automatic",
            "Highest available",
            "2160p (4K)",
            "1440p (2K)",
            "1080p",
            "720p",
            "480p",
            "360p",
            "Lowest available",
        )
        private val PREF_QUALITY_VALUES = arrayOf(
            "auto",
            "highest",
            "2160",
            "1440",
            "1080",
            "720",
            "480",
            "360",
            "lowest",
        )

        private const val PREF_MUXED_KEY = "pref_muxed"
        private const val PREF_MUXED_DEFAULT = true

        private const val PREF_DASH_KEY = "pref_dash"
        private const val PREF_DASH_DEFAULT = true

        private const val PREF_PAGE_DASH_KEY = "pref_page_dash"
        private const val PREF_PAGE_DASH_DEFAULT = false

        private const val PREF_VERIFY_KEY = "pref_verify"
        private const val PREF_VERIFY_DEFAULT = true

        private const val PREF_SUBTITLES_KEY = "pref_subs"
        private const val PREF_SUBTITLES_DEFAULT = true

        private const val PREF_DIAG_KEY = "pref_diag_video"
        private const val PREF_DIAG_RUN_KEY = "pref_diag_run"

        private const val PREF_SUBTITLE_LANG_KEY = "pref_sub_lang"
        private const val PREF_SUBTITLE_LANG_DEFAULT = "auto"
        private val PREF_SUBTITLE_LANG_ENTRIES = arrayOf("Auto", "English", "Spanish", "Japanese", "All")
        private val PREF_SUBTITLE_LANG_VALUES = arrayOf("auto", "en", "es", "ja", "all")

        private const val PREF_AUDIO_LANG_KEY = "pref_audio_lang"
        private const val PREF_AUDIO_LANG_DEFAULT = "original"
        private val PREF_AUDIO_LANG_ENTRIES = arrayOf("Original", "Spanish", "English", "Japanese", "All")
        private val PREF_AUDIO_LANG_VALUES = arrayOf("original", "es", "en", "ja", "all")

        private const val CONSENT_COOKIE = "SOCS=CAESEwgDEgk0ODE3Nzk3NTQaAmVuIAEaBgiA_K-fBg"
    }
}
