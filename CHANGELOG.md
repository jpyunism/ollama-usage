# Changelog

Todas las novedades de la app, agrupadas por version. Sigue semver
(`MAJOR.MINOR.PATCH`).

## v0.40.0 (2026-12-15)

### Planes con créditos en dólares (Pro/Max/Team y Pay as you go)

Ollama dejó de medir el consumo en ventanas de sesión/semana para los planes
nuevos: ahora todo se cobra contra créditos en USD. La app entiende los dos
mundos y elige por las claves que manda la API, nunca por el plan que muestra la
web.

- **Saldo en USD**: la tarjeta principal muestra `consumo % del incluido`,
  `$72.50 de $100.00`, los créditos comprados, cuándo se reinicia el período y
  los tokens de 7 días (total y en caché). Esos tres datos son los que explican
  por qué la cuenta sigue funcionando cuando el incluido llega a cero.
- **Pay as you go ya no rompe la app**: con `allowance_usd = 0` (cuenta sin
  incluidos) antes se lanzaba `UnsupportedUsageResponse` y quedabas en la
  pantalla de configuración con una key perfecta. Ahora muestra el saldo
  comprado sin inventar un porcentaje.
- **Desglose por modelo ordenado por gasto**: `/api/usage` ya reporta `usage_usd`
  por grupo. Un request a `deepseek-v4-pro` pesa 14 veces más que uno a
  `deepseek-v4.1-flash`, así que repartir por cantidad de requests mentía. Si el
  rango trae uso legacy (sin costo) se mantiene el reparto por requests.
- **`remainder`**: los modelos fuera del top 10 de gasto se muestran como
  "Otros" con su costo agregado, sin duplicarse con el agrupado de la UI.
- **Errores que ahora dicen la verdad**: `402` = saldo/plan agotado (no key
  rota), `403` = cloud deshabilitado o cuenta suspendida, y `429` respeta
  `Retry-After` y avisa en cuántos segundos reintentar.
- **Última lectura buena a salvo**: un fallo transitorio (cupo de la API,
  5xx, red) ya no reemplaza la pantalla por el setup; se conserva lo último
  leído y aparece un banner con el motivo.
- **Widget y notificación** muestran saldo y período en cuentas de créditos en
  vez de dos veces el mismo porcentaje bajo las etiquetas sesión/semana.
- **Alertas sin duplicados**: en créditos hay un solo período (mensual), así que
  se avisa una vez por umbral y la proyección usa ese período.

Contrato verificado en vivo el 2026-12-15 (`docs/specs/16-planes-credito-usd.md`,
Revisión 2): no hay endpoints nuevos (`/api/subscription`, `/api/credits`,
`/api/plan` → 404) ni parámetros nuevos (`group_by` sólo acepta `model`). El
nombre del plan no viaja por la API, así que la app no lo inventa.

## v0.39.0 (2026-12-15)

### Rendimiento medido, no prometido

Auditoría completa (`docs/auditoria-performance.md`) con números reales de
emulador y microbench, y las optimizaciones que salieron de ella.

- **Arranque en frío −29 %** (743–792 ms → 502–568 ms). El histórico ya no se
  parsea en el hilo principal: vive en su propio archivo de preferencias con
  cache en memoria (un parseo por proceso) y se calienta en un hilo aparte. El
  A/B con 600 snapshots pasó de costar **+270 ms** a **0**.
- **Un solo `load()` del histórico por refresh** (antes 4–6, dos de ellos en el
  hilo principal). Exportar el backup y recargar tras refrescar ya no bloquean
  la UI.
- **Estadísticas**: el cálculo (resumen, marcadores, barras, comparativa,
  proyección) se hace una vez por cambio de datos, no en cada recomposición; las
  tres pestañas ya no se componen siempre; los gráficos cachean Paints,
  formateadores y etiquetas, y dibujan 180 puntos en vez de 600.
- Los textos de "resetea en…" se actualizan solos una vez por minuto (antes se
  quedaban congelados hasta que otra cosa repintara la pantalla).
- **Red**: las tres consultas de la API van en paralelo (antes encadenadas) y el
  desglose por modelo se cachea 3 min. El scraper usa el cliente HTTP compartido
  (adiós al handshake TLS por refresh). La comparativa de cuentas ya no dispara
  una request por cuenta cada vez que abres la app (TTL de 10 min).
- **Build**: `parallel`, `build cache` y `configuration cache` activados
  (build sin cambios: 14 s → 5,6 s).
- Los ajustes ya no reescriben en disco el blob de 90 KB del histórico en cada
  cambio de preferencia.

## v0.38.8 (2026-11-15)

### Nuevo: control de frecuencia con precisión al minuto

El slider anterior sólo tenía 31 posiciones entre 1 y 720 min: cada paso saltaba
~23 min y era imposible fijar 5, 10, 20, 45 o 90 minutos.

- Tres modos como atajo: **Tiempo real** (3 min), **Equilibrado** (15 min) y
  **Ahorro** (2 h). El modo se deduce del valor; pulsarlo sólo lo cambia.
- Presets: 1, 5, 10, 15, 30, 1 h, 2 h, 6 h y 12 h.
- Botones −/+ de un minuto y campo para escribir **cualquier** valor entre 1 y
  720. Un valor inválido (vacío, `0`, `999`) no cambia nada.
- Debajo del control se indica el motor real y su precisión:
  "Servicio en primer plano · notificación persistente…" o
  "WorkManager · puede retrasarse si el teléfono está en reposo".

### Fix: el refresco ya no muere en silencio a mitad de día

Con frecuencias de 1–14 min el refresco lo sostiene un servicio en primer plano
`dataSync`; Android 15+ lo limita a **6 h al día**. Al agotarse, el servicio se
detenía y no se reprogramaba nada hasta abrir la app.

- `UsageMonitorService.onTimeout()` (API 34/35) detecta el corte y cae a
  WorkManager de 15 min, dejando el intervalo pedido pendiente para retomarlo
  al volver a foreground.
- `onDestroy` sin parada explícita (OEM agresivo) hace lo mismo.
- `UsageScheduler.engineFor()` expone el motor elegido para que la UI no
  prometa precisión que no puede dar.

## v0.38.7 (2026-11-15)

### Fix: con API key todo daba "network error: No value for limits"

Ollama reescribió `GET /api/usage` el 2026-11: ahora es una serie temporal de
actividad (`totals` + `buckets`, `range=24h|7d|30d`) y **eliminó `limits.*`**,
que era el único campo que la app leía. Con cualquier API key válida el refresco
fallaba con `JSONException: No value for limits` (mostrado como error de red) y
no se podía configurar la cuenta por API key. La key no tenía nada que ver.

- El consumo ahora se lee de `GET /api/balance`, que entrega
  `included.session.remaining_percent`, `included.weekly.remaining_percent` y
  `resets_at` para cada ventana: `consumo = 100 - restante`.
- Soportado también el esquema de créditos en dólares
  (`allowance_usd` / `balance_usd` / `period.until`) y el formato legacy
  `limits.*` con fracciones 0..1, por si Ollama vuelve a cambiarlo.
- **Nuevo:** las fechas de reset de sesión y semana ahora son reales (vienen de
  la API); antes la app las estimaba porque la API vieja no las daba.
- El desglose por modelo se pide a `/api/usage?range=24h|7d&group_by=model`
  (best-effort: si la API limita a 429 se pierde el desglose, nunca el
  porcentaje).
- HTTP 429 ahora dice "Demasiadas consultas a la API. Reintenta en un minuto."
  en vez de un error genérico.

## v0.38.6 (2026-11-15)

### Fix: tocar "Actualizar" mataba la app (y el update nunca avanzaba)

Tocar el botón **Actualizar** del banner de nueva versión cerraba la app: el
proceso moría con `ForegroundServiceDidNotStartInTimeException` y la pantalla
quedaba congelada en el último frame. Por eso la actualización automática nunca
se completaba.

- `UpdaterService.onStartCommand()` llama `startForeground()` **antes** de
  cualquier validación. Antes lo hacía después de comprobar el permiso
  "Instalar apps desconocidas"; sin ese permiso (el estado normal: lo tiene la
  app con la que instalaste el APK, no Ollama Usage) el servicio retornaba sin
  publicar el foreground y el sistema mataba el proceso a los ~5 s.
- `UpdaterService.start()` ya no arranca el servicio cuando falta el permiso:
  publica `NeedsPermission`, notifica y abre el ajuste del sistema para
  concederlo. Al volver con el permiso concedido, la descarga se retoma sola.
- El banner ahora muestra el aviso de permiso y el CTA "Habilitar instalación"
  en vez de repetir un botón que no hacía nada.
- `UsageViewModel.startUpdateDownload()` cancela el collector anterior: cada
  toque dejaba un collector colgado en `viewModelScope`.
- Al volver del ajuste "Instalar apps desconocidas" con el permiso ya
  concedido, la descarga se reintenta automáticamente al reanudar la app.

### Fix: la pantalla de error de crash ya no se cae sola

`CrashActivity` corre en su propio proceso (`:crash`) y la `Application` se
inicializaba también ahí: agendar WorkManager en ese proceso lanzaba
`IllegalStateException: WorkManager is not initialized properly` y mataba la
pantalla de error, tapando el crash original. Ahora el pipeline de la app solo
arranca en el proceso principal.

## v0.38.4 (2026-09-13)

### Limpieza interna (auditoría ponytail): sin cambios de comportamiento

Auditoría de mínimos sobre el repo. Tres hallazgos, ninguno un bug:

**1. `UsageViewModel` creaba 9 `AccountStore` cuando ya tenía uno.** El campo
`accountStore` existía y solo se usaba para inicializar los `StateFlow`; los 8
métodos restantes (`switchAccount`, `addAccount`, `renameAccount`,
`removeAccount`, `refreshAccountUsages`) instanciaban `AccountStore(prefs)` de
nuevo. `AccountStore` es stateless (solo envuelve `prefs`), así que no era un
bug de correctitud — era inconsistencia y ruido. Ahora todos usan el campo.

**2. `AppContainer.resetForTest()` eliminado.** Era `internal` con cero
llamadores en todo el repo: código muerto dejado "por si acaso" (YAGNI).

**3. `UsageNotifier.notifyLimit` ya no falla en silencio.** El `runCatching`
que envolvía `NotificationManagerCompat.notify` no dejaba rastro de nada:

```kotlin
runCatching { NotificationManagerCompat.from(context).notify(id, notification) }
```

Esa alerta es el **único** aviso al usuario de que se acercó a su cuota; si
fallaba, nadie se enteraba. Se agregó `.onFailure { Log.w(TAG, ...) }`. No se
re-lanza: el refresh ya fue exitoso y un fallo de notificación no debe
abrirlo. Requiere `TAG` y el import de `android.util.Log` (ambos nuevos en el
archivo; `android.util.Log` ya se usaba en `CrashReporter`).

**Verificación:** `:core:data:testDebugUnitTest` y
`:feature:usage:testDebugUnitTest` en verde; `lintDebug` + `assembleRelease`
OK. Sin cambios de comportamiento observable.

## v0.38.3 (2026-09-13)

### Fix: el launcher mostraba "Couldn't add widget" (acción no permitida en RemoteViews)

Al agregar el widget al home screen, el launcher respondía con un recuadro
**"Couldn't add widget"** en vez del widget. La causa estaba en el semáforo de
la barra de progreso:

```kotlin
views.setInt(R.id.widget_progress, "setProgressDrawable", R.drawable.widget_progress_red)
```

`RemoteViews` solo permite invocar métodos anotados `@RemotableViewMethod` en
vistas `@RemoteView`. **`ProgressBar#setProgressDrawable` no lo está** (se
verificó contra el código de AOSP; tampoco `setProgressDrawableTiled`), así que
`RemoteViews.apply()` lanzaba:

```
android.widget.RemoteViews$ActionException:
  view: android.widget.ProgressBar doesn't have method: setProgressDrawable(int)
    at android.widget.RemoteViews.performApply(RemoteViews.java:6506)
    at android.widget.RemoteViews.apply(RemoteViews.java:6115)
```

La excepción aborta la **inflación completa** del widget, el `AppWidgetHostView`
del launcher cae a su *error view* y el usuario ve "Couldn't add widget". El
mismo error había que evitarlo con las tres variantes del semáforo.

**Fix:** el semáforo ahora se resuelve por **visibilidad**. El layout declara
las tres barras pre-tintadas (verde/ámbar/rojo) en el mismo slot y el provider
muestra solo la del nivel activo, aplicándole el progreso con `setProgressBar`:

```kotlin
setViewVisibility(greenId, if (activeId == greenId) View.VISIBLE else View.GONE)
setProgressBar(activeId, 100, percent, false)
```

`setViewVisibility` y `setProgressBar` sí son acciones válidas en API 26+ (el
mínimo de la app). Se descartó `setProgressTintList`, que necesita
`RemoteViews#setColorStateList` (API 31).

**Verificación:**
- Test instrumentado nuevo (`UsageWidgetRemoteViewsTest`) que hace
  `RemoteViews.apply()` — el mismo camino del launcher — sobre las dos
  variantes y los tres niveles del semáforo. Con el bug reintroducido falla con
  el `ActionException` exacto citado arriba; con el fix, los 6 tests pasan.
- Validado en el launcher real del emulador: el widget 4×2 se agrega y muestra
  "Ollama Cloud · Plan Pro · SESSION 42.5% · resets soon · Week: 61%" con la
  barra en verde; sin *error view* ni `ActionException` en logcat.

## v0.38.2 (2026-09-13)

### Fix: spinner congelado al ingresar la cookie (recursión infinita en `modelColor`)

Al guardar una cookie válida la app entra a la pantalla de consumo, y ahí se
componía la lista de modelos por uso. `UsageTab.kt` definía un wrapper local
`modelColor(...)` que pretendía delegar en el de `:core:ui`, pero la llamada
`com.jpyunism.ollamacloudusage.ui.modelColor(model)` resolvía **a la misma
función local** (mismo paquete `ui`) en vez de a la de `:core:ui`:

```kotlin
private fun modelColor(model: String): Color =
    com.jpyunism.ollamacloudusage.ui.modelColor(model)  // ← se llama a sí misma
```

La recursión infinita moría con `StackOverflowError` en el hilo de composición
(el `Recomposer`), justo mientras se dibujaba el frame. El `CrashReporter`
además se tragaba la excepción para "dejar la app viva", así que el hilo
principal quedaba inservible y la UI se congelaba en el último frame dibujado:
el spinner de "Consultando ollama.com...". Sin crash visible ni forma de
recuperarse. Reproducido en el emulador con 24/24 frames idénticos y el stack
real en `crash.log`.

- Se elimina el wrapper recursivo; la UI usa directamente la función de
  `:core:ui` (importada con alias `coreModelColor` para que no se repita la
  colisión de nombres).
- `CrashReporter` ahora **re-lanza siempre** la excepción tras registrarla y
  abrir `CrashActivity`: con el hilo muerto, tragarse el error solo escondía el
  problema. `CrashActivity` corre en su propio proceso (`:crash`) para
  sobrevivir a la muerte del proceso principal.
- `CrashReporter` captura `Throwable` (no `Exception`) al escribir el log: un
  `OutOfMemoryError` es un `Error`, así que el handler moría justo cuando el
  heap estaba agotado y no dejaba ningún rastro.
- `UsageViewModel.startUpdateDownload()` recursaba infinitamente: llamaba a
  `startUpdateDownload(info)`, que Kotlin resolvía al método de la clase en vez
  del lambda inyectado en el constructor (mismo nombre). Se renombra el lambda
  a `onUpdateDownload`.
- `modelColor` indexaba con `abs(hashCode)`: `abs(Int.MIN_VALUE)` sigue siendo
  negativo, así que un modelo cuyo hash sea `Int.MIN_VALUE` producía un índice
  negativo y `IndexOutOfBoundsException` en composición. Ahora usa
  `and 0x7FFFFFFF`.
- Tests de regresión: `ModelColorTest` (hash `Int.MIN_VALUE` no rompe, color
  estable, colores distintos) y `StartUpdateDownloadTest` (delega en el lambda
  inyectado sin recursar). Ambos fallan sin el fix.

## v0.38.1 (2026-09-12)

### Fix: spinner congelado al iniciar (el update-check tumbaba el arranque)

Al lanzar la app con `update_last_check_ms` vencido y sin salida a Internet
(sin red, DNS caido, proxy inaccesible), el chequeo diario de actualizaciones
lanzaba un `IOException` que **no estaba capturado** en el camino del
`UsageViewModel` (el `UsageWorker` si lo protegia con `runCatching`, el
ViewModel no). La excepcion escapaba de la corrutina de arranque, se registraba
en el `CrashReporter` y la interfaz quedaba mostrando el spinner de
"Consultando ollama.com..." sin recuperarse nunca ni mostrar error.

- `UpdateChecker.check()` captura cualquier fallo (red, DNS, proxy, timeout,
  respuesta no-2xx) y devuelve `null`: el chequeo es best-effort y nunca
  propaga una excepcion a quien lo invoca.
- `UsageViewModel.checkForUpdate()` y `checkForUpdateNow()` envuelven el
  chequeo en `runCatching`. El spinner del boton "Revisar" siempre se apaga y
  `checkResult` siempre se resuelve (Available / UpToDate), aunque falle la red.
- Tests de regresion: `check()` con `IOException`, con HTTP 503 y con JSON
  corrupto devuelve `null` sin lanzar; un update-check que falla no propaga la
  excepcion ni impide cargar el consumo.

## v0.37.2 (2026-09-12)

### Fix: congelamiento al inicio (widget ya no bloquea el main thread)

La actualizacion del widget de home screen corria en el main thread dentro
del refresh (`updateAppWidget` es una llamada binder SINCRONA al system
server). Cuando el launcher/host del widget no respondia (tras force-stop,
al arrancar, o por backpressure del binder), el main thread quedaba colgado
segundos y la UI se congelaba en "Checking ollama.com..." sin lanzar ninguna
excepcion (por eso el catch de la v0.37.1 no alcanzaba). El widget ahora
corre fire-and-forget en un executor dedicado: el refresh nunca espera al
widget y el main thread nunca se bloquea por el binder.

## v0.37.1 (2026-09-11)

### Fix: la app se quedaba pegada en "Checking ollama.com..." (spinner infinito)

Si un side-effect post-fetch (widget, notificacion persistente, scheduler de
reset de sesion) lanzaba una excepcion, esta escapaba del pipeline y mataba la
corrutina del ViewModel, dejando la UI atascada en `UiState.Loading` para
siempre con el spinner de "Checking ollama.com...".

- `UsageRepository.propagate()` ahora ejecuta todos los side-effects
  best-effort con `runCatching`: un fallo de widget/notificacion/scheduler
  nunca aborta un refresh ya exitoso.
- `UsageViewModel.refresh()` agrega un `catch` de red de seguridad que mapea
  cualquier excepcion inesperada a `UiState.Error` (respetando
  `CancellationException`), de modo que la UI nunca queda colgada en Loading.
- Tests de regresion: un side-effect que lanza no aborta el refresh exitoso;
  una excepcion inesperada del repository deja la UI en Error, no en Loading.

## v0.37.0 (2026-09-11)

### Accion "Refrescar ahora" en la notificacion persistente (issue #94)

La notificacion permanente solo abria la app al tocarla; para forzar un
refresco habia que abrir la app y tocar el boton. Ahora trae una accion
"Refrescar ahora" que actualiza el consumo sin abrir la app:

- `UsageNotifier.buildPersistent` agrega un `NotificationCompat.Action` con
  icono propio (`ic_notification_refresh`) y label localizado ES/EN.
- Nuevo `RefreshActionReceiver` (`:core:notify`), registrado en el manifest de
  `:app` con `android:exported="false"`, recibe el broadcast y encola un
  `OneTimeWorkRequest` de `UsageWorker` (trabajo unico `usage_manual_refresh`,
  `ExistingWorkPolicy.KEEP` para no cancelar un refresco en vuelo).
- El `PendingIntent` es un broadcast con `FLAG_IMMUTABLE`: nunca abre la app.
- Sin auth configurada degrada en silencio: el pipeline devuelve `NoAuth` y el
  worker lo resuelve como `Result.success()` (sin reintentos ni crash).
- Tests: `RefreshActionReceiverTest` cubre el filtrado de la accion.

### Feature: comparativa de consumo entre cuentas (issue #93)

Con varias cuentas de Ollama Cloud cargadas ya se podia cambiar la activa, pero
solo se veia el consumo de esa cuenta. Ahora Configuracion tiene una seccion
"Comparativa de cuentas" con una tarjeta por cuenta: label, % semanal, % de
sesion, indicador de cuenta activa y una barra de progreso por periodo con el
color del semaforo (verde/ambar/rojo segun los umbrales de alerta).

- El consumo de cada cuenta se trae por separado con su propia API key
  (`UsageRepository.fetchUsageForAccount`), reusando el scraper oficial
  `/api/usage` sin side-effects: no toca widget, notificaciones, alertas ni
  historico (eso corresponde a la cuenta activa).
- Los errores quedan aislados por cuenta: una API key invalida muestra su
  tarjeta en error con boton "Reintentar" sin ocultar las demas.
- El fetch es secuencial con estado de carga por cuenta, sin bloquear la UI.
- La seccion se oculta con 0 o 1 cuentas.
- Localizado ES/EN.

### Feature: grafico de evolucion temporal por modelo (issue #92)

El historico ya persistia el desglose % semanal por modelo en cada snapshot
(Feature C, issue #20), pero solo se veia el % actual en una lista estatica.

- Nueva seccion "Evolucion por modelo" en Stats: chips con los top 5 modelos
  ordenados por % desc (mas un chip "Otros" con el resto), toggle "Superponer
  modelos" para ver uno solo o hasta 3 lineas a la vez, y grafico de linea
  (Canvas, mismo patron y eje temporal que el grafico semanal) con el % de
  cada modelo a lo largo del historico.
- La seccion se oculta si el historico no tiene al menos 3 snapshots con
  desglose por modelo (snapshots viejos o fuente sin modelos). Si el modelo
  elegido tiene menos de 3 puntos, se muestra un mensaje en vez de un grafico
  vacio.
- Logica pura en `:core:model` (`ModelTimeline.kt`): `modelSeries` (serie de un
  modelo, omitiendo snapshots sin el dato en vez de contar 0),
  `othersSeries`, `latestModelShares`/`topModelNames`/`hasOtherModels` y
  `hasModelHistory`/`modelSeriesVisible`; 12 tests JVM nuevos.
- La paleta por modelo se movio a `:core:ui` (`ModelColors.kt`) para que la
  barra de consumo de Usage y la evolucion en Stats pinten el mismo modelo con
  el mismo color.
- Strings ES/EN.

## v0.36.2 (2026-09-11)

### Fix: secciones de Configuracion mal alineadas al expandir

Al expandir una seccion en Configuracion el contenido quedaba pegado al borde
de la tarjeta (sin el padding de 16 dp de la cabecera) y algunas secciones
duplicaban el encabezado (icono + titulo + subtitulo) dentro del contenido.

- `SettingsSection` ahora aplica padding horizontal de 16 dp al contenido
  (alineado con la cabecera) y padding inferior de 16 dp.
- Solo la cabecera es clickeable (no la tarjeta entera): tocar un slider,
  switch o boton del contenido ya no colapsa la seccion.
- Nuevo slot `trailing` en la cabecera para controles como el Switch, que
  evita duplicar el encabezado (aplicado en Resumen diario).
- `UpdateSection` ya no repite el encabezado dentro del contenido.
- Fix adicional: el time picker del resumen diario guardaba siempre la hora
  inicial (el estado elegido no se leia al confirmar).

## v0.36.1 (2026-09-11)

### Corregido (issue #74): alerta de ritmo en bucle con API key

Con API key, el ancla de sesión es `fallbackResetAnchor(SESSION)` que devuelve
null: sin inicio de período no se puede proyectar el ritmo y el guard por
período nunca coincidía, por lo que la alerta de ritmo se disparaba en cada
refresh. Ahora:

- `checkPaceAlerts()` saltea la alerta cuando el ancla es null (no se puede
  calcular sin inicio del período).
- `paceAlert()` devuelve null sin ancla (defensa en la capa pura).
- Test: API key con 2 refrescos consecutivos verifica que la alerta de ritmo
  de sesión no se repite.

### Fix: hint cuando la comparativa semanal no esta disponible (issue #80)

La comparativa semana actual vs anterior (`comparisonSeries`) necesitaba un
`resetAnchor` real. Con API key el anchor de sesion es null y la comparativa se
desactivaba silenciosamente, sin que el usuario supiera por que no la veia.

Ahora la comparativa usa solo el ancla real (cookie/scraper o el reset
detectado automaticamente, issue #15) y, si no hay ancla, se muestra un hint
"Comparativa no disponible sin fecha de reset (solo cookie)" en lugar de
desactivarla en silencio.

### Fix: widget no se actualiza en Android < 12 (issue #79)

`widgetSaver` y `widgetUpdater` se ejecutaban dentro de `propagate()`, que corre
en el `ioDispatcher`. Pero `AppWidgetManager.updateAppWidget()` exige main
thread en Android < 12, así que la actualización podía fallar silenciosamente y
el widget quedaba sin refrescar.

Ahora los side-effects del widget (`saveData` + `updateAll`) corren en el main
dispatcher (`Dispatchers.Main`, inyectable como `mainDispatcher`), mientras el
resto del pipeline sigue en el `ioDispatcher`. Se agregó un test que verifica
que `widgetSaver`/`widgetUpdater` se ejecutan en el main dispatcher.

### Fix: apiKeyValidator usa el httpClient compartido (issue #81)

`UsageViewModel` defaulteaba a `OllamaApiKeyValidator()` (con su propio
`OkHttpClient` sin interceptors). Al validar la API key en Settings, la
validacion hacia una llamada HTTP extra por fuera del cliente compartido.

Ahora se quito el default del parametro y el factory inyecta siempre
`OllamaApiKeyValidator(client = container.httpClient)`, el mismo cliente
compartido por el resto de la app (interceptors, timeouts).

### Fix: markChecked se ejecuta aunque el check de update falla (issue #76)

`UsageWorker` ejecutaba `UpdateChecker.markChecked()` despues de `runCatching`.
Si `UpdateChecker.check()` fallaba con excepcion, `runCatching` capturaba el
error pero `markChecked()` igual se ejecutaba, asi que el usuario no veia la
notificacion de update disponible aunque esta existiera.

Ahora `markChecked()` se ejecuta solo dentro del `if (info != null)`: si el
check falla, no se marca y el proximo ciclo reintenta.

### Fix: backoff exponencial se resetea al reiniciar el servicio (issue #77)

`UsageMonitorService` reseteaba `consecutiveFailures = 0` en cada
`onStartCommand`. Con `START_STICKY`, si el sistema reiniciaba el servicio, el
backoff se perdía y volvía a martillar ollama.com.

Ahora el contador de fallos consecutivos se persiste en prefs y se carga al
arrancar el servicio, de modo que un reinicio sticky conserva el backoff
acumulado (1, 2, 4... 30 min máx).

### Fix: banner de cookie expira no se actualiza tras renovar (issue #78)

Cuando la cookie expiraba, `refreshAndPropagate()` fallaba con
`CookieExpiredException` y la UI mostraba el banner de "cookie expira pronto".
Al pegar una cookie nueva, `saveCookie()` guardaba y registraba la renovación,
pero el banner podía seguir mostrándose porque el estado interno no se
recalculaba.

Ahora `UsageRepository` recalcula `cookieExpiryStatus()` al inicio de cada
`refreshAndPropagate()` y al registrar una renovación, y `UsageViewModel`
propaga ese estado al banner tras cada refresh (aunque el fetch falle). El
banner desaparece en cuanto se renueva la cookie.

### Fix: notificaciones de umbral se sobreescriben (issue #73)

Todas las alertas de umbral (semanal, sesion, pace) compartian el mismo ID de
notificacion (1001), asi que si dos alertas disparaban en el mismo ciclo la
segunda reemplazaba a la primera. Ahora cada tipo de alerta tiene su propio ID:

- Semanal: `WEEKLY_ALERT_ID = 1007`
- Sesion: `SESSION_ALERT_ID = 1008`
- Pace semanal: `PACE_WEEKLY_ID = 1009`
- Pace sesion: `PACE_SESSION_ID = 1012`

`notifyLimit()` recibe el ID como parametro (default 1001) y `UsageRepository`
pasa el ID correcto segun el tipo. Si semana y sesion cruzan umbral en el mismo
ciclo, el usuario ve ambas notificaciones.

### Fix: cookie/API key se pierde tras update (issue #75)

`SecurePrefs.purgeLegacy()` borraba el XML legacy (`ollama_usage`, cookie/API
key en claro) antes de migrar al formato cifrado (`ollama_usage_secure_v2`).
Los usuarios que aún no habían migrado perdían la cookie: el viejo se borraba
y el nuevo cifrado no existía todavía.

Ahora `migrateLegacy()` lee el valor legacy con SharedPreferences, lo cifra y
lo guarda en el formato actual, y solo después borra los archivos de formatos
anteriores. La migración no sobreescribe un secreto ya presente en el destino.

## v0.36.0 (2026-09-10)

### Validacion en vivo de API key (issue #63)

Al pegar una API key en el flujo de Configuracion (agregar cuenta o cambiar
acceso), la app la valida en vivo contra ollama.com antes de guardar:

- Spinner mientras valida.
- "API key valida" en verde cuando el ping responde 2xx.
- "API key invalida o sin permisos" en rojo cuando responde 401.
- Degrada a "no se pudo validar" (no concluyente) si hay timeout/red/servidor.
- El boton Guardar queda deshabilitado hasta que la validacion pase.

Reutiliza `OllamaApiKeyValidator` (timeout 5s) y aplica el mismo patron de
feedback en el dialogo de agregar cuenta y en el setup de acceso.

### Recordatorio proactivo de cookie (issue #62)

La cookie de sesion de ollama.com expira periodicamente y antes el usuario
solo se enteraba al querer usar la app. Ahora la app detecta proactivamente
cuando la cookie esta por expirar (menos de 3 dias estimados) o ya expiro y
avisa con un CTA para renovarla:

- **Banner persistente** en la pantalla principal: "Tu cookie expira pronto"
  con el boton "Renovar ahora" que abre el WebView de login de ollama.com
  para capturar la cookie nueva automaticamente.
- **Notificacion** (si las alertas estan activadas) cuando la cookie expira
  o esta por expirar, con tap que abre la app.
- **Reset automatico**: al renovar la cookie exitosamente se registra la
  nueva fecha y el banner desaparece.
- **No molesta con API key**: el recordatorio solo aplica cuando el metodo
  de auth es cookie.

### Componentes nuevos

- `CookieExpiry` (`:core:model`) — logica pura del calculo de dias restantes
  y umbral de aviso, testeable en JVM.
- `UsageRepository.cookieExpiryStatus()` / `recordCookieRenewal()` /
  `notifyCookieExpiryIfNeeded()` (`:core:data`).
- `UsageNotifier.notifyCookieExpiry()` (`:core:data`).
- `CookieExpiryBanner` (`:app`) — banner Material 3 con CTA.
- `UsageViewModel.cookieExpiry` / `renewCookie()` (`:feature:usage`).
- `UsageWorker` y `UsageMonitorService` notifican en cada ciclo.

### Tests

- `CookieExpiryTest` (8 casos): sin renovacion, recien renovada, umbrales de
  3 dias, expirada, vida util custom.
- `UsageRepositoryTest` (4 casos nuevos): API key no molesta, sin renovacion
  EXPIRED, renovacion reciente OK, persistencia del timestamp.

### Localizacion

- 7 strings nuevos en ES y EN (banner, CTA, notificaciones).

### Notificación proactiva de reset de sesión (issue #57)

La app ahora avisa al usuario 1 hora antes de que se resetee la sesión de
Ollama Cloud, para que no pierda la ventana de uso. Solo notifica si el
consumo de la sesión supera el 70% (caso en que importa avisar).

- `SessionResetScheduler` (`:core:model`): lógica pura del delay (resetAt - 1h)
  y del umbral de disparo (> 70%).
- `SessionResetWorker` (`:core:notify`): OneTimeWorkRequest con delay hasta
  el aviso; al disparar re-verifica el consumo con el último snapshot y no
  notifica si bajó del 70% (criterio de cancelación).
- Se reprograma en cada refresh que actualice el `resetAt` (vía
  `UsageRepository` → `SessionResetWorker.schedule`).
- Strings ES/EN en `:core:ui`.

### Refactor (issue #65): Gradle multi-module

El modulo `app` (95 archivos .kt) se dividio en 9 modulos Gradle por capa
y feature, mejorando el incremental build time y forzando boundaries
claros entre componentes. Refactor mecanico (`git mv`), sin cambio de
logica ni de API publica.

- `:core:model` — data classes puras (UsageData, UsageHistory, Balance,
  TrafficLight, ProjectionEngine, ResetStrings, DailySummary, PrefsKeys).
- `:core:net` — `HttpClientFactory` (OkHttpClient builder compartido).
- `:core:data` — repos/scrapers/stores (UsageRepository, OllamaApiUsage,
  OllamaUsageScraper, UsageHistoryStore, AccountStore, SecurePrefs,
  UpdateChecker, AlertEngine, UsageError), `UsageNotifier`,
  `UsageWidgetProvider` y `AppContainer` (DI wiring).
- `:core:notify` — services/workers (UsageMonitorService, UsageWorker,
  UsageScheduler, DailySummaryWorker, UpdaterService, CrashReporter,
  CrashActivity).
- `:core:ui` — Theme, AppDarkMode/AppLanguage/AppTheme, SettingsSection
  (IconBox/ResetModeChip) y todos los recursos compartidos (strings ES/EN,
  colors, themes, drawables, layouts, xml).
- `:feature:usage` — UsageScreen/UsageTab/UsageViewModel, onboarding
  (OnboardingScreen + steps + OnboardingViewModel/OnboardingPrefs),
  CookieSetup/CookieWebView, ProjectionCard.
- `:feature:settings` — SettingsTab + secciones de configuracion.
- `:feature:stats` — StatsTab.
- `:app` — solo entry point (OllamaUsageApp, MainActivity, UsageScreen
  orquestador) + manifest + proguard.

Los tests viajan con su codigo (mismo modulo). `settings.gradle.kts`
incluye los 9 modulos. R8 sigue generando el mapping file y el APK release
queda firmado con el mismo cert.

## v0.35.0 (2026-09-10)

### Onboarding guiado para primera configuracion (issue #61)

Antes, un usuario nuevo aterrizaba directo en la pantalla de login sin
saber que hacia la app ni por que necesitaba una cookie o API key. Ahora:

- **3 pantallas** en un flujo guiado (Welcome / Method / Validate) con
  navegacion swipe entre paginas.
- **Bienvenida** explica que hace la app y los beneficios antes de pedir
  credenciales.
- **Elegir metodo** entre WebView (captura automatica de cookie al iniciar
  sesion) o API key (pegar + validar contra ollama.com).
- **Validacion** de la API key contra `https://ollama.com/api/usage`
  (Bearer token) con feedback inmediato: valida, invalida (401) o
  no concluyente (5xx / timeout).
- **Boton "Saltar"** en la TopAppBar, siempre visible: el usuario puede
  irse a Configuracion y configurar la auth despues.
- **Flag `onboarding_completed`** se persiste en `SecurePrefs` (en claro,
  no es un secreto). En el segundo arranque la app abre directo en la
  pantalla principal.

### Componentes nuevos

- `OnboardingPrefs` — helper de flag, testeable sin Android.
- `OllamaApiKeyValidator` — ping ligero al endpoint, mapea HTTP a
  `Result.{Valid, Invalid, Inconclusive}`, inyectable.
- `OnboardingViewModel` — estado del flujo, navegacion, validacion,
  persistencia al completar.
- `OnboardingScreen` (raiz con HorizontalPager),
  `OnboardingWelcomeStep`, `OnboardingMethodStep`, `OnboardingValidateStep`
  — Material 3, consistente con el resto del repo.
- `MainActivity` — gate `if !onboarding_completed -> OnboardingScreen else
  UsageScreen`.

### Tests

- `OnboardingPrefsTest` (7 casos): lectura/escritura/reset/round-trip.
- `OllamaApiKeyValidatorTest` (10 casos): 200, 201, 401, 403, 500, 503,
  IOException, key vacia, key en blanco, trim de espacios.
- `OnboardingViewModelTest` (14 casos): estado inicial, navegacion
  forward/back, pickMethod, validacion (3 outcomes), persistencia API key,
  persistencia cookie, skip, reset de validacion al cambiar input.

### Localizacion

- 24 strings nuevos en ES y EN (titulos, bullets, errores, CTAs).

### No rompe

- El flujo existente de "Configuracion > Cambiar acceso" sigue accesible:
  el onboarding NO lo reemplaza, solo agrega una capa para el primer launch.
- Si el usuario falla a mitad del onboarding, la app degrada
  gracefully a Configuracion (puede seguir saltando).

### Corregido (issue #64)

- El estado de la UI ahora sobrevive a la rotacion del dispositivo y a la
  muerte de proceso: se migraron los estados de `remember` a
  `rememberSaveable` en las pestanas de uso, estadisticas y ajustes. Esto
  incluye el filtro de periodo, la comparativa semanal, el tooltip del
  grafico, el sheet de evolucion por modelo, los dialogos de cuentas y el
  time picker del resumen diario. Se agrego el test instrumentado
  `UiStateSurviveRotationTest`.

### Agregado (issue #54)

- Proyeccion de agotamiento en la pantalla principal: tarjeta que
  muestra, a este ritmo de consumo, cuando se agotaria la cuota semanal y de
  sesion. Solo informativa; se oculta si hay menos de 3 snapshots en el
  historico. Logica pura en `ProjectionEngine` (regresion lineal sobre los
  ultimos 7 dias), UI en `ProjectionCard`, expuesta via `UsageViewModel`.

### Refactor (issue #58)

- `SettingsTab.kt` (997 lineas) se dividio en secciones colapsables en
  `ui/settings/`: `SettingsSection` (composable generico con
  `rememberSaveable` + `animateContentSize`), `AlertSection`, `ThemeSection`,
  `AccountsSection`, `BackupSection`, `UpdateSection`, `DailySummarySection`,
  `RefreshSection` y `Thresholds`. `SettingsTab.kt` quedo como orquestador
  (71 lineas). Sin cambio de funcionalidad.
