package com.jpyunism.ollamacloudusage.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/**
 * "Ahora" (epoch millis) que se refresca una vez por minuto.
 *
 * Leer `System.currentTimeMillis()` directamente en composición hacía dos
 * cosas malas a la vez: el valor cambiaba en cada recomposición (rompía
 * cualquier `remember` que dependiera de él) y los countdowns se quedaban
 * congelados hasta que otra cosa recomponía la pantalla.
 *
 * Con este helper la pantalla se recomputa como máximo una vez por minuto y
 * los textos de "resetea en …" siguen vivos.
 */
@Composable
fun rememberNow(refreshMillis: Long = MINUTE_MILLIS): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(refreshMillis) {
        while (true) {
            // Alinear al próximo múltiplo del intervalo evita que el tick se
            // desplace respecto al reloj de la pantalla.
            val current = System.currentTimeMillis()
            val untilNext = refreshMillis - (current % refreshMillis)
            delay(if (untilNext <= 0) refreshMillis else untilNext)
            now = System.currentTimeMillis()
        }
    }
    return now
}

const val MINUTE_MILLIS = 60_000L
