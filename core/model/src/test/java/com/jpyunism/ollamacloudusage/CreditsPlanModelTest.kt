package com.jpyunism.ollamacloudusage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Modelo de los planes medidos en dólares (spec 16): formato de moneda/tokens,
 * segmento "Otros" de la fila `remainder` y porcentaje de consumo del incluido.
 */
class CreditsPlanModelTest {

    @Test
    fun `formatUsd usa dos decimales`() {
        assertEquals("$72.50", formatUsd(72.5))
        assertEquals("$0.00", formatUsd(0.0))
        assertEquals("$1000.00", formatUsd(1000.0))
    }

    @Test
    fun `formatTokens abrevia miles y millones`() {
        assertEquals("950", formatTokens(950))
        assertEquals("116 k", formatTokens(116_000))
        assertEquals("1.3 M", formatTokens(1_250_000))
    }

    @Test
    fun `la fila remainder se suma al segmento Otros y no se duplica`() {
        val models = listOf(
            ModelUsage("a", 600, 60.0, costUsd = 0.6),
            ModelUsage("b", 20, 2.0, costUsd = 0.02),
            ModelUsage("c", 20, 2.0, costUsd = 0.02),
            ModelUsage("Otros", 0, 36.0, costUsd = 0.36, isRemainder = true),
        )
        val segments = groupModels(models, othersLabel = "Otros")
        // a individual + "Otros" (b + c + remainder) = 40 %.
        assertEquals(2, segments.size)
        assertEquals("a", segments[0].label)
        assertEquals("Otros", segments[1].label)
        assertEquals(40.0, segments[1].percent, 0.001)
        assertEquals(2, segments[1].modelCount)
        assertNull(segments[1].colorKey)
    }

    @Test
    fun `con remainder y sin agrupacion el remainder sigue siendo Otros`() {
        val models = listOf(
            ModelUsage("a", 100, 90.0, costUsd = 0.9),
            ModelUsage("Otros", 0, 10.0, costUsd = 0.1, isRemainder = true),
        )
        val segments = groupModels(models, othersLabel = "Otros")
        assertEquals(listOf("a", "Otros"), segments.map { it.label })
        assertEquals(10.0, segments[1].percent, 0.001)
    }

    @Test
    fun `othersGroup ignora la fila remainder`() {
        val models = listOf(
            ModelUsage("a", 100, 90.0),
            ModelUsage("Otros", 0, 8.0, isRemainder = true),
        )
        assertNull(othersGroup(models))
    }

    @Test
    fun `creditsPercent es null en pay as you go y con saldo incluido`() {
        val payg = credits(allowance = 0.0, balance = 0.0, percent = 0.0)
        assertNull(payg.creditsPercent)
        assertEquals(0.0, payg.creditsLeftUsd ?: -1.0, 0.001)

        val pro = credits(allowance = 60.0, balance = 45.0, percent = 25.0)
        assertEquals(25.0, pro.creditsPercent!!, 0.001)
        assertEquals(45.0, pro.creditsLeftUsd!!, 0.001)
        assertTrue(pro.isCredits)
    }

    @Test
    fun `creditsLeftUsd suma incluido y comprado`() {
        val data = credits(allowance = 100.0, balance = 72.5, percent = 27.5, purchased = 25.0)
        assertEquals(97.5, data.creditsLeftUsd!!, 0.001)
    }

    private fun credits(
        allowance: Double?,
        balance: Double?,
        percent: Double,
        purchased: Double = 0.0,
    ) = UsageData(
        sessionPercent = percent,
        weeklyPercent = percent,
        sessionResetAt = null,
        sessionModels = emptyList(),
        weeklyModels = emptyList(),
        plan = PLAN_CLOUD,
        planKind = PlanKind.CREDITS,
        allowanceUsd = allowance,
        balanceUsd = balance,
        purchasedUsd = purchased,
    )
}
