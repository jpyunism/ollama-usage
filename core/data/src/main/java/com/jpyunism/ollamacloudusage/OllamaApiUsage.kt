package com.jpyunism.ollamacloudusage

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Cómo autentica el usuario ante ollama.com. */
enum class AuthSource { COOKIE, API_KEY }

/** Credencial inválida/vencida al usar API key. */
class InvalidApiKeyException : Exception("La API key es inválida o expiró. Crea una nueva en ollama.com/settings/keys.")

/** La API respondió 200 pero sin datos de consumo que la app sepa leer. */
class UnsupportedUsageResponse(detail: String) :
    Exception("La respuesta de consumo de ollama.com no es reconocible ($detail).")

/**
 * HTTP 402: el plan no cubre el modelo, los créditos se agotaron o el pago
 * falló. Es un estado de saldo, no una credencial inválida (spec 16 rev2).
 */
class CreditsDepletedException : Exception(
    "Tu cuenta se quedó sin créditos o el plan no cubre este modelo. Revisa el saldo en ollama.com/settings."
)

/** HTTP 403: cloud deshabilitado en la cuenta o cuenta suspendida. */
class CloudDisabledException : Exception(
    "Ollama Cloud está deshabilitado o la cuenta está suspendida."
)

/**
 * HTTP 429 con `Retry-After`. El cupo es de 10 req/min por usuario compartido
 * entre keys y dispositivos: no se reintenta antes de [retryAfterSeconds].
 */
class RateLimitedException(val retryAfterSeconds: Long?) : Exception(
    when (retryAfterSeconds) {
        null -> "Demasiadas consultas a ollama.com. Reintenta en un minuto."
        else -> "Demasiadas consultas a ollama.com. Reintenta en $retryAfterSeconds s."
    }
)

/**
 * Fuente oficial de consumo con API key (Bearer).
 *
 * Noviembre 2026: Ollama reescribió `GET /api/usage` como serie temporal de
 * actividad (`totals` + `buckets`, `range=24h|7d|30d`) y **eliminó `limits.*`**,
 * que era lo único que esta app leía. Resultado: `JSONException: No value for
 * limits` en cada refresco con API key. El porcentaje de cuota vive ahora en
 * `GET /api/balance`.
 *
 *  - `/api/balance` — porcentaje restante de la ventana de sesión (5 h) y
 *    semanal, con `resets_at`. Fuente de verdad del consumo.
 *  - `/api/usage?range=24h|7d&group_by=model` — desglose por modelo. Se pide
 *    best-effort: el endpoint tiene 10 req/min por usuario, y quedarse sin el
 *    desglose es mucho menos grave que perder el porcentaje.
 */
class OllamaApiUsage(
    private val client: OkHttpClient = defaultClient(),
    private val baseUrl: String = BASE_URL,
    private val now: () -> Long = System::currentTimeMillis,
) : UsageScraper {

    /**
     * Pool para pedir las tres rutas en paralelo: antes eran tres round-trips
     * encadenados (3 × RTT por refresh). Dos hilos alcanzan (balance + los dos
     * `/api/usage`).
     */
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "ollama-api-fetch").apply { isDaemon = true }
    }

    /**
     * Cache corto del desglose por modelo: cambia lento y el endpoint está
     * limitado a 10 req/min. Clave = ruta + hash de la key (nunca la key).
     */
    private val modelsCache = ConcurrentHashMap<String, Pair<Long, RangeUsage>>()

    override fun fetchUsage(apiKey: String): UsageData {
        // Las tres llamadas son independientes: se lanzan juntas y se espera
        // al máximo, no a la suma. `/api/balance` es la única que puede
        // propagar error (key inválida / límite), así que se lee primero.
        val balanceFuture = pool.submit(Callable { getJson("/api/balance", apiKey) })
        val sessionFuture = pool.submit(Callable { cachedRange(PATH_SESSION_MODELS, apiKey) })
        val weeklyFuture = pool.submit(Callable { cachedRange(PATH_WEEKLY_MODELS, apiKey) })

        val usage = parseBalance(await(balanceFuture))
        val session = awaitOrEmpty(sessionFuture)
        val weekly = awaitOrEmpty(weeklyFuture)
        // Tokens: el desglose de 7 días es el que se muestra junto al saldo.
        // El gasto del período NO se toma de aquí: los rangos 24h/7d/30d no
        // coinciden con el período mensual de créditos (spec 16 rev2).
        return usage.copy(
            sessionModels = session.models,
            weeklyModels = weekly.models,
            inputTokens = usage.inputTokens ?: weekly.inputTokens,
            cachedInputTokens = usage.cachedInputTokens ?: weekly.cachedInputTokens,
            outputTokens = usage.outputTokens ?: weekly.outputTokens,
        )
    }

    private fun <T> await(future: Future<T>): T = try {
        future.get(FETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: ExecutionException) {
        throw e.cause ?: e
    }

    private fun awaitOrEmpty(future: Future<RangeUsage>): RangeUsage =
        runCatching { await(future) }.getOrDefault(RangeUsage())

    /** Desglose por modelo con TTL corto, o vacío si el endpoint falla. */
    private fun cachedRange(path: String, apiKey: String): RangeUsage {
        val key = "$path|${apiKey.hashCode()}"
        val cached = modelsCache[key]
        val ts = now()
        if (cached != null && ts - cached.first < MODELS_TTL_MS) return cached.second
        return rangeOrEmpty(path, apiKey).also { range ->
            if (range.models.isNotEmpty()) modelsCache[key] = ts to range
        }
    }

    private fun getJson(path: String, apiKey: String): String {
        val request = Request.Builder()
            .url("$baseUrl$path")
            .header("Authorization", "Bearer $apiKey")
            .header("Accept", "application/json")
            .header("User-Agent", "OllamaUsage/Android")
            .build()

        client.newCall(request).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            when {
                resp.code == 401 -> throw InvalidApiKeyException()
                // 402: modelo de pago sin plan, créditos agotados o pago fallido.
                // No es una key rota (spec 16 rev2, criterio 11).
                resp.code == 402 -> throw CreditsDepletedException()
                resp.code == 403 -> throw CloudDisabledException()
                resp.code == 429 -> throw RateLimitedException(retryAfterSeconds(resp))
                !resp.isSuccessful -> throw RuntimeException("HTTP ${resp.code}")
            }
            return body
        }
    }

    /** `Retry-After` en segundos; los planes de la app no deben reintentar antes. */
    private fun retryAfterSeconds(resp: Response): Long? =
        resp.header("Retry-After")?.trim()?.toLongOrNull()?.takeIf { it > 0 }

    /** Desglose por modelo, o vacío si el endpoint falla o está limitado. */
    private fun rangeOrEmpty(path: String, apiKey: String): RangeUsage =
        runCatching { parseRange(getJson(path, apiKey)) }.getOrDefault(RangeUsage())

    /**
     * Parsea `GET /api/balance`. Tres formas conviven y se discriminan por las
     * claves presentes, nunca por el plan que muestra la web (spec 16):
     *
     * 1. Planes por ventanas (legacy Pro/Max):
     * ```json
     * {"included":{"session":{"remaining_percent":94.91,"resets_at":"…Z"},
     *              "weekly":{"remaining_percent":84.17,"resets_at":"…Z"}},
     *  "purchased":{"balance_usd":0}}
     * ```
     * 2. Planes medidos en dólares (Pro/Max/Team nuevos y Pay as you go):
     * ```json
     * {"included":{"balance_usd":72.5,"allowance_usd":100,
     *              "period":{"from":"…Z","until":"…Z"}},
     *  "purchased":{"balance_usd":25}}
     * ```
     * 3. Legacy `limits.*` con fracciones 0..1.
     *
     * En (1) `remaining_percent` es lo que **queda**: consumo = `100 - restante`.
     * En (2) consumo = `1 - balance_usd/allowance_usd`; con `allowance_usd = 0`
     * (Pay as you go) no hay porcentaje y **no es un error**.
     */
    internal fun parseBalance(json: String): UsageData {
        val root = JSONObject(json)
        val included = root.optJSONObject("included")
            ?: return parseUsage(json) // legacy: {"limits":{...}}

        creditsOf(included, purchasedUsdOf(root))?.let { return it }

        val session = windowOf(included.optJSONObject("session"))
        val weekly = windowOf(included.optJSONObject("weekly"))
        if (session == null && weekly == null) {
            throw UnsupportedUsageResponse("sin ventanas session/weekly ni saldo en USD")
        }
        return UsageData(
            sessionPercent = session?.percent ?: 0.0,
            weeklyPercent = weekly?.percent ?: 0.0,
            sessionResetAt = session?.resetAt,
            weeklyResetAt = weekly?.resetAt,
            sessionModels = emptyList(),
            weeklyModels = emptyList(),
            plan = PLAN_CLOUD,
            planKind = PlanKind.WINDOWS,
            purchasedUsd = purchasedUsdOf(root),
        )
    }

    /** `purchased.balance_usd`: créditos comprados no vencidos (puede faltar). */
    private fun purchasedUsdOf(root: JSONObject): Double? =
        root.optJSONObject("purchased")?.optDoubleOrNull("balance_usd")

    /** `Double` o null si la clave no existe (optDouble devuelve NaN y miente). */
    private fun JSONObject.optDoubleOrNull(key: String): Double? =
        if (has(key) && !isNull(key)) optDouble(key).takeUnless { it.isNaN() } else null

    /**
     * Esquema de créditos: `included` trae `allowance_usd` y/o `balance_usd` y
     * el período cuelga de `period`. Devuelve null si la cuenta usa ventanas.
     *
     * Pay as you go (`allowance_usd = 0` o ausente) NO lanza excepción: es una
     * cuenta válida sin porcentaje, sólo saldo comprado (criterio 2).
     */
    private fun creditsOf(included: JSONObject, purchasedUsd: Double?): UsageData? {
        if (included.has("session") || included.has("weekly")) return null
        val allowance = included.optDoubleOrNull("allowance_usd")
        val balance = included.optDoubleOrNull("balance_usd")
        if (allowance == null && balance == null) return null

        val allowanceUsd = allowance?.takeIf { it > 0.0 }
        val usageUsd = if (allowanceUsd != null && balance != null) {
            (allowanceUsd - balance).coerceAtLeast(0.0)
        } else {
            null
        }
        val percent = if (allowanceUsd != null && usageUsd != null) {
            (usageUsd / allowanceUsd * 100.0).coerceIn(0.0, 100.0)
        } else {
            0.0
        }
        val period = included.optJSONObject("period")
        val from = period?.optString("from", "")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }
        val until = period?.optString("until", "")?.takeIf { it.isNotBlank() }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }

        return UsageData(
            sessionPercent = percent,
            // El período de créditos es mensual: alimenta el histórico y las
            // proyecciones bajo la misma serie que la ventana semanal.
            weeklyPercent = percent,
            sessionResetAt = until,
            weeklyResetAt = until,
            sessionModels = emptyList(),
            weeklyModels = emptyList(),
            plan = PLAN_CLOUD,
            planKind = PlanKind.CREDITS,
            allowanceUsd = allowanceUsd,
            balanceUsd = balance,
            purchasedUsd = purchasedUsd,
            periodFrom = from,
            periodUntil = until,
            usageUsd = usageUsd,
        )
    }

    private data class Window(val percent: Double, val resetAt: Instant?)

    private fun windowOf(o: JSONObject?): Window? {
        if (o == null) return null
        val resetAt = o.optString("resets_at", "")
            .takeIf { it.isNotBlank() }
            ?.let { runCatching { Instant.parse(it) }.getOrNull() }

        val percent = when {
            o.has("remaining_percent") -> 100.0 - o.optDouble("remaining_percent")
            o.has("usage") && o.optDouble("usage") <= 1.0 -> o.optDouble("usage") * 100.0
            else -> null
        } ?: return null
        return Window(percent.coerceIn(0.0, 100.0), resetAt)
    }

    /**
     * Parsea el formato legacy `{"limits":{"session":{"usage":0.06},...}}`.
     * Se mantiene porque el esquema de créditos aún puede devolverlo y porque
     * fija el comportamiento histórico de la app.
     */
    internal fun parseUsage(json: String): UsageData {
        val root = JSONObject(json)
        val limits = root.optJSONObject("limits")
            ?: throw UnsupportedUsageResponse("sin 'limits' ni 'included'")
        val session = limits.optJSONObject("session")
            ?: throw UnsupportedUsageResponse("sin 'limits.session'")
        val weekly = limits.optJSONObject("weekly")
            ?: throw UnsupportedUsageResponse("sin 'limits.weekly'")

        return UsageData(
            sessionPercent = session.getDouble("usage") * 100.0,
            weeklyPercent = weekly.getDouble("usage") * 100.0,
            sessionResetAt = null,
            weeklyResetAt = null,
            sessionModels = parseModels(session.optJSONArray("models")),
            weeklyModels = parseModels(weekly.optJSONArray("models")),
            plan = "cloud",
        )
    }

    /**
     * Resultado de una llamada a `/api/usage`: grupos por modelo + tokens del
     * rango. `models` ya viene ordenado por la API (costo si hay `usage_usd`,
     * requests si el rango mezcla uso legacy).
     */
    internal data class RangeUsage(
        val models: List<ModelUsage> = emptyList(),
        val inputTokens: Long? = null,
        val cachedInputTokens: Long? = null,
        val outputTokens: Long? = null,
    )

    /**
     * Parsea `GET /api/usage?range=…&group_by=model` (spec 16):
     *
     * ```json
     * {"totals":{"request_count":16,"usage_usd":0.0268,"input_tokens":116000,
     *            "cached_input_tokens":60000,"output_tokens":15000,
     *            "groups":[{"model":"glm-5.3-flash","request_count":12,
     *                       "usage_usd":0.0132,"input_tokens":96000}]},
     *  "buckets":[…]}
     * ```
     *
     * El reparto se calcula por **costo** cuando el rango trae `usage_usd`
     * (un request a un modelo caro pesa decenas de veces más que uno barato) y
     * cae a requests cuando la cuenta es legacy. La fila `remainder` de la API
     * (los modelos fuera del top 10) se conserva marcada como tal.
     */
    internal fun parseRange(json: String): RangeUsage {
        val totals = JSONObject(json).optJSONObject("totals") ?: return RangeUsage()
        val models = buildList {
            val groups = totals.optJSONArray("groups")
            if (groups != null) {
                for (i in 0 until groups.length()) {
                    val o = groups.optJSONObject(i) ?: continue
                    val name = o.optString("model", "")
                    if (name.isNotBlank()) add(groupOf(o, name))
                }
            }
            // `remainder` se omite cuando está vacío: un agregado en cero no
            // debe aparecer como un modelo "Otros" fantasma.
            remainderOf(totals)
                ?.takeIf { it.requests > 0 || it.costUsd > 0.0 }
                ?.let { add(it) }
        }
        return RangeUsage(
            models = withPercents(models),
            inputTokens = totals.optLongOrNull("input_tokens"),
            cachedInputTokens = totals.optLongOrNull("cached_input_tokens"),
            outputTokens = totals.optLongOrNull("output_tokens"),
        )
    }

    /** Un grupo de `groups[]` a [ModelUsage]; 0 en lo que la API no mande. */
    private fun groupOf(o: JSONObject, name: String, isRemainder: Boolean = false): ModelUsage {
        val tokens = if (o.has("input_tokens") || o.has("output_tokens")) {
            TokenSplit(
                input = o.optLong("input_tokens", 0),
                cachedInput = o.optLong("cached_input_tokens", 0),
                output = o.optLong("output_tokens", 0),
            )
        } else {
            null
        }
        return ModelUsage(
            model = name,
            requests = o.optLong("request_count", 0),
            percent = 0.0,
            costUsd = o.optDoubleOrNull("usage_usd") ?: 0.0,
            tokens = tokens,
            isRemainder = isRemainder,
        )
    }

    /**
     * Fila agregada `remainder`: los docs la describen como "grupos adicionales
     * combinados", sin fijar la forma. Se aceptan objeto y array para no romper
     * si cambia.
     */
    private fun remainderOf(totals: JSONObject): ModelUsage? {
        val obj = totals.optJSONObject("remainder")
        if (obj != null) return groupOf(obj, REMAINDER_MODEL, isRemainder = true)
        val arr = totals.optJSONArray("remainder") ?: return null
        val first = arr.optJSONObject(0) ?: return null
        return groupOf(first, REMAINDER_MODEL, isRemainder = true)
    }

    private fun JSONObject.optLongOrNull(key: String): Long? =
        if (has(key) && !isNull(key)) optLong(key) else null

    /** Conserva `parseModelGroups` para los consumidores que sólo quieren la lista. */
    internal fun parseModelGroups(json: String): List<ModelUsage> = parseRange(json).models

    private fun parseModels(arr: JSONArray?): List<ModelUsage> {
        if (arr == null) return emptyList()
        val models = buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name", "")
                if (name.isNotBlank()) {
                    add(ModelUsage(name, o.optLong("request_count", 0), 0.0))
                }
            }
        }
        return withPercents(models)
    }

    /**
     * Porcentaje de cada modelo sobre el total del rango: por costo cuando hay
     * `usage_usd`, por requests cuando el rango es legacy.
     */
    private fun withPercents(models: List<ModelUsage>): List<ModelUsage> {
        val totalCost = models.sumOf { it.costUsd }
        if (totalCost > 0.0) {
            return models.map { it.copy(percent = it.costUsd / totalCost * 100.0) }
                .sortedByDescending { it.percent }
        }
        val total = models.sumOf { it.requests }.toDouble()
        if (total <= 0.0) return models
        return models.map { it.copy(percent = it.requests / total * 100.0) }
    }

    private companion object {
        const val BASE_URL = "https://ollama.com"

        /** Desglose por modelo, ventana de sesión y ventana semanal. */
        const val PATH_SESSION_MODELS = "/api/usage?range=24h&group_by=model"
        const val PATH_WEEKLY_MODELS = "/api/usage?range=7d&group_by=model"

        /**
         * Nombre con el que se muestra la fila agregada `remainder` de la API
         * (los modelos fuera del top 10). Coincide con el "Otros" de la UI.
         */
        const val REMAINDER_MODEL = "Otros"

        /** TTL del cache de desglose: cambia lento y el endpoint tiene 10 req/min. */
        const val MODELS_TTL_MS = 3 * 60_000L

        /** Tope por request dentro del pool (el OkHttpClient ya tiene callTimeout). */
        const val FETCH_TIMEOUT_SECONDS = 25L

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}
