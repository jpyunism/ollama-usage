# 15 — Optimización de red, arranque y build (M1, M2, M3, M5, M6, L2–L4, L8)

## Objetivo

Cada refresh hace menos round-trips y reutiliza conexiones; el arranque aprovecha un baseline profile propio; el build deja de pagar configuración en cada invocación; y la comparativa de cuentas no dispara N requests en cada apertura.

## Por qué

Auditoría `docs/auditoria-performance.md` (M1–M6, L2–L4). Medido: `clean assembleRelease` = **1 m 29 s** con Gradle pidiendo en cada build que se habilite configuration cache; arranque release 743–792 ms sin baseline profile propio; `OllamaApiUsage.fetchUsage` encadena 3 requests (balance, 24h, 7d); `OllamaUsageScraper` usa `Jsoup.connect()` (conexión propia, sin pool ni HTTP/2); `UsageViewModel.init` lanza una request por cuenta sin TTL.

## Alcance

**Sí:** `core/data/OllamaApiUsage.kt`, `core/data/OllamaUsageScraper.kt` (+ interfaz `UsageScraper`), `core/data/UsageRepository.kt` (llamadas suspend), `core/data/di/AppContainer.kt` (client compartido, `callTimeout`), `feature/usage/UsageViewModel.kt` (TTL comparativa), `gradle.properties`, `app/proguard-rules.pro`, `app/build.gradle.kts` + `:baselineprofile` (módulo nuevo).

**No:** cambiar el contrato de la API de Ollama, tocar el flujo de onboarding, cambiar versiones de dependencias.

## Contexto embebido

- `UsageScraper` es `interface { fun fetchUsage(secret: String): UsageData }`. Implementaciones: `OllamaUsageScraper` (cookie, jsoup) y `OllamaApiUsage` (API key, OkHttp). `UsageRepository.refreshAndPropagate()` las invoca dentro de `withContext(ioDispatcher)`; `fetchUsageForAccount()` igual.
- `OllamaApiUsage.fetchUsage` = `parseBalance(getJson("/api/balance"))` + `modelsOrEmpty("/api/usage?range=24h&group_by=model")` + `modelsOrEmpty("/api/usage?range=7d&group_by=model")`, secuenciales. Límite documentado: 10 req/min por usuario.
- `OllamaUsageScraper` usa `Jsoup.connect("https://ollama.com/settings")` con headers Cookie/UA y timeout 15 s.
- `AppContainer.httpClient`: OkHttp con `connectTimeout(15s)` y `readTimeout(15s)`, sin `callTimeout`.
- `UsageViewModel.refreshAccountUsages()` se llama desde `init`, `switchAccount`, `addAccount`, `removeAccount`, `renameAccount`.
- `gradle.properties` tiene solo `android.useAndroidX`, `android.nonTransitiveRClass`, `org.gradle.jvmargs=-Xmx2g`. `./gradlew --configuration-cache help` ya funciona (entry stored).
- `app/proguard-rules.pro`: `-keep class org.jsoup.** { *; }` y `-keep class androidx.work.impl.WorkDatabase_Impl { *; }`.
- AVD de validación: `test64` (API 35), headless, `swiftshader_indirect`.

## Criterios de aceptación (verificables)

1. `UsageScraper.fetchUsage` es `suspend`; `OllamaApiUsage` lanza los dos `/api/usage` en paralelo (`async`) y reutiliza el desglose por modelo con TTL corto (≤ 3 min).
2. `OllamaUsageScraper` usa el `OkHttpClient` compartido (sin `Jsoup.connect`) y sigue detectando la página de login (`CookieExpiredException`).
3. Verificación en release: con una cookie inválida la app muestra el error de cookie expirada (no un `NoSuchMethodError`/`ClassNotFoundException` de jsoup tras R8).
4. `httpClient` con `callTimeout(30s)`.
5. `refreshAccountUsages()` no refetchea si los datos tienen < 10 min, salvo cambio/alta/baja de cuenta (test del VM: dos llamadas seguidas → un fetch por cuenta).
6. `gradle.properties` con `parallel`, `caching`, `configuration-cache` y `-Xmx4g`; el build sigue verde y más rápido.
7. Baseline profile: módulo `:baselineprofile` con `StartupTimingMetric`; el APK release incluye el perfil de la app; el cold start medido no empeora y el A/B queda documentado.
8. Regex de `parseMeter`/`parseUsage` compiladas una vez (constantes de `companion`).
9. `./gradlew testDebugUnitTest lintDebug assembleRelease` verde.

## Evidencia requerida

Tests nuevos (paralelismo/TTL/scraper), salida de `assembleRelease`, `adb shell am start -W` antes/después del baseline profile, captura de la app release con cookie inválida y `git show --stat`.
