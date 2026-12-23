package eu.kanade.tachiyomi.animeextension.all.twbox

import android.net.Uri
import android.text.InputType
import android.util.Log
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * TWbox: X/Twitter videos as a normal Aniyomi/ExtYomi video source.
 *
 * X closed its public search and timeline APIs to logged-out clients. This source uses the
 * public, documented FxTwitter API v2 (api.fxtwitter.com) instead:
 *
 * - `GET /2/profile/id:<userId>/media` lists a user's posts with media, with cursor pagination.
 *   Numeric ids are stable; handle lookups (`/2/profile/<handle>`) fail intermittently upstream,
 *   so the catalogue ships with numeric ids and cached handle→id resolutions.
 * - `GET /2/status/<id>` resolves one post and carries the direct `video.twimg.com` MP4/HLS URLs.
 * - Media are separated by kind: `media.videos` (video + GIF) is playable, `media.photos` is
 *   image-only. Image-only posts never enter Populares/Recientes/@cuenta results; opening one by
 *   direct link shows an informational entry (no episodes) instead of a broken video.
 * - Text search is not offered by the public API ("Search posts: unavailable", HTTP 503). A
 *   multi-word query filters the catalogue posts already downloaded (small JSON cache in the
 *   app cache directory); otherwise the search box accepts a post link/ID, a profile link or
 *   `@handle`.
 */
class TwBox :
    AnimeHttpSource(),
    ConfigurableAnimeSource {

    override val name = "TWbox"
    override val lang = "all"
    override val id: Long = 3371226858326243875L
    override val supportsLatest = true
    override var baseUrl: String = "https://x.com"

    private val preferences by getPreferencesLazy()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", UA)
        .set("Accept", "application/json")

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .addInterceptor(TwboxLocalInterceptor())
            .addInterceptor(FxRetryInterceptor())
            .build()
    }

    // mpv/ffmpeg fetch the CDN files; the signed URLs work without cookies, with a browser UA.
    private val mediaHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", UA)
            .add("Referer", "$baseUrl/")
            .add("Accept", "*/*")
            .build()
    }

    // ============================ Catalogue ============================

    override fun popularAnimeRequest(page: Int): Request = feedRequest(page, MODE_POPULAR)

    override fun popularAnimeParse(response: Response): AnimesPage = parseFeed(response, MODE_POPULAR)

    override fun latestUpdatesRequest(page: Int): Request = feedRequest(page, MODE_LATEST)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseFeed(response, MODE_LATEST)

    /**
     * One catalogue page per configured account: Populares sorts its latest videos by likes,
     * Recientes keeps them newest-first. Pages walk the account list in order, skipping accounts
     * whose recent media contains no playable video (for example a photo-only account).
     */
    private fun feedRequest(page: Int, mode: String): Request {
        val pageNo = page.coerceAtLeast(1)
        val accounts = catalogAccounts()
        val stored = if (pageNo <= 1) null else feedIndex(mode, accounts, pageNo)
        val rawIndex = stored ?: (pageNo - 1)
        val index = ((rawIndex % accounts.size) + accounts.size) % accounts.size
        val account = accounts[index]
        val url = fxMediaUrl(account.target, count = MEDIA_PAGE_COUNT)
        Log.d(TAG, "feed $mode p$pageNo -> cuenta #$index ${account.target}")
        return apiGet(url).newBuilder()
            .header(HEADER_MODE, mode)
            .header(HEADER_PAGE, pageNo.toString())
            .header(HEADER_ACCOUNT_INDEX, index.toString())
            .build()
    }

    private fun parseFeed(response: Response, mode: String): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        val index = request.header(HEADER_ACCOUNT_INDEX)?.toIntOrNull() ?: (page - 1)
        val accounts = catalogAccounts()
        val body = response.use { it.body.string() }
        val first = parseFxMediaPage(body)
            ?: throw Exception("FxTwitter devolvió una respuesta no válida (HTTP ${response.code}).")
        val includeGifs = includeGifs()
        val hideSensitive = hideSensitive()
        val statuses = first.results.toMutableList()
        first.results.forEach(::rememberStatus)
        cachePosts(first.results)

        var lastIndex = index
        var extra = 0
        val maxExtra = minOf(MAX_FEED_ACCOUNT_SKIPS, accounts.size - 1)
        while (lastIndex + 1 < accounts.size && extra < maxExtra &&
            filterStatuses(statuses, includeGifs, hideSensitive).isEmpty()
        ) {
            extra++
            lastIndex++
            val fetched = fetchMediaPage(accounts[lastIndex].target) ?: break
            fetched.results.forEach(::rememberStatus)
            cachePosts(fetched.results)
            statuses += fetched.results
        }

        val next = lastIndex + 1
        saveFeedIndex(mode, accounts, page + 1, if (next in accounts.indices) next else null)
        val entries = entriesFor(statuses, mode, includeGifs, hideSensitive)
            .take(FEED_PAGE_LIMIT)
            .map { animeFromStatus(it) }
        Log.d(
            TAG,
            "feed $mode p$page: cuenta #$lastIndex, ${first.results.size} con medios, " +
                "${entries.size} vídeos mostrados, más=${next in accounts.indices}",
        )
        return AnimesPage(entries, next in accounts.indices)
    }

    private fun entriesFor(
        statuses: List<FxStatus>,
        mode: String,
        includeGifs: Boolean,
        hideSensitive: Boolean,
    ): List<FxStatus> {
        val filtered = filterStatuses(statuses, includeGifs, hideSensitive)
        val sorted = when (mode) {
            MODE_POPULAR -> filtered.sortedWith(
                compareByDescending<FxStatus> { popularity(it) }
                    .thenByDescending { it.created_timestamp ?: 0L },
            )
            else -> filtered.sortedByDescending { it.created_timestamp ?: 0L }
        }
        return sorted.distinctBy { it.id }
    }

    private fun filterStatuses(
        statuses: List<FxStatus>,
        includeGifs: Boolean,
        hideSensitive: Boolean,
    ): List<FxStatus> = statuses.filter { isCatalogCandidate(it, includeGifs, hideSensitive) }

    private fun isCatalogCandidate(
        status: FxStatus,
        includeGifs: Boolean,
        hideSensitive: Boolean,
    ): Boolean {
        if (status.id.isBlank()) return false
        if (hideSensitive && status.possibly_sensitive == true) return false
        val videos = status.playableVideos
        if (videos.isEmpty()) return false
        if (!includeGifs && videos.none { it.type == "video" }) return false
        return true
    }

    private fun popularity(status: FxStatus): Long = (status.likes ?: 0L) +
        3L * (status.reposts ?: 0L) +
        2L * (status.quotes ?: 0L) +
        (status.views ?: 0L) / 50L

    // ============================== Search ==============================

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val pageNo = page.coerceAtLeast(1)
        val trimmed = query.trim()

        // A post link or numeric ID resolves straight to that post (videos, or an image-only entry).
        extractStatusId(trimmed)?.let { id ->
            return apiGet(fxStatusUrl(id)).newBuilder()
                .header(HEADER_MODE, MODE_STATUS)
                .header(HEADER_PAGE, pageNo.toString())
                .build()
        }

        // @handle or x.com/<handle>[/media]: list that account's recent videos.
        extractProfileHandle(trimmed)?.let { handle ->
            return profileSearchRequest(handle, pageNo)
        }

        // A bare word that matches a configured account (for example "nasa") opens its videos.
        // Unknown bare words are text searches over the saved catalogue index, because trying a
        // handle lookup would turn a normal word into an HTTP 404 from FxTwitter.
        if (BARE_HANDLE_REGEX.matches(trimmed)) {
            resolveHandleToId(trimmed)?.let {
                return profileSearchRequest(trimmed, pageNo)
            }
        }

        return localSearchRequest(pageNo, trimmed)
    }

    override fun searchAnimeParse(response: Response): AnimesPage = when (response.request.header(HEADER_MODE)) {
        MODE_STATUS -> parseStatusSearch(response)
        MODE_PROFILE -> parseProfileResponse(response)
        MODE_TEXT -> parseLocalSearch(response)
        else -> AnimesPage(emptyList(), false)
    }

    private fun parseStatusSearch(response: Response): AnimesPage {
        val body = response.use { it.body.string() }
        val parsed = parseFxStatusResponse(body)
        val status = parsed?.status ?: throw Exception(
            "FxTwitter no devolvió la publicación (${parsed?.message ?: "HTTP ${response.code}"}).",
        )
        if (status.id.isBlank()) throw Exception("La publicación no tiene ID.")
        rememberStatus(status)
        cachePosts(listOf(status))
        return AnimesPage(listOf(animeFromStatus(status)), false)
    }

    private fun profileSearchRequest(handle: String, page: Int): Request {
        val clean = handle.removePrefix("@").trim()
        val cursor = if (page <= 1) null else profileCursor(clean, page)
        val target = resolveHandleToId(clean)?.let { "id:$it" } ?: clean
        val url = fxMediaUrl(target, cursor = cursor, count = MEDIA_PAGE_COUNT)
        Log.d(TAG, "búsqueda @$clean p$page -> ${target.ifBlank { "?" }} cursor=${!cursor.isNullOrEmpty()}")
        return apiGet(url).newBuilder()
            .header(HEADER_MODE, MODE_PROFILE)
            .header(HEADER_HANDLE, clean)
            .header(HEADER_PAGE, page.toString())
            .build()
    }

    private fun parseProfileResponse(response: Response): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        val handle = request.header(HEADER_HANDLE).orEmpty()
        val target = request.url.pathSegments.getOrNull(2).orEmpty()
        val includeGifs = includeGifs()
        val hideSensitive = hideSensitive()
        val body = response.use { it.body.string() }
        val first = parseFxMediaPage(body)
            ?: throw Exception("FxTwitter devolvió una respuesta no válida (HTTP ${response.code}).")
        var results = first.results
        var nextCursor = first.cursor?.bottom
        var skips = 0
        // A media page can be all photos (or a mix with zero videos). Walk a few pages so the
        // account's first answer is not an empty grid when videos exist a page deeper.
        while (filterStatuses(results, includeGifs, hideSensitive).isEmpty() &&
            !nextCursor.isNullOrEmpty() && skips < MAX_EMPTY_PAGE_SKIPS && target.isNotEmpty()
        ) {
            skips++
            val next = fetchMediaPage(target, nextCursor) ?: break
            results = next.results
            nextCursor = next.cursor?.bottom
        }
        results.forEach(::rememberStatus)
        cachePosts(results)
        if (handle.isNotBlank()) {
            val author = results.firstOrNull {
                it.author?.screen_name?.equals(handle, ignoreCase = true) == true
            }?.author
            author?.id?.takeIf { it.isNotBlank() }?.let { rememberHandleId(handle, it) }
        }
        val entries = filterStatuses(results, includeGifs, hideSensitive)
            .distinctBy { it.id }
            .sortedByDescending { it.created_timestamp ?: 0L }
            .map { animeFromStatus(it) }
        val next = nextCursor
        if (handle.isNotBlank()) {
            saveProfileCursor(handle, page + 1, next)
        }
        Log.d(
            TAG,
            "búsqueda @$handle p$page (saltos=$skips): ${results.size} con medios, " +
                "${entries.size} vídeos, más=${!next.isNullOrEmpty()}",
        )
        return AnimesPage(entries, !next.isNullOrEmpty())
    }

    private fun localSearchRequest(page: Int, query: String): Request {
        // Intercepted locally (TwboxLocalInterceptor): this search only walks the catalogue index
        // saved by the feed parsers. It must not spend network or FxTwitter requests; ExtYomi's
        // Home calls search with its recommendation titles.
        return GET("https://$TWBOX_LOCAL_HOST/search", headers).newBuilder()
            .header(HEADER_MODE, MODE_TEXT)
            .header(HEADER_PAGE, page.toString())
            .header(HEADER_QUERY, Uri.encode(query.take(MAX_LOCAL_QUERY)))
            .build()
    }

    private fun parseLocalSearch(response: Response): AnimesPage {
        val page = response.request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        response.close()
        if (page > 1) return AnimesPage(emptyList(), false)
        val query = Uri.decode(response.request.header(HEADER_QUERY).orEmpty()).trim()
        val tokens = query.split(TOKEN_SPLIT_REGEX)
            .map { it.trim().removePrefix("#").lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return AnimesPage(emptyList(), false)
        val includeGifs = includeGifs()
        val hideSensitive = hideSensitive()
        val posts = cachedPosts()
        val matches = posts
            .asSequence()
            .filter { !(hideSensitive && it.sensitive) }
            .filter { includeGifs || it.hasVideo }
            .filter { post ->
                val haystack = post.searchText.lowercase(Locale.US)
                tokens.all { haystack.contains(it) }
            }
            .sortedByDescending { it.created }
            .distinctBy { it.id }
            .take(LOCAL_SEARCH_LIMIT)
            .map { cachedPostToAnime(it) }
            .toList()
        // No fake "notice" entry on zero matches: the Home feed searches sources with AniList
        // recommendation titles, and an invented card would show up as a bogus result.
        if (matches.isNotEmpty()) {
            Log.d(TAG, "búsqueda local '$query' -> ${matches.size} de ${posts.size} en caché")
        }
        return AnimesPage(matches, false)
    }

    // ============================== Details =============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val id = extractStatusId(anime.url)
            ?: throw Exception("URL de publicación no válida: ${anime.url}")
        return apiGet(fxStatusUrl(id)).newBuilder()
            .header(HEADER_MODE, MODE_STATUS)
            .build()
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val body = response.use { it.body.string() }
        val parsed = parseFxStatusResponse(body)
        val status = parsed?.status ?: throw Exception(
            "FxTwitter no devolvió la publicación (${parsed?.message ?: "HTTP ${response.code}"}).",
        )
        rememberStatus(status)
        cachePosts(listOf(status))
        return animeFromStatus(status)
    }

    private fun animeFromStatus(status: FxStatus): SAnime {
        val videos = status.playableVideos
        val photos = status.photos
        val handle = status.handle
        return SAnime.create().apply {
            url = statusPageUrl(status)
            title = titleOf(status, videos.isNotEmpty(), photos.isNotEmpty())
            author = when {
                handle.isNotBlank() -> "@$handle"
                else -> status.author?.name.orEmpty()
            }
            thumbnail_url = status.thumbnail.orEmpty()
            description = descriptionOf(status, videos, photos)
            genre = genreOf(videos, photos)
            initialized = true
        }
    }

    private fun titleOf(status: FxStatus, hasVideos: Boolean, hasPhotos: Boolean): String {
        val handle = status.handle
        val who = if (handle.isNotBlank()) "@$handle" else "X"
        val fallback = when {
            hasVideos -> "Vídeo de $who"
            hasPhotos -> "Imágenes de $who"
            else -> "Publicación de $who"
        }
        val text = cleanText(status.text)
        if (text.isEmpty()) return fallback
        return if (text.length <= TITLE_MAX) text else text.take(TITLE_MAX - 1).trimEnd() + "…"
    }

    private fun descriptionOf(
        status: FxStatus,
        videos: List<FxMediaItem>,
        photos: List<FxMediaItem>,
    ): String = buildString {
        val text = status.text.trim()
        if (text.isNotEmpty()) append(text).append("\n\n")

        status.author?.let { a ->
            val name = a.name.takeIf { it.isNotBlank() } ?: a.screen_name
            if (name.isNotBlank()) append(name)
            if (a.screen_name.isNotBlank()) append(" (@").append(a.screen_name).append(')')
            a.followers?.let { append(" · ").append(formatCount(it)).append(" seguidores") }
            append('\n')
        }
        status.created_timestamp?.let { ts ->
            append("Fecha: ").append(formatDate(ts)).append('\n')
        }
        val stats = buildList {
            status.likes?.let { add("${formatCount(it)} me gusta") }
            status.reposts?.let { add("${formatCount(it)} reposts") }
            status.quotes?.let { add("${formatCount(it)} citas") }
            status.replies?.let { add("${formatCount(it)} respuestas") }
            status.views?.let { add("${formatCount(it)} vistas") }
        }
        if (stats.isNotEmpty()) append(stats.joinToString(" · ")).append('\n')
        append("Medios: ").append(mediaSummary(videos, photos)).append('\n')

        if (videos.isNotEmpty() && photos.isNotEmpty()) {
            append("Nota: la publicación también trae ").append(photos.size)
                .append(if (photos.size == 1) " imagen" else " imágenes")
                .append("; esta extensión solo reproduce la parte de vídeo.\n")
        }
        if (videos.isEmpty() && photos.isNotEmpty()) {
            append("\nEsta publicación solo tiene imágenes: esta extensión es de vídeo y no las reproduce.\n")
            photos.forEachIndexed { i, photo ->
                append("Imagen ").append(i + 1).append(": ").append(photo.url).append('\n')
            }
        }
        if (videos.isEmpty() && photos.isEmpty()) {
            append("\nEsta publicación no contiene vídeo ni imágenes.\n")
        }
        append('\n').append(statusPageUrl(status))
    }

    private fun mediaSummary(videos: List<FxMediaItem>, photos: List<FxMediaItem>): String {
        val parts = mutableListOf<String>()
        val realVideos = videos.count { it.type == "video" }
        val gifs = videos.count { it.type == "gif" }
        if (realVideos > 0) parts += if (realVideos == 1) "1 vídeo" else "$realVideos vídeos"
        if (gifs > 0) parts += if (gifs == 1) "1 GIF" else "$gifs GIF"
        if (photos.isNotEmpty()) parts += if (photos.size == 1) "1 imagen" else "${photos.size} imágenes"
        return if (parts.isEmpty()) "ninguno" else parts.joinToString(" + ")
    }

    private fun genreOf(videos: List<FxMediaItem>, photos: List<FxMediaItem>): String {
        val hasVideo = videos.any { it.type == "video" }
        val hasGif = videos.any { it.type == "gif" }
        return when {
            hasVideo && hasGif && photos.isNotEmpty() -> "Vídeo + GIF + imágenes"
            hasVideo && hasGif -> "Vídeo + GIF"
            hasVideo && photos.isNotEmpty() -> "Vídeo + imágenes"
            hasVideo -> "Vídeo"
            hasGif && photos.isNotEmpty() -> "GIF + imágenes"
            hasGif -> "GIF"
            photos.isNotEmpty() -> "Solo imágenes"
            else -> "Sin medios"
        }
    }

    // ============================== Episodes ============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> = withContext(Dispatchers.IO) {
        val id = extractStatusId(anime.url) ?: run {
            Log.w(TAG, "getEpisodeList sin ID: ${anime.url}")
            return@withContext emptyList()
        }
        val status = cachedStatus(id) ?: fetchStatus(id)
            ?: throw Exception("No se pudo consultar la publicación $id en FxTwitter.")
        val videos = status.playableVideos
        if (videos.isEmpty()) {
            Log.d(TAG, "publicación $id sin vídeo: ${mediaSummary(videos, status.photos)}")
            return@withContext emptyList()
        }
        val handle = status.handle.ifBlank { handleFromStatusUrl(anime.url) }
        val base = statusPageUrl(status)
        videos.mapIndexed { index, item ->
            SEpisode.create().apply {
                url = "$base#v$index"
                name = episodeName(item, index, videos.size, handle)
                episode_number = (index + 1).toFloat()
                date_upload = (status.created_timestamp ?: 0L) * 1000L
                scanlator = status.author?.name.orEmpty()
            }
        }
    }

    override fun episodeListParse(response: Response): List<SEpisode> = throw UnsupportedOperationException()

    private fun episodeName(item: FxMediaItem, index: Int, total: Int, handle: String): String {
        val base = if (item.type == "gif") "GIF" else "Vídeo"
        val numbered = if (total > 1) "$base ${index + 1}" else base
        // The app strips the series title from the episode name; keeping the author in the name
        // prevents a tweet whose text is just "Vídeo" from leaving an empty download filename.
        return if (handle.isNotBlank()) "$numbered · @$handle" else numbered
    }

    private fun fetchStatus(id: String): FxStatus? = try {
        client.newCall(apiGet(fxStatusUrl(id))).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w(TAG, "status $id -> HTTP ${response.code}")
                null
            } else {
                val status = parseFxStatusResponse(response.body.string())?.status
                if (status != null) rememberStatus(status)
                status
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "status $id: fallo de red", e)
        null
    }

    // ================================ Video =============================

    override fun videoListRequest(episode: SEpisode): Request {
        val ref = extractEpisodeRef(episode.url)
        val id = ref?.first ?: episode.url
        val index = ref?.second ?: 0
        return apiGet(fxStatusUrl(id)).newBuilder()
            .header(HEADER_VIDEO_INDEX, index.toString())
            .build()
    }

    override fun videoListParse(response: Response): List<Video> {
        val index = response.request.header(HEADER_VIDEO_INDEX)?.toIntOrNull() ?: 0
        val body = response.use { it.body.string() }
        val parsed = parseFxStatusResponse(body)
        val status = parsed?.status ?: throw Exception(
            "FxTwitter no devolvió la publicación (${parsed?.message ?: "HTTP ${response.code}"}).",
        )
        rememberStatus(status)
        val items = status.playableVideos
        val item = items.getOrNull(index) ?: items.firstOrNull()
            ?: throw Exception("La publicación no tiene vídeos reproducibles.")
        val videos = buildVideoList(item)
        if (videos.isEmpty()) throw Exception("La publicación no ofrece formatos de vídeo reproducibles.")
        Log.d(TAG, "vídeo ${status.id} #$index (${item.type}) -> ${videos.size} calidad(es)")
        return videos
    }

    private fun buildVideoList(item: FxMediaItem): List<Video> {
        val raw = mutableListOf<FxFormat>()
        raw += item.formats
        if (item.url.isHttpUrl() && raw.none { it.url == item.url }) {
            raw += FxFormat(url = item.url)
        }
        val seen = mutableSetOf<String>()
        val candidates = raw.mapNotNull { format ->
            val url = format.url.trim()
            if (!url.isHttpUrl() || !seen.add(url)) return@mapNotNull null
            val container = format.container?.lowercase(Locale.US).orEmpty()
            val codec = format.codec?.lowercase(Locale.US).orEmpty()
            val path = url.substringBefore('?')
            val isMp4 = container == "mp4" || (container.isEmpty() && path.endsWith(".mp4", ignoreCase = true))
            val isHls = container == "m3u8" || path.endsWith(".m3u8", ignoreCase = true)
            val isH264 = when {
                codec.isNotEmpty() -> codec == "h264" || codec.startsWith("avc")
                path.contains("/avc1/", ignoreCase = true) || path.contains("avc1", ignoreCase = true) -> true
                // FxTwitter's progressive MP4 variants are H.264 when the codec field is absent.
                isMp4 -> true
                else -> false
            }
            val kind = when {
                isMp4 && isH264 -> KIND_MP4_H264
                isMp4 -> KIND_MP4_OTHER
                isHls -> KIND_HLS
                else -> KIND_OTHER
            }
            val height = shortSideOf(format, url)
            val label = when {
                item.type == "gif" && raw.size <= 1 -> "GIF"
                isHls -> "HLS (adaptativo)" + if (codec.isNotEmpty() && !isH264) " · ${codecLabel(codec)}" else ""
                height != null && height > 0 -> "${height}p" + if (kind == KIND_MP4_OTHER && codec.isNotEmpty()) " · ${codecLabel(codec)}" else ""
                kind == KIND_MP4_OTHER && codec.isNotEmpty() -> "MP4 · ${codecLabel(codec)}"
                item.type == "gif" -> "GIF"
                else -> "MP4"
            }
            VideoCandidate(url, kind, format.bitrate ?: 0L, label)
        }
        val sorted = candidates.sortedWith(
            compareBy<VideoCandidate> { it.kind }.thenByDescending { it.bitrate },
        )
        return sorted.map { c -> Video(c.url, c.label, c.url, mediaHeaders) }
    }

    private fun shortSideOf(format: FxFormat, url: String): Int? {
        val w = format.width ?: 0
        val h = format.height ?: 0
        if (w > 0 && h > 0) return minOf(w, h)
        val match = RESOLUTION_PATH_REGEX.find(url) ?: return null
        val mw = match.groupValues[1].toIntOrNull() ?: return null
        val mh = match.groupValues[2].toIntOrNull() ?: return null
        return if (mw > 0 && mh > 0) minOf(mw, mh) else null
    }

    private fun codecLabel(codec: String): String = when {
        codec.startsWith("hvc") || codec.startsWith("hev") -> "HEVC"
        codec == "av1" || codec.startsWith("av01") -> "AV1"
        codec == "vp9" || codec.startsWith("vp09") -> "VP9"
        codec == "h264" || codec.startsWith("avc") -> "H.264"
        else -> codec
    }

    private data class VideoCandidate(
        val url: String,
        val kind: Int,
        val bitrate: Long,
        val label: String,
    )

    // ============================== Accounts ============================

    private data class CatalogAccount(val target: String, val handle: String?)

    private fun catalogAccounts(): List<CatalogAccount> {
        val raw = preferences.getString(PREF_ACCOUNTS_KEY, null).orEmpty()
        if (raw.isBlank()) return parseAccounts(DEFAULT_ACCOUNTS)
        return parseAccounts(raw).ifEmpty { parseAccounts(DEFAULT_ACCOUNTS) }
    }

    private fun parseAccounts(raw: String): List<CatalogAccount> {
        val out = mutableListOf<CatalogAccount>()
        val seen = mutableSetOf<String>()
        raw.lineSequence().forEach { line ->
            val spec = line.substringBefore('#').trim()
            if (spec.isEmpty()) return@forEach
            val noAt = spec.removePrefix("@").trim()
            val idMatch = ID_SPEC_REGEX.matchEntire(noAt)
            if (idMatch != null) {
                val target = "id:${idMatch.groupValues[1]}"
                if (seen.add(target.lowercase(Locale.US))) {
                    out += CatalogAccount(target, null)
                }
                return@forEach
            }
            val handle = when {
                BARE_HANDLE_REGEX.matches(noAt) -> noAt
                else -> extractProfileHandle(spec)
            } ?: return@forEach
            val target = resolveHandleToId(handle)?.let { "id:$it" } ?: handle
            if (seen.add(target.lowercase(Locale.US))) {
                out += CatalogAccount(target, handle)
            }
        }
        return out.take(MAX_ACCOUNTS)
    }

    private val defaultHandleIds: Map<String, String> by lazy {
        DEFAULT_ACCOUNTS.lineSequence().mapNotNull { line ->
            val before = line.substringBefore('#').trim()
            val comment = line.substringAfter('#', "").trim()
            val match = ID_SPEC_REGEX.matchEntire(before) ?: return@mapNotNull null
            val handle = comment.takeWhile { it.isLetterOrDigit() || it == '_' }
            if (handle.length in 1..15) {
                handle.lowercase(Locale.US) to match.groupValues[1]
            } else {
                null
            }
        }.toMap()
    }

    private fun resolveHandleToId(handle: String): String? {
        val key = handle.removePrefix("@").trim().lowercase(Locale.US)
        if (key.isEmpty()) return null
        defaultHandleIds[key]?.let { return it }
        val cached = preferences.getString(PREF_HANDLE_IDS_KEY, "").orEmpty()
        for (line in cached.lineSequence()) {
            val sep = line.indexOf('=')
            if (sep > 0 && line.substring(0, sep).trim().equals(key, ignoreCase = true)) {
                return line.substring(sep + 1).trim().takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    @Synchronized
    private fun rememberHandleId(handle: String, id: String) {
        val key = handle.removePrefix("@").trim().lowercase(Locale.US)
        if (key.isEmpty() || id.isBlank() || resolveHandleToId(key) != null) return
        val previous = preferences.getString(PREF_HANDLE_IDS_KEY, "").orEmpty().trim()
        val updated = if (previous.isEmpty()) "$key=$id" else "$previous\n$key=$id"
        preferences.edit().putString(PREF_HANDLE_IDS_KEY, updated).apply()
    }

    // ============================== Helpers =============================

    private fun apiGet(url: HttpUrl): Request = GET(url.toString(), headers)

    private fun extractStatusId(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        STATUS_URL_REGEX.find(trimmed)?.let { return it.groupValues[1] }
        STATUS_PATH_REGEX.find(trimmed)?.let { return it.groupValues[1] }
        if (BARE_STATUS_ID_REGEX.matches(trimmed)) return trimmed
        return null
    }

    private fun extractProfileHandle(text: String): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        AT_HANDLE_REGEX.matchEntire(trimmed)?.let { return it.groupValues[1] }
        PROFILE_URL_REGEX.matchEntire(trimmed)?.let { match ->
            val handle = match.groupValues[1]
            if (handle.lowercase(Locale.US) !in RESERVED_PROFILE_PATHS) return handle
        }
        return null
    }

    private fun extractEpisodeRef(url: String): Pair<String, Int>? {
        val id = extractStatusId(url) ?: return null
        val index = EPISODE_INDEX_REGEX.find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0
        return id to index.coerceAtLeast(0)
    }

    private fun statusPageUrl(status: FxStatus): String {
        if (status.id.isBlank()) return status.url.ifBlank { baseUrl }
        val handle = status.handle.ifBlank { "i" }
        return "$baseUrl/$handle/status/${status.id}"
    }

    private fun handleFromStatusUrl(url: String): String {
        val match = URL_HANDLE_REGEX.find(url) ?: return ""
        val handle = match.groupValues[1]
        return if (handle.equals("i", ignoreCase = true)) "" else handle
    }

    private fun profileCursorKey(handle: String, page: Int): String = "cursor_${handle.removePrefix("@").lowercase(Locale.US)}_$page"

    private fun profileCursor(handle: String, page: Int): String? = preferences.getString(profileCursorKey(handle, page), null)?.takeIf { it.isNotEmpty() }

    private fun saveProfileCursor(handle: String, page: Int, cursor: String?) {
        val key = profileCursorKey(handle, page)
        val editor = preferences.edit()
        if (cursor.isNullOrEmpty()) editor.remove(key) else editor.putString(key, cursor)
        editor.apply()
    }

    private fun accountsFingerprint(accounts: List<CatalogAccount>): Int = accounts.joinToString("|") { it.target }.hashCode()

    private fun feedIndexKey(mode: String, accounts: List<CatalogAccount>, page: Int): String = "feed_${mode}_${accountsFingerprint(accounts)}_$page"

    private fun feedIndex(mode: String, accounts: List<CatalogAccount>, page: Int): Int? = preferences.getInt(feedIndexKey(mode, accounts, page), -1).takeIf { it >= 0 }

    private fun saveFeedIndex(mode: String, accounts: List<CatalogAccount>, page: Int, index: Int?) {
        val key = feedIndexKey(mode, accounts, page)
        val editor = preferences.edit()
        if (index == null) editor.remove(key) else editor.putInt(key, index)
        editor.apply()
    }

    private fun rememberStatus(status: FxStatus) {
        if (status.id.isBlank()) return
        synchronized(statusCache) { statusCache[status.id] = status }
    }

    private fun cachedStatus(id: String): FxStatus? = synchronized(statusCache) { statusCache[id] }

    // ============================ Catalogue cache ======================

    private fun cachedPostOf(status: FxStatus): CachedPost? {
        if (status.id.isBlank()) return null
        val videos = status.playableVideos
        if (videos.isEmpty()) return null
        val anime = animeFromStatus(status)
        return CachedPost(
            id = status.id,
            url = anime.url,
            title = anime.title,
            author = anime.author.orEmpty(),
            thumbnail = anime.thumbnail_url.orEmpty(),
            description = anime.description.orEmpty(),
            genre = anime.genre.orEmpty(),
            searchText = buildString {
                append(status.text)
                append(' ')
                append(status.author?.name.orEmpty())
                append(' ')
                append(status.handle)
            },
            created = status.created_timestamp ?: 0L,
            sensitive = status.possibly_sensitive == true,
            hasVideo = videos.any { it.type == "video" },
            hasGif = videos.any { it.type == "gif" },
        )
    }

    private fun cachedPostToAnime(post: CachedPost): SAnime = SAnime.create().apply {
        url = post.url
        title = post.title
        author = post.author
        thumbnail_url = post.thumbnail
        description = post.description
        genre = post.genre
        initialized = true
    }

    /**
     * The app can recreate the source instance between calls and wipes cache directories at
     * will, so the compact catalogue index lives in a small JSON file in the cache dir. It is
     * what local text search reads, and it survives instance/classloader changes.
     */
    private fun cachePosts(statuses: List<FxStatus>) {
        val posts = statuses.mapNotNull { cachedPostOf(it) }
        if (posts.isEmpty()) return
        synchronized(postCacheLock) {
            loadPostCacheLocked()
            posts.forEach { post ->
                postCache.remove(post.id)
                postCache[post.id] = post
            }
            while (postCache.size > MAX_CACHED_POSTS) {
                val oldest = postCache.keys.firstOrNull() ?: break
                postCache.remove(oldest)
            }
            savePostCacheLocked()
        }
    }

    private fun cachedPosts(): List<CachedPost> = synchronized(postCacheLock) {
        loadPostCacheLocked()
        postCache.values.toList()
    }

    private fun loadPostCacheLocked() {
        if (postCacheLoaded) return
        postCacheLoaded = true
        val file = File(applicationContext.cacheDir, POST_CACHE_FILE)
        if (!file.isFile) return
        runCatching {
            val saved: List<CachedPost> = fxJson.decodeFromString(file.readText(Charsets.UTF_8))
            saved.forEach { post ->
                if (post.id.isNotBlank()) postCache[post.id] = post
            }
            while (postCache.size > MAX_CACHED_POSTS) {
                val oldest = postCache.keys.firstOrNull() ?: break
                postCache.remove(oldest)
            }
            Log.d(TAG, "caché del catálogo cargada desde disco: ${postCache.size} publicaciones")
        }.onFailure {
            Log.w(TAG, "caché del catálogo ilegible: ${it.message}")
        }
    }

    private fun savePostCacheLocked() {
        runCatching {
            val file = File(applicationContext.cacheDir, POST_CACHE_FILE)
            file.writeText(fxJson.encodeToString(postCache.values.toList()), Charsets.UTF_8)
        }.onFailure {
            Log.w(TAG, "no se pudo guardar la caché del catálogo: ${it.message}")
        }
    }

    private fun fetchMediaPage(target: String, cursor: String? = null): FxMediaPage? = try {
        client.newCall(apiGet(fxMediaUrl(target, cursor = cursor, count = MEDIA_PAGE_COUNT))).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w(TAG, "media $target -> HTTP ${response.code}")
                null
            } else {
                parseFxMediaPage(response.body.string())
            }
        }
    } catch (e: Exception) {
        Log.e(TAG, "media $target: fallo de red", e)
        null
    }

    private fun cleanText(text: String): String = text.replace(WHITESPACE_REGEX, " ").trim()

    private fun formatCount(value: Long): String = String.format(Locale.US, "%,d", value)

    private fun formatDate(seconds: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(seconds * 1000L))

    private fun includeGifs(): Boolean = preferences.getBoolean(PREF_INCLUDE_GIFS_KEY, PREF_INCLUDE_GIFS_DEFAULT)

    private fun hideSensitive(): Boolean = preferences.getBoolean(PREF_HIDE_SENSITIVE_KEY, PREF_HIDE_SENSITIVE_DEFAULT)

    // ============================== Settings ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_ACCOUNTS_KEY
                title = "Cuentas del catálogo"
                summary = "${catalogAccounts().size} cuentas · busca con @usuario, enlace o ID; el texto libre filtra la caché"
                dialogTitle = "Cuentas para Populares y Recientes"
                dialogMessage = "Cada página del catálogo muestra los vídeos de una cuenta, en el orden de la lista. " +
                    "Usa id:12345 (recomendado: FxTwitter resuelve los id sin fallos) o @usuario. " +
                    "Las líneas que empiezan por # son comentarios. Si lo dejas vacío se usa la lista por defecto.\n\n" +
                    "Búsqueda: @usuario o un enlace x.com abren esa cuenta; un enlace de publicación o su ID abre ese vídeo. " +
                    "El texto libre filtra por texto y autor entre los vídeos ya guardados en la caché; X no ofrece búsqueda global sin sesión."
                setDefaultValue(DEFAULT_ACCOUNTS)
                setOnBindEditTextListener { editText ->
                    editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    editText.minLines = 8
                    editText.maxLines = 20
                    editText.setHorizontallyScrolling(false)
                }
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_INCLUDE_GIFS_KEY
                title = "Incluir GIFs"
                summary = "X sirve los GIF como MP4 cortos. Si lo desactivas, el catálogo y las búsquedas solo muestran publicaciones con vídeo."
                setDefaultValue(PREF_INCLUDE_GIFS_DEFAULT)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_HIDE_SENSITIVE_KEY
                title = "Ocultar contenido sensible"
                summary = "Descarta publicaciones marcadas como sensibles en el catálogo y en las búsquedas por @cuenta o texto."
                setDefaultValue(PREF_HIDE_SENSITIVE_DEFAULT)
            },
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    // ExtYomi "Inicio" format metadata (optional reflection hook, ignored by other clients).
    @Suppress("unused")
    fun getContentFormats(): Collection<String> = listOf("MOVIE")

    companion object {
        private const val TAG = "TWbox"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val MEDIA_PAGE_COUNT = 100
        private const val FEED_PAGE_LIMIT = 30
        private const val LOCAL_SEARCH_LIMIT = 60
        private const val TITLE_MAX = 110
        private const val MAX_CACHE = 600
        private const val MAX_CACHED_POSTS = 120
        private const val MAX_LOCAL_QUERY = 200
        private const val MAX_ACCOUNTS = 120
        private const val MAX_FEED_ACCOUNT_SKIPS = 3
        private const val MAX_EMPTY_PAGE_SKIPS = 3
        private const val POST_CACHE_FILE = "twbox_catalog.json"

        // Kept in the companion so they survive the app recreating the source instance
        // (same extension classloader). The catalogue index is also persisted to a file.
        private val statusCache = object : LinkedHashMap<String, FxStatus>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FxStatus>?): Boolean = size > MAX_CACHE
        }
        private val postCacheLock = Any()
        private val postCache = LinkedHashMap<String, CachedPost>()
        private var postCacheLoaded = false

        private const val KIND_MP4_H264 = 0
        private const val KIND_MP4_OTHER = 1
        private const val KIND_HLS = 2
        private const val KIND_OTHER = 3

        private const val PREF_ACCOUNTS_KEY = "preferred_accounts"
        private const val PREF_INCLUDE_GIFS_KEY = "include_gifs"
        private const val PREF_INCLUDE_GIFS_DEFAULT = true
        private const val PREF_HIDE_SENSITIVE_KEY = "hide_sensitive"
        private const val PREF_HIDE_SENSITIVE_DEFAULT = true
        private const val PREF_HANDLE_IDS_KEY = "handle_ids"

        private const val HEADER_MODE = "X-TWBOX-MODE"
        private const val HEADER_PAGE = "X-TWBOX-PAGE"
        private const val HEADER_ACCOUNT_INDEX = "X-TWBOX-ACCOUNT-INDEX"
        private const val HEADER_HANDLE = "X-TWBOX-HANDLE"
        private const val HEADER_QUERY = "X-TWBOX-QUERY"
        private const val HEADER_VIDEO_INDEX = "X-TWBOX-VIDEO-INDEX"

        private const val MODE_POPULAR = "popular"
        private const val MODE_LATEST = "latest"
        private const val MODE_STATUS = "status"
        private const val MODE_PROFILE = "profile"
        private const val MODE_TEXT = "text"

        private val DEFAULT_ACCOUNTS = """
            # Ciencia y espacio
            id:11348282 # NASA
            id:34743251 # SpaceX
            id:17471979 # NatGeo
            id:1854812412 # NASARoman
            id:347420129 # NASA_es
            id:21436960 # ESA
            # Noticias
            id:612473 # BBCNews
            id:1652541 # Reuters
            id:51241574 # AP
            id:759251 # CNN
            # España
            id:26729931 # rtve
            id:22954354 # laSextaTV
            id:79939248 # antena3com
            id:31090827 # 20m
            id:19923515 # abc_es
            # Deportes
            id:2557521 # ESPN
            id:19426551 # NFL
            id:14872237 # realmadrid
            # Cine, series y anime
            id:750751206427860992 # MarvelStudios
            id:16573941 # Netflix
            id:20255162 # warnerbros
            id:67418441 # Disney
            id:28023330 # Crunchyroll
            id:17220817 # PrimeVideo
            # Variado
            id:177101260 # Rainmaker1973
            id:17842366 # Discovery
            id:9695312 # billboard
            id:783214 # X
        """.trimIndent()

        private val ID_SPEC_REGEX = Regex("""^(?:id:)?(\d{1,25})$""", RegexOption.IGNORE_CASE)
        private val BARE_HANDLE_REGEX = Regex("""^[A-Za-z0-9_]{1,15}$""")
        private val AT_HANDLE_REGEX = Regex("""^@([A-Za-z0-9_]{1,15})$""")
        private val PROFILE_URL_REGEX = Regex(
            """^(?:https?://)?(?:www\.|mobile\.|m\.)?(?:x|twitter)\.com/([A-Za-z0-9_]{1,15})(?:/(?:media|with_replies))?/?(?:[?#].*)?$""",
            RegexOption.IGNORE_CASE,
        )
        private val URL_HANDLE_REGEX = Regex("""(?:x|twitter)\.com/([A-Za-z0-9_]{1,15})/status/""", RegexOption.IGNORE_CASE)
        private val STATUS_URL_REGEX = Regex(
            """(?:https?://)?(?:www\.|mobile\.|m\.|api\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx|fixvx)\.com/(?:[A-Za-z0-9_]{1,15}|i|i/web)/status(?:es)?/(\d{2,20})""",
            RegexOption.IGNORE_CASE,
        )
        private val STATUS_PATH_REGEX = Regex("""/status(?:es)?/(\d{8,20})""")
        private val BARE_STATUS_ID_REGEX = Regex("""^\d{8,20}$""")
        private val EPISODE_INDEX_REGEX = Regex("""#v(\d+)""")
        private val RESOLUTION_PATH_REGEX = Regex("""/(\d{2,4})x(\d{2,4})/""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
        private val TOKEN_SPLIT_REGEX = Regex("""\s+""")
        private val RESERVED_PROFILE_PATHS = setOf(
            "home", "explore", "search", "notifications", "messages", "i", "settings", "compose",
            "login", "signup", "tos", "privacy", "intent", "share", "hashtag", "about", "jobs",
            "download", "oauth", "account", "lists", "bookmarks", "communities", "premium",
            "verified", "grok", "spaces", "status",
        )
    }
}
