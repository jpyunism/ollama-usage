# 16 — Soporte de planes con créditos en USD (Pro/Max/Team y Pay as you go)

## Objetivo

La app muestra el consumo real de una cuenta que migró al esquema de **créditos en
dólares**: saldo restante incluido, créditos comprados, costo del periodo, fecha de
reset mensual y desglose por modelo ordenado por costo — sin romper las cuentas
legacy que aún reciben ventanas `session`/`weekly`.

## Por qué

Ollama migró el producto a planes medidos en dólares (docs 2026-12-15):

| Plan | Precio | Créditos incluidos |
| --- | --- | --- |
| Pay as you go | $0 | — (compra créditos) |
| Pro | $20/mes ($200/año) | $60/mes |
| Max | $100/mes | $300/mes |
| Team | $500/mes | $1.000/mes compartidos |

El contrato de la API cambió en consecuencia:

```json
GET /api/balance
{"included":{"balance_usd":72.5,"allowance_usd":100,
             "period":{"from":"2026-09-15T09:30:00Z","until":"2026-10-15T09:30:00Z"}},
 "purchased":{"balance_usd":25}}
```

y `/api/usage` ahora reporta **costo y tokens**, no solo requests:

```json
{"totals":{"request_count":16,"usage_usd":0.0268,"input_tokens":116000,
           "cached_input_tokens":60000,"output_tokens":15000,
           "groups":[{"model":"glm-5.3-flash","request_count":12,"usage_usd":0.0132}]}}
```

La app sólo entiende el esquema anterior (spec 10). Consecuencias medidas sobre el
código actual:

- **HIGH** `OllamaApiUsage.kt:176` `allowancePercent()` devuelve `null` si
  `allowance_usd <= 0` → en **Pay as you go** `windowOf(included)` es `null` para
  `session` y `weekly` → `parseBalance` lanza `UnsupportedUsageResponse` y la app
  queda en error permanente con una key válida.
- **HIGH** `parseBalance` descarta `purchased.balance_usd` (`OllamaApiUsage.kt:132-152`).
  Quien agota los créditos incluidos sigue funcionando con los comprados y la app
  mostraría 100 % de consumo sin explicar que la cuenta opera con saldo comprado.
- **MEDIUM** `parseModelGroups` (`OllamaApiUsage.kt:212-227`) ignora `usage_usd` y
  deriva el porcentaje por **cantidad de requests**: un request a `kimi-k3` ($15/M
  output) pesa lo mismo que uno a `gpt-oss:20b` ($0.30/M). El reparto mostrado deja
  de ser el reparto del gasto.
- **MEDIUM** No se leen `input_tokens` / `output_tokens` / `cached_input_tokens` ni
  el grupo `remainder` (docs: hasta 10 grupos por costo; el resto va en `remainder`).
- **MEDIUM** 429/503: `/api/balance` con 429 lanza un `RuntimeException` genérico y no
  se lee `Retry-After`; el endpoint admite **10 req/min por usuario compartido entre
  keys y dispositivos**. El fetch hace 3 llamadas por refresco y el intervalo mínimo
  es 1 min: dos dispositivos = 6/min, y el pico con el widget puede acercarse al tope.
- **LOW** `scope=team` (admin de Team) y `range=30d` no se usan; el periodo de
  créditos es mensual y no hay ventana de 30 días asociada.

Evidencia de hoy (2026-12-15, key real, HTTP 200): la cuenta de prueba sigue en plan
legacy → `/api/balance` devuelve `session` (98.87 % restante, reset 12:00Z) y
`weekly` (95.25 %, reset 21-dic); `/api/usage` devuelve sólo `request_count`
(2.198 en 7d). O sea: **ambos esquemas conviven** y el parseo debe discriminarlos sin
adivinar por la presencia de `allowance_usd`.

## Alcance y límites

Tocar:

- `core/model/.../UsageData.kt` — `UsageData` gana campos opcionales (`allowanceUsd`,
  `balanceUsd`, `purchasedUsd`, `periodFrom`, `periodUntil`, `usageUsd`, tokens,
  `kind: PlanKind`), todos con default para no romper llamadas existentes.
- `core/model/.../ModelUsage` — gana `costUsd: Double = 0.0`.
- `core/data/.../OllamaApiUsage.kt` — `parseBalance` (3 formas: créditos, legacy
  balance, legacy limits), `parseModelGroups` (rank por `usage_usd`, `remainder`,
  fallback a requests), reintento con `Retry-After` acotado y una sola llamada de
  desglose por refresco.
- `feature/usage` / `feature:stats` — mostrar saldo en USD y periodo mensual cuando
  `kind == CREDITS`; gauges de sesión/semana sólo cuando `kind == WINDOWS`.
- Tests en `core/data/src/test/.../OllamaApiUsageTest.kt` y del modelo.

**NO** tocar: `OllamaUsageScraper` (parseo HTML por cookie), `UsageRepository`,
`UsageScheduler`, `AlertEngine` (los umbrales de % se mantienen; si no hay porcentaje
aplicable se omite la alerta), onboarding, widget layout.

## Contexto embebido

- `OllamaApiUsage` es la única implementación `UsageScraper` con API key;
  `UsageRepository` la inyecta como `apiScraper`.
- `UsageData` es un `data class` de `:core:model` sin dependencias Android: los
  campos nuevos deben ser nullable o con default para que los ~9 constructores
  existentes (tests incluidos) sigan compilando.
- `parseBalance` recibe el cuerpo de `/api/balance`; `parseUsage` (legacy `limits`) se
  mantiene como fallback y no debe cambiar de comportamiento.
- `windowOf` usa `has("remaining_percent")` → consumo = `100 - restante`;
  `remaining_percent` va de 0 a 100.
- Endpoints: `/api/balance` (sin parámetros) y `/api/usage?range=24h|7d|30d`,
  opcional `group_by=model` y `scope=self|team`. Parámetros desconocidos o repetidos
  → HTTP 400 `{"error":"unsupported or repeated parameter: X"}`.
- Límite: 10 req/min por usuario (keys y dispositivos comparten cupo); 429 trae
  `Retry-After` en segundos; 503 = temporalmente no disponible.
- Los modelos con más costo se listan en `groups` (máx. 10); el resto en `remainder`.
  Si el rango incluye requests legacy, los grupos se ordenan por `request_count`.

## Criterios de aceptación

1. **Dado** el JSON de créditos (`allowance_usd=100`, `balance_usd=72.5`,
   `period.until=2026-10-15T09:30:00Z`, `purchased.balance_usd=25`), **cuando** se
   parsea, **entonces** `kind = CREDITS`, `usageUsd=27.5`, `balanceUsd=72.5`,
   `purchasedUsd=25`, `periodUntil = 2026-10-15T09:30:00Z` y `sessionPercent=27.5`
   (compatibilidad con la UI actual).
2. **Dado** Pay as you go (`allowance_usd=0`, `balance_usd=0`, `purchased=25`),
   **entonces** no se lanza excepción: `kind = CREDITS`, `usageUsd=null` (sin
   porcentaje) y la UI muestra "saldo comprado $25".
3. **Dado** el JSON legacy con `session.remaining_percent=98.87` y
   `weekly.remaining_percent=95.25`, **entonces** `kind = WINDOWS` y los porcentajes
   calculados son 1.13 % y 4.75 %.
4. **Dado** `/api/usage?range=7d&group_by=model` con `usage_usd` por grupo,
   **entonces** el orden y el `percent` de cada modelo salen del costo
   (`glm-5.3-flash` 0.0132 de 0.0268 → 49.3 %), y el grupo `remainder` aparece como
   "Otros" si existe.
5. **Dado** un JSON de grupos **sin** `usage_usd` (legacy), **entonces** se mantiene
   el reparto por `request_count` (comportamiento actual).
6. **Dado** un 429 con `Retry-After: 12`, **entonces** no se reintenta antes de 12 s,
   se conserva la última lectura buena y el mensaje de error dice cuándo reintentar.
7. `./gradlew testDebugUnitTest lintDebug` verde con los tests nuevos y los
   existentes de `:core:data`, `:core:model` y `:feature:usage` sin cambios de firma.

## Evidencia requerida

- Salida real de `curl` contra `/api/balance` y `/api/usage?range=7d&group_by=model`
  con una key de plan de créditos (o el JSON de docs en su defecto, declarado como tal).
- Captura del emulador con la tarjeta de créditos: saldo restante en USD, periodo
  mensual y desglose por modelo ordenado por costo.
- `adb logcat -d -b crash` sin `FATAL EXCEPTION` y sin `ANR`.
