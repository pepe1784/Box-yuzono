# TWbox — extensión de X/Twitter para ExtYomi (Aniyomi)

Módulo: `src/all/twbox` · paquete `eu.kanade.tachiyomi.animeextension.all.twbox` · clase `.TwBox`
· `extVersionCode = 5` (v14.5) · id de fuente `3371226858326243875` · `lang = all`.

Extensión **normal de vídeo** (`AnimeHttpSource` + `ConfigurableAnimeSource`), no `CarouselAnimeSource`.

## 1. Lo esencial

**No necesita cuenta de X, ni login, ni cookies, ni WebView.** Funciona en invitado:

| Uso | Cómo funciona |
| --- | --- |
| Populares / Recientes | Tendencias actuales de X por región (o «Temas del catálogo») → búsqueda de vídeos de Yahoo con `site:x.com <tema> video` → ficha real de cada post con FxTwitter `/2/status/<id>` |
| Búsqueda de texto | Misma búsqueda de Yahoo con `site:x.com <texto> video` → prefiltro por título/descripción → FxTwitter → relevancia local → filtros |
| Enlace/ID de publicación | Ficha de FxTwitter `/2/status/<id>` (vídeo/GIF, imágenes aparte o sin medios) |
| `@usuario` o enlace de perfil | FxTwitter `/2/profile/<handle\|id:...>/media?count=100` con cursor |
| Reproducción | FxTwitter `media.videos`: MP4 H.264 primero, otros MP4, HLS `m3u8` al final |

No se lee ni se envía ninguna cookie de X. En instalaciones que vengan de 14.3/14.4, los ajustes
antiguos «Sesión de X (cookies)» y «Cuentas de respaldo» quedan en preferencias pero **ya no se usan**
ni aparecen en Ajustes.

## 2. Descubrimiento y API (medido el 24-dic-2026)

### Búsqueda de vídeos de Yahoo — motor principal

- `GET https://video.search.yahoo.com/search?p=site%3Ax.com+<consulta>+video&b=1`
  (página de ~400–430 KB con ~60 resultados de X; `b` es el desplazamiento 1-based).
- Cada tarjeta es un `<li ... id="resitem-N">`; la URL de X va dentro de un redirect
  `RU=https%3a%2f%2fx.com%2f...` y la tarjeta trae título + descripción del post.
  El parser (`XApi.kt`, `parseYahooVideoResults`) extrae ID, usuario, título y descripción.
- Es la misma fuente que usa la búsqueda de vídeos de DuckDuckGo/Yahoo (índice tipo Bing), pero
  Yahoo no exige token `vqd` y responde HTML directo.
- A veces devuelve HTTP 500 transitorio → se reintenta hasta 3 veces (350/700 ms).
- Una consulta sin resultados (p. ej. una tendencia rara) devuelve página válida con 0 tarjetas de X.

### Respaldos de descubrimiento

1. **DuckDuckGo vídeos**:
   `GET https://duckduckgo.com/?q=...&iax=videos&ia=videos&kl=es-es` → `vqd` en el HTML →
   `GET https://duckduckgo.com/v.js?l=es-es&o=json&q=...&vqd=...&f=,,,&p=1` → JSON `results[]` con
   `content` (URL x.com), `title`, `description`, `images`.
   Puede devolver la portada (sin `vqd`) o 403 si limita la IP; por eso es respaldo.
2. **Bing vídeos**:
   `GET https://www.bing.com/videos/search?q=x.com+<consulta>+filter:video&first=1|41&count=35&FORM=HDRSC2`.
   Se normalizan `&quot;`, `\/`, `%2f`, `%3a` y se buscan URLs `x.com/<usuario>/status/<id>` en `murl`.

### Tendencias — invitado de X

- `POST https://api.x.com/1.1/guest/activate.json` (`Authorization: Bearer <web bearer>`) → `guest_token`.
- `GET https://api.x.com/1.1/trends/place.json?id=<WOEID>` con `x-guest-token` → `[0].trends[].name`.
- Regiones: España (23424950, por defecto), México (23424900), Argentina (23424747), Colombia
  (23424787), Chile (23424782), Perú (23424919), EE. UU. (23424977), Venezuela (23424992),
  Ecuador (23424801), Uruguay (23424880), Mundial (1). Todas respondieron 200 en invitado.
- Respaldo: `api.fxtwitter.com/2/trends` (devolvió lista vacía en la medición) y `FALLBACK_TOPICS`.

### FxTwitter (público, sin cuenta)

- `GET https://api.fxtwitter.com/2/status/<id>` — ficha completa: `text`, `author` (nombre, handle,
  seguidores), `likes`, `reposts`, `quotes`, `replies`, `views`, `lang`, `created_timestamp`,
  `possibly_sensitive`, `media.videos` (incluye `type: video|gif`, formatos y URLs) y `media.photos`.
- `GET https://api.fxtwitter.com/2/profile/<handle o id:123>/media?count=100&cursor=...` — página de
  medios del perfil (100 por página; cursor `bottom`).
- Límite documentado: **1000 peticiones/minuto (≈16,7/s) por IP**. TWbox espacia las peticiones
  **85 ms entre inicios (≈11,7/s)** con `paceFxRequest()` y reintenta 429/5xx respetando `Retry-After`.
- `media.videos` = reproducible; `media.photos` = solo imagen. Los posts solo de imágenes no entran
  al catálogo; enlazados directamente dan ficha «Solo imágenes» con 0 episodios.
- El cliente OkHttp propio de TWbox **no** usa el interceptor de Cloudflare/WebView de la app: una
  respuesta 403/429 de FxTwitter falla rápido (se registra y se salta) sin abrir prompts.

## 3. Catálogo y búsqueda

### Populares / Recientes

- Temas: `Temas del catálogo` si el usuario escribió alguno; si está vacío, tendencias actuales de X
  según la región. Las líneas `//` se ignoran. En temas personalizados, `@cuenta` se convierte en
  `from:cuenta` para Yahoo (probado: `site:x.com from:NASA video` devuelve 60 posts de X).
- Cada página mezcla **2 temas** (mínimo 2, hasta 5 intentos si un tema no da vídeos):
  - Con tendencias: 14 candidatos FxTwitter por tema, tope 24 vídeos por página; si un tema no
    aporta nada se pasa al siguiente. El índice del próximo tema se guarda por modo y hash de temas
    (`xfeed_<modo>_<hash>_<página>`); con listas largas (>4 temas) puede dar la vuelta y continuar.
  - Con temas personalizados (≤4): 26 candidatos FxTwitter por tema, se agotan los temas una sola
    vez y `hasNext` pasa a `false` (no repite páginas idénticas en bucle).
- Cada candidato se resuelve con FxTwitter y se filtra: sin vídeo/GIF → fuera; sensible según ajuste;
  GIF según ajuste. Se ordena por popularidad (`likes + 3·reposts + 2·citas + vistas/50`) en
  Populares y por fecha en Recientes.
- Ejemplo de log real (frío, 2 temas): `tema 'Congreso': 60 refs, 14 fichas, 14 con vídeo` →
  `catálogo popular p1: 24 vídeos (24 candidatos) de [Congreso | Feliz Nochebuena]; siguiente=2, más=true`.

### Búsqueda de texto

1. `discoverVideoRefs(texto)` → Yahoo (`site:x.com <texto> video`); si falla/vacío → DuckDuckGo → Bing.
2. `prefilterRefs`: usa título+descripción de Yahoo para descartar candidatos que no mencionan la
   consulta (normaliza acentos, `#`, plurales simples). Los candidatos sin metadatos se conservan; si
   nada coincide se usa la lista completa. Ejemplo «gatos»: 59 refs → 37 candidatos.
3. Se resuelven como máximo 36 candidatos con FxTwitter (`enrichStatuses`, lotes de 8, caché LRU 600).
4. `relevantStatuses`: exige todos los términos significativos en texto, nombre/handle del autor o
   texto citado; variantes sin `s`/`es`; si nada coincide, conserva la lista para no vaciar la búsqueda.
5. `applySearchFilters` (local): contenido (Vídeos y GIFs / Solo vídeos / Solo GIFs), sensibilidad,
   fecha y **idioma** (`es`/`en` sobre `status.lang`). Después ordena (Populares/Recientes).
6. Paginación: 24 resultados por página; el lote filtrado se cachea 5 min en memoria
   (`guestSearchCache`, 16 consultas+filtros); página 2 usa el resto del mismo lote si hay >24.
7. Si no hay ningún resultado en red, la página 1 cae a la caché local `twbox_catalog.json`.

Ejemplo de log real: `búsqueda invitado 'gatos' (1,0,0,0,0): 59 refs, 37 candidatos, 28 fichas,
27 relevantes, 8 resultados` (filtro «Solo vídeos»; con el filtro por defecto eran 9).

### Enlaces, IDs y perfiles

- Enlace `x.com/.../status/<id>`, variantes `twitter.com`, `fxtwitter`, `fixupx`, `vxtwitter`, etc.,
  o ID numérico → ficha directa de FxTwitter.
- `@handle` o URL de perfil → medios recientes del perfil; tras la primera respuesta se guarda
  `handle=id` en `handle_ids` y las páginas siguientes piden `id:<id>` (evita 404 intermitentes de
  FxTwitter por handle). Probado `@NASA`: p1 80 con medios/28 vídeos; p2 74/25.
- Un término suelto como `nasa` ya **no** abre la cuenta: es búsqueda de texto normal.

### Caché y persistencia

- `SharedPreferences` de la fuente: `catalog_topics`, `trends_region`, `include_gifs`,
  `hide_sensitive`, `handle_ids`, `xfeed_*`, `cursor_*`.
- `cacheDir/twbox_catalog.json`: hasta 120 `CachedPost` (id, url, título, autor, miniatura,
  descripción, género, `searchText`, fecha, likes, sensible, hasVideo, hasGif, **lang**). Lo
  alimentan catálogo, búsquedas y perfiles; lo usa la búsqueda local de respaldo.
- Memoria (compañera, sobrevive recreación de instancia): `statusCache` LRU 600, `trendsCache`
  10 min, `guestToken` 3 h, `guestSearchCache` 5 min/16 entradas.

## 4. Ajustes (4 apartados)

1. **Temas del catálogo** — vacío = tendencias actuales de X según la región. Una línea por tema:
   `#etiqueta`, texto libre o `@cuenta` (también `@cuenta texto` → `from:cuenta texto`). `//` comenta.
2. **Región de tendencias** — lista de 11 regiones/WOEID.
3. **Incluir GIFs en Populares/Recientes**.
4. **Ocultar contenido sensible en Populares/Recientes**.

## 5. Filtros de búsqueda (5 selectores visibles en la hoja «Filter»)

- **Contenido**: Vídeos y GIFs / Solo vídeos / Solo GIFs.
- **Orden**: Populares / Recientes.
- **Fecha**: cualquier fecha, 24 h, semana, mes, 3 meses, año (filtro local por `created_timestamp`).
- **Idioma**: Cualquiera / Español / Inglés (filtro local por `lang`).
- **Contenido sensible**: Ocultar / Mostrar.

Todos se aplican localmente sobre el lote de resultados; cambiarlos vuelve a ejecutar la búsqueda
con nueva clave de caché.

## 6. Protección contra el fondo de ExtYomi

ExtYomi Home llama a `getSearchAnime(1, títuloAnime, ...)` para cada sugerencia de AniList
(`StandaloneFeedScreenModel.findLocalEntry` / `findSourceEntry`). En la primera prueba de 14.5 esas
~8 búsquedas automáticas dispararon ~480 peticiones FxTwitter en pocos segundos → HTTP 429 y
desafíos de Cloudflare (el interceptor de la app intentaba abrir WebView). Solución:

- `isHomeBackgroundLookup()` detecta esas dos rutas por pila de llamadas y responde al instante desde
  la caché local (`MODE_LOCAL`), sin red. Verificado: solo logs `búsqueda local (fondo Home) ...`,
  0 búsquedas de red y 0 HTTP 429 al cargar Home.
- Las búsquedas normales (pantalla de búsqueda de la fuente o búsqueda inline de Home) sí van a red.
- Además: pacing FxTwitter (85 ms), `enrichStatuses` serializado (dos páginas que piden el mismo tema
  comparten caché y no duplican peticiones), cliente OkHttp sin Cloudflare/WebView y reintentos con
  `Retry-After`.

## 7. Verificación 14.5 (ExtYomi 0.4.16 x86_64, 24-dic-2026)

- APK release local 14.5 instalada y confiada; Ajustes muestra solo los 4 apartados; hoja de filtros
  con los 5 selectores.
- Catálogo por defecto sin cuenta: Populares p1 = 24 vídeos de `[Congreso | Feliz Nochebuena]`,
  p2 = 23 vídeos de `[Clint Eastwood | #FelizJueves]`; temas sin resultados (`Cayetana`,
  `Isabel y Fernando`) se saltan pasando por Yahoo → DDG → Bing; 0 HTTP 429, 0 Cloudflare.
- Búsqueda `gatos`: 59 refs → 37 candidatos → 28 fichas → 27 relevantes → 9 resultados (8 con «Solo
  vídeos»); resultados visiblemente de gatos.
- `@NASA`: 28 vídeos en p1, 25 en p2, reutilizando `id:11348282`.
- Tema personalizado `gatos`: el catálogo muestra vídeos de gatos sin cuenta, `más=false` y sin
  bucle de paginación; al vaciar el ajuste vuelven las tendencias reales.
- Reproducción: `vídeo 2126519540360077725 #0 (video) -> 3 calidad(es)`; mpv/MediaCodec decodificando;
  player con 00:03/00:29 y pistas de audio cargadas.
- Fondo de Home: solo búsquedas locales, sin red ni 429.
- Publicaciones borradas/protegidas (401/404 de FxTwitter) se omiten sin romper la página.

## 8. Limitaciones y riesgos

- X bloquea a invitados su propia búsqueda/exploración (`SearchByRawQuery` devuelve 404 incluso con
  el id actual `wpr2r_G_rNu2D8tj6_LEnA` y el antiguo; el flujo con sesión se retiró). El catálogo y la
  búsqueda dependen de que Yahoo/Bing/DDG indexen posts de X; la cobertura no es exhaustiva ni en
  tiempo real y varía por región/tema.
- Yahoo puede devolver 500 puntuales (se reintenta 3 veces) o 0 resultados para términos raros; DDG
  puede limitar la IP; Bing suele devolver menos resultados.
- FxTwitter es un servicio de terceros con límite de 1000 req/min por IP (compartida si hay más
  dispositivos tras la misma IP); por eso el pacing y los reintentos. Posts borrados, protegidos o
  restringidos (401/404) se saltan.
- La búsqueda de texto enriquece como máximo 36 candidatos tras el prefiltro (24 por página); si la
  consulta tiene muchísimos resultados, no hay paginación más allá de ese lote.
- La detección del fondo de Home depende de los nombres `StandaloneFeedScreenModel.findLocalEntry` y
  `findSourceEntry` de ExtYomi 0.4.16; si una versión futura los ofusca/cambia, Home podría volver a
  lanzar búsquedas de red (mitigado por caché y pacing, pero más lento).
- Solo contenido público y uso personal; sin login, cookies, DRM ni contenido redistribuido. TWbox
  no está afiliada a X Corp., Yahoo, DuckDuckGo, Microsoft ni FxEmbed.
