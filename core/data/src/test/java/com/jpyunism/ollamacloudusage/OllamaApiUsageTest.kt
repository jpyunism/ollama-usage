package com.jpyunism.ollamacloudusage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests del parsing de la respuesta JSON de GET /api/usage (API key).
 */
class OllamaApiUsageTest {

    private val api = OllamaApiUsage()

    private val json = """
        {
          "activity": {
            "cost": "0.00000",
            "period": {
              "type": "last_4_weeks",
              "starting_at": "2026-07-13T00:00:00Z",
              "ending_at": "2026-08-09T18:29:43Z"
            },
            "models": []
          },
          "limits": {
            "session": {
              "usage": 0.062,
              "models": [
                { "name": "deepseek-v4-flash:0731", "request_count": 385 }
              ]
            },
            "weekly": {
              "usage": 0.456,
              "models": [
                { "name": "deepseek-v4-flash:0731", "request_count": 2846 },
                { "name": "qwen3.5:397b", "request_count": 116 }
              ]
            }
          }
        }
    """.trimIndent()

    @Test
    fun `parsea porcentajes de session y weekly`() {
        val data = api.parseUsage(json)
        assertEquals(6.2, data.sessionPercent, 0.001)
        assertEquals(45.6, data.weeklyPercent, 0.001)
    }

    @Test
    fun `no expone fechas de reset (la API no las entrega)`() {
        val data = api.parseUsage(json)
        assertNull(data.sessionResetAt)
        assertNull(data.weeklyResetAt)
    }

    @Test
    fun `deriva el porcentaje por modelo de la proporcion de requests`() {
        val data = api.parseUsage(json)
        assertEquals(2, data.weeklyModels.size)
        // 2846 / (2846 + 116) = 96.08%
        assertEquals(96.08, data.weeklyModels[0].percent, 0.01)
        assertEquals(2846L, data.weeklyModels[0].requests)
        assertEquals("deepseek-v4-flash:0731", data.weeklyModels[0].model)
    }

    @Test
    fun `sin modelos devuelve lista vacia`() {
        val empty = """{"limits":{"session":{"usage":0.0,"models":[]},"weekly":{"usage":0.0,"models":[]}}}"""
        val data = api.parseUsage(empty)
        assertTrue(data.sessionModels.isEmpty())
        assertTrue(data.weeklyModels.isEmpty())
        assertEquals(0.0, data.weeklyPercent, 0.001)
    }

    @Test
    fun `modelos con request_count 0 no rompen la distribucion`() {
        val withZero = """{"limits":{"session":{"usage":0.0,"models":[]},"weekly":{"usage":0.5,"models":[
            {"name":"a","request_count":10},{"name":"b","request_count":0}]}}}"""
        val data = api.parseUsage(withZero)
        assertEquals(2, data.weeklyModels.size)
        assertEquals(100.0, data.weeklyModels[0].percent, 0.001)
        assertEquals(0.0, data.weeklyModels[1].percent, 0.001)
    }

    // ── /api/balance: contrato vigente desde 2026-11 ──────────────────────
    // Regresion: `/api/usage` dejo de devolver `limits` y la app mostraba
    // "network error, no value for limits" con cualquier API key valida.

    private val balance = """
        {
          "included": {
            "session": {"remaining_percent": 94.91, "resets_at": "2026-11-15T22:00:00Z"},
            "weekly":  {"remaining_percent": 84.17, "resets_at": "2026-11-16T00:00:00Z"}
          },
          "purchased": {"balance_usd": 0}
        }
    """.trimIndent()

    @Test
    fun `balance convierte el restante en consumo`() {
        val data = api.parseBalance(balance)
        assertEquals(5.09, data.sessionPercent, 0.001)
        assertEquals(15.83, data.weeklyPercent, 0.001)
    }

    @Test
    fun `balance entrega las fechas de reset que la API vieja no daba`() {
        val data = api.parseBalance(balance)
        assertEquals("2026-11-15T22:00:00Z", data.sessionResetAt.toString())
        assertEquals("2026-11-16T00:00:00Z", data.weeklyResetAt.toString())
    }

    @Test
    fun `balance acepta el esquema de creditos en dolares`() {
        val credits = """{"included":{"allowance_usd":60.0,"balance_usd":45.0,
            "period":{"until":"2026-12-01T00:00:00Z"}},"purchased":{"balance_usd":0}}"""
        val data = api.parseBalance(credits)
        assertEquals(25.0, data.weeklyPercent, 0.001)
        assertEquals("2026-12-01T00:00:00Z", data.weeklyResetAt.toString())
    }

    @Test
    fun `balance sin ventanas conocidas lanza un error explicito`() {
        try {
            api.parseBalance("""{"included":{}}""")
            throw AssertionError("debia lanzar UnsupportedUsageResponse")
        } catch (e: UnsupportedUsageResponse) {
            assertTrue(e.message!!.contains("no es reconocible"))
        }
    }

    @Test
    fun `desglose por modelo del endpoint de actividad`() {
        val groups = """{"range":"7d","totals":{"request_count":3080,"groups":[
            {"model":"deepseek-v4.1-flash:1017","request_count":2987},
            {"model":"deepseek-v4-pro:0813","request_count":52},
            {"model":"minimax-m3","request_count":38},
            {"model":"gemma4:31b","request_count":3}]}}"""
        val models = api.parseModelGroups(groups)
        assertEquals(4, models.size)
        assertEquals("deepseek-v4.1-flash:1017", models[0].model)
        assertEquals(96.98, models[0].percent, 0.01)
        assertEquals(2987L, models[0].requests)
    }

    @Test
    fun `json sin groups devuelve lista vacia y no explota`() {
        assertTrue(api.parseModelGroups("""{"error":"too many requests"}""").isEmpty())
        assertTrue(api.parseModelGroups("""{"totals":{"request_count":0}}""").isEmpty())
    }

    // ── Esquema de créditos en USD (spec 16) ────────────────────────────────

    @Test
    fun `creditos en dolares calculan consumo periodo y saldo comprado`() {
        val json = """
            {"included":{"balance_usd":72.5,"allowance_usd":100,
              "period":{"from":"2026-09-15T09:30:00Z","until":"2026-10-15T09:30:00Z"}},
             "purchased":{"balance_usd":25}}
        """.trimIndent()
        val data = api.parseBalance(json)
        assertEquals(PlanKind.CREDITS, data.planKind)
        assertTrue(data.isCredits)
        assertEquals(72.5, data.balanceUsd!!, 0.001)
        assertEquals(100.0, data.allowanceUsd!!, 0.001)
        assertEquals(25.0, data.purchasedUsd!!, 0.001)
        assertEquals(27.5, data.usageUsd!!, 0.001)
        assertEquals(27.5, data.sessionPercent, 0.001)
        assertEquals(27.5, data.creditsPercent!!, 0.001)
        assertEquals(97.5, data.creditsLeftUsd!!, 0.001)
        assertEquals("2026-10-15T09:30:00Z", data.periodUntil.toString())
        assertEquals("2026-10-15T09:30:00Z", data.weeklyResetAt.toString())
    }

    @Test
    fun `pay as you go sin incluidos no lanza y queda solo el saldo comprado`() {
        val json =
            """{"included":{"allowance_usd":0,"balance_usd":0},"purchased":{"balance_usd":25}}"""
        val data = api.parseBalance(json)
        assertEquals(PlanKind.CREDITS, data.planKind)
        assertNull(data.usageUsd)
        assertNull(data.creditsPercent)
        assertEquals(25.0, data.creditsLeftUsd!!, 0.001)
        assertNull(data.periodUntil)
    }

    @Test
    fun `creditos sin allowance pero con balance tampoco es un error`() {
        val json = """{"included":{"balance_usd":12.5},"purchased":{"balance_usd":0}}"""
        val data = api.parseBalance(json)
        assertEquals(PlanKind.CREDITS, data.planKind)
        assertNull(data.creditsPercent)
        assertEquals(12.5, data.balanceUsd!!, 0.001)
    }

    @Test
    fun `plan por ventanas se marca como WINDOWS aunque traiga comprados`() {
        val data = api.parseBalance(
            """{"included":{"session":{"remaining_percent":90},"weekly":{"remaining_percent":80}},
                "purchased":{"balance_usd":25}}""",
        )
        assertEquals(PlanKind.WINDOWS, data.planKind)
        assertEquals(25.0, data.purchasedUsd!!, 0.001)
        assertEquals(10.0, data.sessionPercent, 0.001)
    }

    @Test
    fun `until con nanosegundos no rompe el parseo`() {
        val data = api.parseBalance(
            """{"included":{"balance_usd":50,"allowance_usd":100,
                "period":{"until":"2026-12-15T11:30:11.872490406Z"}}}""",
        )
        assertEquals("2026-12-15T11:30:11.872490406Z", data.periodUntil.toString())
        assertEquals(50.0, data.creditsPercent!!, 0.001)
    }

    // ── /api/usage con costo y tokens ───────────────────────────────────────

    private val usageWithCost = """
        {"range":"7d","totals":{"request_count":16,"usage_usd":0.0268,
          "input_tokens":116000,"cached_input_tokens":60000,"output_tokens":15000,
          "groups":[
            {"model":"glm-5.3-flash","request_count":12,"usage_usd":0.0132,
             "input_tokens":96000,"cached_input_tokens":60000,"output_tokens":12000},
            {"model":"kimi-k3","request_count":1,"usage_usd":0.01,
             "input_tokens":4000,"cached_input_tokens":0,"output_tokens":1000},
            {"model":"gpt-oss:20b","request_count":3,"usage_usd":0.0036,
             "input_tokens":16000,"cached_input_tokens":0,"output_tokens":2000}],
          "remainder":{"model":"","request_count":4,"usage_usd":0.0066}}}
    """.trimIndent()

    @Test
    fun `el reparto por modelo usa el costo y no la cantidad de requests`() {
        val range = api.parseRange(usageWithCost)
        val glm = range.models.first { it.model == "glm-5.3-flash" }
        val kimi = range.models.first { it.model == "kimi-k3" }
        // Costo total 0.0334 (incluye remainder): glm 39.5 %, kimi 29.9 %.
        assertEquals(39.52, glm.percent, 0.01)
        assertEquals(29.94, kimi.percent, 0.01)
        // Orden por costo: kimi (1 request) queda sobre gpt-oss (3 requests).
        val names = range.models.map { it.model }
        assertTrue(names.indexOf("kimi-k3") < names.indexOf("gpt-oss:20b"))
    }

    @Test
    fun `tokens del rango y por grupo se parsean`() {
        val range = api.parseRange(usageWithCost)
        assertEquals(116000L, range.inputTokens)
        assertEquals(60000L, range.cachedInputTokens)
        assertEquals(15000L, range.outputTokens)
        val glm = range.models.first { it.model == "glm-5.3-flash" }
        assertEquals(96000L, glm.tokens!!.input)
        assertEquals(60000L, glm.tokens!!.cachedInput)
        assertEquals(12000L, glm.tokens!!.output)
    }

    @Test
    fun `la fila remainder queda marcada para mostrarse como Otros`() {
        val models = api.parseModelGroups(usageWithCost)
        val remainder = models.single { it.isRemainder }
        assertEquals("Otros", remainder.model)
        assertEquals(4L, remainder.requests)
        assertEquals(0.0066, remainder.costUsd, 0.00001)
        assertTrue(remainder.percent > 0.0)
    }

    @Test
    fun `bucket vacio con groups vacio no explota`() {
        val json = """{"totals":{"request_count":0,"groups":[]},
            "buckets":[{"from":"2026-12-15T00:00:00Z","until":"2026-12-15T01:00:00Z",
                        "request_count":0,"groups":[]}]}"""
        assertTrue(api.parseModelGroups(json).isEmpty())
        assertNull(api.parseRange(json).inputTokens)
    }

    @Test
    fun `grupos legacy sin usage_usd conservan el reparto por requests`() {
        val json = """{"totals":{"request_count":10,"groups":[
            {"model":"a","request_count":9},{"model":"b","request_count":1}]}}"""
        val models = api.parseModelGroups(json)
        assertEquals(90.0, models[0].percent, 0.001)
        assertEquals(0.0, models[0].costUsd, 0.0001)
    }
}
