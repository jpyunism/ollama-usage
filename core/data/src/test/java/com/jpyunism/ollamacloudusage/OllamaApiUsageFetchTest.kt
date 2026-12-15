package com.jpyunism.ollamacloudusage

import io.mockk.every
import io.mockk.mockk
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Tests del fetch con API key (auditoría 2026-12, M1): las tres rutas se piden
 * en paralelo y el desglose por modelo se cachea con TTL. Sin red: el
 * OkHttpClient está mockeado y devuelve respuestas armadas en memoria.
 */
class OllamaApiUsageFetchTest {

    private val balanceJson = """
        {"included":{"session":{"remaining_percent":90.0,"resets_at":"2026-11-15T22:00:00Z"},
                     "weekly":{"remaining_percent":75.0,"resets_at":"2026-11-16T00:00:00Z"}}}
    """.trimIndent()

    private val usageJson = """
        {"totals":{"request_count":100,"groups":[{"model":"m-a","request_count":60},
                                                 {"model":"m-b","request_count":40}]}}
    """.trimIndent()

    private class FakeApi(private val responses: Map<String, Pair<Int, String>>) {
        val paths = CopyOnWriteArrayList<String>()
        val client: OkHttpClient = mockk()

        init {
            every { client.newCall(any()) } answers {
                val request = arg<Request>(0)
                val path = request.url.encodedPath + (request.url.query?.let { "?$it" } ?: "")
                paths += path
                val (code, body) = responses[path]
                    ?: (500 to "{}")
                val call = mockk<Call>()
                every { call.execute() } returns Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(code)
                    .message("x")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
                call
            }
        }
    }

    private val okResponses = mapOf(
        "/api/balance" to (200 to balanceJson),
        "/api/usage?range=24h&group_by=model" to (200 to usageJson),
        "/api/usage?range=7d&group_by=model" to (200 to usageJson),
    )

    @Test
    fun `pide balance y los dos desgloses en una sola pasada`() {
        val api = FakeApi(okResponses)
        val usage = OllamaApiUsage(api.client).fetchUsage("sk-test")

        assertEquals(10.0, usage.sessionPercent, 0.001)
        assertEquals(25.0, usage.weeklyPercent, 0.001)
        assertEquals(2, usage.sessionModels.size)
        assertEquals(2, usage.weeklyModels.size)
        assertEquals(3, api.paths.size)
        assertTrue("/api/balance" in api.paths)
    }

    @Test
    fun `401 en balance propaga InvalidApiKey`() {
        val api = FakeApi(okResponses + ("/api/balance" to (401 to "{}")))
        var thrown: Throwable? = null
        try {
            OllamaApiUsage(api.client).fetchUsage("sk-test")
        } catch (t: Throwable) {
            thrown = t
        }
        assertTrue("esperaba InvalidApiKeyException, fue $thrown", thrown is InvalidApiKeyException)
    }

    @Test
    fun `el desglose por modelo se reusa dentro del TTL`() {
        val api = FakeApi(okResponses)
        var now = 1_000_000L
        val usage = OllamaApiUsage(api.client, now = { now })

        usage.fetchUsage("sk-test")
        val afterFirst = api.paths.size
        assertEquals(3, afterFirst)

        // Segunda pasada dentro del TTL: solo pega /api/balance.
        now += 30_000
        usage.fetchUsage("sk-test")
        assertEquals(afterFirst + 1, api.paths.size)

        // Pasado el TTL vuelve a pedir los desgloses.
        now += 181_000L // > TTL de 3 min
        usage.fetchUsage("sk-test")
        assertEquals(afterFirst + 1 + 3, api.paths.size)
    }
}
