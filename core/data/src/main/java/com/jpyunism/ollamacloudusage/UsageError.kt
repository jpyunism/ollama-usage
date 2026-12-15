package com.jpyunism.ollamacloudusage

/**
 * Errores tipados del refresco de consumo. Extienden [Exception] para poder
 * viajar en `kotlin.Result.failure`. El repository mapea Throwable →
 * [UsageError]; la UI mapea [UsageError] → String con string resources.
 */
sealed class UsageError(message: String? = null) : Exception(message) {
    /** No hay cookie ni API key configuradas. */
    data object NoAuth : UsageError()

    /** La cookie de sesión expiró o es inválida. */
    data object CookieExpired : UsageError()

    /** La API key es inválida o expiró. */
    data object InvalidApiKey : UsageError()

    /** Error de red u otro fallo inesperado. */
    data class Network(val detail: String) : UsageError(detail)

    /**
     * HTTP 402: créditos agotados o plan que no cubre el modelo. Es un estado
     * de saldo, no una credencial inválida (spec 16 rev2).
     */
    data class CreditsDepleted(val usageUsd: Double? = null) : UsageError()

    /** HTTP 403: cloud deshabilitado en la cuenta o cuenta suspendida. */
    data object CloudDisabled : UsageError()

    /** HTTP 429 con `Retry-After`: no reintentar antes de esos segundos. */
    data class RateLimited(val retryAfterSeconds: Long? = null) : UsageError()

    /**
     * true si el fallo es pasajero y conviene conservar la última lectura buena
     * (cupo de la API, red, saldo agotado) en vez de mandar al usuario al setup.
     */
    fun isTransient(): Boolean = when (this) {
        is RateLimited, is Network, is CreditsDepleted -> true
        NoAuth, CookieExpired, InvalidApiKey, CloudDisabled -> false
    }

    companion object {
        /** Mapea un Throwable del fetch a [UsageError]. */
        fun fromThrowable(e: Throwable): UsageError = when (e) {
            is CookieExpiredException -> CookieExpired
            is InvalidApiKeyException -> InvalidApiKey
            is CreditsDepletedException -> CreditsDepleted()
            is CloudDisabledException -> CloudDisabled
            is RateLimitedException -> RateLimited(e.retryAfterSeconds)
            else -> Network(e.message ?: "")
        }
    }
}
