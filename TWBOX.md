# TWbox — extensión de X/Twitter para ExtYomi (Aniyomi)

Módulo: `src/all/twbox` · paquete `eu.kanade.tachiyomi.animeextension.all.twbox` · clase `.TwBox`
· `extVersionCode = 4` (v14.4) · id de fuente `3371226858326243875` · `lang = all`.

Extensión **normal de vídeo** (`AnimeHttpSource` + `ConfigurableAnimeSource`), no `CarouselAnimeSource`.

## 1. Lo que importa saber

X bloquea a invitados la búsqueda y el catálogo general (SearchByRawQuery responde 404 a un guest).
Por eso TWbox tiene dos modos:

| | Con sesión de X | Sin sesión |
| --- | --- | --- |
| Populares / Recientes | Tendencias de X (o temas propios) → `SearchByRawQuery` con `filter:video`, Top/Latest | Cuentas de respaldo (FxTwitter) + tarjeta «Inicia sesión en X» en la página 1 |
| Búsqueda de texto | `SearchByRawQuery` real de X con filtros y cursor | Filtro local sobre la caché del catálogo (`twbox_catalog.json`) |
| Enlace/ID de publicación | Ficha del post (vídeo, GIF, solo imágenes o sin medios) | Igual |
| `@usuario` / enlace de perfil | Vídeos recientes de la cuenta (FxTwitter) | Igual |
| Reproducción | FxTwitter `/2/status/<id>` → MP4 H.264 primero, HLS al final | Igual |

La sesión se toma de las **cookies compartidas del WebView de ExtYomi** (`auth_token` + `ct0`) o de
las cookies pegadas en Ajustes de la extensión → «Sesión de X (cookies)».
Ruta fácil: abrir cualquier entrada → WebView → iniciar sesión en x.com → volver y actualizar la
fuente. Si la app no comparte las cookies, copiar `auth_token` y `ct0` de x.com y pegarlas en ese
ajuste. Las cookies solo se guardan en las preferencias locales y solo se envían a x.com.

## 2. API usada (medida el 24-dic-2026)

### x-web Relay (`api.x.com/graphql/<opId>/<opName>`) — con sesión

- Operación **`SearchByRawQuery`**, id `b-1UNrJdZPl5U-Z7L1lUdw` (leída del bundle x-web actual).
- URL: `https://api.x.com/graphql/b-1UNrJdZPl5U-Z7L1lUdw/SearchByRawQuery?variables=<JSON>`.
- Variables: `rawQuery`, `product` (`Top`/`Latest`; también `Media`), `querySource: "typed_query"`,
  `count: 20`, `cursor` (null o bottom), `withMediaGridTweet: false` y las 15 variables
  `__relay_internal__pv__…relayprovider` que exige la operación (booleanas; `isloggedin=true`).
- Cabeceras: `Authorization: Bearer <web bearer>`, cookies `auth_token` + `ct0`,
  `x-csrf-token: <ct0>`, `x-twitter-active-user: yes`, `x-twitter-auth-type: OAuth2Session`,
  `content-type: application/json`, UA Chrome, `Referer`/`Origin: https://x.com`.
- Comprobado en emulador con cookies falsas: la petición sale y X responde **401** (no 404 como a
  invitado), o sea la ruta y la cabecera de sesión llegan a X; con cookies válidas debe devolver 200.
- Respuesta esperada: `data.search_by_raw_query.search_timeline.timeline.instructions` con
  `entries[]/moduleItems[]` → `itemContent.tweet_results.result` (`rest_id`, `legacy.{full_text,
  created_at, extended_entities.media, favorite_count, ...}`, `core.user_results.result.legacy`).
  El parser (`XApi.kt`) además hace un recorrido recursivo de respaldo y extrae el cursor
  `cursorType == "Bottom"`.

### Tendencias — disponible para invitados

- `POST https://api.x.com/1.1/guest/activate.json` → `guest_token`.
- `GET https://api.x.com/1.1/trends/place.json?id=<WOEID>` con guest token devuelve
  `[0].trends[].name`. Regiones en ajustes: España (23424950, por defecto), México (23424900),
  Argentina (23424747), Colombia (23424787), Chile (23424782), Perú (23424919), EE. UU. (23424977),
  Venezuela (23424992), Ecuador (23424801), Uruguay (23424880), Mundial (1). Medido: todas 200.
- Si falla: `api.fxtwitter.com/2/trends` y, si no, lista de temas de respaldo.

### FxTwitter API v2 (público, sin sesión)

- `GET /2/profile/id:<id>/media?count=100&cursor=…` — cuentas de respaldo y `@usuario`.
  `count` máx. 100. Handle por nombre falla a veces (404 intermitente): se usan ids numéricos y
  caché `handle→id` en preferencias.
- `GET /2/status/<id>` — ficha y formatos: `media.videos` (vídeo/GIF) frente a `media.photos`.
  MP4 H.264 por bitrate → otros MP4 → HLS `m3u8`. Los MP4 progresivos llevan audio.
- `media.videos` = reproducible; `media.photos` = solo imagen. Las publicaciones solo de imágenes
  no entran al catálogo; enlazadas directamente dan una ficha «Solo imágenes» con URLs y 0 episodios.
- `Video(url, etiqueta, url, mediaHeaders)` con UA Chrome + `Referer: https://x.com/`.

## 3. Catálogo y búsqueda

- **Con sesión · Populares/Recientes**: cada página usa un tema: los `Temas del catálogo` si hay,
  o las tendencias de la región. Consulta = `<tema> filter:video` (`@usuario` → `from:usuario
  filter:video`); Populares usa `product=Top` y Recientes `Latest`. Si un tema no da vídeos se
  prueban hasta 4 temas. El índice de tema para la página siguiente se guarda en preferencias.
- **Filtros de búsqueda** (`getFilterList`, visibles en la hoja «Filter» de ExtYomi):
  - Contenido: «Vídeos y GIFs», «Solo vídeos», «Solo GIFs» (filtro local sobre el tipo real).
  - Orden: «Populares» (`Top`, orden por interacciones) o «Recientes» (`Latest`, fecha).
  - Fecha: cualquier fecha, 24 h, semana, mes, 3 meses, año → `since:YYYY-MM-DD` + filtro local.
  - Idioma: cualquiera, español (`lang:es`), inglés (`lang:en`).
  - Contenido sensible: ocultar o mostrar (`possibly_sensitive`).
- **Búsqueda con sesión**: texto + `filter:video` + operadores de los filtros →
  `SearchByRawQuery`; paginación por cursor guardada por hash de consulta/página en preferencias
  (`xcur_<hash>_<página>`); si una página trae solo fotos avanza hasta 2 páginas más. Resultados
  ordenados por interacciones (Populares) o fecha (Recientes).
- **Sin sesión**: @cuenta/perfil y enlaces/IDs siguen igual; texto = filtro local sobre la caché
  (máx. 120 posts en `cacheDir/twbox_catalog.json`, con texto, autor, fecha, likes, tipo de medio
  y sensible). Si la lista de cuentas de respaldo está vacía (o solo comentarios `#`) se muestra
  la tarjeta «Inicia sesión en X» en vez de volver silenciosamente a la lista por defecto.
- **Cuentas de respaldo**: campo aparte, solo se usa sin sesión. Una por línea `id:12345`
  (recomendado), `@usuario` o URL de perfil; `#` comenta la línea; guardar vacío = sin cuentas
  (tarjeta de login). Cambiar esta lista sí cambia el catálogo de invitado (verificado: dejar solo
  `id:759251` mostró solo vídeos de CNN).
- **Temas del catálogo (con sesión)**: campo aparte; una línea por tema (`#etiqueta`, texto libre
  o `@usuario`); vacío = tendencias de X; `//` comenta la línea.

## 4. Caché y persistencia

- `SharedPreferences` de la fuente: `x_cookies`, `catalog_topics`, `trends_region`,
  `preferred_accounts`, `include_gifs`, `hide_sensitive`, `handle_ids`, `xcur_*`, `cursor_*`,
  `feed_*`, `xfeed_*`.
- `cacheDir/twbox_catalog.json`: índice compacto de hasta 120 `CachedPost` (`likes` incluido) para
  la búsqueda local; sobrevive reinicios/recreación de instancia.
- `companion`: caché LRU de estados (600), posts cargados, resultados de búsqueda X (90 s),
  tendencias (10 min) y guest token (3 h).

## 5. Ajustes

1. **Sesión de X (cookies)** — `auth_token` + `ct0` (WebView compartido o pegado).
2. **Temas del catálogo (con sesión)** — vacío = tendencias.
3. **Región de tendencias** — WOEID.
4. **Cuentas de respaldo (solo sin sesión)** — ids/handles; vacío = tarjeta de login.
5. **Incluir GIFs en Populares/Recientes**.
6. **Ocultar contenido sensible en Populares/Recientes**.

## 6. Verificación 14.3/14.4 (ExtYomi 0.4.16 x86_64)

- Instalada y confiada; Ajustes muestra los 6 apartados; hoja de filtros muestra los 5 selectores.
- Invitado: catálogo FxTwitter, búsqueda local (`starship`), reproducción ya verificada en 14.1.
- Cambio de cuentas de respaldo a `id:759251` → `feed invitado ... cuenta #0 id:759251`, solo CNN.
- Cookies falsas `auth_token=abc; ct0=def` → sesión detectada, tendencias de España cargadas
  (`Congreso`, `Clint Eastwood`, …), `SearchByRawQuery` devolvió 401 en los 4 temas y la app mostró
  error/Reintentar sin caerse.
- **Pendiente de prueba real**: respuesta 200 de `SearchByRawQuery` con cookies válidas de una
  cuenta de X (no había sesión válida en el emulador). Si el formato nuevo difiere, revisar logcat
  con etiqueta `TWbox` (`SearchByRawQuery errors/JSON`).

## 7. Riesgos

- `SearchByRawQuery` y su id son de x-web (pueden cambiar); el parser tolera campos extra y hace
  recorrido recursivo, pero un cambio de operación requiere actualizar el id/constantes en `XApi.kt`.
- X puede exigir `x-client-transaction-id` en algunas cuentas/operaciones: si con sesión válida se
  ve HTTP 404 en `SearchByRawQuery`, sería eso (no se ha portado el generador xclid).
- FxTwitter es un servicio de terceros; límite 1000 req/min por IP.
- Solo contenido público y para uso personal; no se saltan logins ni DRM; no se redistribuye
  contenido. Las cookies quedan solo en las preferencias locales de la fuente.
