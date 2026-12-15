package com.jpyunism.ollamacloudusage

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToLong

data class ModelUsage(
    val model: String,
    val requests: Long,
    val percent: Double,
    /**
     * Costo en USD del rango (planes con créditos, spec 16). 0.0 cuando la
     * cuenta es legacy: ahí la API sólo informa `request_count`.
     */
    val costUsd: Double = 0.0,
    val tokens: TokenSplit? = null,
    /**
     * Fila agregada `remainder` de la API: los modelos fuera del top 10 que se
     * muestran como "Otros" y no deben volver a agruparse.
     */
    val isRemainder: Boolean = false,
)

/** Tokens del rango. `cachedInput` es un subconjunto de [input]: no se suman. */
data class TokenSplit(
    val input: Long = 0,
    val cachedInput: Long = 0,
    val output: Long = 0,
) {
    val total: Long get() = input + output
}

/** Formato USD de la app: `$72.50` (dos decimales, punto decimal). */
fun formatUsd(value: Double): String = String.format(Locale.US, "\$%.2f", value)

/** Tokens abreviados para la UI: 116000 → "116 k", 1_250_000 → "1.3 M". */
fun formatTokens(tokens: Long): String = when {
    tokens >= 1_000_000 -> String.format(Locale.US, "%.1f M", tokens / 1_000_000.0)
    tokens >= 1_000 -> String.format(Locale.US, "%.0f k", tokens / 1_000.0)
    else -> tokens.toString()
}

/**
 * Segmento de la barra de consumo: un modelo individual o el grupo "Otros".
 * [colorKey] = nombre del modelo para asignar color de la paleta;
 * `null` para "Otros" (color neutro del tema).
 */
data class UsageSegment(
    val label: String,
    val percent: Double,
    val modelCount: Int,
    val colorKey: String?,
)

/**
 * Ordena los modelos por % de uso descendente (tiebreak: requests desc).
 * Usado por la lista de modelos (detalle individual de todos).
 */
fun sortedByUsage(models: List<ModelUsage>): List<ModelUsage> =
    models.sortedWith(compareByDescending<ModelUsage> { it.percent }.thenByDescending { it.requests })

/**
 * Agrupa los modelos para la barra de consumo:
 * - Ordena por % desc (tiebreak requests desc).
 * - Modelos con % >= [threshold] → segmento individual.
 * - Modelos con % < [threshold]: si hay ≥ 2 → un segmento "Otros" con la suma
 *   de sus % y modelCount = N; si hay 1 solo → se mantiene individual.
 * - Si todos están bajo el umbral → no agrupa (la barra conserva los colores).
 * - "Otros" siempre va al final.
 */
fun groupModels(
    models: List<ModelUsage>,
    threshold: Double = 3.0,
    othersLabel: String = "Otros",
): List<UsageSegment> {
    // La fila `remainder` que ya manda la API ya es "Otros": no se vuelve a
    // agrupar, se suma al segmento neutro (spec 16).
    val explicitRemainder = models.filter { it.isRemainder }.sumOf { it.percent }
    val sorted = sortedByUsage(models.filterNot { it.isRemainder })
    fun othersSegment(percent: Double, count: Int) =
        UsageSegment(label = othersLabel, percent = percent, modelCount = count, colorKey = null)

    if (sorted.isEmpty()) {
        return if (explicitRemainder > 0.0) listOf(othersSegment(explicitRemainder, 0)) else emptyList()
    }
    val others = othersGroup(sorted, threshold)
    if (others != null) {
        val big = sorted.filter { it !in others }
        return big.map { UsageSegment(it.model, it.percent, 1, it.model) } +
            othersSegment(others.sumOf { it.percent } + explicitRemainder, others.size)
    }
    val segments = sorted.map { UsageSegment(it.model, it.percent, 1, it.model) }
    return if (explicitRemainder > 0.0) segments + othersSegment(explicitRemainder, 0) else segments
}

/**
 * Modelos que irían al grupo "Otros" (los < [threshold] cuando hay ≥ 2 y
 * existe al menos un modelo grande). Devuelve null si no corresponde agrupar
 * (mismo criterio que [groupModels]); la lista queda en el orden de entrada
 * (ya ordenada por % desc).
 */
fun othersGroup(
    models: List<ModelUsage>,
    threshold: Double = 3.0,
): List<ModelUsage>? {
    val candidates = models.filterNot { it.isRemainder }
    val (small, big) = candidates.partition { it.percent < threshold }
    return if (small.size >= 2 && big.isNotEmpty()) small else null
}

/** Prefijo del plan cuando la cuenta no expone su nombre (la API no lo manda). */
const val PLAN_CLOUD = "cloud"

/** Plan medido en dólares (Pro/Max/Team y Pay as you go, spec 16). */
enum class PlanKind { WINDOWS, CREDITS }

data class UsageData(
    val sessionPercent: Double,
    val weeklyPercent: Double,
    val sessionResetAt: Instant?,
    val weeklyResetAt: Instant? = null,
    val sessionModels: List<ModelUsage>,
    val weeklyModels: List<ModelUsage>,
    val plan: String,
    // ── Planes medidos en dólares (spec 16). Todos con default: los ~10
    // constructores existentes (UI, widget, tests) siguen compilando. ──
    /** Esquema del que salieron los porcentajes. */
    val planKind: PlanKind = PlanKind.WINDOWS,
    /** Créditos incluidos del período (0 o null en Pay as you go). */
    val allowanceUsd: Double? = null,
    /** Créditos incluidos que quedan en el período. */
    val balanceUsd: Double? = null,
    /** Créditos comprados sin vencer; se gastan después de los incluidos. */
    val purchasedUsd: Double? = null,
    /** Inicio/fin del período incluido (mensual, UTC). */
    val periodFrom: Instant? = null,
    val periodUntil: Instant? = null,
    /** Gasto del período según `1 - balance/allowance`. Null en Pay as you go. */
    val usageUsd: Double? = null,
    val inputTokens: Long? = null,
    val cachedInputTokens: Long? = null,
    val outputTokens: Long? = null,
) {
    val sessionUsed: Boolean get() = sessionPercent > 0.0
    val weeklyUsed: Boolean get() = weeklyPercent > 0.0

    /** Cuenta medida en dólares: la UI muestra saldo, no las ventanas legacy. */
    val isCredits: Boolean get() = planKind == PlanKind.CREDITS

    /**
     * Consumo del incluido en %; null en Pay as you go (`allowance_usd` 0: no
     * hay base sobre la que calcular un porcentaje, spec 16 criterio 2).
     */
    val creditsPercent: Double?
        get() = if (isCredits && (allowanceUsd ?: 0.0) > 0.0 && balanceUsd != null) {
            sessionPercent
        } else {
            null
        }

    /** Saldo total disponible (incluido + comprado); null si la API no lo manda. */
    val creditsLeftUsd: Double?
        get() {
            if (!isCredits) return null
            val included = balanceUsd ?: 0.0
            val purchased = purchasedUsd ?: 0.0
            return if (balanceUsd == null && purchasedUsd == null) null else included + purchased
        }

    /** Tokens del rango; null si la cuenta no reporta tokens (legacy). */
    val tokensTotal: Long?
        get() {
            val input = inputTokens ?: return null
            return input + (outputTokens ?: 0L)
        }
}

/**
 * Formatea un porcentaje a un decimal: 96.08 → "96.1".
 * Los valores enteros se muestran sin decimales (100.0 → "100").
 */
fun formatPercent(value: Double): String {
    val rounded = (value * 10).roundToLong() / 10.0
    return if (rounded == rounded.toLong().toDouble()) {
        rounded.toLong().toString()
    } else {
        String.format(Locale.US, "%.1f", rounded)
    }
}

/** Cómo mostrar el reset de cuota en la notificación y la UI. */
enum class ResetDisplayMode { COUNTDOWN, DATE }

/**
 * Formatea el reset de una cuota según el modo elegido.
 * - COUNTDOWN: tiempo restante ("resetea en 36 min").
 * - DATE: fecha y hora local ("resetea el 8 ago, 18:00").
 * Los textos vienen de [strings] (localizados en la UI); la decisión de
 * formato de fecha usa [locale]. Devuelve null si no hay fecha de reset.
 */
fun formatReset(
    resetAt: Instant?,
    mode: ResetDisplayMode,
    strings: ResetStrings,
    now: Instant = Instant.now(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String? {
    if (resetAt == null) return null
    return when (mode) {
        ResetDisplayMode.DATE -> {
            val date = resetAt.atZone(zone).format(DateTimeFormatter.ofPattern("d MMM, HH:mm", locale))
            strings.resetsOn.format(date)
        }

        ResetDisplayMode.COUNTDOWN -> {
            val diff = Duration.between(now, resetAt)
            when {
                diff.isNegative || diff.isZero -> strings.resetsSoon
                diff.toMinutes() < 1 -> strings.lessThanMin
                diff.toHours() < 1 -> strings.resetsIn.format("${diff.toMinutes()} min")
                diff.toHours() < 24 -> strings.resetsIn.format("${diff.toHours()} h ${diff.toMinutes() % 60} min")
                else -> strings.resetsIn.format("${diff.toDays()} d ${diff.toHours() % 24} h")
            }
        }
    }
}

/**
 * Resumen de consumo para compartir (Feature E, issue #22 / REQ-140).
 * "📊 Ollama Cloud (plan): semana X% · sesión Y% · top: modelo Z%".
 * Top = modelo con mayor % de la semana; sin modelos → se omite "top".
 */
fun shareSummaryText(data: UsageData): String {
    val base = "📊 Ollama Cloud (${data.plan}): semana ${formatPercent(data.weeklyPercent)}% · " +
        "sesión ${formatPercent(data.sessionPercent)}%"
    val top = data.weeklyModels.maxByOrNull { it.percent }
    return if (top != null) {
        "$base · top: ${top.model} ${formatPercent(top.percent)}%"
    } else {
        base
    }
}
