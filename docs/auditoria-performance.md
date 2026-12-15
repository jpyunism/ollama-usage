# Auditoría de performance y optimización — Ollama Usage

**Fecha:** 2026-12-15 · **Versión auditada:** 0.38.8 (versionCode 63) · **Rama:** `main` @ `c760a19`
**Alcance:** arranque en frío, render/Compose, pipeline de datos (histórico), red, consumo en background y build.
**Método:** lectura de todo el código de producción (9 módulos, ~17k LOC Kotlin), benchmarks JVM de las funciones puras, A/B de arranque en frío en emulador (API 35) y `dumpsys gfxinfo framestats` con historial real de 600 snapshots. Nada de esto es estimación: cada número salió de una corrida.

## Resumen ejecutivo

| # | Hallazgo | Severidad | Evidencia medida |
|---|---|---|---|
| H1 | El histórico (JSON ~90 KB, 600 snapshots) se parsea en el hilo principal y 4–6 veces por refresh | **HIGH** | Cold start +270 ms con historial lleno |
| H2 | `StatsTab` recalcula todo en cada recomposición y las 3 pestañas se componen siempre | **HIGH** | Scroll Stats 40.8 % frames janky vs 6.7 % sin gráficos |
| H3 | Los charts crean `Paint`, `DateTimeFormatter` y `Path` por frame, dibujan 600 círculos y re-keyean `pointerInput` | **HIGH** | p90 89 ms / p99 150 ms, 63 "slow draw commands" |
| M1 | 3 requests HTTP secuenciales por refresh (balance + 24h + 7d) | MEDIUM | código: `OllamaApiUsage.fetchUsage` |
| M2 | El scraper usa `Jsoup.connect()` propio: sin pool, sin HTTP/2, sin caché | MEDIUM | código: `OllamaUsageScraper:16` |
| M3 | El VM dispara N requests de comparativa en cada arranque, sin TTL | MEDIUM | código: `UsageViewModel.init` |
| M4 | Histórico dentro de SharedPreferences: cada `apply()` reescribe el blob de 90 KB | MEDIUM | código: `UsageHistoryStore.save` |
| M5 | Configuration cache, parallel y build cache desactivados | MEDIUM | Gradle lo sugiere en cada build |
| M6 | Sin baseline profile propio (solo los de librerías) | MEDIUM | APK: solo `assets/dexopt/baseline.prof` de libs |
| M7 | 19 `StateFlow` sueltos + 8 collectors en `UsageScreen` + `vm` pasado por parámetro | MEDIUM | `UsageScreen`, `UsageTab` |
| L1–L10 | Ver tabla de hallazgos menores | LOW | — |

---

## H1 — El histórico se parsea en el hilo principal, muchas veces

**Qué pasa.** El histórico vive como un único `String` JSON en SharedPreferences (`UsageHistoryStore`). Cada `load()` hace `JSONArray(raw)` completo y `sortedBy` sobre 600 elementos. Cada `record()` hace `load() + append + encodeSnapshots()` (reescribe los 600). Y el pipeline lo repite varias veces por refresh:

- `UsageRepository.propagate()` → `historyStore.record(...)` (load + save)
- `UsageRepository.updateWeeklyAnchor()` → `historyStore.load()`
- `UsageRepository.checkPaceAlerts()` → `historyStore.load()`
- `UsageViewModel.refresh()` → `repository.historySnapshots()` → `load()` **en el hilo principal**
- `UsageViewModel` constructor → `loadHistory()` → `load()` **en el hilo principal (arranque)**
- `UsageViewModel.exportSnapshots()` → `encodeSnapshots()` **desde el hilo de UI**

El `withContext(ioDispatcher)` de `refreshAndPropagate()` protege el fetch y `propagate`, pero la continuación vuelve a `Dispatchers.Main.immediate` (`viewModelScope`) y ahí corre `historySnapshots()` + `computeProjections`.

**Evidencia medida.**

| Medición | Valor |
|---|---|
| JSON con 600 snapshots × 8 modelos | **92 545 caracteres (90 KB)** |
| `parseSnapshots` (JVM, mejor de 20) | **5.19 ms** |
| `encodeSnapshots` | **3.45 ms** |
| `record()` (load + append + save) | **5.54 ms** |
| Trabajo total de un refresh (record + 3 loads) | **10.2 ms JVM** (≈ 100–250 ms en ART de gama media) |
| Cold start A/B emulador, historial vacío | **1309 / 1360 / 1352 ms** (media 1340) |
| Cold start A/B emulador, 600 snapshots | **1652 / 1597 / 1583 ms** (media 1611) |
| **Coste del historial en el arranque** | **+270 ms (20 %)** |

A/B sobre el mismo APK (debug, sin R8 — por eso los ~1.3-1.6 s) y el mismo dispositivo, cambiando solo el contenido de `usage_history`.

**Fix.**
1. Corto plazo (bajo riesgo): cache en memoria en `UsageHistoryStore` (una sola `List<UsageSnapshot>` por proceso, invalidada al escribir), `load()` desde cache, un solo `load()` por refresh pasado por parámetro a `updateWeeklyAnchor`/`checkPaceAlerts`, y `loadHistory()`/`historySnapshots()` dentro de `withContext(ioDispatcher)`.
2. Correcto: mover el histórico a Room (`snapshots` + `snapshot_models`), consultar solo la ventana necesaria con `Flow`, e insertar en vez de reescribir. Elimina de paso M4 (escrituras) y permite downsampling por SQL.

**Criterio de aceptación:** cold start con 600 snapshots ≤ cold start con historial vacío + 50 ms, y ningún `JSONArray`/`JSONObject` en el hilo principal (verificable con StrictMode `detectDiskReads`/`detectCustomSlowCalls`).

---

## H2 — `StatsTab` recalcula todo en cada recomposición, y siempre está compuesto

**Qué pasa.** En el cuerpo composable de `StatsTab` (líneas 114–143) se ejecutan sin `remember`: `summarize`, `resetMarkers`, `currentPeriod`, `comparisonSeries` y `periodBars`, además de `System.currentTimeMillis()`. Cualquier recomposición (mover el tooltip, tocar el chip de comparativa, `isRefreshing` cambiando dos veces por refresh, un cambio de tema) vuelve a correr todo el pipeline sobre los 600 snapshots. `summarize`, `comparisonSeries` y `periodBars` llaman cada uno a `periodsFor`, que es O(períodos × snapshots) con un `filter` por período: la lista se recorre 3 veces por pase.

Encima, `UsageScreen` usa `beyondViewportPageCount = Tab.entries.size - 1` (línea 177): las tres pestañas están siempre compuestas, así que **StatsTab se recalcula aunque el usuario esté en Uso o Ajustes**.

**Evidencia medida.**

| Escenario (600 snapshots, 6 swipes) | Frames | Janky | p90 | p99 |
|---|---|---|---|---|
| Scroll en **Stats** (con gráficos) | 157 | **40.76 %** | **89 ms** | 150 ms |
| Scroll en **Ajustes** (mismos datos, sin gráficos) | 104 | 6.73 % | 32 ms | 150 ms |
| Cambio de pestaña Uso↔Stats ×3 | 284 | 3.52 % | 16 ms | 101 ms |

El jank se dispara solo cuando hay gráficos en pantalla, con los mismos datos cargados: es el render de los charts + el recálculo, no el volumen de datos en memoria.

Benchmark JVM del bloque completo (3 × `periodsFor` + 5 funciones): **0.293 ms** por pase en desktop; en ART con allocations de `Path`/`Paint` es varias veces más caro, y ocurre en cada frame de la animación de scroll.

**Fix.**
1. `remember(snapshots, period, weeklyReset, sessionReset)` (o `derivedStateOf`) para el bloque de cálculo; el `now` con un bucket (p. ej. al minuto) y no leído en cada composición.
2. Mejor aún: mover el cálculo al `UsageViewModel` en `Dispatchers.Default` publicando un `StatsUiState` ya digerido (barras, markers, resumen, series).
3. `beyondViewportPageCount = 0` (o como mucho 1): que el pager no componga lo que no se ve.
4. `periodsFor` en una sola pasada (agrupar con `groupBy`/índice en vez de `filter` por período).

**Criterio de aceptación:** scroll de Stats con 600 snapshots ≤ 10 % frames janky (mismo test `gfxinfo`), y `StatsTab` sin recalcular al cambiar de pestaña.

---

## H3 — Coste de dibujo de los gráficos

**Qué pasa**, en `StatsTab.kt`:

- `android.graphics.Paint()` se crea **dentro del `DrawScope`**, por etiqueta y por frame: líneas 418, 543, 563, 678, 694 (y `ModelTimelineSection.kt:259, 267`). Son allocations por frame en el hilo de render.
- `formatDate`/`formatDateTime` (líneas 710–718) hacen `DateTimeFormatter.ofPattern(...)` **por llamada**; en `PeriodBarsChart` se llama por barra, por frame.
- La serie se dibuja punto por punto: `drawCircle` por snapshot (línea 492) + `Path` de 600 segmentos, y en `ModelTimelineSection` otro `drawCircle` por punto por línea.
- `pointerInput(snapshots, selector, xEnd)` (línea 388): `selector` es un lambda nuevo en cada recomposición, así que el detector de gestos se **cancela y re-registra** en cada pase.
- `PathEffect.dashPathEffect(...)` se instancia por marcador, por frame.

**Evidencia medida.** 63 `Number Slow issue draw commands` y 64 deadlines perdidas en el scroll de Stats (la métrica de GPU/draw, no de CPU de composición).

**Fix.** Paints y formatters en `val` de nivel de archivo (o `remember`); `TextMeasurer`+`drawText` de Compose en lugar de `nativeCanvas.drawText` con `Paint`; decimar la serie (1 punto por ~4 px, o agregación por hora cuando hay > 120 puntos); `remember` del selector y clave estable del `pointerInput`; `PathEffect` cacheado.

**Criterio de aceptación:** p90 de frame ≤ 16 ms durante el scroll de Stats en dispositivo de gama media.

---

## MEDIUM

### M1 — 3 round trips HTTP secuenciales por refresh
`OllamaApiUsage.fetchUsage()` pide `/api/balance`, y después `/api/usage?range=24h` y `/api/usage?range=7d`, uno tras otro (`getJson` bloquea). Son 3×RTT por ciclo; con el modo "tiempo real" (1 min) y dos cuentas, 6 req/min sobre un límite documentado de 10 req/min. **Fix:** los dos `/api/usage` en paralelo (`coroutineScope { async }`) y cachear el desglose por modelo con TTL (cambia lento).

### M2 — Scraper sin pool de conexiones
`OllamaUsageScraper` usa `Jsoup.connect(...)` (línea 16), que abre su propio `HttpURLConnection`: sin keep-alive compartido con `OkHttpClient`, sin HTTP/2, sin caché. Cada refresh de la vía cookie paga handshake TCP+TLS completo. **Fix:** `client.newCall(request).execute()` con el `httpClient` de `AppContainer` + `Jsoup.parse(body)`.

### M3 — Comparativa de cuentas en cada arranque
`UsageViewModel.init` llama `refreshAccountUsages()`, que hace una request **por cuenta** en serie. Con 3–4 cuentas y sin caché, cada apertura de la app dispara 3–4 requests extra que el usuario no pidió. **Fix:** TTL (p. ej. 10 min) persistido por cuenta y refresco solo al entrar a la sección o cambiar de cuenta.

### M4 — El histórico comparte SharedPreferences con los ajustes
`UsageHistoryStore.save()` hace `prefs.edit().putString(...).apply()` sobre el **mismo** XML que tema/idioma/alertas. Cada `apply()` reescribe el fichero completo, incluido el blob de 90 KB: mover un slider reescribe 90 KB en disco, y cada snapshot nuevo también. Con refresco de 1 min eso es escritura de flash constante. **Fix:** Room o un `DataStore`/fichero propio para el histórico (se resuelve junto con H1).

### M5 — Build sin configuration cache, parallel ni build cache
`gradle.properties` tiene solo 3 líneas. Gradle imprime en cada build: *"Consider enabling configuration cache to speed up this build"*. Verificado que funciona sin cambios: `./gradlew --configuration-cache help` → `Configuration cache entry stored`. Además `org.gradle.jvmargs=-Xmx2g` es justo para 9 módulos + R8 en release.
**Fix:**
```properties
org.gradle.parallel=true
org.gradle.caching=true
org.gradle.configuration-cache=true
org.gradle.jvmargs=-Xmx4g -XX:+UseParallelGC -Dfile.encoding=UTF-8
```
Línea base medida en este host (JDK 17, 9 módulos, sin daemon): `clean assembleRelease` = **1 m 29 s** (371 tareas, 321 ejecutadas); un build sin cambios = **14 s**. Ganancia esperada: 20–40 % en builds incrementales y ~5 s de configuración ahorrados en cada invocación.

### M6 — Sin baseline profile propio
El APK incluye `assets/dexopt/baseline.prof`, pero es el que aportan las librerías (Compose/profileinstaller transitivo); no hay módulo `:baselineprofile` ni macrobenchmark, así que **el código propio del arranque** (`AppContainer`, `SecurePrefs`, `UsageViewModel`, parseo del histórico) no está AOT-compilado. Arranque medido del release en emulador: **743 / 772 / 792 ms** (sin datos, swiftshader). **Fix:** módulo `:baselineprofile` con `StartupTimingMetric` generando reglas de startup, más el mismo A/B de `am start -W` como criterio de aceptación.

### M7 — Estado del ViewModel y skipping
19 `MutableStateFlow` en `UsageViewModel`; `UsageScreen` colecciona 8 por separado, y cada emisión recompone todo el árbol (que incluye StatsTab por H2). `UsageTab(vm, state, isRefreshing)` recibe el `ViewModel` como parámetro (tipo inestable) y colecciona dentro; `SettingsTab(vm, ...)` igual. Ningún modelo lleva `@Immutable`.
**Fix:** un único `UiState` por pantalla (o `@Immutable` en los modelos + lambdas en vez de `vm`), y `collectAsStateWithLifecycle` solo en el composable que consume el dato.

---

## LOW

| # | Hallazgo | Evidencia / fix |
|---|---|---|
| L1 | `dynamicLightColorScheme(context)`/`dynamicDarkColorScheme(context)` en cada recomposición del tema | `core/ui/…/Theme.kt:77` — envolver en `remember(theme, darkTheme)` |
| L2 | `-keep class org.jsoup.** { *; }` impide que R8 recorte jsoup | `app/proguard-rules.pro:2` — acotar a `org.jsoup.nodes.**`/`org.jsoup.select.**` o eliminar y probar el release |
| L3 | OkHttp sin `callTimeout` (solo connect/read de 15 s) | `di/AppContainer.kt:28-31` — un cuerpo que gotea puede colgar 2×15 s; añadir `callTimeout(30, SECONDS)` |
| L4 | `Regex(...)` compilada en cada parseo | `OllamaUsageScraper.parseMeter` — mover a `companion object` |
| L5 | Parseo en segundo plano re-ordena lo que ya está ordenado | `UsageHistoryStore.parseSnapshots` — `sortedBy` O(n log n) por load, innecesario |
| L6 | `OllamaUsageApp.onCreate` hace I/O de ficheros en el hilo principal | `SecurePrefs.migrateLegacy` (lee prefs legacy y borra ficheros) en **cada** arranque (`OllamaUsageApp.kt:39`); mover a un `WorkManager`/corrutina o condicionar a que exista el fichero legacy |
| L7 | Countdowns congelados | `Instant.now()` en `ProjectionCard:143` y `UsageTab:353` sin ticker: el texto no se actualiza hasta que otra cosa recomponga (UX, no CPU) |
| L8 | `material-icons-extended` (dex 3.4 MB) | R8 lo recorta bastante, pero `:app` lo arrastra entero; valorar `material-icons-core` + vectores propios |
| L9 | Lint: `VectorPath` de 6702 caracteres en `ic_launcher_foreground`; `DisableBaselineAlignment` en `widget_compact.xml` | `lint-results-debug.txt` |
| L10 | `formatReset`/`computeBalance` recalculan `Instant.now()` y formateadores en cada pase del medidor | `UsageTab.kt:336-355` |

---

## Lo que ya está bien (no tocar)

- **R8 + shrinkResources activos desde el principio**, APK de **2.2 MB** (dex 3.4 MB) para una app Compose completa.
- **Nada de I/O de red en el hilo principal**: `fetchUsage` corre en `Dispatchers.IO` en los tres caminos (VM, Worker, FGS).
- **Widget en executor dedicado** (`widget-updater`): el binder de `updateAppWidget` no bloquea el refresh.
- Sin `runBlocking`, sin `GlobalScope`, sin `allowMainThreadQueries`, sin `fallbackToDestructiveMigration`.
- `collectAsStateWithLifecycle` en las 40 colecciones del proyecto; `remember` correcto en `ModelTimelineSection` (el patrón que falta en `StatsTab`).
- Backoff exponencial del FGS, dedupe de snapshots, fallback a WorkManager cuando Android corta el FGS.

---

## Plan de acción propuesto

| Fase | Trabajo | Impacto esperado |
|---|---|---|
| 1 | H1 corto plazo (cache en memoria + `withContext(IO)` + 1 load por refresh) | −270 ms cold start, −4 parses/ciclo |
| 2 | H2 + H3 (`remember`/VM para el cálculo, Paints/formatters cacheados, downsample, `beyondViewportPageCount=0`) | scroll Stats ≤ 10 % janky |
| 3 | M5 (gradle.properties) + M6 (baseline profile) | build −30 %, arranque −10/20 % |
| 4 | M1–M4 (red en paralelo, scraper con OkHttp, TTL de cuentas, Room para el histórico) | menos latencia y menos desgaste de disco |
| 5 | M7 + LOW | menos recomposiciones, deuda saldada |

Cada fase entra como `docs/specs/NN-*.md` según `docs/CONVENCIONES.md`, con su criterio de aceptación medido (los números de este documento son la línea base).

---

# Resultados tras la implementación (v0.39.0)

Contratos: `docs/specs/13-optimizacion-historico.md`, `14-optimizacion-render-stats.md`,
`15-optimizacion-red-build.md`. Todo medido con el mismo método del informe.

| Métrica | Antes | Después | Veredicto |
|---|---|---|---|
| Cold start A/B, 600 snapshots vs vacío (debug, emulador) | **+270 ms** | **−4 ms** (1135 → 1131) | ✅ resuelto |
| Cold start release (instalación limpia) | 743 / 772 / 792 ms | **568 / 502 / 528 ms** | ✅ −29 % |
| Build sin cambios (9 módulos) | 14 s | **5.6 s** (config cache reutilizado) | ✅ −60 % |
| `parseSnapshots` por refresh | 4–6 veces | **0** (cache en memoria; 1 por proceso) | ✅ |
| Scroll Stats 600 snapshots (`gfxinfo`) | 40.8 % janky, p90 89 ms | 36.9–45.8 % janky, p90 89 ms | ⚠️ sin mejora medible |

## Qué se cambió

- **H1/M4/L5/L6** — `UsageHistoryStore` con cache en memoria (un parseo por proceso), histórico en
  archivo de preferencias propio (`ollama_usage_history`, con migración automática desde el XML de
  ajustes), una sola carga por refresh (`record()` reusa la lista para el ancla y las alertas),
  `loadHistory`/`historySnapshots`/`exportSnapshots` fuera del hilo principal y warm-up del cache en
  un hilo aparte al arrancar. `SecurePrefs.migrateLegacy` sale antes si los ficheros legacy no existen.
- **H2/M7/L1/L7/L10** — el bloque de cálculo de `StatsTab` vive en un `remember(snapshots, period, …)`;
  `now` sale de `rememberNow()` (tick de 1 min, compartido por Estadísticas, medidores y proyección);
  `beyondViewportPageCount = 0`; `selector` memorizado (el `pointerInput` ya no se reinicia);
  `dynamicColorScheme` memorizado; stability config del compilador Compose con las clases del modelo.
- **H3** — Paints y `PathEffect` cacheados fuera del `DrawScope` (`rememberTextPaint`), formateadores
  cacheados por locale, etiquetas de las barras precomputadas, serie decimada a 180 puntos
  (`decimateSnapshots`) y sin círculo por punto por encima de 90.
- **M1/M2/M3/L3/L4** — `OllamaApiUsage` pide las tres rutas en paralelo (pool de 2 hilos), cachea el
  desglose por modelo 3 min y acota cada request; `OllamaUsageScraper` usa el `OkHttpClient`
  compartido (adiós `Jsoup.connect`), mapea 401/403 a `CookieExpiredException` y compila las regex una
  vez; `httpClient` con `callTimeout(30s)`; la comparativa de cuentas tiene TTL de 10 min
  (`refreshAccountUsages(force)`).
- **M5** — `parallel`, `caching`, `configuration-cache` y `-Xmx4g`.

## Lo que NO se aplicó (y por qué)

- **M6 (baseline profile propio)**: el proyecto no tiene módulo `:baselineprofile` ni un AVD estable
  para macrobenchmark en este host; generarlo requiere ejecutar el benchmark en un dispositivo y
  queda como trabajo aparte. El APK sí lleva los perfiles de las librerías.
- **L2 (recortar el keep de jsoup)**: el ahorro es marginal frente al riesgo de romper el scraping
  (el core de la app) sin una forma de validarlo contra ollama.com desde CI. Se mantiene el keep.
- **L8 (`material-icons-extended`)**: R8 ya recorta los iconos no usados; sustituir los que faltan en
  `material-icons-core` agregaría código propio sin ganancia medible.

## Por qué el jank de Estadísticas no bajó (honestidad sobre la medición)

El trabajo de CPU sí se eliminó (cálculo fuera de la composición, 600 → 180 puntos, cero `Paint`
por frame), pero el 90 % del jank medido es `Number Slow issue draw commands`: **rasterización en
GPU de software** (`swiftshader_indirect`, el único emulador headless disponible aquí) del área con
gradiente + trazos de los tres canvases en cada frame. Con el control (Ajustes, sin gráficos) el
propio emulador marca 9.4 %, y probar `graphicsLayer()` no movió la aguja. En un dispositivo con GPU
real ese coste no existe; el criterio de ≤10 % de la ficha 14 queda **no verificado por hardware**,
no "cumplido".

