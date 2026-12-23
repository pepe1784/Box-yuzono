# TWbox — extensión de X/Twitter para ExtYomi (Aniyomi)

Módulo: `src/all/twbox` · paquete `eu.kanade.tachiyomi.animeextension.all.twbox` · clase `.TwBox`
· `extVersionCode = 1` · id de fuente `3371226858326243875` · `lang = all`.

Es una extensión **normal de vídeo** (`AnimeHttpSource` + `ConfigurableAnimeSource`), no una
`CarouselAnimeSource`: se ve en Fuentes, Populares/Recientes, búsqueda, ficha, episodios, mpv y
descargas, y ExtYomi la usa también en su Inicio (fila por fuente).

## 1. Qué resuelve y qué no

| Pieza | Estado | Cómo |
| --- | --- | --- |
| Catálogo (Populares / Recientes) | Sí | `GET /2/profile/id:<id>/media?count=100` de FxTwitter, una cuenta por página |
| Separar vídeo de imagen | Sí | `media.videos` (vídeo + GIF) es reproducible; `media.photos` es solo imagen |
| Reproducción | Sí | `GET /2/status/<id>` → URLs directas `video.twimg.com` (MP4 H.264 y HLS) |
| Enlace de publicación o ID | Sí | va directo a `/2/status/<id>` |
| Vídeos de una cuenta | Sí | `@usuario`, `x.com/usuario`, o un nombre conocido de la lista de cuentas |
| Búsqueda de texto global de X | **No** | FxTwitter `/2/search` y `/2/search/users` están deshabilitados (HTTP 503) |
| Texto libre en el buscador | Parcial | filtra por texto/autor entre los vídeos ya guardados en la caché del catálogo |
| Fotos en la app | **No** | ExtYomi es una app de vídeo: una publicación solo de imágenes no tiene episodios |

No se usan cookies, sesión ni el módulo URL (`Module_Extension`): las URLs del CDN de X
responden 206 sin sesión y `Video.headers` lleva UA + `Referer: https://x.com/`.

## 2. API pública usada (FxTwitter API v2, `https://api.fxtwitter.com`)

Medido el 23-dic-2026 desde esta máquina y desde el emulador:

- `GET /2/profile/id:<userId>/media?count=100&cursor=…`
  → `{code, results:[FxStatus…], cursor:{top,bottom}}`. Máximo `count=100` (200 da HTTP 400).
  El página siguiente se pide con `cursor=<cursor.bottom>`.
- `GET /2/status/<id>` → `{code, status:FxStatus, …}`. Incluye `media.{all,videos,photos}`,
  `author`, `text`, `created_timestamp`, `likes`, `reposts`, `quotes`, `replies`, `views`,
  `possibly_sensitive`.
- `media.videos[]`: `{type:"video"|"gif", url, thumbnail_url, width, height, duration,
  formats:[{url, container:"mp4"|"m3u8"|"webm", codec:"h264"|"hevc"|"vp9"|"av1", bitrate}]}`.
- `media.photos[]`: `{type:"photo", url, width, height}`.
- Un `video`/`gif` de `media.videos` siempre trae `formats` MP4 H.264 por resolución
  (p. ej. 480x270, 640x360, 1280x720, 1920x1080; `bitrate` 288k…10M) más un `m3u8` con audio y
  subtítulos aparte. Los MP4 progresivos ya llevan audio.
- **Trampa medida:** `/2/profile/<handle>` (búsqueda por @) devuelve a veces `404 User not found`
  de forma intermitente aunque la cuenta exista; `/2/profile/id:<id>/media` es estable. Por eso
  las cuentas por defecto son ids numéricos, la extensión reintenta 404/429/5xx dos veces
  (`FxRetryInterceptor`) y cachea `handle→id` en preferencias (`handle_ids`) para usar `id:` después.
- **Trampa medida:** el borrador de la respuesta puede traer `media.sin videos` (foto) —
  `videos` puede faltar—, así que `playableVideos` cae a `media.all` filtrando `video`/`gif`.

## 3. Separación vídeo / imagen

En `FxTwitter.kt`:

- `FxStatus.playableVideos`: `media.videos` (o `media.all` con `type` `video`/`gif` si falta),
  descartando `photo` y URLs no `http(s)`. Un GIF de X es un MP4 corto y cuenta como vídeo.
- `FxStatus.photos`: `media.photos` (o `media.all` con `type == "photo"`), solo imágenes.
- `isCatalogCandidate` (en `TwBox.kt`): exige `playableVideos.isNotEmpty()`; con
  «Incluir GIFs» desactivado exige al menos un `type == "video"`; con «Ocultar contenido
  sensible» descarta `possibly_sensitive == true`.
- Una publicación **solo de imágenes** nunca entra en Populares, Recientes, `@cuenta` ni en la
  caché de búsqueda local. Si se pega su enlace/ID en el buscador se devuelve una ficha
  informativa: género «Solo imágenes», miniatura = primera foto, descripción con las URLs de las
  imágenes y «esta extensión es de vídeo y no las reproduce», **0 episodios**.
- Una publicación **sin medios** se muestra igual como ficha «Sin medios», 0 episodios.
- Una publicación mixta (vídeo + fotos) se reproduce como vídeo y la descripción lo indica.
- Varios vídeos en una misma publicación → un episodio por vídeo (`#v0`, `#v1`, …).

## 4. Catálogo

- `DEFAULT_ACCOUNTS` (28 cuentas, en `TwBox.kt`): Ciencia (NASA, SpaceX, NatGeo, NASARoman,
  NASA_es, ESA), Noticias (BBCNews, Reuters, AP, CNN), España (rtve, laSextaTV, antena3com, 20m,
  abc_es), Deportes (ESPN, NFL, realmadrid), Cine/anime (MarvelStudios, Netflix, warnerbros,
  Disney, Crunchyroll, PrimeVideo) y Variado (Rainmaker1973, Discovery, billboard, X).
- **Una página = una cuenta**: `Populares` ordena los vídeos de esa cuenta por
  likes + 3·reposts + 2·citas + vistas/50; `Recientes` los ordena por fecha. Se muestran hasta 30
  por página (`FEED_PAGE_LIMIT`). Si la cuenta no tiene ningún vídeo en sus últimos 100 medios
  (p. ej. solo fotos), se salta a la siguiente (hasta 3) y se recuerda el índice en preferencias.
- El usuario edita la lista en Ajustes de la extensión: una cuenta por línea, `id:12345`
  (recomendado), `@usuario`, `usuario`, o URL de perfil; `#` es comentario; vacío = lista por
  defecto; máximo 120.
- El índice de la página siguiente se guarda en preferencias con la huella de la lista
  (`feed_<modo>_<hash>_<página>`), así ExtYomi puede pedir páginas sueltas (su Inicio pide p3/p4)
  y nada depende de que se conserve la instancia de la fuente.

## 5. Búsqueda (`searchAnimeRequest` → `searchAnimeParse`)

1. **Enlace de estado o ID numérico** (`x.com/usuario/status/<id>`, `/i/status/<id>`,
   `twitter.com`, `fxtwitter`, `vxtwitter`, `fixupx`, `fixvx`, `/statuses/`, o solo dígitos):
   petición a `/2/status/<id>`; devuelve la ficha (vídeo, GIF, solo imágenes o sin medios).
2. **`@usuario` o URL de perfil** (`x.com/usuario`, `/media`, `/with_replies`): lista los vídeos
   recientes de esa cuenta con paginación real por cursor (`cursor_<handle>_<página>` en
   preferencias). Si la primera página es solo fotos, avanza hasta 3 páginas más buscando vídeos.
   El `handle→id` se guarda al primer resultado.
3. **Palabra suelta que coincide con una cuenta conocida** (por defecto o cacheada): igual que 2.
   Una palabra desconocida **no** prueba a resolverla como handle (evita convertirse en un 404).
4. **Texto libre (`#etiqueta`, varias palabras)**: filtra por todos los términos (AND, sin
   distinguir mayúsculas) sobre `texto + nombre + @handle` de los vídeos guardados en la caché
   del catálogo. Sin coincidencias devuelve lista vacía (nada de fichas «Aviso»: el Inicio de
   ExtYomi llama a `search` con títulos de AniList y esas fichas aparecerían como resultados
   falsos). La petición de esta búsqueda es `https://twbox.local/search`, contestada por
   `TwboxLocalInterceptor` sin tocar la red.

> Nota: `/2/search` de FxTwitter responde 503 («Search posts: unavailable»). No hay búsqueda
> global de texto sin sesión; para eso hay que usar x.com/search en el navegador.

## 6. Caché y persistencia (por qué no basta un campo en la clase)

ExtYomi puede recrear la instancia de la fuente (y su classloader) entre llamadas; se comprobó
que un caché en memoria de instancia se perdía. Todo lo que debe sobrevivir vive en
`SharedPreferences` de la fuente o en un archivo:

- `handle_ids`: líneas `handle=id`.
- `cursor_<handle>_<página>`: `cursor.bottom` de FxTwitter para la página siguiente.
- `feed_<modo>_<hash>_<página>`: índice de cuenta de la página siguiente.
- `cacheDir/twbox_catalog.json`: índice compacto de hasta 120 `CachedPost` (id, url, título, autor,
  miniatura, descripción ya formateada, género, `searchText`, fecha, `sensitive`, `hasVideo`,
  `hasGif`). Se escribe al parsear catálogo/perfil/estado y se lee al buscar texto. Verificado
  tras forzar parada y reinstalar el APK: «caché del catálogo cargada desde disco: 120
  publicaciones».
- En el `companion object` quedan `statusCache` (LRU de 600 `FxStatus` para episodios/detalles) y
  el `postCache` cargado; si el classloader se recrea, se recarga del archivo.

## 7. Reproducción y episodios

- `getEpisodeList(anime)`: lee el id del estado; usa `statusCache` o pide `/2/status/<id>`.
  Un `SEpisode` por vídeo/GIF con `url = https://x.com/<handle>/status/<id>#v<índice>`,
  `name = "Vídeo · @handle"` / `"GIF · @handle"` (con número si hay varios). El nombre lleva el
  autor para que el saneador de la app no lo deje vacío si el tuit se titula literalmente
  «Vídeo» (trampa conocida de INbox/ONbox). `date_upload` = timestamp × 1000, `scanlator` = nombre.
  Publicación solo de imágenes → lista vacía (0 episodios).
- `videoListRequest` → `/2/status/<id>` (el índice del vídeo va en cabecera `X-TWBOX-VIDEO-INDEX`).
- `videoListParse` → `buildVideoList`: junta `formats` y `url`; ordena
  MP4 H.264 (0) → MP4 otro códec (1) → HLS `m3u8` (2) → resto (3), y por bitrate descendente.
  Etiqueta con el lado corto de la resolución (`1080p`, `720p`, `360p`, `270p`; GIF si es GIF);
  añade `· HEVC/AV1/VP9` si no es H.264; `HLS (adaptativo)` para m3u8.
  Construye `Video(url, etiqueta, url, mediaHeaders)` con el constructor clásico de la lib 14
  (`eu.kanade.tachiyomi.animesource.model.Video` de la API compilada solo tiene `url`, `quality`,
  `videoUrl`, `headers`, `subtitleTracks`, `audioTracks`).
- `mediaHeaders`: UA de Chrome + `Referer: https://x.com/` + `Accept: */*` para mpv y ffmpeg.

## 8. Ajustes de la extensión

- **Cuentas del catálogo** (`EditTextPreference` multilínea): lista de cuentas; el resumen y el
  mensaje del diálogo explican la sintaxis y las limitaciones de búsqueda.
- **Incluir GIFs** (por defecto sí).
- **Ocultar contenido sensible** (por defecto sí; afecta catálogo, perfiles y búsqueda local).
- `getFilterList()` vacío; `getContentFormats()` devuelve `["MOVIE"]` (hook opcional de ExtYomi
  para sus filas de formato en Inicio).

## 9. Verificación hecha (ExtYomi 0.4.16 x86_64, emulador Android 17/API 37)

- Instalada y marcada como confiable desde Browse → Anime Extensions.
- Fuente listada en Browse → Anime Sources; Populares carga NASA (p1) y SpaceX (p2) con
  miniaturas, títulos, paginación y `hasNext=true`.
- Ficha: título, `@NASA`, miniatura, descripción con estadísticas y enlace, 1 episodio
  «Vídeo · @NASA»; **Start reproduce con mpv** (fotograma visible, 00:36).
- Enlace/ID de solo imágenes (`2135500652348375153`): ficha «Solo imágenes», URL de la imagen,
  «0 episodes».
- Enlace/ID de GIF (`2131513609939272163`): ficha «GIF», 1 episodio «GIF · @NASA», reproduce.
- `@SpaceX` y `@NBA` (handle no incluido en la lista por defecto): decenas de vídeos, página 2 con
  cursor (`cursor=true`) y sin repetir la página 1.
- Texto libre `starship`: 21 resultados de 87/120 en caché; `gatos`: lista vacía.
- Inicio de ExtYomi: fila «TWbox (Multi)» con vídeos; las consultas de recomendaciones llaman a
  `search` y no gastan red ni generan fichas falsas.
- Caché cargada desde disco tras `force-stop` + reinstalación (`twbox_catalog.json`).

## 10. Compilar y publicar

```powershell
$env:JAVA_HOME="C:\Program Files\Android\Android Studio\jbr"
$env:ANDROID_HOME="$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat :src:all:twbox:spotlessApply :src:all:twbox:assembleRelease --console=plain
```

APK local: `src/all/twbox/build/outputs/apk/release/aniyomi-all.twbox-v14.1-release.apk` (firmado
con la clave debug si no hay `signingkey.jks`; en CI lo firma el keystore del repo).

`settings.gradle.kts` ya carga `loadIndividualExtension("all", "twbox")` y
`.github/workflows/build.yml` copia el módulo, lo compila y lo añade al `index.min.json` con
id `3371226858326243875`. **Subir `extVersionCode` en cada push** que publique cambios. El push a
`master` dispara el workflow; comprobar `origin/repo` → `index.min.json` y
`repo/apk/aniyomi-all.twbox-v14.X-release.apk`.

## 11. Riesgos y límites

- Depende de un servicio de terceros (FxTwitter) y de la API pública de X: si cambian campos o
  cierran endpoints, el parser (`ignoreUnknownKeys`, valores por defecto) devolverá vacío o
  lanzará un error legible; habrá que ajustar `FxStatus`/`FxMedia*`.
- Límite de FxTwitter: 1000 peticiones/min por IP. El catálogo gasta 1 por página (más saltos) y
  la búsqueda de texto 0; la búsqueda por `@cuenta` gasta 1 por página y salto.
- `handle→id` solo se resuelve la primera vez; si FxTwitter falla en ese primer intento, el
  usuario ve un error HTTP y puede reintentar; la lista por defecto no depende de handles.
- Los MP4 de X son H.264 en su mayoría; se ordenan primero y HLS queda como último recurso.
- Solo contenido público y para uso personal; sin saltarse inicios de sesión ni DRM; no se
  redistribuye contenido. La caché local guarda metadatos públicos y URLs, nada de credenciales.
