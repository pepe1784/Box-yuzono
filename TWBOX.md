# TWbox — extensión de X/Twitter para ExtYomi (Aniyomi)

Módulo: `src/all/twbox` · paquete `eu.kanade.tachiyomi.animeextension.all.twbox` · clase `.TwBox`
· `extVersionCode = 6` (v14.6) · id de fuente `3371226858326243875` · `lang = all`.

Extensión **normal de vídeo** (`AnimeHttpSource` + `ConfigurableAnimeSource`), no `CarouselAnimeSource`.

## 1. Lo esencial

**No necesita cuenta de X, ni login, ni cookies, ni WebView.** Funciona en invitado:

| Uso | Cómo funciona |
| --- | --- |
| Populares / Recientes | Tendencias actuales de X por región (o «Temas del catálogo») → búsqueda de vídeos de Yahoo con `site:x.com <tema> video` → ficha de cada post con FxTwitter `/2/status/<id>` (y vxTwitter si FxTwitter la da por no disponible) |
| Búsqueda de texto | Yahoo `site:x.com <texto> video` → prefiltro por título/descripción → resolución → filtros locales; si Yahoo/DDG no dan nada, páginas de Bing |
| Búsqueda para adultos | Detección de términos adultos → se salta Yahoo/DDG (devuelven 0 para términos explícitos) → Bing con expansión de términos → FxTwitter/vxTwitter; contenido sensible mostrado por defecto |
| Enlace/ID de publicación | FxTwitter `/2/status/<id>`; si es tombstone/404 (adulto), vxTwitter (directo → Jina → AllOrigins) |
| `@usuario` o enlace de perfil | FxTwitter `/2/profile/<handle\|id:...>/media?count=100` con cursor |
| Reproducción | `media.videos`: MP4 H.264 primero, otros MP4, HLS `m3u8` al final |
| Paginación | Cada consulta/tema tiene un **feed persistente**: al deslizar se piden páginas nuevas (Yahoo b=1 → b=61 → DDG → Bing) y se excluyen los IDs ya entregados |

No se lee ni se envía ninguna cookie de X. En instalaciones que vengan de 14.3/14.4, los ajustes
antiguos «Sesión de X (cookies)» y «Cuentas de respaldo» quedan en preferencias pero **ya no se usan**
ni aparecen en Ajustes.

## 2. Descubrimiento y API (medido el 24-dic-2026)

### 2.1 Feeds (`QueryFeed`)

Cada búsqueda o tema del catálogo crea un `QueryFeed` (caché LRU de 24 feeds) con:

- `pending`: IDs descubiertos pendientes de resolver.
- `enqueued` / `attempted` / `statuses`: deduplicación y fichas ya resueltas.
- `delivered[clave]`: IDs ya entregados a la UI (clave `cat_popular`, `cat_latest` o la tupla de
  filtros de búsqueda) para que ninguna página repita resultados.
- Cursor de descubrimiento: Yahoo `b=1`, Yahoo `b=61`, DuckDuckGo y trabajos de Bing.
- `discoveryCap`: 8 peticiones de descubrimiento por tema normal del catálogo, 28 por tema adulto,
  40 por búsqueda.

Orden de descubrimiento:

1. **Yahoo Vídeos** `GET https://video.search.yahoo.com/search?p=site%3Ax.com+<term>+video&b=1`
   y luego `b=61` (≈60 posts de X por página; `b=121` ya no devuelve resultados).
   Cada tarjeta `li#resitem-N` trae la URL de X (`RU=https%3a%2f%2fx.com%2f...`), título y
   descripción; el parser (`parseYahooVideoResults`) los extrae y `prefilterRefs` descarta los que
   no mencionan los términos de la consulta. HTTP 500 transitorio → 3 intentos (350/700 ms).
2. **DuckDuckGo vídeos** (solo si Yahoo no dio nada):
   `https://duckduckgo.com/?q=...&iax=videos&ia=videos&kl=es-es` → `vqd` →
   `https://duckduckgo.com/v.js?l=es-es&o=json&q=...&vqd=...&f=,,,&p=1`.
   Puede devolver portada/403 si limita la IP; es respaldo.
3. **Bing Vídeos**: 5 plantillas × 5 desplazamientos (`first=1,11,21,31,41`, `count=35`):
   - `x.com <term>`
   - `x.com <term> video`
   - `<term> x.com video`
   - `x.com <term> filter:video`
   - `site:x.com <term> video`

   Los términos de `bingTerms` se intercalan (varía el término más rápido, luego `first`, luego la
   plantilla), de modo que las primeras páginas de cada término llegan pronto. Se normalizan
   `&quot;`, `&amp;`, `\/`, `%2f`, `%3a` y se extraen URLs `x.com/<usuario>/status/<id>`.

### 2.2 Hashtags y contenido para adultos

- **Hashtags**: `normalizeDiscoveryTerm` quita `#`, `filter:video` y `site:x.com` antes de buscar.
  `#gatos` en búsqueda o en «Temas del catálogo» busca `gatos` en Yahoo/Bing (probado: 59 refs en
  Yahoo para `#gatos`). El `#` se conserva solo como texto visible en la consulta.
- **Detección de adultos** (`isAdultTerm`): tokens como `porno`, `porn`, `xxx`, `sexo`, `sexual`,
  `erotico`, `nsfw`, `hentai`, `onlyfans`, `adulto`, `+18/18+`, `desnuda`, `orgia`, `escort`,
  `xvideos`, `xnxx`, `brazzers`, etc. (sin acentos).
- Si es adulto:
  - Se saltan Yahoo y DuckDuckGo (devolvían 0 resultados para términos explícitos).
  - `adultExpansionTerms` amplía términos flojos: `porno` → `porno, porn, xxx, sexo`;
    `sexo` → `sexo, erotico, porno, porn, xxx`; `hentai` → `hentai, anime hentai`;
    `onlyfans` → `onlyfans, porno, erotico, porn`; `nsfw` → `nsfw, porno, erotico, porn`;
    `erotico` → `erotico, porno, porn, sexo`; otro adulto → el término + `porno, erotico, porn, sexo`.
  - El descubrimiento usa los trabajos de Bing con esos términos.
- **Filtro «Contenido sensible»**: ahora el orden es **Mostrar** (por defecto) / **Ocultar**. El
  ajuste de catálogo «Ocultar contenido sensible en Populares/Recientes» también queda
  **desactivado por defecto**. Con «Ocultar» se descartan `possibly_sensitive = true`.

### 2.3 Resolución de publicaciones: FxTwitter + vxTwitter

- **FxTwitter** `GET https://api.fxtwitter.com/2/status/<id>`: ficha completa (`text`, `author`,
  `likes`, `reposts`, `quotes`, `replies`, `views`, `lang`, `created_timestamp`,
  `possibly_sensitive`, `media.videos` con formatos/calidades y `media.photos`).
  Límite documentado 1000 req/min por IP; TWbox espacia inicios cada **85 ms (≈11,7/s)** y reintenta
  429/5xx respetando `Retry-After`.
- **vxTwitter** `GET https://api.vxtwitter.com/status/<id>` (API heredada): devuelve JSON con
  `text`, `user_screen_name`, `user_name`, `likes`, `replies`, `retweets`, `date_epoch`, `lang`,
  `possibly_sensitive` y `media_extended[]` (`type: video|gif|image`, `url` MP4 directa,
  `thumbnail_url`, `duration_millis`, `size`). Es la vía que recupera muchos posts que FxTwitter
  contesta como **404/tombstone** (contenido para adultos/restringido por edad).
  - Cabeceras tipo navegador (`sec-ch-ua`, `Sec-Fetch-*`, `Referer/Origin` de vxtwitter) para pasar
    mejor Cloudflare.
  - Peticiones a vx espaciadas cada **300 ms (≈3,3/s)** y **solo** cuando el feed es adulto o se
    abre un enlace/ficha directamente. Los feeds normales no gastan peticiones vx en posts 404.
  - Si la respuesta directa es HTTP 200 con HTML/JSON inválido (página «Failed to scan your link!»
    de vxTwitter: post borrado/privado/no disponible), se da por no disponible y **no** se prueban
    proxies.
  - Si la llamada directa falla por HTTP no-2xx/red (p. ej. challenge 403 de Cloudflare):
    1. **r.jina.ai**: `GET https://r.jina.ai/https://api.vxtwitter.com/status/<id>`; devuelve un
       wrapper JSON con el JSON de vx dentro de `data.content` (`parseJinaVxStatusResponse`).
    2. **AllOrigins**: `GET https://api.allorigins.win/raw?url=<vx url>`; devuelve el JSON original
       (más lento/inestable; último recurso).
- Fichas directas (`parseStatusSearch`, `animeDetailsParse`, `videoListParse`) usan la misma cascada
  FxTwitter → vxTwitter, así que abrir un enlace adulto también funciona.
- Los `media.videos` de vx se convierten a `FxMediaItem` (`video`/`gif` con formato MP4 y
  `photo` como imagen), y el resto del flujo (`buildVideoList`, episodios, calidades) es común.
- `media.videos` = reproducible; `media.photos` = solo imagen. Los posts solo de imágenes no entran
  al catálogo; enlazados directamente dan ficha «Solo imágenes» con 0 episodios.
- El cliente OkHttp propio de TWbox **no** usa el interceptor de Cloudflare/WebView de la app: una
  respuesta 403/429 falla rápido (se registra y se salta) sin abrir prompts.

### 2.4 Tendencias — invitado de X

- `POST https://api.x.com/1.1/guest/activate.json` (`Authorization: Bearer <web bearer>`) → `guest_token`.
- `GET https://api.x.com/1.1/trends/place.json?id=<WOEID>` con `x-guest-token` → `[0].trends[].name`.
- Regiones: España (23424950, por defecto), México (23424900), Argentina (23424747), Colombia
  (23424787), Chile (23424782), Perú (23424919), EE. UU. (23424977), Venezuela (23424992),
  Ecuador (23424801), Uruguay (23424880), Mundial (1). Todas respondieron 200 en invitado.
- Respaldo: `api.fxtwitter.com/2/trends` (devolvió lista vacía en la medición) y `FALLBACK_TOPICS`.

## 3. Catálogo y búsqueda

### 3.1 Populares / Recientes

- Temas: `Temas del catálogo` si el usuario escribió alguno; si está vacío, tendencias actuales de X
  según la región. Las líneas `//` se ignoran. `@cuenta` se convierte en `from:cuenta` para Yahoo y
  Bing (probado: `site:x.com from:NASA video` devuelve 60 posts de X).
- Cada página mezcla hasta **2 temas** y cada tema aporta como máximo **12 videos nuevos**
  (`takeFreshStatuses`, `minReady=8`, hasta 12 pumps). Si un tema no da nada se prueba el siguiente
  (hasta 5 intentos). Las siguientes páginas siguen con el tema guardado en `xfeed_<modo>_<hash>_<p>`;
  cuando el tema vuelve a salir (listas largas > 4 temas) su feed continúa desde donde iba:
  pendientes → Yahoo b=61 → DDG → Bing. Listas cortas (≤4 temas) no ciclan al azar: agotan cada
  feed y luego pasan al respaldo.
- **Respaldo cuando no hay nada**: si una página queda vacía (tema/hashtag sin resultados indexados
  o feed agotado), se intenta hasta 2 temas de `FALLBACK_TOPICS` rotados por modo y página
  (`anime, ciencia, deportes, cine, música, noticias, tecnología, videojuegos, naturaleza, humor,
  fútbol, baloncesto, NASA, SpaceX, cultura, animales`) para no mostrar una rejilla vacía.
- Filtros propios del catálogo: `include_gifs` (GIFs sí/no) y `hide_sensitive` (por defecto
  **mostrar**). Orden: Populares por `likes + 3·reposts + 2·citas + vistas/50`; Recientes por fecha.
- Log real de tema: `feed 'Feliz Navidad' (cat_popular): 12 nuevos, pumps=1, fichas=43,
  pendientes=8, agotado=false`.

### 3.2 Búsqueda de texto

1. `normalizeDiscoveryTerm` limpia `filter:video`, `site:x.com` y `#`. Si queda vacío → sin resultados.
2. `parseGuestSearch` obtiene/crea el `QueryFeed` de la consulta (clave `search|<term>`):
   - Página 1 reinicia el conjunto `delivered` de esa tupla de filtros; las siguientes páginas no.
   - `available()` = fichas que pasan `applySearchFilters` (contenido, sensible, fecha, idioma) y
     no están en `delivered`, ordenadas por Populares o Recientes.
   - Mientras haya menos de 24 disponibles se llama a `pumpFeed` (resuelve hasta 16 IDs del feed):
     - Si `pending` está vacío y ya hay ≥8 disponibles (`SEARCH_MIN_PAGE_RESULTS`), se corta y se
       devuelve la página parcial con `hasNext=true`; al deslizar se pedirá la siguiente fuente
       (p. ej. Yahoo b=61 o la siguiente página de Bing).
     - Si no hay 8, se sigue descubriendo/resolviendo (hasta 14 pumps por petición).
   - Los resultados entregados se marcan en `delivered`, así que la página siguiente nunca repite IDs
     aunque hayan entrado fichas nuevas con más likes/fecha.
3. Prefiltro: solo se descartan candidatos de Yahoo/DDG cuyo título+descripción no mencionan la
   consulta (normaliza acentos, `#`, plurales simples). Los candidatos de Bing no traen metadatos y
   se conservan; no se aplica un segundo filtro de relevancia sobre el texto de la ficha (eso
   perjudicaba a resultados adultos cuyo texto no contiene literalmente el término buscado).
4. `applySearchFilters` (local): contenido (Vídeos y GIFs / Solo vídeos / Solo GIFs), sensible
   (`sensitive != SENSITIVE_HIDE`), fecha (24 h, semana, mes, 3 meses, año) e idioma (`es`/`en`
   sobre `status.lang`).
5. Si la página 1 queda vacía y el feed está agotado, se cae a la caché local `twbox_catalog.json`.

Ejemplo real `#gatos`: Yahoo `site:x.com gatos video` b1 → 59 refs; página 1:
`fichas=28, entregados=9, pumps=3, resultados=9, más=true, feedAgotado=false`; al deslizar, Yahoo
b61 → 16 refs y página 2: `fichas=82, entregados=28, pumps=4, resultados=19, más=true` (19 nuevos,
sin repetir los 9 anteriores).

### 3.3 Enlaces, IDs y perfiles

- Enlace `x.com/.../status/<id>`, variantes `twitter.com`, `fxtwitter`, `fixupx`, `vxtwitter`, etc.,
  o ID numérico → ficha directa (FxTwitter → vxTwitter).
- `@handle` o URL de perfil → medios recientes del perfil con FxTwitter; tras la primera respuesta
  se guarda `handle=id` en `handle_ids` y las páginas siguientes piden `id:<id>`.
- Un término suelto como `nasa` ya **no** abre la cuenta: es búsqueda de texto normal.

### 3.4 Caché y persistencia

- `SharedPreferences` de la fuente: `catalog_topics`, `trends_region`, `include_gifs`,
  `hide_sensitive`, `handle_ids`, `xfeed_*`, `cursor_*`.
- `cacheDir/twbox_catalog.json`: hasta 120 `CachedPost` (id, url, título, autor, miniatura,
  descripción, género, `searchText`, fecha, likes, sensible, hasVideo, hasGif, **lang**).
- Memoria (compañera, sobrevive recreación de instancia): `statusCache` LRU 600, `trendsCache`
  10 min, `guestToken` 3 h, `queryFeedCache` LRU 24 (estado de paginación), `fxInFlight`
  (`CompletableDeferred` por ID para no duplicar peticiones concurrentes del mismo post).

## 4. Ajustes (4 apartados)

1. **Temas del catálogo** — vacío = tendencias actuales de X según la región. Una línea por tema:
   `#etiqueta`, texto libre o `@cuenta` (también `@cuenta texto` → `from:cuenta texto`). `//` comenta.
2. **Región de tendencias** — lista de 11 regiones/WOEID.
3. **Incluir GIFs en Populares/Recientes** (por defecto activado).
4. **Ocultar contenido sensible en Populares/Recientes** (por defecto **desactivado**).

## 5. Filtros de búsqueda (5 selectores visibles en la hoja «Filter»)

- **Contenido**: Vídeos y GIFs / Solo vídeos / Solo GIFs.
- **Orden**: Populares / Recientes.
- **Fecha**: cualquier fecha, 24 h, semana, mes, 3 meses, año (filtro local por `created_timestamp`).
- **Idioma**: Cualquiera / Español / Inglés (filtro local por `lang`).
- **Contenido sensible**: **Mostrar** (por defecto) / Ocultar.

Todos se aplican localmente sobre las fichas del feed; cambiarlos usa una clave `delivered` distinta
y recalcula desde las fichas ya resueltas, pidiendo más al feed si hace falta.

## 6. Protección contra el fondo de ExtYomi

ExtYomi 0.4.16 Home llama a `getSearchAnime(1, títuloAnime, ...)` para cada sugerencia de AniList
(`StandaloneFeedScreenModel.findLocalEntry` / `findSourceEntry`). Esas ~8 búsquedas automáticas
disparaban cientos de peticiones FxTwitter en segundos (429/Cloudflare). `isHomeBackgroundLookup()`
detecta esas dos rutas por pila de llamadas y responde al instante desde la caché local
(`MODE_LOCAL`), sin red. Las búsquedas normales (pantalla de búsqueda de la fuente o búsqueda inline
de Home) sí van a red.

Nota: en una prueba preliminar con ExtYomi **0.4.20** (Home nuevo con filas de Popular/Reciente por
extensión) se observó que Home consume páginas del catálogo del source y no se lanzaron búsquedas de
texto automáticas; la verificación completa de 14.6 se hizo en 0.4.16.

Además:

- Pacing global FxTwitter (85 ms) y vxTwitter (300 ms); reintentos 429/5xx respetando `Retry-After`.
- `fetchStatusCoalesced` deduplica peticiones simultáneas del mismo ID (Popular y Reciente pidiendo
  el mismo tema a la vez comparten resultado).
- Cliente OkHttp propio sin el interceptor Cloudflare/WebView de la app.

## 7. Verificación 14.6 (ExtYomi 0.4.16 x86_64, 24-dic-2026)

- APK release local 14.6 instalada en ExtYomi 0.4.16 (instalación limpia; aviso de actualización a
  0.4.20 descartado). Ajustes con 4 apartados; hoja de filtros con 5 selectores y «Mostrar» por
  defecto.
- Catálogo Populares p1: 24 vídeos de `[Feliz Navidad | Feliz Nochebuena]`; al deslizar se cargaron
  temas nuevos (`FelizJueves`, `Argentina`, …) con `feed ... 12 nuevos` y resultados distintos.
- Búsqueda `#gatos`: normalizada a `gatos`; p1 9 resultados con `más=true`; al deslizar se pidió
  Yahoo b61 (16 refs) y se añadieron 19 resultados nuevos (28 entregados, sin repetir).
- Búsqueda `#porno` (adulto): detectada como adulta → trabajos de Bing (`x.com porno`, `x.com porn`,
  `x.com xxx`, `x.com sexo`, …); se mostraron resultados adultos reales en la rejilla y varios posts
  se resolvieron con `status ... resuelto por vxTwitter (FxTwitter HTTP 404)`. Respuestas «sin
  ficha» de vx se omitieron sin probar proxies.
- Reproducción de un resultado adulto de la búsqueda: `vídeo 2129673354089267400 #0 (video) -> 4
  calidad(es)`, mpv/MediaCodec y `PlayerViewModel: Tracks loaded: subs=0 audio=2`.
- Hashtag normal y búsqueda normal sin cuenta ya funcionaban en 14.5; se reverificaron con el nuevo
  feed paginado.
- Pruebas de proxies desde PC: Jina devolvió el JSON de vx envuelto en `data.content` (~0,9 s por
  post); AllOrigins `/raw` devolvió el JSON original pero con latencias de 5–20 s y algún 522.

## 8. Limitaciones y riesgos

- X bloquea a invitados su propia búsqueda/exploración (`SearchByRawQuery` y
  `TweetResultByRestId` devuelven 404/tombstone; comprobado también con el id actual
  `Rmw8uYjnKGzhFtcqQVlvRQ`). El catálogo y la búsqueda dependen de que Yahoo/Bing/DDG indexen posts
  de X; la cobertura no es exhaustiva ni en tiempo real y varía por región/tema.
- **Adultos**: Yahoo y DuckDuckGo devuelven 0 para términos explícitos; la búsqueda adulta depende de
  Bing y de su expansión de términos. Términos con pocos resultados indexados (`sexo`, `onlyfans`)
  traen menos videos que `porno`/`hentai`. Los posts que FxTwitter y vxTwitter no pueden recuperar
  (borrados, privados, «Failed to scan your link!») se omiten.
- **vxTwitter**: API de terceros con Cloudflare propio y límites estrictos. En algunas redes/IPs la
  llamada directa desde OkHttp recibe 403/challenge; entonces se usan Jina (límite público de
  peticiones, ~1 s por post) y AllOrigins (lento/inestable) como respaldo. Todo el flujo vx está
  espaciado a 300 ms y solo se usa en feeds adultos o al abrir una ficha directamente.
- FxTwitter: 1000 req/min por IP (compartida si hay varios dispositivos tras la misma IP); posts
  borrados/protegidos/restringidos (401/404) se saltan. El pacing de 85 ms deja margen.
- La paginación es finita por feed: Yahoo ofrece dos páginas (b=1 y b=61); después van DDG y las
  páginas de Bing según `discoveryCap`. Cuando un feed se agota, el catálogo pasa a otros temas o a
  los temas de respaldo; la búsqueda deja de ofrecer más páginas.
- El estado de paginación (`QueryFeed`) vive en memoria: si el proceso de la app muere, la siguiente
  página puede volver a empezar y repetir resultados ya vistos; el catálogo conserva el índice de
  tema en preferencias, pero no los IDs entregados.
- La detección del fondo de Home depende de nombres de métodos de ExtYomi 0.4.16; versiones nuevas
  del Home (0.4.20) cambian ese flujo y podrían requerir revisión.
- Solo contenido público y uso personal; sin login, cookies, DRM ni contenido redistribuido. TWbox no
  está afiliada a X Corp., Yahoo, DuckDuckGo, Microsoft, FxEmbed/vxTwitter ni Jina.
