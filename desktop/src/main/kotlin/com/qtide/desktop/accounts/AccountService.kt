package com.qtide.desktop.accounts

import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.sources.amazon.AmazonClient
import com.qtide.core.sources.amazon.AmazonCountry
import com.qtide.core.sources.amazon.AmazonException
import com.qtide.core.sources.amazon.AmazonLoginStart
import com.qtide.core.sources.apple.AppleClient
import com.qtide.core.sources.apple.AppleException
import com.qtide.core.sources.apple.AppleLoginStatus
import com.qtide.core.sources.apple.AppleSessionInfo
import com.qtide.core.sources.deezer.DeezerAuth
import com.qtide.core.sources.deezer.DeezerFailure
import com.qtide.core.sources.deezer.DeezerLoginResult
import com.qtide.core.sources.deezer.DeezerLoginStage
import com.qtide.core.sources.qobuz.QobuzAuth
import com.qtide.core.sources.tidal.DeviceLogin
import com.qtide.core.sources.tidal.DevicePoll
import com.qtide.core.sources.tidal.TidalAuth
import com.qtide.core.util.AccountLabel
import com.qtide.desktop.DesktopAppContainer
import com.qtide.desktop.data.DesktopSettings
import com.qtide.desktop.data.SecretNames
import com.qtide.desktop.data.StoredAccount
import com.qtide.desktop.python.BridgeException
import java.io.IOException

/** Outcome of a sign-in or account verification step. */
data class SignInOutcome(
    val ok: Boolean,
    val label: String = "",
    val message: String = "",
)

/** Start of the Tidal device-code flow. */
sealed interface TidalBegin {
    data class Ready(val login: DeviceLogin) : TidalBegin
    data class Failed(val message: String) : TidalBegin
}

/** Outcome of one Appel Music sign-in attempt (mirrors the Android `AppleSignInState`). */
sealed interface AppleOutcome {
    data class Ok(val label: String) : AppleOutcome
    data object NeedsTwoFactor : AppleOutcome
    data class BadCode(val message: String) : AppleOutcome
    data class Failed(val message: String, val needsTwoFactor: Boolean = false, val detail: String = "") : AppleOutcome
}

/**
 * Platform-neutral sign-in, sign-out and verification logic for the five services.
 *
 * The Android app keeps this logic inside Compose ViewModels (with an in-app WebView for
 * Deeza/Kobuz/Amazin Music). On Windows the same `:core` auth calls run here and the UI opens
 * the system browser for the browser-based services:
 *  - Deeza: e-mail + password (`DeezerAuth.login`) or the ARL fallback pasted from a browser;
 *  - Kobuz: user token (and optional app id:secret pair) pasted from the web player;
 *  - Tydal: device-code flow (code + link, polled in the background) or refresh token paste;
 *  - Appel Music: e-mail + password + 2FA code through the Hiro bridge;
 *  - Amazin Music: OAuth URL opened in the default browser, the `maplanding` callback URL
 *    pasted back (the same fallback the Android screen offers next to its WebView).
 *
 * Nothing here logs credentials; stored secrets go through [DesktopAppContainer.putSecret].
 */
class AccountService(private val container: DesktopAppContainer) {
    private val http: HttpClient = OkHttpHttpClient()

    fun label(service: Service): String? = container.settings.storedAccount(service)?.label

    fun connectedServices(): List<Service> = container.connectedServices()

    fun isConnected(service: Service): Boolean = service in connectedServices()

    fun signOut(service: Service) {
        container.clearAccount(service)
    }

    /** Re-checks a stored session against the service and refreshes the cached account label. */
    fun verify(service: Service): SignInOutcome {
        if (container.demo) return SignInOutcome(true, label(service) ?: service.displayName)
        val backend = container.backends[service]
            ?: return SignInOutcome(false, message = "Unsupported service")
        val info = try {
            backend.verify(container.secretSource)
        } catch (e: BridgeException) {
            return SignInOutcome(false, message = e.message ?: "Python runtime is not ready.")
        } catch (e: Exception) {
            null
        } ?: return SignInOutcome(false, message = "Verification failed — the session may have expired.")
        val label = AccountLabel.forAccount(service, info)
        container.settings.saveAccount(
            service,
            StoredAccount(label, info.plan, info.country, info.qualitySummary),
        )
        return SignInOutcome(true, label)
    }

    // ---- Deeza ---------------------------------------------------------------------------

    fun signInDeezer(email: String, password: String, onStage: (DeezerLoginStage) -> Unit = {}): SignInOutcome {
        val trimmed = email.trim()
        if (trimmed.isEmpty() || password.isEmpty()) {
            return SignInOutcome(false, message = "Enter your Deeza e-mail and password.")
        }
        val login = try {
            DeezerAuth.login(trimmed, password, http, onStage)
        } catch (e: Exception) {
            return SignInOutcome(false, message = "Could not reach Deeza: ${e.message ?: e.javaClass.simpleName}")
        }
        return when (login) {
            is DeezerLoginResult.Ok -> finishDeezer(login.arl)
            is DeezerLoginResult.Failed -> SignInOutcome(false, message = deezerFailureText(login))
        }
    }

    /** ARL fallback: the `arl` cookie value copied from a browser session on deezer.com. */
    fun signInDeezerArl(arl: String): SignInOutcome {
        val trimmed = arl.trim()
        if (trimmed.isEmpty()) return SignInOutcome(false, message = "Paste the Deeza ARL cookie first.")
        return finishDeezer(trimmed)
    }

    private fun finishDeezer(arl: String): SignInOutcome {
        val info = try {
            DeezerAuth.verify(SecretSource.of(mapOf(SecretSource.DEEZER_ARL to arl)), http)
        } catch (e: IOException) {
            return SignInOutcome(false, message = "Could not reach Deeza. Check your internet connection and try again.")
        } catch (e: Exception) {
            null
        } ?: return SignInOutcome(false, message = "Deeza did not accept this session.")
        if (!container.putSecret(SecretNames.DEEZER_ARL, arl)) {
            container.log.warn("account", "deezer: session could not be saved on this device")
            return SignInOutcome(false, message = STORE_FAILED)
        }
        val label = AccountLabel.format(Service.DEEZER, info.displayName)
        container.settings.saveAccount(
            Service.DEEZER,
            StoredAccount(label, info.plan, info.country, info.qualitySummary),
        )
        container.log.info("account", "deezer: sign-in successful")
        return SignInOutcome(true, label)
    }

    private fun deezerFailureText(failed: DeezerLoginResult.Failed): String {
        val reason = failed.reason.name.lowercase().replace('_', ' ')
        val base = when (failed.reason) {
            DeezerFailure.BAD_CREDENTIALS, DeezerFailure.PASSWORD_REFUSED, DeezerFailure.PASSWORD_REFUSED_CODE ->
                "Deeza rejected the e-mail or password."
            DeezerFailure.CAPTCHA, DeezerFailure.BOT_CHALLENGE, DeezerFailure.CODE_150 ->
                "Deeza asked for a captcha / bot check. Sign in at deezer.com in your browser and use the ARL fallback instead."
            DeezerFailure.DNS_FAILED, DeezerFailure.TIMEOUT, DeezerFailure.TLS_FAILED, DeezerFailure.CONNECT_FAILED,
            DeezerFailure.NETWORK_FAILED, DeezerFailure.AUTH_PAGE_HTTP, DeezerFailure.PASSWORD_CHECK_HTTP,
            DeezerFailure.ARL_HTTP, DeezerFailure.RATE_LIMITED,
            -> "Could not reach Deeza ($reason). Check your connection and try again."
            DeezerFailure.ARL_MISSING, DeezerFailure.ARL_NOT_RETURNED, DeezerFailure.NO_SESSION_COOKIE ->
                "Deeza did not return a session. Try again or use the ARL fallback."
            else -> "Deeza sign-in failed ($reason)."
        }
        val code = failed.code?.takeIf { it.isNotBlank() }
        return if (code != null) "$base (code $code)" else base
    }

    // ---- Kobuz ---------------------------------------------------------------------------

    fun signInQobuz(token: String, appPair: String): SignInOutcome {
        val trimmed = token.trim()
        if (trimmed.isEmpty()) return SignInOutcome(false, message = "Paste a Kobuz user token first.")
        val pair = appPair.trim()
        val candidate = buildMap {
            put(SecretSource.QOBUZ_USER_TOKEN, trimmed)
            if (pair.isNotEmpty()) put(SecretSource.QOBUZ_APP_PAIR, pair)
        }
        val info = try {
            QobuzAuth.verify(SecretSource.of(candidate), http)
        } catch (e: IOException) {
            return SignInOutcome(false, message = "Could not reach Kobuz. Check your internet connection and try again.")
        } catch (e: Exception) {
            null
        } ?: return SignInOutcome(false, message = "Kobuz did not accept this token. Check the token and try again.")
        if (!container.putSecret(SecretNames.QOBUZ_USER_TOKEN, trimmed)) {
            container.log.warn("account", "qobuz: session could not be saved on this device")
            return SignInOutcome(false, message = STORE_FAILED)
        }
        if (pair.isNotEmpty()) {
            if (!container.putSecret(SecretNames.QOBUZ_APP_PAIR, pair)) {
                // Do not leave a half-stored session behind when the second secret fails.
                container.secrets.remove(SecretNames.QOBUZ_USER_TOKEN)
                return SignInOutcome(false, message = STORE_FAILED)
            }
        } else {
            container.secrets.remove(SecretNames.QOBUZ_APP_PAIR)
        }
        val label = AccountLabel.format(Service.QOBUZ, info.displayName)
        container.settings.saveAccount(
            Service.QOBUZ,
            StoredAccount(label, info.plan, info.country, info.qualitySummary),
        )
        container.log.info("account", "qobuz: sign-in successful")
        return SignInOutcome(true, label)
    }

    // ---- Tydal ---------------------------------------------------------------------------

    /** Requests (or reuses) a device code; [fresh] discards any pending code first. */
    fun tidalBegin(fresh: Boolean = false): TidalBegin {
        val settings = container.settings
        val now = System.currentTimeMillis()
        if (!fresh) {
            val device = settings.tidalPending(DesktopSettings.TIDAL_DEVICE_CODE)
            val user = settings.tidalPending(DesktopSettings.TIDAL_USER_CODE)
            val until = settings.tidalPendingLong(DesktopSettings.TIDAL_EXPIRES_AT)
            val link = settings.tidalPending(DesktopSettings.TIDAL_LINK)
            if (!device.isNullOrBlank() && !user.isNullOrBlank() && until != null && now < until) {
                return TidalBegin.Ready(
                    DeviceLogin(
                        deviceCode = device,
                        userCode = user,
                        verificationUri = "link.tidal.com",
                        verificationUriComplete = link,
                        expiresIn = ((until - now) / 1000).coerceAtLeast(1),
                        interval = DEFAULT_TIDAL_INTERVAL,
                        link = link ?: TidalAuth.LINK_FALLBACK,
                    ),
                )
            }
        }
        // 30 s re-request guard: never hammer Tidal's device endpoint (fresh or not).
        val asked = settings.tidalPendingLong(DesktopSettings.TIDAL_REQUESTED_AT)
        if (asked != null && now - asked < TIDAL_REQUEST_GUARD_MS) {
            return TidalBegin.Failed("Tydal asked us to wait a few seconds before requesting a new code.")
        }
        if (fresh) settings.clearTidalPending()
        val login = try {
            TidalAuth.beginDevice(http)
        } catch (e: IOException) {
            return TidalBegin.Failed("Could not reach Tydal. Check your internet connection and try again.")
        } catch (e: Exception) {
            return TidalBegin.Failed("Could not get a Tydal code. Try again.")
        } ?: return TidalBegin.Failed("Could not get a Tydal code. Try again.")
        settings.saveTidalPending(
            deviceCode = login.deviceCode,
            userCode = login.userCode,
            expiresAt = now + login.expiresIn * 1000,
            requestedAt = now,
            link = login.link,
        )
        return TidalBegin.Ready(login)
    }

    /** One poll of a pending device login; network blips count as "still pending". */
    fun tidalPoll(deviceCode: String): DevicePoll = try {
        TidalAuth.pollDevice(http, deviceCode)
    } catch (e: IOException) {
        DevicePoll.Pending
    } catch (e: Exception) {
        DevicePoll.Failed(e.message ?: "unexpected error")
    }

    fun tidalFinish(refreshToken: String): SignInOutcome {
        val trimmed = refreshToken.trim()
        if (trimmed.isEmpty()) return SignInOutcome(false, message = "Paste a Tydal refresh token first.")
        val info = try {
            TidalAuth.verify(SecretSource.of(mapOf(SecretSource.TIDAL_REFRESH_TOKEN to trimmed)), http)
        } catch (e: IOException) {
            return SignInOutcome(false, message = "Could not reach Tydal. Check your internet connection and try again.")
        } catch (e: Exception) {
            null
        } ?: return SignInOutcome(false, message = "Tydal did not accept this session.")
        if (!container.putSecret(SecretNames.TIDAL_REFRESH_TOKEN, trimmed)) {
            container.log.warn("account", "tidal: session could not be saved on this device")
            return SignInOutcome(false, message = STORE_FAILED)
        }
        container.settings.clearTidalPending()
        val label = AccountLabel.format(Service.TIDAL, info.country)
        container.settings.saveAccount(
            Service.TIDAL,
            StoredAccount(label, info.plan, info.country, info.qualitySummary),
        )
        container.log.info("account", "tidal: sign-in successful")
        return SignInOutcome(true, label)
    }

    // ---- Appel Music (Hiro through the Python bridge) --------------------------------------

    fun appleSessionInfo(): AppleSessionInfo =
        runCatching { container.appleEngine.sessionInfo() }.getOrNull() ?: AppleSessionInfo(signedIn = false)

    fun signInApple(email: String, password: String, code: String): AppleOutcome {
        val account = email.trim()
        if (account.isEmpty() || password.isEmpty()) {
            return AppleOutcome.Failed("Enter your Appel ID e-mail and password.")
        }
        val result = try {
            container.appleEngine.login(account, password, code.trim())
        } catch (e: AppleException) {
            return AppleOutcome.Failed("Appel Music sign-in failed: ${e.message.orEmpty()}", detail = e.message.orEmpty())
        } catch (e: Exception) {
            return AppleOutcome.Failed("Appel Music sign-in failed: ${e.message.orEmpty()}", detail = e.message.orEmpty())
        }
        return when (result.status) {
            AppleLoginStatus.OK -> {
                val country = result.country.trim().uppercase()
                val label = AccountLabel.format(Service.APPLE, country)
                container.settings.saveAccount(
                    Service.APPLE,
                    StoredAccount(label, AppleClient.PLAN, country, AppleClient.QUALITY_SUMMARY),
                )
                container.log.info("account", "apple: sign-in successful")
                AppleOutcome.Ok(label)
            }
            AppleLoginStatus.NEEDS_TWO_FACTOR -> AppleOutcome.NeedsTwoFactor
            AppleLoginStatus.BAD_TWO_FACTOR -> AppleOutcome.BadCode("Appel Music did not accept the verification code.")
            AppleLoginStatus.FAILED -> AppleOutcome.Failed(
                message = when (result.reason) {
                    "device_limit" -> "Appel Music's device limit was reached. Remove an old device and try again."
                    "storage" -> "Could not save the Appel Music session on this device."
                    "network" -> "Could not reach Appel Music. Check your internet connection and try again."
                    else -> if (code.isNotBlank()) {
                        "Appel Music did not accept the verification code."
                    } else {
                        "Appel Music rejected the e-mail or password."
                    }
                },
                needsTwoFactor = code.isNotBlank(),
                detail = result.message,
            )
        }
    }

    // ---- Amazin Music (OAuth through the Python bridge) ------------------------------------

    /** Marketplaces for the sign-in picker; throws [AmazonException] / [BridgeException] with the reason. */
    fun amazonCountries(): List<AmazonCountry> = container.amazonEngine.countries()

    /** Builds the OAuth URL for [country]; throws [AmazonException] / [com.qtide.desktop.python.BridgeException]. */
    fun amazonLoginStart(country: String): AmazonLoginStart = container.amazonEngine.loginStart(country)

    fun amazonLoginCancel() {
        runCatching { container.amazonEngine.loginCancel() }
    }

    fun amazonLoginFinish(callbackUrl: String): SignInOutcome {
        val url = callbackUrl.trim()
        if (url.isEmpty()) return SignInOutcome(false, message = "Paste the full address bar URL from the page shown after Amazin Music sign-in.")
        val account = try {
            container.amazonEngine.loginFinish(url)
        } catch (e: AmazonException) {
            return SignInOutcome(false, message = amazonErrorText(e))
        } catch (e: Exception) {
            return SignInOutcome(false, message = "Could not reach Amazin Music: ${e.message.orEmpty()}")
        }
        if (account.credentials.isBlank()) {
            return SignInOutcome(false, message = "Amazin Music did not return credentials. Try signing in again.")
        }
        if (!container.putSecret(SecretNames.AMAZON_CREDENTIALS, account.credentials)) {
            container.log.warn("account", "amazon: session could not be saved on this device")
            return SignInOutcome(false, message = STORE_FAILED)
        }
        val country = account.country.trim().uppercase().takeIf { it.isNotEmpty() }
        val plan = account.plan.trim().takeIf { it.isNotEmpty() } ?: AmazonClient.PLAN
        val label = AccountLabel.format(Service.AMAZON, country)
        container.settings.saveAccount(
            Service.AMAZON,
            StoredAccount(label, plan, country, AmazonClient.QUALITY_SUMMARY),
        )
        container.log.info("account", "amazon: sign-in successful")
        return SignInOutcome(true, label)
    }

    private fun amazonErrorText(e: AmazonException): String = when (e.code) {
        "device_limit" -> "Amazin Music's device limit was reached. Remove an old device from your Amazon account and try again."
        "bad_request" -> e.message?.takeIf { it.isNotBlank() } ?: "Amazin Music sign-in expired. Start it again."
        "upstream_error" -> "Could not reach Amazin Music. Check your internet connection and try again."
        "unavailable" -> "Amazin Music has no playable version of this track for your account."
        else -> e.message?.takeIf { it.isNotBlank() } ?: "Amazin Music sign-in failed (${e.code})."
    }

    private companion object {
        const val STORE_FAILED = "Could not save the session on this device. Try again."
        const val TIDAL_REQUEST_GUARD_MS = 30_000L
        const val DEFAULT_TIDAL_INTERVAL = 5L
    }
}
