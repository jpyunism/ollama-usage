package com.jpyunism.ollamacloudusage.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.sp

/**
 * `Paint` de texto cacheado para dibujar con `nativeCanvas`.
 *
 * Crear `android.graphics.Paint` dentro del `DrawScope` asigna uno por etiqueta
 * y por frame (medido: 63 "slow issue draw commands" con 600 snapshots en
 * Estadísticas). Acá se crea una vez por (color, tamaño, alineación, densidad).
 */
@Composable
fun rememberTextPaint(
    color: Color,
    textSizeSp: Float,
    align: android.graphics.Paint.Align = android.graphics.Paint.Align.LEFT,
): android.graphics.Paint {
    val density = LocalDensity.current
    return remember(color, textSizeSp, align, density) {
        android.graphics.Paint().apply {
            this.color = color.toArgb()
            textSize = with(density) { textSizeSp.sp.toPx() }
            textAlign = align
        }
    }
}
