# TWbox — extensión de X/Twitter para ExtYomi (Aniyomi)

Módulo: `src/all/twbox` · paquete `eu.kanade.tachiyomi.animeextension.all.twbox` · clase `.TwBox`
· `extVersionCode = 8` (v14.8) · id de fuente `3371226858326243875` · `lang = all`.

Extensión **normal de vídeo** (`AnimeHttpSource` + `ConfigurableAnimeSource`), no `CarouselAnimeSource`.

## 1. Lo esencial

**No necesita cuenta de X, ni login, ni cookies, ni WebView.**

| Uso | Cómo funciona |
| --- | --- |
| Populares / Recientes | Tendencias actuales de X por región (o «Temas del catálogo») → Yahoo `site:x.com <tema> video` → FxTwitter `/2/status/<id>` (o vxTwitter si hace falta) |
| Búsqueda de texto | Yahoo `site:x.com <texto> video` → prefiltro por título/descripción → resolución → filtros locales; si no hay nada, DuckDuckGo y Bing |
| Búsqueda para adultos | Se salta Yahoo/DDG (devuelven 0) → Bing con términos ampliados → **handles de autores** → id numérico con `UserByScreenName` (invitado) → **FxTwitter `/2/profile/id:<id>/media`** en bloque → filtro adulto por texto/sensible |
| Enlace/ID de publicación | FxTwitter `/2/status/<id>`; si es tombstone/404 (adulto), vxTwitter (directo → Jina → AllOrigins), o la ficha ya cacheada si vino de un perfil |
| `@usuario` o enlace de perfil | FxTwitter `/2/profile/<handle\|id:...>/media?count=100` con cursor |
| Reproducción | `media.videos`: MP4 H.264 primero, otros MP4, HLS `m3u8` al final |
| Paginación | Cada consulta/tema tiene un **feed persistente** con cursor de descubrimiento y IDs entregados: al deslizar se piden páginas nuevas sin repetir |

No se lee ni se envía ninguna cookie de X. Los ajustes antiguos «Sesión de X (cookies)» y «Cuentas
de respaldo» de 14.3/14.4 ya no se usan ni aparecen en Ajustes.

## 2. Descubrimiento y API (medido el 24-dic-2026)

### 2.1 Feeds (`QueryFeed`)

Cada búsqueda o tema crea un `QueryFeed` (caché LRU de 24 feeds):

- `pending`: IDs descubiertos pendientes de resolver (feeds normales).
- `enqueued` / `attempted` / `statuses` / `statusIds`: deduplicación y fichas resueltas.
- `delivered[clave]`: IDs ya entregados a la UI (`cat_popular`, `cat_latest` o la tupla de filtros)
  para que ninguna página repita resultados.
- `enqueuedHandles`, `profileHandles`, `profileMore`, `fetchedProfileCursors`: cola de perfiles
  adultos (handle → id → página de medios y cursor).
- `discoveryCap`: 8 peticiones por tema normal del catálogo, **48** por tema adulto, 40 por búsqueda
  normal y **80** por búsqueda adulta (cada perfil consume 2: `UserByScreenName` + medios).

Orden en feeds normales:
1. **Yahoo Vídeos** `https://video.search.yahoo.com/search?p=site%3Ax.com+<term>+video&b=1` y
   `b=61` (≈60 posts de X por página; `b=121` ya no da resultados). Cada tarjeta `li#resitem-N`
   trae URL de X (`RU=https%3a%2f%2fx.com%2f...`), título y descripción; `prefilterRefs` descarta
   los que no mencionan la consulta. HTTP 500 → 3 intentos (350/700 ms).
2. **DuckDuckGo vídeos** si Yahoo no dio nada:
   `https://duckduckgo.com/?q=...&iax=videos&ia=videos&kl=es-es` → `vqd` →
   `https://duckduckgo.com/v.js?l=es-es&o=json&q=...&vqd=...&f=,,,&p=1`.
3. **Bing Vídeos**: 5 plantillas (`x.com <term>`, `x.com <term> video`, `<term> x.com video`,
   `x.com <term> filter:video`, `site:x.com <term> video`) × 5 desplazamientos
   (`first=1,11,21,31,41`, `count=35`), con los términos intercalados.

### 2.2 Hashtags y contenido para adultos

- **Hashtags**: `normalizeDiscoveryTerm` quita `#`, `filter:video` y `site:x.com` antes de buscar
  (`#gatos` → `gatos`). El `#` solo queda como texto visible de la consulta/tema.
- **Detección de adultos** (`isAdultTerm`): tokens como `porno`, `porn`, `xxx`, `sexo`, `sexual`,
  `erotico`, `nsfw`, `hentai`, `onlyfans`, `adulto`, `+18/18+`, `desnuda`, `orgia`, `escort`,
  `xvideos`, `xnxx`, `brazzers`, etc. (sin acentos).
- En consultas adultas se saltan Yahoo y DuckDuckGo. `adultExpansionTerms` amplía:
  `porno` → `porno, porn, xxx, sexo`; `sexo` → `sexo, erotico, porno, porn, xxx`;
  `hentai` → `hentai, anime hentai`; `onlyfans` → `onlyfans, porno, erotico, porn`;
  `nsfw` → `nsfw, porno, erotico, porn`; `erotico` → `erotico, porno, porn, sexo`;
  otro adulto → término + `porno, erotico, porn, sexo`.
- **Filtro «Contenido sensible»**: orden **Mostrar** (por defecto) / Ocultar. El ajuste del catálogo
  «Ocultar contenido sensible en Populares/Recientes» también queda desactivado por defecto.

### 2.3 Resolución de adultos en bloque (clave de 14.7)

FxTwitter `/2/status/<id>` devuelve **404/tombstone** para posts adultos/restringidos, pero:

1. Los resultados de Bing (`parseXStatusRefsFromHtml`) traen **ID + handle del autor**.
   Para un feed adulto se encolan los handles (no se intenta resolver cada ID con vxTwitter).
2. Se resuelve el **id numérico** del usuario con la GraphQL de invitado de X:
   `GET https://api.x.com/graphql/gFItwaarqCVk6mXBeVywRA/UserByScreenName?variables={"screenName":"<handle>","withIdentity":false,...}`
   (token de invitado; se lee `data.user_result_by_screen_name.result.rest_id`; los
   `UserUnavailable` y peticiones sin id se omiten). El resultado se guarda en `handle_ids`.
3. Con ese id se pide **`GET https://api.fxtwitter.com/2/profile/id:<id>/media?count=100&cursor=...`**.
   FxTwitter devuelve aquí las publicaciones adultas completas con `media.videos` y formatos (la
   misma cuenta por handle suele dar 404; por `id:` responde 200). Cada página trae 10–99 medios;
   el cursor `bottom` se encola para más tarde.
   Probado: `latamporn18` 17 vídeos, `xvideotrk1` 19, `animevideosx` 14 (todos sensibles),
   `SakuraHentaiSol` 5, `ditsystar_NSFW` 17, `pervyaltgirl` 6; por handle: 404.
4. **Filtro adulto + relevancia** (`relevantToFeed` / `isAdultMediaStatus` / `matchesAdultQuery`):
   - La ficha debe ser adulta de verdad: `possibly_sensitive = true` o marcadores explícitos en el
     **texto del post** (subcadenas como `porn, xxx, hentai, nsfw, onlyfans, lencer, gordibuen,
     culaso, tetas, verga, mamand, cabalg, rule34, ...`; tokens como `porno, sexo, sexual, milf,
     cum, dick, anal, puta, desnuda, caliente, ...`). No se mira el nombre/bio/handle de la cuenta,
     así cuentas con nombre adulto pero vídeos normales (`interiorporn1`, diseño de interiores) o
     spam «Wataa» sin marcadores quedan fuera.
   - Además, si la consulta tiene términos específicos, el post (texto + nombre/handle del autor)
     debe contener alguno de sus sinónimos: `hentai → hentai/rule34/r34/ahegao/ecchi`,
     `onlyfans → onlyfans/0nlyfans/only fans`, `milf → milf/madura/mature`,
     `lesbiana → lesbiana/lesbian/lesbica`, `anal`, `oral → oral/mamada/mamar/blowjob/...`,
     `casero → casero/amateur`, `espanol → espanol/spanish`, `latina`, `culona`, `tetas`,
     `orgia`, `masturbacion → masturb/squirt`, `escort`, `femboy`, `futa`, `rubia`, `morena`,
     `asiatica`, etc.
   - Los términos adultos genéricos (`porno, porn, xxx, sexo, sexual, erotico, nsfw, +18/18+,
     adulto, desnuda, videos, mujeres, chicas, ...`) no exigen coincidencia literal: cualquier post
     adulto verificado vale. Así `#porno`/`#sexo`/`#+18` llenan páginas con vídeos +18 reales,
     mientras `#hentai`, `milf` o `onlyfans` solo muestran contenido de esa categoría.
5. Las fichas aceptadas se guardan en `statusCache` y en la caché de catálogo. Al abrir una de ellas,
   `resolveStatusFromFxResponse` devuelve primero la ficha cacheada (tras el 404 de `/2/status`), sin
   volver a gastar vxTwitter.

### 2.4 vxTwitter (respaldo para enlaces/fichas directas)

`GET https://api.vxtwitter.com/status/<id>` (API heredada) devuelve JSON con `tweetID`, `text`,
`user_screen_name`, `user_name`, `likes`, `replies`, `retweets`, `date_epoch`, `lang`,
`possibly_sensitive` y `media_extended[]` (`type: video|gif|image`, `url` MP4 directa,
`thumbnail_url`, `duration_millis`, `size`). Se usa cuando FxTwitter `/2/status` falla y la ficha no
está en caché:

- Cabeceras tipo navegador para Cloudflare; peticiones espaciadas 300 ms y solo en feeds adultos o
  al abrir un enlace directamente.
- Respuesta 200 con HTML/JSON inválido («Failed to scan your link!», post borrado/privado) → se da
  por no disponible y **no** se prueban proxies.
- HTTP no-2xx/red (p. ej. challenge de Cloudflare): se intenta **r.jina.ai**
  (`https://r.jina.ai/https://api.vxtwitter.com/status/<id>`, JSON de vx dentro de `data.content`)
  y, como último recurso, **AllOrigins** (`https://api.allorigins.win/raw?url=<vx url>`, lento).

FxTwitter mantiene un pacing global de 85 ms entre inicios (≈11,7/s) y reintentos 429/5xx
respetando `Retry-After`. El cliente OkHttp de TWbox es propio (sin el interceptor
Cloudflare/WebView de la app).

### 2.5 Tendencias — invitado de X

- `POST https://api.x.com/1.1/guest/activate.json` → `guest_token`.
- `GET https://api.x.com/1.1/trends/place.json?id=<WOEID>` con `x-guest-token`.
- Regiones: España (23424950, por defecto), México (23424900), Argentina (23424747), Colombia
  (23424787), Chile (23424782), Perú (23424919), EE. UU. (23424977), Venezuela (23424992),
  Ecuador (23424801), Uruguay (23424880), Mundial (1).
- Respaldo: `api.fxtwitter.com/2/trends` y `FALLBACK_TOPICS`.

## 3. Catálogo y búsqueda

### 3.1 Populares / Recientes

- Temas: `Temas del catálogo` si hay; si no, tendencias actuales de X por región. `//` comenta.
  `@cuenta` se convierte en `from:cuenta`.
- Cada página mezcla hasta **2 temas**, con hasta **12 vídeos nuevos** por tema
  (`takeFreshStatuses`: `want`, `minReady=8`, 12 pumps; en temas adultos `minReady=want`).
- **Relevancia en el catálogo**: `takeFreshStatuses` recibe
  `isCatalogCandidate(...) && relevantToFeed(feed, status)` tanto para los temas como para los de
  respaldo. En temas normales se exige que el texto o el autor contengan todos los términos
  significativos del tema (sin acentos, mayúsculas, plurales ni stopwords); en temas adultos se
  aplica el filtro +18 y la relevancia adulta de la sección 2.3. Cambiar «Temas del catálogo» por
  otro texto cambia de verdad el contenido mostrado.
- Las páginas siguientes continúan con el tema guardado en `xfeed_<modo>_<hash>_<p>`; al agotarse
  un tema, su feed sigue con pendientes → Yahoo b=61 → DDG → Bing → perfiles; si no hay nada se
  prueban hasta 2 temas de `FALLBACK_TOPICS` rotados por modo y página para no dejar la rejilla
  vacía. `hasNext` es verdadero mientras haya resultados.
- Orden: Populares por `likes + 3·reposts + 2·citas + vistas/50`; Recientes por fecha.

### 3.2 Búsqueda de texto

1. `normalizeDiscoveryTerm` limpia la consulta; si queda vacía no hay resultados.
2. `parseGuestSearch` usa el `QueryFeed` `search|<term>`:
   - Página 1 reinicia `delivered` para esa tupla de filtros; las demás no.
   - `available()` = fichas que pasan `applySearchFilters` **y `relevantToFeed`** (relevancia de
     consulta normal o adulta) y no están entregadas, ordenadas por Populares o Recientes.
   - Mientras haya menos de 24 disponibles se llama a `pumpFeed` (normal: resuelve hasta 16 IDs;
     adulto: obtiene el siguiente perfil/página). Se corta cuando `pending` está vacío y hay
     suficiente: **24** en feeds adultos (`minReady=SEARCH_PAGE_LIMIT`) o **8** en normales
     (`SEARCH_MIN_PAGE_RESULTS`), devolviendo `hasNext=true` para que al deslizar siga con más
     perfiles / Yahoo b=61 / Bing. Máximo 14 pumps por petición.
   - Los IDs entregados quedan en `delivered`, así que las páginas siguientes no repiten aunque
     entren fichas nuevas con más likes/fecha.
3. **Relevancia** (`relevantToFeed`):
   - Consultas normales (`matchesPlainQuery`): todos los términos significativos de la consulta
     (normalizados sin acentos/mayúsculas, con variantes de plural y sin stopwords) deben aparecer
     en el texto del post o en el nombre/handle del autor. Los resultados sueltos de Bing/Yahoo que
     no mencionan la búsqueda se descartan.
   - Consultas adultas: `isAdultMediaStatus` + `matchesAdultQuery` (ver 2.3). Los términos genéricos
     aceptan cualquier post adulto real; los específicos exigen su término o sinónimo.
   - Prefiltro Yahoo/DDG (título+descripción deben mencionar la consulta; Bing y perfiles no traen
     metadatos y se conservan hasta la relevancia sobre la ficha). No hay segundo filtro literal
     sobre el texto en adultos genéricos para no vaciar `#porno`/`#sexo`.
4. `applySearchFilters`: contenido (Vídeos y GIFs / Solo vídeos / Solo GIFs), sensible
   (`Mostrar`/`Ocultar`), fecha (24 h, semana, mes, 3 meses, año) e idioma (`es`/`en`).
5. Página 1 vacía y feed agotado → caché local `twbox_catalog.json`.

Ejemplo real `#gatos` (14.6/14.7): Yahoo `site:x.com gatos video` b1 → 59 refs; p1 9 resultados
(`más=true`); al deslizar, Yahoo b61 → 16 refs y p2 añadió 19 resultados nuevos (28 entregados).

### 3.3 Enlaces, IDs y perfiles

- Enlace/ID → FxTwitter `/2/status/<id>`; fallback vxTwitter (directo → Jina → AllOrigins) o ficha
  cacheada si procede de un perfil.
- `@handle` o URL de perfil → FxTwitter `/2/profile/<handle|id:...>/media?count=100`; se guarda
  `handle=id` en `handle_ids`.
- Un término suelto (`nasa`) ya no abre la cuenta: es búsqueda de texto.

### 3.4 Caché y persistencia

- `SharedPreferences`: `catalog_topics`, `trends_region`, `include_gifs`, `hide_sensitive`,
  `handle_ids`, `xfeed_*`, `cursor_*`.
- `cacheDir/twbox_catalog.json`: hasta 120 `CachedPost` (incluye likes y lang).
- Memoria: `statusCache` LRU 600, `trendsCache` 10 min, `guestToken` 3 h, `queryFeedCache` LRU 24,
  `fxInFlight` (`CompletableDeferred` por ID para deduplicar peticiones concurrentes).

## 4. Ajustes (4 apartados)

1. **Temas del catálogo** — vacío = tendencias actuales de X según región. Líneas: `#etiqueta`,
   texto libre o `@cuenta` (también `@cuenta texto` → `from:cuenta texto`). `//` comenta.
2. **Región de tendencias** — 11 regiones/WOEID.
3. **Incluir GIFs en Populares/Recientes** (activado por defecto).
4. **Ocultar contenido sensible en Populares/Recientes** (desactivado por defecto).

## 5. Filtros de búsqueda (5 selectores en la hoja «Filter»)

- **Contenido**: Vídeos y GIFs / Solo vídeos / Solo GIFs.
- **Orden**: Populares / Recientes.
- **Fecha**: cualquier fecha, 24 h, semana, mes, 3 meses, año (local por `created_timestamp`).
- **Idioma**: Cualquiera / Español / Inglés (local por `lang`).
- **Contenido sensible**: Mostrar (por defecto) / Ocultar.

## 6. Fondo de ExtYomi

ExtYomi 0.4.16 Home llama a `getSearchAnime(1, títuloAnime, ...)` para sugerencias de AniList
(`StandaloneFeedScreenModel.findLocalEntry` / `findSourceEntry`). `isHomeBackgroundLookup()` detecta
esas rutas por pila y responde al instante desde la caché local (`MODE_LOCAL`) sin red. En una
prueba preliminar con 0.4.20 (Home nuevo) se observó que consume páginas del catálogo y no lanza
búsquedas de texto automáticas; la verificación de 14.6/14.7 se hizo en 0.4.16.

## 7. Verificación

### 14.6 (ExtYomi 0.4.16 x86_64, 24-dic-2026)

- Catálogo Populares p1 24 vídeos de `[Feliz Navidad | Feliz Nochebuena]`; al deslizar cargó temas
  nuevos (`FelizJueves`, `Argentina`, …).
- `#gatos` normalizado a `gatos`; p1 9 resultados y p2 +19 nuevos.
- `#porno` con vxTwitter directo resolvió varios posts 404 de FxTwitter; reproducción de un
  resultado adulto con 4 calidades y pistas de audio cargadas.
- Proxies probados desde PC: Jina ~0,9 s con JSON en `data.content`; AllOrigins `/raw` JSON
  original con 5–20 s y algún 522.

### 14.7 (perfil en bloque)

- **Nivel API (PC, medido)**: FxTwitter `/2/profile/id:<id>/media` devolvió 200 para cuentas
  adultas (`animevideosx` 14 vídeos sensibles, `latamporn18` 17, `xvideotrk1` 19,
  `SakuraHentaiSol` 5, `ditsystar_NSFW` 17, `pervyaltgirl` 6); por handle esas mismas cuentas dieron
  404. `UserByScreenName` de invitado devolvió el id numérico; algunas cuentas son
  `UserUnavailable` (`AhegaoOnline`, `Hentai_X_Zone`, `Random_guy_0_1`) y se omiten.
- **Emulador (14.7 en construcción)**: `#porno` encoló handles de Bing, resolvió ids y descargó
  perfiles en bloque: `@jacobujkz993 (id:…) -> 2 medios`, `@robertokwr913 -> 16 medios`,
  `@interiorporn1 -> 99 medios, 66 nuevos`; la búsqueda pasó de 18 resultados en p1 a 42 entregados
  con p2 automática.
- La prueba anterior detectó dos contaminaciones: `interiorporn1` era una cuenta de diseño de
  interiores (vídeos normales) y cuentas de spam tipo «Wataa» sin marcadores. Por eso la versión
  final filtra **solo por `possibly_sensitive` o marcadores en el texto del post**
  (`isAdultMediaStatus`), y se comprobó sobre las muestras reales: los textos de `latamporn18`
  contienen `lencería`, `gordibuena`, `culaso`, `verga`, `sexo`, …; `ditsystar_NSFW` usa
  `#nsfw #rule34 #hentai`; `pervyaltgirl` usa `dick/cum/horny`; `animevideosx` y `SakuraHentaiSol`
  vienen con `possibly_sensitive=true`; `interiorporn1` («$20m home», «Airbnb in Paris») y los textos
  «Wataa» quedan fuera.
- La compilación local release 14.7 y el APK se generaron correctamente; la verificación visual
  final en emulador de este último filtro quedó pendiente por inestabilidad del emulador tras un
  cierre inesperado.

### 14.8 (relevancia de búsqueda y temas)

- **Simulación con muestras reales de perfiles adultos** (28–30 medios por cuenta) aplicando
  `isAdultMediaStatus` + `matchesAdultQuery`:
  - `latamporn18`: 28/28 adultos → `porno` 28, `sexo` 28, `milf` 4.
  - `ditsystar_NSFW`: 29/29 adultos → `hentai` 26, `porno`/`sexo` 29.
  - `animevideosx`: 14/14 adultos → `hentai` 14, `porno`/`sexo` 14.
  - `pervyaltgirl`: 4/6 adultos → `porno`/`sexo` 4.
  - `robertokwr913` y `jacobujkz993` (spam «Wataa», `sens=false`, sin marcadores): 0/16 y 0/2.
  - `interiorporn1` (diseño de interiores, vídeos normales): 0/3.
  - `hentai` no acepta `latamporn18` (0) ni `onlyfans` acepta cuentas sin mención (0):
    los términos específicos filtran de verdad.
- Búsqueda normal y temas del catálogo: se añadió `matchesPlainQuery` (todos los términos
  significativos en texto o autor) además del prefiltro de Yahoo/DDG, también en los temas de
  respaldo.
- Compilación local release 14.8 correcta (`aniyomi-all.twbox-v14.8-release.apk`). La pasada visual
  final en emulador de esta versión quedó pendiente por la inestabilidad del emulador; la lógica de
  relevancia se validó con las muestras anteriores.

## 8. Limitaciones y riesgos

- Yahoo y DuckDuckGo devuelven 0 para términos adultos explícitos; la búsqueda adulta depende de
  Bing (5 plantillas × 5 páginas × términos ampliados) para descubrir handles. Términos con pocos
  resultados indexados (`sexo`, `onlyfans`) traerán menos cuentas que `porno`/`hentai`.
- Muchas cuentas adultas son `UserUnavailable` para invitados o devuelven perfiles sin vídeos;
  se omiten. Los perfiles suelen traer 10–99 medios; el cursor posterior a veces devuelve 0 y se
  agota en un intento.
- El filtro por texto/sensible puede excluir posts adultos sin texto explícito y `sens=false`; es
  deliberado para no llenar la búsqueda +18 con vídeos normales de cuentas con nombre engañoso.
  Términos específicos muy raros (`milf`, `onlyfans`, nombres propios) pueden devolver pocos
  resultados porque exigen coincidencia real en texto/autor.
- En búsquedas normales se exige que todos los términos significativos aparezcan en el post o en
  el autor; una consulta muy larga o con sinónimos no literales puede quedarse corta. Los temas
  del catálogo usan la misma regla, por lo que un tema inexistente ya no rellena con vídeos
  arbitrarios (el catálogo salta al siguiente tema o a los de respaldo si la página queda vacía).
- FxTwitter: 1000 req/min por IP; pacing 85 ms. vxTwitter: Cloudflare estricto, pacing 300 ms,
  solo para fichas directas; si falla, Jina (límite público) y AllOrigins (lento/inestable).
- La paginación es finita por feed: Yahoo b=1/b=61, DDG y las páginas de Bing/perfiles dentro del
  `discoveryCap` (8/48/40/80). Al agotarse, el catálogo pasa a otros temas o respaldos y la búsqueda
  deja de ofrecer más páginas.
- `QueryFeed` vive en memoria: si el proceso muere, la paginación puede repetir resultados ya
  vistos; el catálogo conserva el índice de tema en preferencias.
- Solo contenido público y uso personal; sin login, cookies, DRM ni redistribución. TWbox no está
  afiliada a X Corp., Yahoo, DuckDuckGo, Microsoft, FxEmbed/vxTwitter ni Jina.
