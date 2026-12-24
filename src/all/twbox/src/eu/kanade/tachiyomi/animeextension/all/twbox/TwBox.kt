package eu.kanade.tachiyomi.animeextension.all.twbox

import android.net.Uri
import android.text.InputType
import android.util.Log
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
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.applicationContext
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * TWbox: X/Twitter videos as a normal Aniyomi/ExtYomi video source.
 *
 * - Funciona sin cuenta de X (no pide login ni lee cookies). El catálogo general y la búsqueda
 *   de texto descubren publicaciones con vídeo indexadas de x.com mediante la búsqueda de vídeos
 *   de Yahoo (`site:x.com ... video`), con la búsqueda de vídeos de DuckDuckGo y la de Bing como
 *   respaldos. Cada publicación se resuelve con la API pública de FxTwitter (`/2/status/<id>`).
 * - Las tendencias salen del endpoint de invitado de X (`trends/place.json` por región); también
 *   se pueden fijar «Temas del catálogo» propios (#etiqueta, texto libre o @cuenta).
 * - Los videos/GIF de X (`video`/`animated_gif`) son reproducibles; las fotos (`photo`) no entran
 *   al catálogo y una publicación solo de imágenes abre una ficha informativa con 0 episodios.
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

    // Own OkHttp client (without the app's Cloudflare WebView interceptor): these are public
    // JSON/HTML APIs, and a challenge must simply fail fast instead of opening a WebView prompt.
    override val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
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

    private val webHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", UA)
            .add("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            .add("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            .build()
    }

    private val jsonWebHeaders: Headers by lazy {
        webHeaders.newBuilder()
            .set("Accept", "application/json, text/javascript, */*; q=0.01")
            .set("Referer", "https://duckduckgo.com/")
            .build()
    }

    // ============================ Catalogue ============================

    override fun popularAnimeRequest(page: Int): Request = catalogRequest(page, MODE_POPULAR)

    override fun popularAnimeParse(response: Response): AnimesPage = parseCatalog(response, MODE_POPULAR)

    override fun latestUpdatesRequest(page: Int): Request = catalogRequest(page, MODE_LATEST)

    override fun latestUpdatesParse(response: Response): AnimesPage = parseCatalog(response, MODE_LATEST)

    private fun catalogRequest(page: Int, mode: String): Request = GET("https://$TWBOX_LOCAL_HOST/catalog", headers).newBuilder()
        .header(HEADER_MODE, mode)
        .header(HEADER_PAGE, page.coerceAtLeast(1).toString())
        .build()

    /**
     * Guest catalogue: each page mixes videos discovered for [CATALOG_TOPICS_PER_PAGE] topics
     * (live X trends by default, or the user's custom topics). Topics with no video posts are
     * skipped, and the next page resumes at the next topic.
     */
    private fun parseCatalog(response: Response, mode: String): AnimesPage {
        val page = response.request.header(HEADER_PAGE)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        response.close()
        val includeGifs = includeGifs()
        val hideSensitive = hideSensitive()
        val topics = catalogTopics()
        if (topics.isEmpty()) return AnimesPage(emptyList(), false)

        val stored = if (page <= 1) null else xFeedIndex(mode, topics, page)
        val start = ((stored ?: 0) % topics.size + topics.size) % topics.size
        val collected = LinkedHashMap<String, FxStatus>()
        val usedTopics = mutableListOf<String>()
        // With a long topic list (live trends) pages may wrap around and start again from the first
        // topic. Short custom lists are exhausted after a single pass instead of repeating the same
        // small set forever (which would also make the grid auto-load identical pages).
        val canCycle = topics.size > CATALOG_TOPICS_PER_PAGE * 2
        val enrichLimit = if (canCycle) DDG_ENRICH_PER_TOPIC else DDG_ENRICH_PER_CUSTOM_TOPIC
        val remaining = if (canCycle) topics.size else (topics.size - start).coerceAtLeast(1)
        val maxTries = minOf(CATALOG_TOPIC_TRIES, remaining)
        val minTopics = minOf(CATALOG_MIN_TOPICS, maxTries)
        var tried = 0
        while (tried < maxTries) {
            if (tried >= minTopics && collected.size >= X_FEED_PAGE_LIMIT) break
            if (tried >= CATALOG_TOPICS_PER_PAGE && collected.size >= CATALOG_MIN_PAGE) break
            val topic = topics[(start + tried) % topics.size]
            val candidates = topicStatuses(topic, enrichLimit)
                .filter { isCatalogCandidate(it, includeGifs, hideSensitive) }
            if (candidates.isNotEmpty()) {
                usedTopics += topic
                candidates.forEach { status ->
                    if (collected.size < X_FEED_PAGE_LIMIT) collected.putIfAbsent(status.id, status)
                }
            }
            tried++
        }

        val next = (start + tried) % topics.size
        val hasNext = collected.isNotEmpty() && (start + tried < topics.size || canCycle)
        if (collected.isNotEmpty()) {
            saveXFeedIndex(mode, topics, page + 1, next)
            cachePosts(collected.values.toList())
        }
        if (collected.isEmpty()) {
            Log.w(TAG, "catálogo $mode p$page sin vídeos (temas intentados: $tried)")
            return AnimesPage(emptyList(), false)
        }
        val sorted = if (mode == MODE_POPULAR) {
            collected.values.sortedWith(
                compareByDescending<FxStatus> { popularity(it) }
                    .thenByDescending { it.created_timestamp ?: 0L },
            )
        } else {
            collected.values.sortedByDescending { it.created_timestamp ?: 0L }
        }
        val entries = sorted.take(X_FEED_PAGE_LIMIT).map { animeFromStatus(it) }
        Log.d(
            TAG,
            "catálogo $mode p$page: ${entries.size} vídeos (${collected.size} candidatos) de " +
                "[${usedTopics.joinToString(" | ").take(120)}]; siguiente=$next, más=$hasNext",
        )
        return AnimesPage(entries, hasNext)
    }

    private fun catalogTopics(): List<String> {
        val custom = customTopics()
        if (custom.isNotEmpty()) return custom
        val trends = fetchTrends(selectedWoeid()).take(MAX_TOPICS)
        return trends.ifEmpty { FALLBACK_TOPICS }
    }

    /** Returns the full posts found for one catalogue topic (already resolved via FxTwitter). */
    private fun topicStatuses(topic: String, enrichLimit: Int): List<FxStatus> {
        val clean = topic.trim().take(MAX_TOPIC_LENGTH)
        val first = clean.substringBefore(' ')
        val rest = clean.substringAfter(' ', "").trim()
        val base = if (first.startsWith("@") && first.length in 2..16) {
            "from:${first.drop(1)}" + if (rest.isEmpty()) "" else " $rest"
        } else {
            clean
        }
        val ids = discoverStatusIds(base)
        if (ids.isEmpty()) return emptyList()
        val statuses = enrichStatuses(ids, enrichLimit)
        Log.d(
            TAG,
            "tema '$clean': ${ids.size} refs, ${statuses.size} fichas, " +
                "${statuses.count { it.playableVideos.isNotEmpty() }} con vídeo",
        )
        return statuses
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

        val state = filterState(filters)
        // ExtYomi's Home resolves AniList suggestions by calling every source's search with the
        // anime's title (StandaloneFeedScreenModel.findLocalEntry/findSourceEntry). Those are not
        // user searches: answer instantly from the local cache instead of spending discovery and
        // FxTwitter requests on a dozen unrelated titles every time Home loads.
        if (isHomeBackgroundLookup()) {
            return localSearchRequest(pageNo, trimmed, state)
        }
        return GET("https://$TWBOX_LOCAL_HOST/searchguest", headers).newBuilder()
            .header(HEADER_MODE, MODE_GUEST_SEARCH)
            .header(HEADER_PAGE, pageNo.toString())
            .header(HEADER_QUERY, Uri.encode(trimmed.take(MAX_QUERY)))
            .header(HEADER_FILTERS, encodeFilters(state))
            .build()
    }

    private fun isHomeBackgroundLookup(): Boolean = Thread.currentThread().stackTrace.any { frame ->
        frame.className.contains("StandaloneFeedScreenModel") &&
            (
                frame.className.contains("findLocalEntry") ||
                    frame.className.contains("findSourceEntry") ||
                    frame.methodName == "findLocalEntry" ||
                    frame.methodName == "findSourceEntry"
                )
    }

    private fun localSearchRequest(page: Int, query: String, state: XFilterState): Request = GET("https://$TWBOX_LOCAL_HOST/localsearch", headers).newBuilder()
        .header(HEADER_MODE, MODE_LOCAL)
        .header(HEADER_PAGE, page.toString())
        .header(HEADER_QUERY, Uri.encode(query.take(MAX_QUERY)))
        .header(HEADER_FILTERS, encodeFilters(state))
        .build()

    override fun searchAnimeParse(response: Response): AnimesPage = when (response.request.header(HEADER_MODE)) {
        MODE_STATUS -> parseStatusSearch(response)
        MODE_PROFILE -> parseProfileResponse(response)
        MODE_GUEST_SEARCH -> parseGuestSearch(response)
        MODE_LOCAL -> parseLocalSearch(response)
        else -> AnimesPage(emptyList(), false)
    }

    private fun parseLocalSearch(response: Response): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val query = Uri.decode(request.header(HEADER_QUERY).orEmpty()).trim()
        val state = request.header(HEADER_FILTERS)?.let(::decodeFilters) ?: XFilterState()
        response.close()
        if (query.isEmpty()) return AnimesPage(emptyList(), false)
        val entries = localSearchAnimes(query, state, page, SEARCH_PAGE_LIMIT)
        if (entries.isNotEmpty()) Log.d(TAG, "búsqueda local (fondo Home) '$query' -> ${entries.size}")
        return AnimesPage(entries, false)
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

    /**
     * Guest text search: discover X video posts through Yahoo/DuckDuckGo video search, enrich them
     * with FxTwitter, keep the relevant ones, apply all filters locally, sort and slice. The whole
     * batch is cached in memory so following pages do not repeat the network work. If discovery
     * yields nothing, the local catalogue cache answers as a last resort.
     */
    private fun parseGuestSearch(response: Response): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val query = Uri.decode(request.header(HEADER_QUERY).orEmpty()).trim()
        val state = request.header(HEADER_FILTERS)?.let(::decodeFilters) ?: XFilterState()
        response.close()
        if (query.isEmpty()) return AnimesPage(emptyList(), false)

        val cacheKey = "$query|${encodeFilters(state)}"
        val now = System.currentTimeMillis()
        val cached = synchronized(guestSearchCache) {
            guestSearchCache[cacheKey]?.takeIf { now - it.first < SEARCH_CACHE_TTL_MS }?.second
        }
        var results: List<FxStatus>? = cached
        if (results == null) {
            val cleanQuery = query.replace(FILTER_VIDEO_REGEX, " ")
                .replace(WHITESPACE_REGEX, " ")
                .trim()
            val refs = discoverVideoRefs(cleanQuery)
            val candidateRefs = prefilterRefs(refs, cleanQuery)
            val ids = candidateRefs.map { it.id }
            val statuses = enrichStatuses(ids, SEARCH_ENRICH_LIMIT)
            val relevant = relevantStatuses(statuses, cleanQuery)
            val filtered = applySearchFilters(relevant, state)
            val sorted = if (state.sort == SORT_LATEST) {
                filtered.sortedByDescending { it.created_timestamp ?: 0L }
            } else {
                filtered.sortedWith(
                    compareByDescending<FxStatus> { popularity(it) }
                        .thenByDescending { it.created_timestamp ?: 0L },
                )
            }
            results = sorted
            if (sorted.isNotEmpty()) {
                cachePosts(sorted)
                synchronized(guestSearchCache) {
                    guestSearchCache[cacheKey] = now to sorted
                    while (guestSearchCache.size > SEARCH_CACHE_SIZE) {
                        val oldest = guestSearchCache.keys.firstOrNull() ?: break
                        guestSearchCache.remove(oldest)
                    }
                }
            }
            Log.d(
                TAG,
                "búsqueda invitado '$query' (${encodeFilters(state)}): ${refs.size} refs, " +
                    "${ids.size} candidatos, ${statuses.size} fichas, ${relevant.size} relevantes, " +
                    "${sorted.size} resultados",
            )
        }

        val all = results.orEmpty()
        val from = (page - 1) * SEARCH_PAGE_LIMIT
        if (from >= all.size) {
            if (page == 1 && all.isEmpty()) {
                val local = localSearchAnimes(query, state, page = 1, limit = SEARCH_PAGE_LIMIT)
                if (local.isNotEmpty()) {
                    Log.d(TAG, "búsqueda '$query' sin resultados en red: ${local.size} de caché local")
                    return AnimesPage(local, false)
                }
            }
            return AnimesPage(emptyList(), false)
        }
        val slice = all.subList(from, minOf(from + SEARCH_PAGE_LIMIT, all.size))
            .map { animeFromStatus(it) }
        val hasNext = from + SEARCH_PAGE_LIMIT < all.size
        return AnimesPage(slice, hasNext)
    }

    /**
     * Search-discovery results mix loose matches (accounts with a similar name, unrelated popular
     * videos). Keep posts whose text/author contains every meaningful query token; if that would
     * drop everything (e.g. the word only appeared in an indexed title), keep the discovery list.
     */
    private fun relevantStatuses(statuses: List<FxStatus>, rawQuery: String): List<FxStatus> {
        val tokens = queryTokens(rawQuery)
        if (tokens.isEmpty() || statuses.isEmpty()) return statuses
        val matched = statuses.filter { status ->
            val haystack = normalizeSearch(
                buildString {
                    append(status.text)
                    append(' ')
                    append(status.author?.name.orEmpty())
                    append(' ')
                    append(status.author?.screen_name.orEmpty())
                    append(' ')
                    append(status.handle)
                    append(' ')
                    append(status.quote?.text.orEmpty())
                },
            )
            tokens.all { token -> tokenVariants(token).any { haystack.contains(it) } }
        }
        return matched.ifEmpty { statuses }
    }

    private fun queryTokens(rawQuery: String): List<String> = rawQuery.split(WHITESPACE_REGEX)
        .map { it.trim().removePrefix("#") }
        .filter { it.length >= 2 && !it.contains(':') && !it.startsWith("-") }
        .map(::normalizeSearch)
        .filter { it.isNotEmpty() }
        .distinct()

    /**
     * Uses the title/description Yahoo already returns for each result to drop candidates that do
     * not mention the query, before spending FxTwitter requests. Unjudgeable refs (no metadata)
     * are kept; if nothing matches, fall back to the full discovery list.
     */
    private fun prefilterRefs(refs: List<DdgVideoRef>, rawQuery: String): List<DdgVideoRef> {
        val tokens = queryTokens(rawQuery)
        if (tokens.isEmpty() || refs.isEmpty()) return refs
        val judged = refs.filter { !it.title.isNullOrBlank() || !it.description.isNullOrBlank() }
        if (judged.isEmpty()) return refs
        val matched = refs.filter { ref ->
            val meta = buildString {
                append(ref.title.orEmpty())
                append(' ')
                append(ref.description.orEmpty())
            }
            if (meta.isBlank()) return@filter true
            val haystack = normalizeSearch(meta)
            tokens.all { token -> tokenVariants(token).any { haystack.contains(it) } }
        }
        return matched.ifEmpty { refs }
    }

    private fun normalizeSearch(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFD)
        .replace(DIACRITICS_REGEX, "")
        .lowercase(Locale.US)

    private fun tokenVariants(token: String): List<String> = buildList {
        add(token)
        if (token.length >= 4 && token.endsWith("s")) add(token.dropLast(1))
        if (token.length >= 5 && token.endsWith("es")) add(token.dropLast(2))
    }

    private fun applySearchFilters(statuses: List<FxStatus>, state: XFilterState): List<FxStatus> {
        val cutoff = cutoffSeconds(state)
        return statuses.filter { status ->
            val videos = status.playableVideos
            if (videos.isEmpty()) return@filter false
            val contentOk = when (state.content) {
                CONTENT_VIDEOS_ONLY -> videos.any { it.type == "video" }
                CONTENT_GIFS_ONLY -> videos.all { it.type == "gif" }
                else -> true
            }
            val sensitiveOk = state.sensitive == SENSITIVE_SHOW || status.possibly_sensitive != true
            val periodOk = cutoff == null || (status.created_timestamp ?: Long.MAX_VALUE) >= cutoff
            val languageOk = matchesLanguage(status.lang, state.language)
            contentOk && sensitiveOk && periodOk && languageOk
        }.distinctBy { it.id }
    }

    private fun matchesLanguage(rawLang: String?, language: Int): Boolean {
        if (language == 0) return true
        val code = rawLang?.trim()?.lowercase(Locale.US).orEmpty()
        return when (language) {
            LANG_ES -> code == "es" || code.startsWith("es-")
            LANG_EN -> code == "en" || code.startsWith("en-")
            else -> true
        }
    }

    private fun localSearchAnimes(
        query: String,
        state: XFilterState,
        page: Int,
        limit: Int,
    ): List<SAnime> {
        val tokens = query.split(WHITESPACE_REGEX)
            .map { it.trim().removePrefix("#").lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val cutoff = cutoffSeconds(state)
        val filtered = cachedPosts().asSequence()
            .filter { post ->
                val contentOk = when (state.content) {
                    CONTENT_VIDEOS_ONLY -> post.hasVideo
                    CONTENT_GIFS_ONLY -> post.hasGif && !post.hasVideo
                    else -> true
                }
                val sensitiveOk = state.sensitive == SENSITIVE_SHOW || !post.sensitive
                val periodOk = cutoff == null || post.created >= cutoff
                val languageOk = matchesLanguage(post.lang, state.language)
                contentOk && sensitiveOk && periodOk && languageOk
            }
            .filter { post ->
                val haystack = post.searchText.lowercase(Locale.US)
                tokens.all { haystack.contains(it) }
            }
        val sorted = if (state.sort == SORT_LATEST) {
            filtered.sortedByDescending { it.created }
        } else {
            filtered.sortedWith(
                compareByDescending<CachedPost> { it.likes }
                    .thenByDescending { it.created },
            )
        }
        val distinct = sorted.distinctBy { it.id }.toList()
        val from = (page - 1) * limit
        if (from >= distinct.size) return emptyList()
        return distinct.subList(from, minOf(from + limit, distinct.size))
            .map { cachedPostToAnime(it) }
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
        if (handle.isNotBlank()) saveProfileCursor(handle, page + 1, next)
        Log.d(
            TAG,
            "búsqueda @$handle p$page (saltos=$skips): ${results.size} con medios, " +
                "${entries.size} vídeos, más=${!next.isNullOrEmpty()}",
        )
        return AnimesPage(entries, !next.isNullOrEmpty())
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

    /**
     * Spaces FxTwitter request starts globally (catalogue, search, profiles) to stay well below
     * the public API's 1000 req/min (≈16.7 req/s) limit; bursts trigger Cloudflare 429/challenges.
     */
    private fun paceFxRequest() {
        val waitMs = synchronized(fxThrottleLock) {
            val now = System.currentTimeMillis()
            val slot = maxOf(now, fxNextRequestAt)
            fxNextRequestAt = slot + FX_MIN_REQUEST_INTERVAL_MS
            slot - now
        }
        if (waitMs > 0) {
            try {
                Thread.sleep(waitMs)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    private fun fetchStatus(id: String): FxStatus? = try {
        paceFxRequest()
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

    // ==================== Discovery, trends and X API ====================

    /**
     * Finds X video posts for a plain query (already stripped of `filter:video`). Yahoo's video
     * search with `site:x.com` indexes real X video posts and works without an account; DuckDuckGo
     * video search and Bing's video search are used as fallbacks when Yahoo fails or has no matches.
     */
    private fun discoverVideoRefs(baseQuery: String): List<DdgVideoRef> {
        val clean = baseQuery.replace(WHITESPACE_REGEX, " ").trim().take(MAX_QUERY)
        if (clean.isEmpty()) return emptyList()
        val term = clean.replace(SITE_X_REGEX, " ").replace(WHITESPACE_REGEX, " ").trim()
        if (term.isEmpty()) return emptyList()
        val siteQuery = "site:x.com $term video"
        val fromYahoo = yahooVideoSearch(siteQuery, offset = 1)
        if (fromYahoo.isNotEmpty()) return fromYahoo
        val fromDdg = ddgVideoSearch(siteQuery)
        if (fromDdg.isNotEmpty()) {
            Log.d(TAG, "Yahoo vacío para '$term'; DDG aportó ${fromDdg.size} refs")
            return fromDdg
        }
        val fromBing = bingVideoSearch("x.com $term filter:video")
        if (fromBing.isNotEmpty()) {
            Log.d(TAG, "Yahoo/DDG vacíos para '$term'; Bing aportó ${fromBing.size} refs")
        }
        return fromBing.map { DdgVideoRef(id = it, user = "", title = null, description = null, thumbnail = null) }
    }

    private fun discoverStatusIds(baseQuery: String): List<String> = discoverVideoRefs(baseQuery).map { it.id }

    /** Yahoo video search lists ~60 X posts per page; `b` is the 1-based result offset. */
    private fun yahooVideoSearch(query: String, offset: Int = 1): List<DdgVideoRef> {
        val url = "https://video.search.yahoo.com/search".toHttpUrl().newBuilder()
            .addQueryParameter("p", query)
            .addQueryParameter("b", offset.coerceAtLeast(1).toString())
            .build()
        for (attempt in 1..YAHOO_MAX_ATTEMPTS) {
            val html = getText(url, webHeaders)
            if (html != null) {
                val refs = parseYahooVideoResults(html)
                Log.d(TAG, "Yahoo '$query' b$offset -> ${refs.size} refs")
                return refs
            }
            if (attempt < YAHOO_MAX_ATTEMPTS) {
                try {
                    Thread.sleep(350L * attempt)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return emptyList()
                }
            }
        }
        return emptyList()
    }

    private fun ddgVideoSearch(query: String): List<DdgVideoRef> {
        val htmlUrl = "https://duckduckgo.com/".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("iax", "videos")
            .addQueryParameter("ia", "videos")
            .addQueryParameter("kl", DDG_LOCALE)
            .build()
        val html = getText(htmlUrl, webHeaders)
        if (html.isNullOrBlank()) {
            Log.w(TAG, "DDG HTML vacío para '$query'")
            return emptyList()
        }
        val vqd = DDG_VQD_REGEX.find(html)?.groupValues?.getOrNull(1)
        if (vqd.isNullOrBlank()) {
            Log.w(TAG, "DDG sin vqd para '$query' (${html.length} bytes)")
            return emptyList()
        }
        val apiUrl = "https://duckduckgo.com/v.js".toHttpUrl().newBuilder()
            .addQueryParameter("l", DDG_LOCALE)
            .addQueryParameter("o", "json")
            .addQueryParameter("q", query)
            .addQueryParameter("vqd", vqd)
            .addQueryParameter("f", ",,,")
            .addQueryParameter("p", "1")
            .build()
        val body = getText(apiUrl, jsonWebHeaders)
        if (body.isNullOrBlank()) {
            Log.w(TAG, "DDG v.js vacío para '$query'")
            return emptyList()
        }
        val refs = parseDdgVideoResults(body)
        if (refs.isEmpty()) Log.w(TAG, "DDG sin resultados X para '$query' (${body.length} bytes)")
        return refs
    }

    private fun bingVideoSearch(query: String): List<String> {
        val ids = LinkedHashSet<String>()
        for (first in BING_FIRST_PAGES) {
            val url = "https://www.bing.com/videos/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("first", first.toString())
                .addQueryParameter("count", "35")
                .addQueryParameter("FORM", "HDRSC2")
                .build()
            val html = getText(url, webHeaders) ?: continue
            ids += parseXStatusIdsFromHtml(html)
            if (ids.size >= BING_ENOUGH_IDS) break
        }
        return ids.toList()
    }

    private fun getText(url: HttpUrl, requestHeaders: Headers): String? = try {
        client.newCall(GET(url.toString(), requestHeaders)).execute().use { response ->
            if (!response.isSuccessful) {
                Log.w(TAG, "GET ${url.host}${url.encodedPath} -> HTTP ${response.code}")
                null
            } else {
                response.body.string()
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "GET ${url.host}${url.encodedPath}: ${e.message}")
        null
    }

    /**
     * Resolves references to full FxTwitter statuses in original order. Already-cached statuses are
     * reused; missing ones are fetched concurrently in small batches to stay polite with FxTwitter.
     * Enrichment is serialised so two pages requesting the same topic at once (Popular and Latest
     * preloads) share the cache instead of fetching the same status IDs twice.
     */
    private fun enrichStatuses(ids: List<String>, limit: Int): List<FxStatus> {
        val ordered = ids.distinct().take(limit.coerceAtLeast(1))
        if (ordered.isEmpty()) return emptyList()
        synchronized(fxEnrichLock) {
            val missing = ordered.filter { cachedStatus(it) == null }
            if (missing.isNotEmpty()) {
                try {
                    runBlocking {
                        missing.chunked(FX_FETCH_BATCH).forEach { batch ->
                            val fetched = coroutineScope {
                                batch.map { id -> async(Dispatchers.IO) { fetchStatus(id) } }.awaitAll()
                            }
                            fetched.forEach { status -> if (status != null) rememberStatus(status) }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "enriquecimiento FxTwitter interrumpido: ${e.message}")
                }
            }
        }
        return ordered.mapNotNull { cachedStatus(it) }
    }

    private fun guestToken(force: Boolean = false): String? {
        synchronized(guestLock) {
            val now = System.currentTimeMillis()
            if (!force && guestTokenValue != null && now - guestTokenTime < GUEST_TOKEN_TTL_MS) {
                return guestTokenValue
            }
            val request = Request.Builder()
                .url("https://api.x.com/1.1/guest/activate.json")
                .header("Authorization", X_BEARER)
                .header("User-Agent", UA)
                .header("Accept", "application/json")
                .post("".toRequestBody(null))
                .build()
            val token = runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    fxJson.parseToJsonElement(response.body.string())
                        .let { it as? kotlinx.serialization.json.JsonObject }
                        ?.stringOrNull("guest_token")
                        ?.takeIf { it.isNotBlank() }
                }
            }.onFailure { Log.w(TAG, "guest token: ${it.message}") }.getOrNull()
            if (token != null) {
                guestTokenValue = token
                guestTokenTime = now
            }
            return guestTokenValue
        }
    }

    private fun requestTrends(woeid: Int, token: String): List<String> {
        val request = Request.Builder()
            .url("https://api.x.com/1.1/trends/place.json?id=$woeid")
            .header("Authorization", X_BEARER)
            .header("x-guest-token", token)
            .header("x-csrf-token", token)
            .header("x-twitter-active-user", "yes")
            .header("x-twitter-client-language", "en")
            .header("User-Agent", UA)
            .header("Accept", "application/json")
            .header("Referer", "https://x.com/")
            .get()
            .build()
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "trends HTTP ${response.code}")
                    emptyList()
                } else {
                    parseTrendsPlace(response.body.string())
                }
            }
        }.onFailure { Log.w(TAG, "trends: ${it.message}") }.getOrDefault(emptyList())
    }

    private fun fxTrends(): List<String> {
        val request = apiGet(fxUrl("2", "trends", query = mapOf("count" to "20")))
        return runCatching {
            client.newCall(request).execute().use { response ->
                if (response.isSuccessful) parseFxTrends(response.body.string()) else emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun fetchTrends(woeid: Int): List<String> {
        val now = System.currentTimeMillis()
        synchronized(trendsLock) {
            trendsCache[woeid]?.let { (time, names) ->
                if (now - time < TRENDS_CACHE_TTL_MS && names.isNotEmpty()) return names
            }
        }
        var names = guestToken()?.let { requestTrends(woeid, it) }.orEmpty()
        if (names.isEmpty()) {
            guestToken(force = true)?.let { names = requestTrends(woeid, it) }
        }
        if (names.isEmpty()) names = fxTrends()
        if (names.size < 3) {
            names = (names + FALLBACK_TOPICS).distinctBy { it.lowercase(Locale.US) }.take(MAX_TOPICS)
        } else {
            names = names.map { it.trim() }.filter { it.isNotEmpty() }.distinctBy { it.lowercase(Locale.US) }.take(MAX_TOPICS)
        }
        if (names.isNotEmpty()) synchronized(trendsLock) { trendsCache[woeid] = now to names }
        return names
    }

    private fun selectedWoeid(): Int = preferences.getString(PREF_WOEID_KEY, PREF_WOEID_DEFAULT)?.toIntOrNull() ?: PREF_WOEID_DEFAULT.toInt()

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

    private fun resolveHandleToId(handle: String): String? {
        val key = handle.removePrefix("@").trim().lowercase(Locale.US)
        if (key.isEmpty()) return null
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

    private fun xFeedKey(mode: String, topics: List<String>, page: Int): String = "xfeed_${mode}_${topics.joinToString("|").hashCode()}_$page"

    private fun xFeedIndex(mode: String, topics: List<String>, page: Int): Int? = preferences.getInt(xFeedKey(mode, topics, page), -1).takeIf { it >= 0 }

    private fun saveXFeedIndex(mode: String, topics: List<String>, page: Int, index: Int?) {
        val key = xFeedKey(mode, topics, page)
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
            likes = status.likes ?: 0L,
            sensitive = status.possibly_sensitive == true,
            hasVideo = videos.any { it.type == "video" },
            hasGif = videos.any { it.type == "gif" },
            lang = status.lang.orEmpty(),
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
     * will, so the compact catalogue index lives in a small JSON file in the cache dir. It backs
     * the local search fallback and survives instance/classloader changes.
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
        paceFxRequest()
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

    // =============================== Filters ===========================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        ContentFilter(),
        SortFilter(),
        PeriodFilter(),
        LanguageFilter(),
        SensitiveFilter(),
    )

    private class ContentFilter :
        AnimeFilter.Select<String>(
            "Contenido",
            arrayOf("Vídeos y GIFs", "Solo vídeos", "Solo GIFs"),
        )

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Orden",
            arrayOf("Populares", "Recientes"),
        )

    private class PeriodFilter :
        AnimeFilter.Select<String>(
            "Fecha",
            arrayOf("Cualquier fecha", "Últimas 24 h", "Última semana", "Último mes", "Últimos 3 meses", "Último año"),
        )

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Idioma",
            arrayOf("Cualquiera", "Español", "Inglés"),
        )

    private class SensitiveFilter :
        AnimeFilter.Select<String>(
            "Contenido sensible",
            arrayOf("Ocultar", "Mostrar"),
        )

    private data class XFilterState(
        val content: Int = 0,
        val sort: Int = 0,
        val period: Int = 0,
        val language: Int = 0,
        val sensitive: Int = 0,
    )

    private fun filterState(filters: AnimeFilterList): XFilterState {
        val list = if (filters.isNotEmpty()) filters else getFilterList()
        return XFilterState(
            content = list.filterIsInstance<ContentFilter>().firstOrNull()?.state ?: 0,
            sort = list.filterIsInstance<SortFilter>().firstOrNull()?.state ?: 0,
            period = list.filterIsInstance<PeriodFilter>().firstOrNull()?.state ?: 0,
            language = list.filterIsInstance<LanguageFilter>().firstOrNull()?.state ?: 0,
            sensitive = list.filterIsInstance<SensitiveFilter>().firstOrNull()?.state ?: 0,
        )
    }

    private fun encodeFilters(state: XFilterState): String = "${state.content},${state.sort},${state.period},${state.language},${state.sensitive}"

    private fun decodeFilters(raw: String): XFilterState {
        val parts = raw.split(',')
        return XFilterState(
            content = parts.getOrNull(0)?.toIntOrNull() ?: 0,
            sort = parts.getOrNull(1)?.toIntOrNull() ?: 0,
            period = parts.getOrNull(2)?.toIntOrNull() ?: 0,
            language = parts.getOrNull(3)?.toIntOrNull() ?: 0,
            sensitive = parts.getOrNull(4)?.toIntOrNull() ?: 0,
        )
    }

    private fun cutoffSeconds(state: XFilterState): Long? {
        val days = when (state.period) {
            1 -> 1L
            2 -> 7L
            3 -> 30L
            4 -> 90L
            5 -> 365L
            else -> return null
        }
        return System.currentTimeMillis() / 1000L - days * 86_400L
    }

    // ============================== Settings ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_TOPICS_KEY
                title = "Temas del catálogo"
                val custom = customTopics()
                summary = if (custom.isEmpty()) {
                    "Vacío = tendencias actuales de X según la región"
                } else {
                    "${custom.size} tema(s): ${custom.take(3).joinToString(", ")}"
                }
                dialogTitle = "Temas del catálogo"
                dialogMessage = "Cada página de Populares/Recientes mezcla vídeos de estos temas; no hace falta cuenta de X. " +
                    "Una línea por tema: #etiqueta, texto libre o @cuenta (también «@cuenta texto» busca desde:cuenta). " +
                    "Vacío = usar las tendencias actuales de X según la región. " +
                    "Las líneas que empiezan por // se ignoran."
                setDefaultValue("")
                setOnBindEditTextListener { editText ->
                    editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    editText.minLines = 5
                    editText.maxLines = 14
                    editText.setHorizontallyScrolling(false)
                }
            },
        )
        screen.addPreference(
            ListPreference(screen.context).apply {
                key = PREF_WOEID_KEY
                title = "Región de tendencias"
                entries = PREF_WOEID_ENTRIES
                entryValues = PREF_WOEID_VALUES
                setDefaultValue(PREF_WOEID_DEFAULT)
                summary = "%s"
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_INCLUDE_GIFS_KEY
                title = "Incluir GIFs en Populares/Recientes"
                summary = "X sirve los GIF como MP4 cortos. En la búsqueda se controla con el filtro «Contenido»."
                setDefaultValue(PREF_INCLUDE_GIFS_DEFAULT)
            },
        )
        screen.addPreference(
            SwitchPreferenceCompat(screen.context).apply {
                key = PREF_HIDE_SENSITIVE_KEY
                title = "Ocultar contenido sensible en Populares/Recientes"
                summary = "Descarta publicaciones marcadas como sensibles en catálogo y perfiles. En la búsqueda se controla con el filtro correspondiente."
                setDefaultValue(PREF_HIDE_SENSITIVE_DEFAULT)
            },
        )
    }

    private fun customTopics(): List<String> = preferences.getString(PREF_TOPICS_KEY, "").orEmpty()
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("//") }
        .distinctBy { it.lowercase(Locale.US) }
        .take(MAX_TOPICS)
        .toList()

    // ExtYomi "Inicio" format metadata (optional reflection hook, ignored by other clients).
    @Suppress("unused")
    fun getContentFormats(): Collection<String> = listOf("MOVIE")

    companion object {
        private const val TAG = "TWbox"
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private const val MEDIA_PAGE_COUNT = 100
        private const val X_FEED_PAGE_LIMIT = 24
        private const val CATALOG_TOPICS_PER_PAGE = 2
        private const val CATALOG_MIN_TOPICS = 2
        private const val CATALOG_TOPIC_TRIES = 5
        private const val CATALOG_MIN_PAGE = 12
        private const val DDG_ENRICH_PER_TOPIC = 14
        private const val DDG_ENRICH_PER_CUSTOM_TOPIC = 26
        private const val SEARCH_ENRICH_LIMIT = 36
        private const val SEARCH_PAGE_LIMIT = 24
        private const val SEARCH_CACHE_SIZE = 16
        private const val SEARCH_CACHE_TTL_MS = 5 * 60 * 1000L
        private const val FX_FETCH_BATCH = 8
        private const val FX_MIN_REQUEST_INTERVAL_MS = 85L
        private const val MAX_EMPTY_PAGE_SKIPS = 3
        private const val MAX_QUERY = 400
        private const val MAX_TOPIC_LENGTH = 80
        private const val MAX_TOPICS = 20
        private const val TITLE_MAX = 110
        private const val MAX_CACHE = 600
        private const val MAX_CACHED_POSTS = 120
        private const val POST_CACHE_FILE = "twbox_catalog.json"

        private const val CONTENT_VIDEOS_ONLY = 1
        private const val CONTENT_GIFS_ONLY = 2
        private const val SORT_LATEST = 1
        private const val LANG_ES = 1
        private const val LANG_EN = 2
        private const val SENSITIVE_SHOW = 1

        private const val KIND_MP4_H264 = 0
        private const val KIND_MP4_OTHER = 1
        private const val KIND_HLS = 2
        private const val KIND_OTHER = 3

        private const val PREF_TOPICS_KEY = "catalog_topics"
        private const val PREF_WOEID_KEY = "trends_region"
        private const val PREF_WOEID_DEFAULT = "23424950"
        private const val PREF_INCLUDE_GIFS_KEY = "include_gifs"
        private const val PREF_INCLUDE_GIFS_DEFAULT = true
        private const val PREF_HIDE_SENSITIVE_KEY = "hide_sensitive"
        private const val PREF_HIDE_SENSITIVE_DEFAULT = true
        private const val PREF_HANDLE_IDS_KEY = "handle_ids"

        private const val DDG_LOCALE = "es-es"
        private const val YAHOO_MAX_ATTEMPTS = 3
        private val SITE_X_REGEX = Regex("""site:x\.com/?""", RegexOption.IGNORE_CASE)
        private val DDG_VQD_REGEX = Regex("""vqd=["']?([\d-]+)""")
        private val FILTER_VIDEO_REGEX = Regex("""\bfilter:video\b""", RegexOption.IGNORE_CASE)
        private val BING_FIRST_PAGES = intArrayOf(1, 41)
        private const val BING_ENOUGH_IDS = 40

        private val PREF_WOEID_ENTRIES = arrayOf<CharSequence>(
            "España", "México", "Argentina", "Colombia", "Chile", "Perú", "Estados Unidos",
            "Venezuela", "Ecuador", "Uruguay", "Mundial",
        )
        private val PREF_WOEID_VALUES = arrayOf<CharSequence>(
            "23424950", "23424900", "23424747", "23424787", "23424782", "23424919", "23424977",
            "23424992", "23424801", "23424880", "1",
        )

        private const val HEADER_MODE = "X-TWBOX-MODE"
        private const val HEADER_PAGE = "X-TWBOX-PAGE"
        private const val HEADER_HANDLE = "X-TWBOX-HANDLE"
        private const val HEADER_QUERY = "X-TWBOX-QUERY"
        private const val HEADER_FILTERS = "X-TWBOX-FILTERS"
        private const val HEADER_VIDEO_INDEX = "X-TWBOX-VIDEO-INDEX"

        private const val MODE_POPULAR = "popular"
        private const val MODE_LATEST = "latest"
        private const val MODE_STATUS = "status"
        private const val MODE_PROFILE = "profile"
        private const val MODE_GUEST_SEARCH = "guestsearch"
        private const val MODE_LOCAL = "localsearch"

        private const val GUEST_TOKEN_TTL_MS = 3 * 60 * 60 * 1000L
        private const val TRENDS_CACHE_TTL_MS = 10 * 60 * 1000L

        private val FALLBACK_TOPICS = listOf(
            "anime", "ciencia", "deportes", "cine", "música", "noticias", "tecnología",
            "videojuegos", "naturaleza", "humor", "fútbol", "baloncesto", "NASA", "SpaceX",
            "cultura", "animales",
        )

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
        private val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
        private val RESERVED_PROFILE_PATHS = setOf(
            "home", "explore", "search", "notifications", "messages", "i", "settings", "compose",
            "login", "signup", "tos", "privacy", "intent", "share", "hashtag", "about", "jobs",
            "download", "oauth", "account", "lists", "bookmarks", "communities", "premium",
            "verified", "grok", "spaces", "status",
        )

        // Companion caches survive the app recreating the source instance (same classloader).
        private val statusCache = object : LinkedHashMap<String, FxStatus>(64, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, FxStatus>?): Boolean = size > MAX_CACHE
        }
        private val postCacheLock = Any()
        private val postCache = LinkedHashMap<String, CachedPost>()
        private var postCacheLoaded = false

        private val guestLock = Any()
        private var guestTokenValue: String? = null
        private var guestTokenTime = 0L

        private val fxThrottleLock = Any()
        private var fxNextRequestAt = 0L
        private val fxEnrichLock = Any()

        private val trendsLock = Any()
        private val trendsCache = mutableMapOf<Int, Pair<Long, List<String>>>()

        private val guestSearchCache = object : LinkedHashMap<String, Pair<Long, List<FxStatus>>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, List<FxStatus>>>?): Boolean = size > SEARCH_CACHE_SIZE
        }
    }
}
