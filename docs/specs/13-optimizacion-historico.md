# 13 — Optimización del histórico (H1, M4, L5, L6)

## Objetivo

El arranque en frío y cada refresh dejan de parsear/serializar el histórico de consumo en el hilo principal, y dejan de reescribir el blob de 90 KB en las preferencias de ajustes.

## Por qué

Auditoría `docs/auditoria-performance.md` (H1, M4). Medido: cold start **+270 ms** con 600 snapshots (1340 → 1611 ms, A/B mismo APK y dispositivo); `parseSnapshots` 5.19 ms y `encodeSnapshots` 3.45 ms por 90 KB en JVM (≈100–250 ms en ART de gama media); el pipeline hace 4–6 `load()` por refresh, dos de ellos en Main. Además el histórico comparte el XML de SharedPreferences con los ajustes: cualquier `apply()` (mover un slider) reescribe el blob entero.

## Alcance

**Sí:** `core/data/UsageHistoryStore.kt`, `core/data/di/AppContainer.kt`, `core/data/UsageRepository.kt` (solo los `load()` redundantes), `feature/usage/UsageViewModel.kt` (`loadHistory`, `historySnapshots`, `exportSnapshots`), `app/OllamaUsageApp.kt` (warm-up), `core/data/SecurePrefs.kt` (early-exit de la migración).

**No:** migrar a Room (queda como trabajo futuro, no hace falta para cerrar el hallazgo), cambiar el formato del JSON persistido, tocar `AlertEngine`/notificaciones.

## Contexto embebido

- `UsageHistoryStore(prefs: SharedPreferences, now: () -> Long, storageKey: String = KEY_HISTORY)`. API: `load()`, `record(session, weekly, models)`, `mergeSnapshots(imported, currentProvider)`, `clear()`, companion `encodeSnapshots`/`parseSnapshots`/`MAX_SNAPSHOTS=600`/`DEDUPE_MINUTES=15`.
- `UsageRepository` recibe `historyStore` por constructor y lo usa en `propagate()` (`record`), `updateWeeklyAnchor()` (`load`), `checkPaceAlerts()` (`load`) y `historySnapshots()` (`load`).
- `AppContainer` crea **dos** instancias distintas (`usageRepository` y `val historyStore`), lo que con cache en memoria sería incoherente: debe quedar una sola.
- La clave `usage_history` vive hoy en el prefs `ollama_usage_secure_v2` (`SecurePrefs`). Debe migrarse al prefs dedicado `ollama_usage_history` la primera vez, sin perder datos.
- Tests existentes construyen `UsageHistoryStore(FakePrefs, now)` y `mockk<UsageHistoryStore>(relaxed=true)`: la firma pública no puede cambiar de forma incompatible (solo parámetros nuevos con default).

## Criterios de aceptación (verificables)

1. `UsageHistoryStore` mantiene un cache en memoria por instancia; `parseSnapshots` se ejecuta **una vez por proceso** (verificable con contador en test: dos `load()` seguidos → un solo parseo).
2. `record()`/`mergeSnapshots()`/`clear()` actualizan o invalidan el cache.
3. `AppContainer` expone **una** instancia (`usageRepository` y `historyStore` comparten el mismo objeto).
4. Migración: con `usage_history` en el prefs legacy y vacío el nuevo, el primer `load()` copia el valor, lo borra del legacy y devuelve los snapshots (test).
5. `UsageViewModel` carga el histórico inicial y el posterior a cada refresh dentro de `withContext(ioDispatcher)`; ningún `historySnapshots()` en Main (test del VM con dispatcher de prueba + revisión de código).
6. Un solo `load()` por refresh en `UsageRepository` (pasar la lista ya cargada a `checkPaceAlerts`/`updateWeeklyAnchor`).
7. Cold start A/B en emulador con 600 snapshots: la diferencia contra historial vacío baja de 270 ms a < 80 ms.
8. `./gradlew testDebugUnitTest lintDebug assembleRelease` verde.

## Evidencia requerida

Salida real de `testDebugUnitTest` (tests nuevos del store), la medición A/B de `am start -W` antes/después y el `git show --stat` del commit.
