# 14 — Optimización del render de Estadísticas (H2, H3, M7, L1, L7, L9, L10)

## Objetivo

El scroll de la pestaña Estadísticas con histórico lleno deja de perder frames, y las pantallas no se recomponen/recalculan cuando no corresponde.

## Por qué

Auditoría `docs/auditoria-performance.md` (H2, H3). Medido con `dumpsys gfxinfo` en emulador y 600 snapshots: scroll de Stats **40.8 % frames janky, p90 89 ms, p99 150 ms**; la misma interacción sobre Ajustes con los mismos datos cargados: 6.7 % y p90 32 ms. Causas: `StatsTab` recalcula `summarize`/`resetMarkers`/`currentPeriod`/`comparisonSeries`/`periodBars` sin `remember` en cada recomposición (y con `System.currentTimeMillis()` leído en composición), las 3 pestañas están siempre compuestas (`beyondViewportPageCount = 2`), y los charts crean `Paint`/`DateTimeFormatter`/`PathEffect` por frame y dibujan un `drawCircle` por snapshot.

## Alcance

**Sí:** `feature/stats/ui/StatsTab.kt`, `feature/stats/ui/ModelTimelineSection.kt`, `app/ui/UsageScreen.kt` (`beyondViewportPageCount`), `feature/usage/ui/UsageTab.kt` (Paints/formatters y `now`), `feature/usage/ui/ProjectionCard.kt` (`now`), `core/ui/*` (helper `rememberNow`), `core/model/UsageData.kt` (formateadores cacheados), `gradle` (stability config del compilador Compose).

**No:** rediseñar los gráficos, cambiar la lógica de negocio del histórico, tocar tests de proyección/balance existentes.

## Contexto embebido

- `StatsTab(history, isRefreshing, onRefresh)`: bloque de cálculo en líneas 114–143; `UsageChart` (líneas 351–586) con `Paint()` en 418/543/563 y `pointerInput(snapshots, selector, xEnd)` en 388; `PeriodBarsChart` (607–708) con `Paint()` en 678/694 y `formatDate` (710) con `DateTimeFormatter.ofPattern` por llamada; `SummaryRow`/`ChartLegend` debajo.
- `ModelTimelineChart` (216–307): `Paint()` en 259 y 267, `formatModelDate` por frame.
- `UsageScreen` usa `HorizontalPager(beyondViewportPageCount = Tab.entries.size - 1)`.
- `UsageMeterCard` (`UsageTab.kt:303-417`) llama `Instant.now()` y `formatReset`/`computeBalance` en composición; `ProjectionCard.kt:143` igual.
- El compilador Compose no tiene config de estabilidad; ninguna clase del modelo lleva `@Immutable`.
- Regresión a no repetir (v0.22.1): cambiar idioma no debe resetear la pestaña activa.

## Criterios de aceptación (verificables)

1. El bloque de cálculo vive en `remember(snapshots, period, weeklyReset, sessionReset, nowMinuto)` (o `derivedStateOf`); no hay `System.currentTimeMillis()` suelto en composición.
2. `now` sale de un único helper con tick de 1 minuto (`rememberNow`), usado también por `ProjectionCard` y `UsageMeterCard`.
3. Ningún `Paint`, `PathEffect` ni `DateTimeFormatter.ofPattern` se crea dentro de un `DrawScope`/bucle de dibujo.
4. La serie se decima antes de dibujarse (`decimate` en `:core:model`, con test) y por encima de 90 puntos no se dibuja un círculo por punto.
5. `beyondViewportPageCount = 0`.
6. Stability config: `UsageData`, `UsageSnapshot`, `HistoryState`, `AlertSettings` declaradas estables al compilador; el build no emite warnings de estabilidad.
7. Scroll de Stats con 600 snapshots: **≤ 10 % frames janky y p90 ≤ 33 ms** (mismo test `gfxinfo` del informe).
8. Cambiar idioma sigue sin resetear la pestaña activa (validación en emulador).
9. `./gradlew testDebugUnitTest lintDebug assembleRelease` verde.

## Evidencia requerida

`dumpsys gfxinfo` antes/después con el mismo guion de swipes, capturas del emulador de las 3 pestañas y la salida del build.
