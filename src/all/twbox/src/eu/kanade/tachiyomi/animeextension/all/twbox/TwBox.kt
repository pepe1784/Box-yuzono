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
import kotlinx.coroutines.CompletableDeferred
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
 *   respaldos. Cada publicación se resuelve con la API pública de FxTwitter (`/2/status/<id>`) y,
 *   si FxTwitter la da por no disponible (posts sensibles/de adultos), con vxTwitter.
 * - Las consultas para adultos explícitas se detectan y van directas a Bing (Yahoo/DDG devuelven
 *   vacío para esos términos), con expansión de términos y filtro de contenido sensible mostrado
 *   por defecto; los hashtags se normalizan sin `#` para buscar el tema.
 * - Cada consulta/tema tiene un feed persistente con cursor de descubrimiento (Yahoo b=1 → b=61 →
 *   DDG → páginas de Bing) y un conjunto de IDs ya entregados, de modo que deslizar carga resultados
 *   nuevos y no repite los primeros.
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

    // Browser-like headers for the direct vxTwitter call (Cloudflare-friendly).
    private val vxDirectHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", UA)
            .add("Accept", "application/json, text/plain, */*")
            .add("Accept-Language", "es-ES,es;q=0.9,en;q=0.8")
            .add("Referer", "https://www.vxtwitter.com/")
            .add("Origin", "https://www.vxtwitter.com")
            .add("sec-ch-ua", "\"Google Chrome\";v=\"131\", \"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\"")
            .add("sec-ch-ua-mobile", "?0")
            .add("sec-ch-ua-platform", "\"Windows\"")
            .add("Sec-Fetch-Dest", "empty")
            .add("Sec-Fetch-Mode", "cors")
            .add("Sec-Fetch-Site", "same-site")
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
     * Guest catalogue built from per-topic feeds. Each page mixes up to
     * [CATALOG_TOPICS_PER_PAGE] topics, each contributing at most [CATALOG_PER_TOPIC_TAKE] fresh
     * videos, so swiping keeps loading different posts: every topic feed keeps its own discovery
     * cursor and delivered set (Yahoo page 1 → Yahoo page 2 → DuckDuckGo → Bing pages). When
     * custom topics run out, general fallback topics keep the catalogue alive instead of showing an
     * empty grid.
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
        val canCycle = topics.size > CATALOG_TOPICS_PER_PAGE * 2
        val remaining = if (canCycle) topics.size else (topics.size - start).coerceAtLeast(1)
        val maxTries = minOf(CATALOG_TOPIC_TRIES, remaining)
        val minTopics = minOf(CATALOG_MIN_TOPICS, maxTries)
        var tried = 0
        while (tried < maxTries) {
            if (tried >= minTopics && collected.size >= X_FEED_PAGE_LIMIT) break
            if (tried >= CATALOG_TOPICS_PER_PAGE && collected.size >= CATALOG_MIN_PAGE) break
            val topic = topics[(start + tried) % topics.size]
            val feed = topicFeed(topic)
            if (feed.term.isEmpty()) {
                tried++
                continue
            }
            val want = minOf(X_FEED_PAGE_LIMIT - collected.size, CATALOG_PER_TOPIC_TAKE)
            val statuses = takeFreshStatuses(
                feed = feed,
                deliveryKey = "cat_$mode",
                want = want,
                minReady = if (feed.adult) want else minOf(want, CATALOG_TOPIC_MIN_READY),
                maxPumps = CATALOG_TOPIC_PUMPS,
            ) { status ->
                isCatalogCandidate(status, includeGifs, hideSensitive) && relevantToFeed(feed, status)
            }
            if (statuses.isNotEmpty()) {
                usedTopics += topic
                statuses.forEach { status ->
                    if (collected.size < X_FEED_PAGE_LIMIT) collected.putIfAbsent(status.id, status)
                }
            }
            tried++
        }

        var fallbackUsed = false
        if (collected.isEmpty()) {
            for (attempt in 0 until CATALOG_FALLBACK_TRIES) {
                val fallback = fallbackTopic(mode, page, attempt)
                val fbFeed = topicFeed(fallback)
                val statuses = takeFreshStatuses(
                    feed = fbFeed,
                    deliveryKey = "cat_$mode",
                    want = X_FEED_PAGE_LIMIT,
                    minReady = CATALOG_TOPIC_MIN_READY,
                    maxPumps = CATALOG_TOPIC_PUMPS + 2,
                ) { status ->
                    isCatalogCandidate(status, includeGifs, hideSensitive) && relevantToFeed(fbFeed, status)
                }
                if (statuses.isNotEmpty()) {
                    fallbackUsed = true
                    usedTopics += "respaldo:$fallback"
                    statuses.forEach { status ->
                        if (collected.size < X_FEED_PAGE_LIMIT) collected.putIfAbsent(status.id, status)
                    }
                    break
                }
            }
        }

        val next = (start + tried) % topics.size
        val hasNext = collected.isNotEmpty()
        if (collected.isNotEmpty()) {
            saveXFeedIndex(mode, topics, page + 1, if (fallbackUsed) start else next)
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
                "[${usedTopics.joinToString(" | ").take(140)}]; siguiente=$next, más=$hasNext",
        )
        return AnimesPage(entries, hasNext)
    }

    private fun fallbackTopic(mode: String, page: Int, attempt: Int): String {
        val base = if (mode == MODE_POPULAR) 0 else FALLBACK_TOPICS.size / 2
        val raw = base + page - 1 + attempt * 3
        val index = (raw % FALLBACK_TOPICS.size + FALLBACK_TOPICS.size) % FALLBACK_TOPICS.size
        return FALLBACK_TOPICS[index]
    }

    private fun catalogTopics(): List<String> {
        val custom = customTopics()
        if (custom.isNotEmpty()) return custom
        val trends = fetchTrends(selectedWoeid()).take(MAX_TOPICS)
        return trends.ifEmpty { FALLBACK_TOPICS }
    }

    /** Converts a catalogue topic line into the search term used for discovery. */
    private fun topicBase(topic: String): String {
        val clean = topic.trim().take(MAX_TOPIC_LENGTH)
        val first = clean.substringBefore(' ')
        val rest = clean.substringAfter(' ', "").trim()
        return if (first.startsWith("@") && first.length in 2..16) {
            "from:${first.drop(1)}" + if (rest.isEmpty()) "" else " $rest"
        } else {
            clean
        }
    }

    private fun topicFeed(topic: String): QueryFeed {
        val term = normalizeDiscoveryTerm(topicBase(topic))
        return getOrCreateFeed("cat|${term.lowercase(Locale.US)}", term, catalog = true)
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
        val status = resolveStatusFromFxResponse(response, body)
            ?: throw Exception("La publicación no está disponible en FxTwitter ni vxTwitter (HTTP ${response.code}).")
        cachePosts(listOf(status))
        return AnimesPage(listOf(animeFromStatus(status)), false)
    }

    /**
     * Guest text search backed by a persistent per-query feed. Each call delivers the next fresh
     * results for the requested page (never repeating already delivered IDs): it pumps discovery
     * and resolution until it has a full page, or less if the current discovery batch ran dry, in
     * which case `hasNext` stays true so swiping fetches the next Yahoo/Bing page. Adult queries
     * skip Yahoo/DuckDuckGo (they return nothing for explicit terms) and use Bing video pages with
     * adult term expansion; vxTwitter resolves media that FxTwitter tombstones.
     */
    private fun parseGuestSearch(response: Response): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull()?.coerceAtLeast(1) ?: 1
        val query = Uri.decode(request.header(HEADER_QUERY).orEmpty()).trim()
        val state = request.header(HEADER_FILTERS)?.let(::decodeFilters) ?: XFilterState()
        response.close()
        if (query.isEmpty()) return AnimesPage(emptyList(), false)

        val term = normalizeDiscoveryTerm(query)
        if (term.isEmpty()) return AnimesPage(emptyList(), false)
        val feed = getOrCreateFeed("search|${term.lowercase(Locale.US)}", term, catalog = false)
        val pageItems: List<FxStatus>
        val hasNext: Boolean
        val minReady = if (feed.adult) SEARCH_PAGE_LIMIT else SEARCH_MIN_PAGE_RESULTS
        synchronized(feed) {
            val filterKey = encodeFilters(state)
            val delivered: MutableSet<String> = if (page <= 1) {
                HashSet<String>().also { feed.delivered[filterKey] = it }
            } else {
                feed.delivered.getOrPut(filterKey) { HashSet() }
            }
            fun available(): List<FxStatus> {
                val filtered = applySearchFilters(feed.statuses, state)
                    .filter { it.id !in delivered && relevantToFeed(feed, it) }
                return if (state.sort == SORT_LATEST) {
                    filtered.sortedByDescending { it.created_timestamp ?: 0L }
                } else {
                    filtered.sortedWith(
                        compareByDescending<FxStatus> { popularity(it) }
                            .thenByDescending { it.created_timestamp ?: 0L },
                    )
                }
            }
            var avail = available()
            var pumps = 0
            while (avail.size < SEARCH_PAGE_LIMIT && pumps < SEARCH_MAX_PUMPS_PER_PAGE) {
                if (feed.pending.isEmpty() && feed.exhausted) break
                if (feed.pending.isEmpty() && avail.size >= minReady) break
                if (!pumpFeed(feed, FEED_FETCH_BATCH)) break
                pumps++
                avail = available()
            }
            pageItems = avail.take(SEARCH_PAGE_LIMIT)
            pageItems.forEach { delivered.add(it.id) }
            val remaining = available().isNotEmpty()
            hasNext = remaining || !feed.exhausted || feed.pending.isNotEmpty()
            Log.d(
                TAG,
                "búsqueda invitado '$query' (${encodeFilters(state)}) p$page: " +
                    "fichas=${feed.statuses.size}, entregados=${delivered.size}, pumps=$pumps, " +
                    "resultados=${pageItems.size}, más=$hasNext, feedAgotado=${feed.exhausted}",
            )
        }
        if (pageItems.isEmpty()) {
            if (page == 1) {
                val local = localSearchAnimes(query, state, page = 1, limit = SEARCH_PAGE_LIMIT)
                if (local.isNotEmpty()) {
                    Log.d(TAG, "búsqueda '$query' sin resultados en red: ${local.size} de caché local")
                    return AnimesPage(local, false)
                }
            }
            return AnimesPage(emptyList(), false)
        }
        cachePosts(pageItems)
        return AnimesPage(pageItems.map { animeFromStatus(it) }, hasNext)
    }

    private fun queryTokens(rawQuery: String): List<String> = rawQuery.split(WHITESPACE_REGEX)
        .map { it.trim().removePrefix("#") }
        .filter { it.length >= 2 && !it.contains(':') && !it.startsWith("-") }
        .map(::normalizeSearch)
        .filter { it.isNotEmpty() && it !in QUERY_STOPWORDS }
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
            val sensitiveOk = state.sensitive != SENSITIVE_HIDE || status.possibly_sensitive != true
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
                val sensitiveOk = state.sensitive != SENSITIVE_HIDE || !post.sensitive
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
        val status = resolveStatusFromFxResponse(response, body)
            ?: throw Exception("La publicación no está disponible en FxTwitter ni vxTwitter (HTTP ${response.code}).")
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

    private fun statusIdFromFxResponse(response: Response): String? = response.request.url.pathSegments.lastOrNull()?.takeIf { BARE_STATUS_ID_REGEX.matches(it) }

    /**
     * Resolves a status from an already executed FxTwitter response. If FxTwitter returns an error
     * or a tombstone/empty status (usual for adult/age-restricted posts), vxTwitter's legacy API is
     * tried, which still serves those posts with direct MP4 media URLs.
     */
    private fun resolveStatusFromFxResponse(response: Response, body: String): FxStatus? {
        val parsed = parseFxStatusResponse(body)
        val direct = parsed?.status?.takeIf { it.id.isNotBlank() }
        if (direct != null) {
            rememberStatus(direct)
            return direct
        }
        val id = statusIdFromFxResponse(response) ?: return null
        // Adult statuses fetched in bulk from a profile are already in the companion cache; reuse
        // them instead of paying another FxTwitter 404 + vxTwitter round trip.
        cachedStatus(id)?.let { return it }
        val fallback = fetchVxStatus(id)
        if (fallback != null) rememberStatus(fallback)
        return fallback
    }

    /**
     * vxTwitter is stricter than FxTwitter (Cloudflare challenges on bursts) and is only used as a
     * fallback, so its request starts are spaced out further apart.
     */
    private fun paceVxRequest() {
        val waitMs = synchronized(vxThrottleLock) {
            val now = System.currentTimeMillis()
            val slot = maxOf(now, vxNextRequestAt)
            vxNextRequestAt = slot + VX_MIN_REQUEST_INTERVAL_MS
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

    /**
     * Resolves an adult/age-restricted post through vxTwitter. Direct api.vxtwitter.com is tried
     * first; if Cloudflare challenges the direct call from OkHttp, the same JSON is fetched through
     * r.jina.ai and, as a last resort, api.allorigins.win.
     */
    private fun fetchVxStatus(id: String): FxStatus? {
        val vxUrl = "https://api.vxtwitter.com/status/$id"
        // 1. Direct vxTwitter API.
        paceVxRequest()
        try {
            client.newCall(GET(vxUrl, vxDirectHeaders)).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body.string()
                    parseVxStatusResponse(body, id)?.let { return it }
                    // HTTP 200 with HTML/other JSON is vxTwitter's own "could not scan this post"
                    // answer (unavailable/deleted); Jina/AllOrigins would return the same, so skip.
                    Log.d(TAG, "vxTwitter directo $id -> sin ficha (${body.length} bytes)")
                    return null
                }
                Log.d(TAG, "vxTwitter directo $id -> HTTP ${response.code}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "vxTwitter directo $id: ${e.message}")
        }

        // 2. Jina reader (fetches vxTwitter server-side and wraps the JSON in data.content).
        paceVxRequest()
        try {
            client.newCall(GET("https://r.jina.ai/$vxUrl", headers)).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body.string()
                    parseJinaVxStatusResponse(body, id)?.let { status ->
                        Log.d(TAG, "vxTwitter $id resuelto vía Jina")
                        return status
                    }
                    Log.d(TAG, "Jina vx $id -> respuesta sin JSON (${body.length} bytes)")
                } else {
                    Log.d(TAG, "Jina vx $id -> HTTP ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Jina vx $id: ${e.message}")
        }

        // 3. AllOrigins raw proxy (slower, but returns the original vx JSON untouched).
        paceVxRequest()
        try {
            val proxyUrl = "https://api.allorigins.win/raw".toHttpUrl().newBuilder()
                .addQueryParameter("url", vxUrl)
                .build()
            client.newCall(GET(proxyUrl.toString(), headers)).execute().use { response ->
                if (response.isSuccessful) {
                    val body = response.body.string()
                    parseVxStatusResponse(body, id)?.let { status ->
                        Log.d(TAG, "vxTwitter $id resuelto vía AllOrigins")
                        return status
                    }
                    Log.d(TAG, "AllOrigins vx $id -> respuesta no JSON (${body.length} bytes)")
                } else {
                    Log.d(TAG, "AllOrigins vx $id -> HTTP ${response.code}")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "AllOrigins vx $id: ${e.message}")
        }
        return null
    }

    private fun fetchStatus(id: String, allowVx: Boolean = true): FxStatus? {
        var fxCode: Int? = null
        try {
            paceFxRequest()
            client.newCall(apiGet(fxStatusUrl(id))).execute().use { response ->
                fxCode = response.code
                if (response.isSuccessful) {
                    val status = parseFxStatusResponse(response.body.string())?.status
                    if (status != null && status.id.isNotBlank()) {
                        rememberStatus(status)
                        return status
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "status $id FxTwitter: ${e.message}")
        }
        if (!allowVx) {
            Log.d(TAG, "status $id no disponible en FxTwitter (HTTP ${fxCode ?: "?"}); vxTwitter omitido")
            return null
        }
        val fallback = fetchVxStatus(id)
        if (fallback != null) {
            Log.d(TAG, "status $id resuelto por vxTwitter (FxTwitter HTTP ${fxCode ?: "?"})")
            rememberStatus(fallback)
            return fallback
        }
        Log.w(TAG, "status $id no disponible (FxTwitter HTTP ${fxCode ?: "?"}, vxTwitter sin datos)")
        return null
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
        val status = resolveStatusFromFxResponse(response, body)
            ?: throw Exception("La publicación no está disponible en FxTwitter ni vxTwitter (HTTP ${response.code}).")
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

    /** Persistent discovery/resolution state for one search query or catalogue topic. */
    private class QueryFeed(
        val term: String,
        val adult: Boolean,
        val bingTerms: List<String>,
        val discoveryCap: Int,
    ) {
        val pending = ArrayDeque<String>()
        val enqueued = HashSet<String>()
        val attempted = HashSet<String>()
        val statuses = ArrayList<FxStatus>()
        val statusIds = HashSet<String>()
        val delivered = HashMap<String, MutableSet<String>>()
        val enqueuedHandles = HashSet<String>()
        val profileHandles = ArrayDeque<String>()
        val profileMore = ArrayDeque<Pair<String, String>>()
        val fetchedProfileCursors = HashSet<String>()
        var yahooActive = !adult
        var yahooOffset = 1
        var ddgDone = adult
        var bingJob = 0
        var discoveryRequests = 0
        var exhausted = false
    }

    /** Removes operators/hash marks and repeated spaces from a query before using it for discovery. */
    private fun normalizeDiscoveryTerm(raw: String): String = raw
        .replace(FILTER_VIDEO_REGEX, " ")
        .replace(SITE_X_REGEX, " ")
        .replace('#', ' ')
        .replace(WHITESPACE_REGEX, " ")
        .trim()
        .take(MAX_QUERY)

    private fun getOrCreateFeed(key: String, term: String, catalog: Boolean): QueryFeed = synchronized(queryFeedLock) {
        queryFeedCache.getOrPut(key) {
            val adult = isAdultTerm(term)
            val cap = when {
                !catalog && adult -> SEARCH_ADULT_DISCOVERY_CAP
                catalog && adult -> CATALOG_ADULT_DISCOVERY_CAP
                !catalog -> SEARCH_DISCOVERY_CAP
                else -> CATALOG_DISCOVERY_CAP
            }
            QueryFeed(
                term = term,
                adult = adult,
                bingTerms = if (adult) adultExpansionTerms(term) else listOf(term),
                discoveryCap = cap,
            )
        }
    }

    private fun feedSiteQuery(term: String): String = "site:x.com $term video"

    /**
     * Adds discovery work to the feed queue:
     * - normal feeds: Yahoo b=1, Yahoo b=61, DuckDuckGo, then Bing video pages (IDs are resolved one
     *   by one with FxTwitter);
     * - adult feeds: Bing pages first collect author handles, then FxTwitter's profile media
     *   endpoint fetches those accounts' videos in bulk. FxTwitter's `/2/status/<id>` tombstones
     *   adult posts, but `/2/profile/<handle>/media` still returns them with full formats, which
     *   gives many real +18 videos per request instead of per-status vxTwitter failures.
     * Returns true when pending IDs were queued or profile statuses were appended.
     */
    private fun fillFeedPending(feed: QueryFeed): Boolean {
        while (!feed.exhausted) {
            if (feed.discoveryRequests >= feed.discoveryCap) {
                feed.exhausted = true
                return false
            }
            val siteQuery = feedSiteQuery(feed.term)
            if (feed.yahooActive) {
                val offset = feed.yahooOffset
                feed.yahooOffset = if (offset == 1) 61 else 0
                if (offset == 61) feed.yahooActive = false
                feed.discoveryRequests++
                val rawRefs = yahooVideoSearch(siteQuery, offset)
                if (rawRefs.isNotEmpty()) {
                    if (enqueueRefs(feed, prefilterRefs(rawRefs, feed.term))) return true
                } else if (offset == 1) {
                    // No first page: skip the second one and go to the fallbacks.
                    feed.yahooActive = false
                }
                continue
            }
            if (!feed.ddgDone) {
                feed.ddgDone = true
                feed.discoveryRequests++
                val rawRefs = ddgVideoSearch(siteQuery)
                if (rawRefs.isNotEmpty() && enqueueRefs(feed, prefilterRefs(rawRefs, feed.term))) return true
                continue
            }
            if (feed.profileHandles.isNotEmpty()) {
                val handle = feed.profileHandles.removeFirst()
                feed.discoveryRequests++
                val userId = lookupUserId(handle)
                if (userId == null) {
                    Log.d(TAG, "perfil @$handle omitido: sin id de usuario")
                    continue
                }
                val page = fetchMediaPage("id:$userId")
                if (page != null) {
                    val added = appendProfileStatuses(feed, page.results)
                    if (added > 0) {
                        page.cursor?.bottom?.takeIf { it.isNotEmpty() }?.let { cursor ->
                            if (feed.fetchedProfileCursors.add("$handle|$cursor")) {
                                feed.profileMore.addLast(handle to cursor)
                            }
                        }
                    }
                    Log.d(TAG, "perfil @$handle (id:$userId) -> ${page.results.size} medios, $added nuevos")
                    if (added > 0) return true
                }
                continue
            }
            if (feed.profileMore.isNotEmpty()) {
                val (handle, cursor) = feed.profileMore.removeFirst()
                feed.discoveryRequests++
                val userId = resolveHandleToId(handle)
                if (userId == null) {
                    Log.d(TAG, "perfil @$handle cursor omitido: sin id")
                    continue
                }
                val page = fetchMediaPage("id:$userId", cursor)
                if (page != null) {
                    val added = appendProfileStatuses(feed, page.results)
                    if (added > 0) {
                        page.cursor?.bottom?.takeIf { it.isNotEmpty() }?.let { next ->
                            if (feed.fetchedProfileCursors.add("$handle|$next")) {
                                feed.profileMore.addLast(handle to next)
                            }
                        }
                    }
                    Log.d(TAG, "perfil @$handle (id:$userId cursor) -> ${page.results.size} medios, $added nuevos")
                    if (added > 0) return true
                }
                continue
            }
            if (feed.bingTerms.isNotEmpty()) {
                val job = feed.bingJob
                val termIdx = job % feed.bingTerms.size
                val afterTerm = job / feed.bingTerms.size
                val pageIdx = afterTerm % BING_FIRST_PAGES.size
                val templateIdx = afterTerm / BING_SEARCH_TEMPLATES
                if (templateIdx >= BING_SEARCH_TEMPLATES) {
                    feed.exhausted = true
                    return false
                }
                feed.bingJob++
                feed.discoveryRequests++
                val bingTerm = feed.bingTerms[termIdx]
                val query = bingTemplateQuery(templateIdx, bingTerm)
                val first = BING_FIRST_PAGES[pageIdx]
                val refs = bingVideoSearchPage(query, first)
                if (refs.isNotEmpty()) {
                    if (feed.adult) {
                        var queued = 0
                        for (ref in refs) {
                            val handle = ref.user.trim().lowercase(Locale.US)
                            if (handle.length in 1..15 && handle != "i" && feed.enqueuedHandles.add(handle)) {
                                feed.profileHandles.addLast(handle)
                                queued++
                            }
                        }
                        if (queued > 0) continue
                    }
                    if (enqueueRefs(feed, prefilterRefs(refs, feed.term))) return true
                }
                continue
            }
            feed.exhausted = true
        }
        return false
    }

    private fun appendProfileStatuses(feed: QueryFeed, results: List<FxStatus>): Int {
        var added = 0
        for (status in results) {
            if (status.id.isBlank() || status.playableVideos.isEmpty()) continue
            if (feed.adult && !relevantToFeed(feed, status)) continue
            if (feed.statusIds.add(status.id)) {
                feed.statuses.add(status)
                rememberStatus(status)
                added++
            }
        }
        return added
    }

    /**
     * Keeps search/catalogue results on topic:
     * - Adult feeds require a genuine adult post (sensitive flag or explicit text markers) and,
     *   when the query has specific terms (hentai, onlyfans, milf, anal...), a matching term in the
     *   post/author (generic terms like porno/sexo/xxx accept any genuine adult post).
     * - Normal feeds require every meaningful query token (accents/case/plural normalised) in the
     *   post text or author name/handle, so Bing/Yahoo loose matches do not leak into results.
     */
    private fun relevantToFeed(feed: QueryFeed, status: FxStatus): Boolean = if (feed.adult) {
        isAdultMediaStatus(status) && matchesAdultQuery(feed.term, status)
    } else {
        matchesPlainQuery(feed.term, status)
    }

    private fun matchesPlainQuery(term: String, status: FxStatus): Boolean {
        val tokens = plainQueryTokens(term)
        if (tokens.isEmpty()) return true
        val haystack = buildStatusHaystack(status)
        return tokens.all { token -> tokenVariants(token).any { haystack.contains(it) } }
    }

    private fun plainQueryTokens(term: String): List<String> = term.split(WHITESPACE_REGEX)
        .map { it.trim().removePrefix("#") }
        .filter { it.length >= 2 && !it.contains(':') && !it.startsWith("-") }
        .map(::normalizeSearch)
        .filter { it.isNotEmpty() && it !in QUERY_STOPWORDS }
        .distinct()

    private fun matchesAdultQuery(term: String, status: FxStatus): Boolean {
        val rawTokens = normalizeSearch(term)
            .split(ADULT_TOKEN_SPLIT_REGEX)
            .filter { it.isNotEmpty() }
        val specific = rawTokens.filterNot { it in ADULT_GENERIC_TOKENS }
        if (specific.isEmpty()) return true
        val haystack = buildStatusHaystack(status)
        if (haystack.isBlank()) return false
        val tokens = haystack.split(ADULT_TOKEN_SPLIT_REGEX).filter { it.isNotEmpty() }.toSet()
        return specific.all { token -> adultTokenMatches(token, haystack, tokens) }
    }

    private fun buildStatusHaystack(status: FxStatus): String = normalizeSearch(
        buildString {
            append(status.text)
            append(' ')
            append(status.author?.name.orEmpty())
            append(' ')
            append(status.author?.screen_name.orEmpty())
        },
    )

    private fun adultTokenMatches(token: String, haystack: String, haystackTokens: Set<String>): Boolean {
        val alternatives = ADULT_QUERY_SYNONYMS[token] ?: listOf(token)
        return alternatives.any { alt ->
            if (alt.contains(' ')) {
                haystack.contains(alt)
            } else {
                tokenVariants(alt).any { variant ->
                    haystackTokens.any { candidate ->
                        candidate == variant || (variant.length >= 5 && candidate.startsWith(variant))
                    }
                }
            }
        }
    }

    /**
     * Keeps profile-media bulk results adult for adult queries: accepts posts flagged sensitive or
     * whose own text contains an explicit adult marker. Text-only (not the author bio/handle) so
     * accounts with adult-sounding names but ordinary videos (e.g. interior design) do not fill an
     * +18 search with normal clips.
     */
    private fun isAdultMediaStatus(status: FxStatus): Boolean {
        if (status.possibly_sensitive == true) return true
        val haystack = normalizeSearch(status.text)
        if (haystack.isEmpty()) return false
        if (ADULT_MEDIA_SUBSTRINGS.any { marker -> haystack.contains(marker) }) return true
        val tokens = haystack.split(ADULT_TOKEN_SPLIT_REGEX).filter { it.isNotEmpty() }
        return tokens.any { token -> token in ADULT_MEDIA_TOKENS }
    }

    private fun enqueueRefs(feed: QueryFeed, refs: List<DdgVideoRef>): Boolean {
        var added = false
        for (ref in refs) {
            if (ref.id.isBlank()) continue
            if (feed.enqueued.add(ref.id)) {
                feed.pending.addLast(ref.id)
                added = true
            }
        }
        return added
    }

    /** Resolves up to [maxIds] queued IDs (or fetches the next profile batch) into the feed. */
    private fun pumpFeed(feed: QueryFeed, maxIds: Int): Boolean {
        if (feed.pending.isEmpty()) {
            val before = feed.statuses.size
            if (!fillFeedPending(feed)) return false
            if (feed.pending.isEmpty()) return feed.statuses.size > before
        }
        val batch = ArrayList<String>(maxIds)
        while (batch.size < maxIds && feed.pending.isNotEmpty()) {
            val id = feed.pending.removeFirst()
            if (feed.attempted.add(id)) batch += id
        }
        if (batch.isEmpty()) return false
        val fetched = enrichStatuses(batch, batch.size, allowVx = feed.adult)
        for (status in fetched) {
            if (feed.statusIds.add(status.id)) feed.statuses.add(status)
        }
        return true
    }

    /**
     * Pulls fresh, filtered statuses from a feed (used by catalogue topics). Stops early once the
     * current discovery batch produced [minReady] items so the next swipe fetches the following
     * Yahoo/Bing page instead of stalling on a topic with few videos.
     */
    private fun takeFreshStatuses(
        feed: QueryFeed,
        deliveryKey: String,
        want: Int,
        minReady: Int,
        maxPumps: Int,
        passes: (FxStatus) -> Boolean,
    ): List<FxStatus> = synchronized(feed) {
        val delivered = feed.delivered.getOrPut(deliveryKey) { HashSet() }
        fun available(): List<FxStatus> = feed.statuses.filter { it.id !in delivered && passes(it) }
        var avail = available()
        var pumps = 0
        while (avail.size < want && pumps < maxPumps) {
            if (feed.pending.isEmpty() && feed.exhausted) break
            if (feed.pending.isEmpty() && avail.size >= minReady) break
            if (!pumpFeed(feed, FEED_FETCH_BATCH)) break
            pumps++
            avail = available()
        }
        val picked = avail.sortedByDescending { it.created_timestamp ?: 0L }.take(want)
        picked.forEach { delivered.add(it.id) }
        Log.d(
            TAG,
            "feed '${feed.term}' ($deliveryKey): ${picked.size} nuevos, pumps=$pumps, " +
                "fichas=${feed.statuses.size}, pendientes=${feed.pending.size}, agotado=${feed.exhausted}",
        )
        picked
    }

    private fun isAdultTerm(term: String): Boolean {
        val normalized = normalizeSearch(term)
        val tokens = normalized.split(ADULT_TOKEN_SPLIT_REGEX).filter { it.isNotEmpty() }
        return tokens.any { it in ADULT_KEYWORDS }
    }

    /**
     * Explicit adult queries are blocked by Yahoo/DuckDuckGo, so they go straight to Bing with a
     * few related adult terms; this also gives search enough results for thin terms like "sexo".
     */
    private fun adultExpansionTerms(term: String): List<String> {
        val normalized = normalizeSearch(term)
        val terms = mutableListOf(term)
        when {
            normalized.contains("porno") || normalized.contains("porn") || normalized.contains("xxx") ||
                normalized.contains("pornografia") ->
                terms += listOf("porno", "porn", "xxx", "sexo")
            normalized.contains("sexo") || normalized.contains("sexual") ->
                terms += listOf("sexo", "erotico", "porno", "porn", "xxx")
            normalized.contains("hentai") -> terms += listOf("hentai", "anime hentai")
            normalized.contains("onlyfans") -> terms += listOf("onlyfans", "porno", "erotico", "porn")
            normalized.contains("nsfw") -> terms += listOf("nsfw", "porno", "erotico", "porn")
            normalized.contains("erotic") -> terms += listOf("erotico", "porno", "porn", "sexo")
            else -> terms += listOf("porno", "erotico", "porn", "sexo")
        }
        val out = LinkedHashSet<String>()
        terms.forEach { raw ->
            val clean = normalizeDiscoveryTerm(raw)
            if (clean.isNotEmpty()) out += clean
        }
        return out.toList()
    }

    private fun bingTemplateQuery(templateIndex: Int, term: String): String = when (templateIndex) {
        0 -> "x.com $term"
        1 -> "x.com $term video"
        2 -> "$term x.com video"
        3 -> "x.com $term filter:video"
        else -> "site:x.com $term video"
    }

    private fun bingVideoSearchPage(query: String, first: Int): List<DdgVideoRef> {
        val url = "https://www.bing.com/videos/search".toHttpUrl().newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("first", first.toString())
            .addQueryParameter("count", "35")
            .addQueryParameter("FORM", "HDRSC2")
            .build()
        val html = getText(url, webHeaders) ?: return emptyList()
        val refs = parseXStatusRefsFromHtml(html)
        if (refs.isNotEmpty()) Log.d(TAG, "Bing '$query' first=$first -> ${refs.size} refs")
        return refs
    }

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
     * Resolves references to full statuses in original order. Cached statuses are reused; missing
     * ones are fetched concurrently in small batches. In-flight requests are coalesced per status
     * ID so two pages asking for the same topic share one request without serialising unrelated
     * searches behind each other.
     */
    private fun enrichStatuses(ids: List<String>, limit: Int, allowVx: Boolean): List<FxStatus> {
        val ordered = ids.distinct().take(limit.coerceAtLeast(1))
        if (ordered.isEmpty()) return emptyList()
        val missing = ordered.filter { cachedStatus(it) == null }
        if (missing.isNotEmpty()) {
            try {
                runBlocking {
                    missing.chunked(FX_FETCH_BATCH).forEach { batch ->
                        val fetched = coroutineScope {
                            batch.map { id -> async(Dispatchers.IO) { fetchStatusCoalesced(id, allowVx) } }.awaitAll()
                        }
                        fetched.forEach { status -> if (status != null) rememberStatus(status) }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "enriquecimiento FxTwitter interrumpido: ${e.message}")
            }
        }
        return ordered.mapNotNull { cachedStatus(it) }
    }

    /** Coalesces concurrent fetches of the same status ID across feeds. */
    private suspend fun fetchStatusCoalesced(id: String, allowVx: Boolean): FxStatus? {
        cachedStatus(id)?.let { return it }
        val deferred: CompletableDeferred<FxStatus?>
        val owner: Boolean
        synchronized(fxInFlightLock) {
            val existing = fxInFlight[id]
            if (existing != null) {
                deferred = existing
                owner = false
            } else {
                val created = CompletableDeferred<FxStatus?>()
                fxInFlight[id] = created
                deferred = created
                owner = true
            }
        }
        if (!owner) return deferred.await()
        val result = try {
            fetchStatus(id, allowVx)
        } catch (e: Exception) {
            Log.w(TAG, "status $id: ${e.message}")
            null
        }
        synchronized(fxInFlightLock) {
            if (fxInFlight[id] === deferred) fxInFlight.remove(id)
        }
        deferred.complete(result)
        return result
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

    /**
     * Resolves a handle to its numeric X user id using the guest UserByScreenName GraphQL query
     * (same endpoint the x-web client uses for guests). FxTwitter's profile media endpoint only
     * works by `id:<id>` for sensitive adult accounts; by handle it answers 404.
     */
    private fun lookupUserId(handle: String): String? {
        val key = handle.removePrefix("@").trim().lowercase(Locale.US)
        if (key.isEmpty()) return null
        resolveHandleToId(key)?.let { return it }
        val token = guestToken() ?: return null
        val vars = """{"screenName":"$key","withIdentity":false,""" +
            """"__relay_internal__pv__xclientsfeaturesappviewercansendmoneyrelayprovider":false,""" +
            """"__relay_internal__pv__xclientsfeaturesappviewerisloggedinrelayprovider":false}"""
        val url = X_USER_BY_SCREEN_NAME_URL.toHttpUrl().newBuilder()
            .addQueryParameter("variables", vars)
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", X_BEARER)
            .header("x-guest-token", token)
            .header("x-csrf-token", token)
            .header("x-twitter-active-user", "yes")
            .header("x-twitter-client-language", "en")
            .header("x-twitter-auth-type", "OAuth2Guest")
            .header("content-type", "application/json")
            .header("Accept", "*/*")
            .header("User-Agent", UA)
            .header("Referer", "https://x.com/")
            .header("Origin", "https://x.com")
            .get()
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "user @$key -> HTTP ${response.code}")
                    return@use null
                }
                val root = fxJson.parseToJsonElement(response.body.string()) as? kotlinx.serialization.json.JsonObject
                val data = root?.objectOrNull("data")
                val result = (data?.objectOrNull("user_result_by_screen_name") ?: data?.objectOrNull("user"))
                    ?.objectOrNull("result")
                if (result?.stringOrNull("__typename") == "UserUnavailable") {
                    Log.d(TAG, "user @$key -> UserUnavailable")
                    return@use null
                }
                val id = result?.stringOrNull("rest_id")
                    ?: result?.stringOrNull("id")
                    ?: result?.objectOrNull("legacy")?.stringOrNull("id_str")
                if (id.isNullOrBlank()) {
                    Log.d(TAG, "user @$key -> sin id")
                    null
                } else {
                    rememberHandleId(key, id)
                    Log.d(TAG, "user @$key -> id $id")
                    id
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "user @$key: ${e.message}")
            null
        }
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
            arrayOf("Mostrar", "Ocultar"),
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
        private const val CATALOG_PER_TOPIC_TAKE = 12
        private const val CATALOG_TOPIC_MIN_READY = 8
        private const val CATALOG_TOPIC_PUMPS = 12
        private const val CATALOG_FALLBACK_TRIES = 2
        private const val CATALOG_DISCOVERY_CAP = 8
        private const val CATALOG_ADULT_DISCOVERY_CAP = 48
        private const val SEARCH_PAGE_LIMIT = 24
        private const val SEARCH_MIN_PAGE_RESULTS = 8
        private const val SEARCH_MAX_PUMPS_PER_PAGE = 14
        private const val SEARCH_DISCOVERY_CAP = 40
        private const val SEARCH_ADULT_DISCOVERY_CAP = 80
        private const val FEED_FETCH_BATCH = 16
        private const val QUERY_FEED_CACHE_SIZE = 24
        private const val FX_FETCH_BATCH = 8
        private const val FX_MIN_REQUEST_INTERVAL_MS = 85L
        private const val VX_MIN_REQUEST_INTERVAL_MS = 300L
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
        private const val SENSITIVE_HIDE = 1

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
        private const val PREF_HIDE_SENSITIVE_DEFAULT = false
        private const val PREF_HANDLE_IDS_KEY = "handle_ids"

        private const val DDG_LOCALE = "es-es"
        private const val YAHOO_MAX_ATTEMPTS = 3
        private val SITE_X_REGEX = Regex("""site:x\.com/?""", RegexOption.IGNORE_CASE)
        private val DDG_VQD_REGEX = Regex("""vqd=["']?([\d-]+)""")
        private val FILTER_VIDEO_REGEX = Regex("""\bfilter:video\b""", RegexOption.IGNORE_CASE)
        private val BING_FIRST_PAGES = intArrayOf(1, 11, 21, 31, 41)
        private const val BING_SEARCH_TEMPLATES = 5
        private val ADULT_TOKEN_SPLIT_REGEX = Regex("""[^a-z0-9+]+""")
        private val ADULT_KEYWORDS = setOf(
            "porno", "porn", "xxx", "sexo", "sexual", "erotico", "erotica", "erotic", "nsfw",
            "hentai", "onlyfans", "adulto", "adultos", "adult", "pornografia", "18+", "+18",
            "desnuda", "desnudas", "desnudo", "desnudos", "tetas", "orgia", "orgias",
            "masturbacion", "squirt", "milf", "lesbiana", "lesbianas", "escort", "escorts",
            "cachonda", "cachondas", "ninfomana", "puta", "putas", "zorra", "zorras", "xvideos",
            "xnxx", "brazzers",
        )
        private val QUERY_STOPWORDS = setOf(
            "de", "del", "la", "el", "los", "las", "y", "o", "u", "a", "al", "en", "con", "para",
            "por", "que", "un", "una", "unos", "unas", "se", "su", "sus", "lo", "le", "les", "es",
            "son", "como", "the", "of", "and", "or", "to", "in", "on", "for", "with", "an", "is", "are",
        )
        private val ADULT_GENERIC_TOKENS = setOf(
            "porno", "porn", "xxx", "sexo", "sexual", "sex", "erotico", "erotica", "erotic", "nsfw",
            "adulto", "adultos", "adult", "pornografia", "+18", "18+", "desnuda", "desnudas", "desnudo",
            "desnudos", "video", "videos", "foto", "fotos", "contenido", "contenidos", "mujer", "mujeres",
            "chica", "chicas", "girl", "girls", "puta", "putas", "zorra", "zorras", "cachonda",
            "cachondas", "caliente", "calientes", "verga", "vergas", "pene", "penes", "pija", "pijas",
            "polla", "pollas", "tetas", "tetasas", "culo", "culos", "culito", "culitos", "rico", "rica",
            "ricos", "ricas", "horny", "hot",
        )
        private val ADULT_QUERY_SYNONYMS = mapOf(
            "hentai" to listOf("hentai", "rule34", "r34", "ahegao", "ecchi"),
            "onlyfans" to listOf("onlyfans", "0nlyfans", "only fans", "onlyfan"),
            "onlyfan" to listOf("onlyfans", "0nlyfans", "only fans", "onlyfan"),
            "lesbiana" to listOf("lesbiana", "lesbianas", "lesbian", "lesbica", "lesbico"),
            "lesbianas" to listOf("lesbiana", "lesbianas", "lesbian", "lesbica", "lesbico"),
            "lesbian" to listOf("lesbiana", "lesbianas", "lesbian", "lesbica", "lesbico"),
            "gay" to listOf("gay", "gays"),
            "anal" to listOf("anal", "anales"),
            "oral" to listOf("oral", "mamada", "mamadas", "mamar", "mamando", "blowjob", "deepthroat", "chupar"),
            "casero" to listOf("casero", "casera", "caseros", "caseras", "amateur"),
            "casera" to listOf("casero", "casera", "caseros", "caseras", "amateur"),
            "espanol" to listOf("espanol", "espanola", "spanish"),
            "espanola" to listOf("espanol", "espanola", "spanish"),
            "latina" to listOf("latina", "latinas", "latino", "latinos"),
            "latinas" to listOf("latina", "latinas", "latino", "latinos"),
            "milf" to listOf("milf", "madura", "maduras", "mature"),
            "culona" to listOf("culona", "culonas", "culon", "culaso", "bigass", "fatass"),
            "culonas" to listOf("culona", "culonas", "culon", "culaso", "bigass", "fatass"),
            "tetas" to listOf("tetas", "tetasas", "tetona", "tetonas", "breasts", "tits", "boobs"),
            "orgia" to listOf("orgia", "orgias", "orgy", "gangbang", "threesome"),
            "masturbacion" to listOf("masturbacion", "masturb", "squirt"),
            "escort" to listOf("escort", "escorts", "scort"),
            "femboy" to listOf("femboy", "femboys", "trap"),
            "futa" to listOf("futa", "futanari"),
            "rubia" to listOf("rubia", "rubias", "blonde", "blondes"),
            "rubias" to listOf("rubia", "rubias", "blonde", "blondes"),
            "morena" to listOf("morena", "morenas", "brunette"),
            "morenas" to listOf("morena", "morenas", "brunette"),
            "asiatica" to listOf("asiatica", "asiaticas", "asian"),
            "asiaticas" to listOf("asiatica", "asiaticas", "asian"),
        )
        private val ADULT_MEDIA_SUBSTRINGS = listOf(
            "porn", "xxx", "hentai", "nsfw", "onlyfans", "xvideos", "xnxx", "brazzers",
            "desnud", "masturb", "cachond", "ninfoman", "erotic", "orgia", "orgasm", "squirt",
            "escort", "lencer", "gordibuen", "culaso", "culon", "culito", "nalga", "tetas",
            "verga", "polla", "semen", "corrida", "mamad", "mamand", "cogiendo", "cogida",
            "cabalg", "excitad", "horny", "blowjob", "deepthroat", "rule34", "r34", "ahegao",
            "ecchi", "femboy", "bigtits", "bigass", "fatass", "breasts", "gangbang", "threesome",
            "creampie", "orgy", "cuerpito", "cuerpazo", "pornografia", "sexologia", "shemale",
            "fuck", "pussy", "dick", "cock", "boobs", "tits", "nude", "nudes", "naked", "topless",
        )
        private val ADULT_MEDIA_TOKENS = setOf(
            "porn", "porno", "sexo", "sexual", "sex", "milf", "fuck", "fucking", "cum", "cumming",
            "suck", "sucking", "ass", "anal", "bbc", "puta", "putas", "zorra", "zorras", "pija",
            "chocho", "desnuda", "desnudo", "caliente", "mamada", "mamar", "coger", "cabalgando",
            "cabalgar", "cuck", "fincuck", "gooner", "plug", "toys", "futa", "trap", "orgasmo",
            "orgasmos", "tetas", "verga", "vergas", "pene", "penes", "chupar", "chupando", "leche",
            "gangbang", "creampie", "latina", "latinas", "chibola", "chibolas", "ricota", "ricas",
        )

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
        private const val X_USER_BY_SCREEN_NAME_URL =
            "https://api.x.com/graphql/gFItwaarqCVk6mXBeVywRA/UserByScreenName"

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
        private val fxInFlightLock = Any()
        private val fxInFlight = HashMap<String, CompletableDeferred<FxStatus?>>()
        private val vxThrottleLock = Any()
        private var vxNextRequestAt = 0L

        private val trendsLock = Any()
        private val trendsCache = mutableMapOf<Int, Pair<Long, List<String>>>()

        private val queryFeedLock = Any()
        private val queryFeedCache = object : LinkedHashMap<String, QueryFeed>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, QueryFeed>?): Boolean = size > QUERY_FEED_CACHE_SIZE
        }
    }
}
