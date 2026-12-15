package com.jpyunism.ollamacloudusage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Tests del decimado de series para dibujar (auditoría 2026-12, H3): el
 * gráfico dibujaba un punto por snapshot (600) y eso costaba 40 % de frames
 * janky al scrollear.
 */
class DecimateSnapshotsTest {

    private fun series(n: Int): List<UsageSnapshot> =
        (0 until n).map { i -> UsageSnapshot(i * 1000L, i.toDouble(), i.toDouble() / 2) }

    @Test
    fun `serie corta se devuelve intacta sin copiar`() {
        val s = series(50)
        assertSame(s, decimateSnapshots(s, 180))
    }

    @Test
    fun `decima al maximo pedido respetando el primero y el ultimo`() {
        val s = series(600)
        val out = decimateSnapshots(s, 180)

        assertTrue("tamaño ${out.size}", out.size <= 181)
        assertEquals(s.first().timestampMillis, out.first().timestampMillis)
        assertEquals(s.last().timestampMillis, out.last().timestampMillis)
    }

    @Test
    fun `mantiene el orden temporal`() {
        val out = decimateSnapshots(series(600), 100)
        assertEquals(out.map { it.timestampMillis }.sorted(), out.map { it.timestampMillis })
    }

    @Test
    fun `maxPoints invalido devuelve la serie original`() {
        val s = series(600)
        assertSame(s, decimateSnapshots(s, 1))
        assertSame(s, decimateSnapshots(s, 0))
    }

    @Test
    fun `serie vacia no rompe`() {
        assertEquals(emptyList<UsageSnapshot>(), decimateSnapshots(emptyList(), 100))
    }
}
