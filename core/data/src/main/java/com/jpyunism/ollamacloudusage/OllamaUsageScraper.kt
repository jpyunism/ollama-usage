package com.jpyunism.ollamacloudusage

import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.time.Instant
import java.util.concurrent.TimeUnit

interface UsageScraper {
    fun fetchUsage(cookie: String): UsageData
}

class OllamaUsageScraper(
    /**
     * Cliente compartido: `Jsoup.connect()` abría su propia conexión y pagaba
     * handshake TCP+TLS completo en cada refresh, sin pool ni HTTP/2.
     */
    private val client: OkHttpClient = defaultClient(),
    private val url: String = SETTINGS_URL,
) : UsageScraper {

    /** Obtiene el consumo desde https://ollama.com/settings usando la cookie de sesión. */
    override fun fetchUsage(cookie: String): UsageData {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml")
            .header("Cookie", cookie)
            .build()
        val html = client.newCall(request).execute().use { resp ->
            when {
                // Cookie inválida/expirada (o sesión bloqueada): no es fallo de red.
                resp.code == 401 || resp.code == 403 -> throw CookieExpiredException()
                !resp.isSuccessful -> throw RuntimeException("HTTP ${resp.code}")
            }
            resp.body?.string().orEmpty()
        }
        return parseUsage(Jsoup.parse(html))
    }

    /**
     * Parsea el HTML de ollama.com/settings. Lógica pura, sin red:
     * testable con un Document armado desde un string.
     */
    internal fun parseUsage(doc: Document): UsageData {
        if (isLoginPage(doc)) throw CookieExpiredException()

        val plan = doc.selectFirst("h2 span.capitalize")?.text() ?: "unknown"

        val session = parseMeter(doc.selectFirst("[data-usage-track][aria-label*='Session']"))
        val weekly = parseMeter(doc.selectFirst("[data-usage-track][aria-label*='Weekly']"))

        // Cada meter tiene su propio "Resets in …" con data-time (ISO 8601).
        val sessionReset = parseResetTime(doc.selectFirst("[data-usage-track][aria-label*='Session']"))
        val weeklyReset = parseResetTime(doc.selectFirst("[data-usage-track][aria-label*='Weekly']"))

        return UsageData(
            sessionPercent = session.percent,
            weeklyPercent = weekly.percent,
            sessionResetAt = sessionReset,
            weeklyResetAt = weeklyReset,
            sessionModels = session.models,
            weeklyModels = weekly.models,
            plan = plan,
        )
    }

    /**
     * Busca el [data-time] (ISO 8601) del meter indicado. El elemento de reset
     * es hermano del bloque del meter dentro de su tarjeta: se sube por los
     * ancestros y se revisan solo los hijos directos, para no filtrar el
     * data-time de la sesión hacia el weekly (ni viceversa).
     */
    private fun parseResetTime(track: Element?): Instant? {
        if (track == null) return null
        var current: Element? = track
        while (current != null) {
            val time = current.children().firstOrNull { it.hasAttr("data-time") }
                ?.attr("data-time")
                ?.let { runCatching { Instant.parse(it) }.getOrNull() }
            if (time != null) return time
            current = current.parent()
        }
        return null
    }

    /** true si el documento es la página de login (cookie inválida/expirada). */
    internal fun isLoginPage(doc: Document): Boolean =
        doc.title().contains("Sign in") || doc.select("input[type=password]").isNotEmpty()

    internal data class Meter(val percent: Double, val models: List<ModelUsage>)

    /** Extrae el porcentaje y el desglose por modelo de un meter [data-usage-track]. */
    internal fun parseMeter(track: Element?): Meter {
        if (track == null) return Meter(0.0, emptyList())

        val pct = PERCENT_USED.find(track.attr("aria-label"))
            ?.groupValues?.get(1)
            ?.toDoubleOrNull()
            ?: 0.0

        val models = track.select("[data-usage-segment]").mapNotNull { seg ->
            val model = seg.attr("data-model")
            val requests = seg.attr("data-requests").toLongOrNull() ?: return@mapNotNull null
            val width = PERCENT_WIDTH.find(seg.attr("style"))
                ?.groupValues?.get(1)
                ?.toDoubleOrNull()
                ?: 0.0
            ModelUsage(model, requests, width)
        }

        return Meter(pct, models)
    }

    private companion object {
        const val SETTINGS_URL = "https://ollama.com/settings"
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/126.0 Mobile Safari/537.36"

        /** Compiladas una vez: antes se instanciaban en cada parseo de meter. */
        val PERCENT_USED = Regex("""([\d.]+)%\s+used""")
        val PERCENT_WIDTH = Regex("""([\d.]+)%""")

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }
}

class CookieExpiredException : Exception("La cookie de sesión expiró. Copia una nueva desde ollama.com/settings.")
