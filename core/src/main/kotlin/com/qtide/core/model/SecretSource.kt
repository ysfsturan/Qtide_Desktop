package com.qtide.core.model

/**
 * Live access to the stored credentials a backend needs (ARL, user token, app pair,
 * refresh token). Reads happen on every call so signing in or out in the app takes
 * effect immediately without recreating the clients.
 */
fun interface SecretSource {
    fun get(name: String): String?

    companion object {
        const val DEEZER_ARL = "deezer.arl"
        const val QOBUZ_USER_TOKEN = "qobuz.userToken"
        const val QOBUZ_APP_PAIR = "qobuz.appPair"
        const val TIDAL_REFRESH_TOKEN = "tidal.refreshToken"

        /** Amazon Music mobile-API credentials JSON blob (OAuth refresh token, device serial, region, tier). */
        const val AMAZON_CREDENTIALS = "amazon.credentials"

        /** No credentials stored (signed out / tests). */
        val EMPTY: SecretSource = SecretSource { null }

        /** Fixed in-memory source; used by sign-in verification and tests. */
        fun of(values: Map<String, String>): SecretSource = SecretSource { values[it] }
    }
}
