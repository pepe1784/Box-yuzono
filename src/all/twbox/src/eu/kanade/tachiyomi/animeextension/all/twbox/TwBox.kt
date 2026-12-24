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
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * TWbox: X/Twitter videos as a normal Aniyomi/ExtYomi video source.
 *
 * - Catálogo general y búsqueda de texto usan la sesión de X del usuario (cookies del WebView de
 *   ExtYomi o pegadas en ajustes) contra la API Relay de x-web:
 *   `https://api.x.com/graphql/<op>/SearchByRawQuery` y tendencias de X. Sin sesión, X bloquea
 *   search/explore (HTTP 404) aunque acepte perfiles; se cae al catálogo de cuentas de respaldo
 *   (FxTwitter) y a la búsqueda local en la caché.
 * - La API pública de FxTwitter (`/2/status/<id>`) resuelve fichas, episodios y URLs directas
 *   MP4/HLS de video.twimg.com.
 * - Separación de medios: los videos/GIF de X (`video`/`animated_gif`) son reproducibles y las
 *   fotos (`photo`) no entran al catálogo; enlazar una publicación solo de imágenes devuelve una
 *   ficha informativa con 0 episodios.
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

    // Shared app cookie jar (shared with the WebView) + manual cookies from settings. The jar is
    // turned off on this client so BridgeInterceptor does not overwrite the merged Cookie header.
    private val xClient: OkHttpClient by lazy {
        val sharedJar = client.cookieJar
        client.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .addInterceptor { chain ->
                val request = chain.request()
                val host = request.url.host
                val usesX = host == "x.com" || host.endsWith(".x.com") ||
                    host == "twitter.com" || host.endsWith(".twitter.com")
                if (!usesX) return@addInterceptor chain.proceed(request)
                val cookies = mergedCookies(sharedJar)
                if (cookies.isEmpty()) return@addInterceptor chain.proceed(request)
                val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
                chain.proceed(request.newBuilder().header("Cookie", cookieHeader).build())
            }
            .build()
    }

    // Cookie-less client for guest tokens and trends (X serves trends to guests).
    private val guestClient: OkHttpClient by lazy {
        client.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()
    }

    // ============================ Catalogue ============================

    override fun popularAnimeRequest(page: Int): Request = catalogRequest(page, MODE_POPULAR)

    override fun popularAnimeParse(response: Response): AnimesPage {
        return when (response.request.header(HEADER_MODE)) {
            MODE_X_POPULAR -> parseXCatalog(response, MODE_POPULAR)
            else -> parseFeed(response, MODE_POPULAR)
        }
    }

    override fun latestUpdatesRequest(page: Int): Request = catalogRequest(page, MODE_LATEST)

    override fun latestUpdatesParse(response: Response): AnimesPage {
        return when (response.request.header(HEADER_MODE)) {
            MODE_X_LATEST -> parseXCatalog(response, MODE_LATEST)
            else -> parseFeed(response, MODE_LATEST)
        }
    }

    private fun catalogRequest(page: Int, mode: String): Request {
        val pageNo = page.coerceAtLeast(1)
        return if (currentXSession() != null) {
            GET("https://$TWBOX_LOCAL_HOST/xcatalog", headers).newBuilder()
                .header(HEADER_MODE, if (mode == MODE_POPULAR) MODE_X_POPULAR else MODE_X_LATEST)
                .header(HEADER_PAGE, pageNo.toString())
                .build()
        } else {
            feedRequest(pageNo, mode)
        }
    }

    /** Catálogo general con sesión: una tendencia/tema por página, buscando solo vídeos. */
    private fun parseXCatalog(response: Response, mode: String): AnimesPage {
        val page = response.request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        response.close()
        val product = if (mode == MODE_POPULAR) "Top" else "Latest"
        val topics = catalogTopics()
        if (topics.isEmpty()) return AnimesPage(emptyList(), false)
        val includeGifs = includeGifs()
        val hideSensitive = hideSensitive()
        val stored = if (page <= 1) null else xFeedIndex(mode, topics, page)
        val start = ((stored ?: (page - 1)) % topics.size + topics.size) % topics.size
        var found: List<FxStatus> = emptyList()
        var usedIndex = start
        var attempts = 0
        while (attempts < X_TOPIC_ATTEMPTS && attempts < topics.size) {
            val index = (start + attempts) % topics.size
            val topic = topics[index]
            val rawQuery = buildTopicQuery(topic)
            val result = searchX(rawQuery, product, cursor = null)
            val candidates = result?.statuses.orEmpty()
                .filter { isCatalogCandidate(it, includeGifs, hideSensitive) }
                .distinctBy { it.id }
            if (candidates.isNotEmpty()) {
                found = candidates
                usedIndex = index
                break
            }
            attempts++
        }
        val next = if (found.isNotEmpty()) usedIndex + 1 else start + attempts + 1
        val hasNext = next < topics.size
        saveXFeedIndex(mode, topics, page + 1, if (hasNext) next else null)
        if (found.isEmpty()) {
            Log.w(TAG, "catálogo X $product p$page sin vídeos en ${attempts} tema(s)")
            return AnimesPage(emptyList(), false)
        }
        found.forEach(::rememberStatus)
        cachePosts(found)
        val sorted = when (mode) {
            MODE_POPULAR -> found.sortedWith(
                compareByDescending<FxStatus> { popularity(it) }
                    .thenByDescending { it.created_timestamp ?: 0L },
            )
            else -> found.sortedByDescending { it.created_timestamp ?: 0L }
        }
        val entries = sorted.take(X_FEED_PAGE_LIMIT).map { animeFromStatus(it) }
        Log.d(
            TAG,
            "catálogo X $product p$page tema '${topics.getOrNull(usedIndex)}' -> " +
                "${entries.size} vídeos, más=$hasNext",
        )
        return AnimesPage(entries, hasNext)
    }

    private fun catalogTopics(): List<String> {
        val custom = preferences.getString(PREF_TOPICS_KEY, "").orEmpty()
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("//") }
            .distinctBy { it.lowercase(Locale.US) }
            .take(MAX_TOPICS)
            .toList()
        if (custom.isNotEmpty()) return custom
        val trends = fetchTrends(selectedWoeid()).take(MAX_TOPICS)
        return trends.ifEmpty { FALLBACK_TOPICS }
    }

    private fun buildTopicQuery(topic: String): String {
        val clean = topic.trim()
        val base = if (clean.startsWith("@")) {
            val handle = clean.drop(1).substringBefore(' ').trim()
            val rest = clean.substringAfter(' ', "").trim()
            "from:$handle${if (rest.isEmpty()) "" else " $rest"}"
        } else {
            clean
        }
        return if (base.contains("filter:", ignoreCase = true)) base else "$base filter:video"
    }

    /** Guest fallback: one page per configured account via FxTwitter (no session needed). */
    private fun feedRequest(page: Int, mode: String): Request {
        val pageNo = page.coerceAtLeast(1)
        val accounts = catalogAccounts()
        if (accounts.isEmpty()) {
            return GET("https://$TWBOX_LOCAL_HOST/login-helper", headers).newBuilder()
                .header(HEADER_MODE, MODE_LOGIN)
                .header(HEADER_PAGE, pageNo.toString())
                .build()
        }
        val stored = if (pageNo <= 1) null else feedIndex(mode, accounts, pageNo)
        val rawIndex = stored ?: (pageNo - 1)
        val index = ((rawIndex % accounts.size) + accounts.size) % accounts.size
        val account = accounts[index]
        val url = fxMediaUrl(account.target, count = MEDIA_PAGE_COUNT)
        Log.d(TAG, "feed invitado $mode p$pageNo -> cuenta #$index ${account.target}")
        return apiGet(url).newBuilder()
            .header(HEADER_MODE, mode)
            .header(HEADER_PAGE, pageNo.toString())
            .header(HEADER_ACCOUNT_INDEX, index.toString())
            .build()
    }

    private fun parseFeed(response: Response, mode: String): AnimesPage {
        val request = response.request
        val page = request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        val accounts = catalogAccounts()
        if (request.header(HEADER_MODE) == MODE_LOGIN || accounts.isEmpty()) {
            response.close()
            return if (page <= 1) AnimesPage(listOf(loginHelperAnime()), false) else AnimesPage(emptyList(), false)
        }
        val index = request.header(HEADER_ACCOUNT_INDEX)?.toIntOrNull() ?: (page - 1)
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
            .toMutableList()
        if (page == 1) entries.add(0, loginHelperAnime())
        Log.d(
            TAG,
            "feed invitado $mode p$page: cuenta #$lastIndex, ${first.results.size} con medios, " +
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
        if (BARE_HANDLE_REGEX.matches(trimmed)) {
            resolveHandleToId(trimmed)?.let {
                return profileSearchRequest(trimmed, pageNo)
            }
        }

        val state = filterState(filters)
        return if (currentXSession() != null) {
            xSearchRequest(pageNo, trimmed, state)
        } else {
            localSearchRequest(pageNo, trimmed, state)
        }
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        return when (response.request.header(HEADER_MODE)) {
            MODE_STATUS -> parseStatusSearch(response)
            MODE_PROFILE -> parseProfileResponse(response)
            MODE_X_SEARCH -> parseXSearch(response)
            MODE_TEXT -> parseLocalSearch(response)
            else -> AnimesPage(emptyList(), false)
        }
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

    private fun xSearchRequest(page: Int, query: String, state: XFilterState): Request {
        return GET("https://$TWBOX_LOCAL_HOST/xsearch", headers).newBuilder()
            .header(HEADER_MODE, MODE_X_SEARCH)
            .header(HEADER_PAGE, page.toString())
            .header(HEADER_QUERY, Uri.encode(query.take(MAX_QUERY)))
            .header(HEADER_FILTERS, encodeFilters(state))
            .build()
    }

    /** Búsqueda real en X (SearchByRawQuery) con sesión; aplica filtros de forma local y servidor. */
    private fun parseXSearch(response: Response): AnimesPage {
        val page = response.request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        val query = Uri.decode(response.request.header(HEADER_QUERY).orEmpty()).trim()
        val state = response.request.header(HEADER_FILTERS)?.let(::decodeFilters) ?: XFilterState()
        response.close()
        if (query.isEmpty()) return AnimesPage(emptyList(), false)
        val product = if (state.sort == SORT_LATEST) "Latest" else "Top"
        val cutoff = cutoffSeconds(state)
        val parts = mutableListOf(query)
        if (!query.contains("filter:video", ignoreCase = true)) parts += "filter:video"
        when (state.language) {
            LANG_ES -> parts += "lang:es"
            LANG_EN -> parts += "lang:en"
        }
        cutoff?.let { parts += "since:" + formatDateOnly(it) }
        val rawQuery = parts.joinToString(" ")
        val queryHash = Integer.toHexString("$product|$rawQuery".hashCode())
        val cursor = if (page <= 1) null else xSearchCursor(queryHash, page)
        var result = searchX(rawQuery, product, cursor)
        var next = result?.nextCursor
        var statuses = result?.statuses.orEmpty()
        var skips = 0
        while (applySearchFilters(statuses, state).isEmpty() && !next.isNullOrEmpty() && skips < X_EMPTY_SEARCH_SKIPS) {
            skips++
            val following = searchX(rawQuery, product, next) ?: break
            statuses = following.statuses
            next = following.nextCursor
        }
        statuses.forEach(::rememberStatus)
        cachePosts(statuses)
        val filtered = applySearchFilters(statuses, state)
        val sorted = if (state.sort == SORT_LATEST) {
            filtered.sortedByDescending { it.created_timestamp ?: 0L }
        } else {
            filtered.sortedWith(
                compareByDescending<FxStatus> { popularity(it) }
                    .thenByDescending { it.created_timestamp ?: 0L },
            )
        }
        saveXSearchCursor(queryHash, page + 1, next)
        val entries = sorted.take(X_SEARCH_LIMIT).map { animeFromStatus(it) }
        Log.d(
            TAG,
            "búsqueda X '${query.take(50)}' p$page -> ${entries.size} vídeos, " +
                "saltos=$skips, más=${!next.isNullOrEmpty()}",
        )
        return AnimesPage(entries, !next.isNullOrEmpty())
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
            contentOk && sensitiveOk && periodOk
        }.distinctBy { it.id }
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

    private fun localSearchRequest(page: Int, query: String, state: XFilterState): Request {
        // Intercepted locally (TwboxLocalInterceptor): without an X session, text search only
        // filters the catalogue index saved by previous parsers. Zero network requests.
        return GET("https://$TWBOX_LOCAL_HOST/search", headers).newBuilder()
            .header(HEADER_MODE, MODE_TEXT)
            .header(HEADER_PAGE, page.toString())
            .header(HEADER_QUERY, Uri.encode(query.take(MAX_QUERY)))
            .header(HEADER_FILTERS, encodeFilters(state))
            .build()
    }

    private fun parseLocalSearch(response: Response): AnimesPage {
        val page = response.request.header(HEADER_PAGE)?.toIntOrNull() ?: 1
        val state = response.request.header(HEADER_FILTERS)?.let(::decodeFilters) ?: XFilterState()
        response.close()
        if (page > 1) return AnimesPage(emptyList(), false)
        val query = Uri.decode(response.request.header(HEADER_QUERY).orEmpty()).trim()
        val tokens = query.split(TOKEN_SPLIT_REGEX)
            .map { it.trim().removePrefix("#").lowercase(Locale.US) }
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return AnimesPage(emptyList(), false)
        val cutoff = cutoffSeconds(state)
        val posts = cachedPosts()
        val filtered = posts.asSequence()
            .filter { post ->
                val contentOk = when (state.content) {
                    CONTENT_VIDEOS_ONLY -> post.hasVideo
                    CONTENT_GIFS_ONLY -> post.hasGif && !post.hasVideo
                    else -> true
                }
                val sensitiveOk = state.sensitive == SENSITIVE_SHOW || !post.sensitive
                val periodOk = cutoff == null || post.created >= cutoff
                contentOk && sensitiveOk && periodOk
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
        val matches = sorted.distinctBy { it.id }
            .take(LOCAL_SEARCH_LIMIT)
            .map { cachedPostToAnime(it) }
            .toList()
        if (matches.isNotEmpty()) {
            Log.d(TAG, "búsqueda local '$query' -> ${matches.size} de ${posts.size} en caché")
        }
        return AnimesPage(matches, false)
    }

    // ============================== Details =============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        if (isLoginHelperUrl(anime.url)) {
            return GET("https://$TWBOX_LOCAL_HOST/login-helper", headers).newBuilder()
                .header(HEADER_MODE, MODE_LOGIN)
                .build()
        }
        val id = extractStatusId(anime.url)
            ?: throw Exception("URL de publicación no válida: ${anime.url}")
        return apiGet(fxStatusUrl(id)).newBuilder()
            .header(HEADER_MODE, MODE_STATUS)
            .build()
    }

    override fun animeDetailsParse(response: Response): SAnime {
        if (response.request.header(HEADER_MODE) == MODE_LOGIN) {
            response.close()
            return loginHelperAnime()
        }
        val body = response.use { it.body.string() }
        val parsed = parseFxStatusResponse(body)
        val status = parsed?.status ?: throw Exception(
            "FxTwitter no devolvió la publicación (${parsed?.message ?: "HTTP ${response.code}"}).",
        )
        rememberStatus(status)
        cachePosts(listOf(status))
        return animeFromStatus(status)
    }

    private fun loginHelperAnime(): SAnime = SAnime.create().apply {
        url = LOGIN_HELPER_URL
        title = "Inicia sesión en X para ver tendencias y búsqueda"
        author = "TWbox"
        thumbnail_url = ""
        description = buildString {
            append("X no permite buscar ni ver el catálogo general (tendencias/explorar) sin sesión: responde 404 a invitados. ")
            append("Para activar el catálogo general y la búsqueda por texto:\n\n")
            append("1. Abre el WebView de esta entrada y toca «Iniciar sesión» en x.com.\n")
            append("2. Vuelve a la fuente y actualiza Populares/Recientes.\n")
            append("3. Si la app no comparte esas cookies, copia auth_token y ct0 de x.com y pégalas en Ajustes de TWbox → «Sesión de X (cookies)».\n\n")
            append("Sin sesión siguen funcionando: enlaces o IDs de publicaciones, @cuentas, el catálogo de cuentas de respaldo ")
            append("y la búsqueda de texto sobre la caché local.")
        }
        genre = "Aviso"
        initialized = true
    }

    private fun isLoginHelperUrl(url: String): Boolean = url == LOGIN_HELPER_URL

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
        if (isLoginHelperUrl(anime.url)) return@withContext emptyList()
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

    // ========================== X session / API ========================

    private fun mergedCookies(jar: CookieJar): Map<String, String> {
        val out = linkedMapOf<String, String>()
        listOf("https://x.com", "https://api.x.com").forEach { base ->
            runCatching { jar.loadForRequest(base.toHttpUrl()) }.getOrDefault(emptyList()).forEach {
                out[it.name] = it.value
            }
        }
        out.putAll(parseCookieString(preferences.getString(PREF_X_COOKIES_KEY, "").orEmpty()))
        return out
    }

    private fun currentXSession(): XSession? {
        val cookies = mergedCookies(client.cookieJar)
        val auth = cookies["auth_token"].orEmpty()
        val ct0 = cookies["ct0"].orEmpty()
        if (auth.isBlank() || ct0.isBlank()) return null
        return XSession(auth, ct0)
    }

    private fun xApiHeaders(session: XSession): Headers = Headers.Builder()
        .add("Authorization", X_BEARER)
        .add("x-csrf-token", session.ct0)
        .add("x-twitter-active-user", "yes")
        .add("x-twitter-client-language", "en")
        .add("x-twitter-auth-type", "OAuth2Session")
        .add("content-type", "application/json")
        .add("Accept", "*/*")
        .add("Accept-Language", "en-US,en;q=0.9")
        .add("User-Agent", UA)
        .add("Referer", "https://x.com/")
        .add("Origin", "https://x.com")
        .build()

    private fun searchX(rawQuery: String, product: String, cursor: String?): XSearchResult? {
        val session = currentXSession() ?: return null
        val cacheKey = "$product|${cursor.orEmpty()}|$rawQuery"
        val now = System.currentTimeMillis()
        synchronized(searchCache) {
            searchCache[cacheKey]?.let { (time, result) ->
                if (now - time < SEARCH_CACHE_TTL_MS) return result
            }
        }
        val url = buildXSearchUrl(buildXSearchVariables(rawQuery, product, cursor, isLoggedIn = true))
        val request = Request.Builder()
            .url(url)
            .headers(xApiHeaders(session))
            .get()
            .build()
        val result = try {
            xClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(
                        TAG,
                        "SearchByRawQuery HTTP ${response.code} (${rawQuery.take(60)}): " +
                            if (response.code == 404) "sesión caducada o endpoint cambiado" else "error de X",
                    )
                    null
                } else {
                    parseSearchXResponse(response.body.string())?.also {
                        Log.d(
                            TAG,
                            "X search '${rawQuery.take(50)}' -> ${it.statuses.size} tweets, " +
                                "cursor=${!it.nextCursor.isNullOrEmpty()}",
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "SearchByRawQuery fallo de red", e)
            null
        }
        if (result != null) {
            synchronized(searchCache) { searchCache[cacheKey] = now to result }
        }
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
                guestClient.newCall(request).execute().use { response ->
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
            guestClient.newCall(request).execute().use { response ->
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

    private fun selectedWoeid(): Int =
        preferences.getString(PREF_WOEID_KEY, PREF_WOEID_DEFAULT)?.toIntOrNull() ?: PREF_WOEID_DEFAULT.toInt()

    // ============================== Accounts ============================

    private data class CatalogAccount(val target: String, val handle: String?)

    private fun catalogAccounts(): List<CatalogAccount> {
        val raw = preferences.getString(PREF_ACCOUNTS_KEY, null)
        if (raw == null) return parseAccounts(DEFAULT_ACCOUNTS)
        return parseAccounts(raw)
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

    private fun profileCursorKey(handle: String, page: Int): String =
        "cursor_${handle.removePrefix("@").lowercase(Locale.US)}_$page"

    private fun profileCursor(handle: String, page: Int): String? =
        preferences.getString(profileCursorKey(handle, page), null)?.takeIf { it.isNotEmpty() }

    private fun saveProfileCursor(handle: String, page: Int, cursor: String?) {
        val key = profileCursorKey(handle, page)
        val editor = preferences.edit()
        if (cursor.isNullOrEmpty()) editor.remove(key) else editor.putString(key, cursor)
        editor.apply()
    }

    private fun accountsFingerprint(accounts: List<CatalogAccount>): Int =
        accounts.joinToString("|") { it.target }.hashCode()

    private fun feedIndexKey(mode: String, accounts: List<CatalogAccount>, page: Int): String =
        "feed_${mode}_${accountsFingerprint(accounts)}_$page"

    private fun feedIndex(mode: String, accounts: List<CatalogAccount>, page: Int): Int? =
        preferences.getInt(feedIndexKey(mode, accounts, page), -1).takeIf { it >= 0 }

    private fun saveFeedIndex(mode: String, accounts: List<CatalogAccount>, page: Int, index: Int?) {
        val key = feedIndexKey(mode, accounts, page)
        val editor = preferences.edit()
        if (index == null) editor.remove(key) else editor.putInt(key, index)
        editor.apply()
    }

    private fun xFeedKey(mode: String, topics: List<String>, page: Int): String =
        "xfeed_${mode}_${topics.joinToString("|").hashCode()}_$page"

    private fun xFeedIndex(mode: String, topics: List<String>, page: Int): Int? =
        preferences.getInt(xFeedKey(mode, topics, page), -1).takeIf { it >= 0 }

    private fun saveXFeedIndex(mode: String, topics: List<String>, page: Int, index: Int?) {
        val key = xFeedKey(mode, topics, page)
        val editor = preferences.edit()
        if (index == null) editor.remove(key) else editor.putInt(key, index)
        editor.apply()
    }

    private fun xSearchCursorKey(queryHash: String, page: Int): String = "xcur_${queryHash}_$page"

    private fun xSearchCursor(queryHash: String, page: Int): String? =
        preferences.getString(xSearchCursorKey(queryHash, page), null)?.takeIf { it.isNotEmpty() }

    private fun saveXSearchCursor(queryHash: String, page: Int, cursor: String?) {
        val key = xSearchCursorKey(queryHash, page)
        val editor = preferences.edit()
        if (cursor.isNullOrEmpty()) editor.remove(key) else editor.putString(key, cursor)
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

    private fun formatDate(seconds: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(seconds * 1000L))

    private fun formatDateOnly(seconds: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.format(Date(seconds * 1000L))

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

    private class ContentFilter : AnimeFilter.Select<String>(
        "Contenido",
        arrayOf("Vídeos y GIFs", "Solo vídeos", "Solo GIFs"),
    )

    private class SortFilter : AnimeFilter.Select<String>(
        "Orden",
        arrayOf("Populares", "Recientes"),
    )

    private class PeriodFilter : AnimeFilter.Select<String>(
        "Fecha",
        arrayOf("Cualquier fecha", "Últimas 24 h", "Última semana", "Último mes", "Últimos 3 meses", "Último año"),
    )

    private class LanguageFilter : AnimeFilter.Select<String>(
        "Idioma",
        arrayOf("Cualquiera", "Español", "Inglés"),
    )

    private class SensitiveFilter : AnimeFilter.Select<String>(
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

    private fun encodeFilters(state: XFilterState): String =
        "${state.content},${state.sort},${state.period},${state.language},${state.sensitive}"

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
                key = PREF_X_COOKIES_KEY
                title = "Sesión de X (cookies)"
                summary = if (currentXSession() != null) {
                    "Sesión detectada: catálogo general por tendencias y búsqueda real activos"
                } else {
                    "Sin sesión: X bloquea tendencias y búsqueda. Inicia sesión en el WebView o pega auth_token y ct0"
                }
                dialogTitle = "Cookies de x.com"
                dialogMessage = "Opción fácil: abre cualquier entrada y pulsa WebView; inicia sesión en x.com y vuelve. " +
                    "La extensión comparte las cookies del WebView de la app.\n\n" +
                    "Si no se comparten, pega aquí las cookies de x.com (solo hacen falta auth_token y ct0), por ejemplo:\n" +
                    "auth_token=xxxx; ct0=yyyy\n\n" +
                    "Se guardan solo en las preferencias locales de esta extensión y solo se envían a x.com."
                setDefaultValue("")
                setOnBindEditTextListener { editText ->
                    editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    editText.minLines = 3
                    editText.maxLines = 8
                    editText.setHorizontallyScrolling(false)
                }
            },
        )
        screen.addPreference(
            EditTextPreference(screen.context).apply {
                key = PREF_TOPICS_KEY
                title = "Temas del catálogo (con sesión)"
                val custom = customTopics()
                summary = if (custom.isEmpty()) {
                    "Vacío = tendencias de X según la región"
                } else {
                    "${custom.size} tema(s): ${custom.take(3).joinToString(", ")}"
                }
                dialogTitle = "Temas del catálogo"
                dialogMessage = "Con sesión, cada página de Populares/Recientes busca en X uno de estos temas con «filter:video». " +
                    "Una línea por tema: #etiqueta, texto libre o @usuario (se convierte en from:usuario). " +
                    "Vacío = usar las tendencias actuales de X. Las líneas que empiezan por // se ignoran."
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
            EditTextPreference(screen.context).apply {
                key = PREF_ACCOUNTS_KEY
                title = "Cuentas de respaldo (solo sin sesión)"
                summary = "${catalogAccounts().size} cuentas configuradas"
                dialogTitle = "Cuentas de respaldo"
                dialogMessage = "Solo se usan cuando no hay sesión de X. Una cuenta por línea: id:12345 (recomendado), " +
                    "@usuario o enlace al perfil. Las líneas que empiezan por # son comentarios. " +
                    "Si lo dejas vacío o solo con comentarios, sin sesión se mostrará la tarjeta para iniciar sesión en X."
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
        private const val FEED_PAGE_LIMIT = 30
        private const val X_FEED_PAGE_LIMIT = 30
        private const val X_SEARCH_LIMIT = 40
        private const val X_TOPIC_ATTEMPTS = 4
        private const val X_EMPTY_SEARCH_SKIPS = 2
        private const val LOCAL_SEARCH_LIMIT = 60
        private const val MAX_QUERY = 400
        private const val MAX_TOPICS = 20
        private const val TITLE_MAX = 110
        private const val MAX_CACHE = 600
        private const val MAX_CACHED_POSTS = 120
        private const val MAX_ACCOUNTS = 120
        private const val MAX_FEED_ACCOUNT_SKIPS = 3
        private const val MAX_EMPTY_PAGE_SKIPS = 3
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

        private const val PREF_X_COOKIES_KEY = "x_cookies"
        private const val PREF_TOPICS_KEY = "catalog_topics"
        private const val PREF_WOEID_KEY = "trends_region"
        private const val PREF_WOEID_DEFAULT = "23424950"
        private const val PREF_ACCOUNTS_KEY = "preferred_accounts"
        private const val PREF_INCLUDE_GIFS_KEY = "include_gifs"
        private const val PREF_INCLUDE_GIFS_DEFAULT = true
        private const val PREF_HIDE_SENSITIVE_KEY = "hide_sensitive"
        private const val PREF_HIDE_SENSITIVE_DEFAULT = true
        private const val PREF_HANDLE_IDS_KEY = "handle_ids"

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
        private const val HEADER_ACCOUNT_INDEX = "X-TWBOX-ACCOUNT-INDEX"
        private const val HEADER_HANDLE = "X-TWBOX-HANDLE"
        private const val HEADER_QUERY = "X-TWBOX-QUERY"
        private const val HEADER_FILTERS = "X-TWBOX-FILTERS"
        private const val HEADER_VIDEO_INDEX = "X-TWBOX-VIDEO-INDEX"

        private const val MODE_POPULAR = "popular"
        private const val MODE_LATEST = "latest"
        private const val MODE_X_POPULAR = "xpopular"
        private const val MODE_X_LATEST = "xlatest"
        private const val MODE_STATUS = "status"
        private const val MODE_PROFILE = "profile"
        private const val MODE_X_SEARCH = "xsearch"
        private const val MODE_TEXT = "text"
        private const val MODE_LOGIN = "login"

        private const val LOGIN_HELPER_URL = "https://x.com/login"

        private const val GUEST_TOKEN_TTL_MS = 3 * 60 * 60 * 1000L
        private const val TRENDS_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val SEARCH_CACHE_TTL_MS = 90 * 1000L

        private val FALLBACK_TOPICS = listOf(
            "anime", "ciencia", "deportes", "cine", "música", "noticias", "tecnología",
            "videojuegos", "naturaleza", "humor", "fútbol", "baloncesto", "NASA", "SpaceX",
            "cultura", "animales",
        )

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

        private val trendsLock = Any()
        private val trendsCache = mutableMapOf<Int, Pair<Long, List<String>>>()

        private val searchCache = object : LinkedHashMap<String, Pair<Long, XSearchResult>>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, XSearchResult>>?): Boolean = size > 24
        }
    }
}
