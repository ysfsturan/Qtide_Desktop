package com.qtide.core.sources.deezer

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.QualitySummary
import com.qtide.core.model.SecretSource
import com.qtide.core.net.HttpClient
import com.qtide.core.net.HttpResult
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.util.Hash
import com.qtide.core.util.UrlCodec
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Random
import javax.net.ssl.SSLException

/**
 * Deezer sign-in and gateway plumbing ported from the legacy Deezer module.
 *
 * App constants below are the public web-login pair every connect.deezer.com browser
 * sign-in posts (never account data) and are documented as such in plan 06. The user's
 * ARL, e-mail, password and password MD5 are never logged or placed in error messages.
 */
object DeezerAuth {
    // Desktop user agent copy from the legacy module; kept out of docs/logs.
    internal const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36"

    const val APP_ID = "447462"
    const val APP_SALT = "a83bf7f38ad2f137e444727cfc3775cf"
    private const val AUTH_URL = "https://connect.deezer.com/oauth/auth.php"
    private const val USER_AUTH_URL = "https://connect.deezer.com/oauth/user_auth.php"
    private const val GW_LIGHT = "https://www.deezer.com/ajax/gw-light.php"
    private const val MEDIA_URL = "https://media.deezer.com/v1/get_url"
    private const val SEARCH_URL = "https://api.deezer.com/search"

    private val ARL_SHAPE = Regex("[0-9a-f]{150,220}", RegexOption.IGNORE_CASE)
    private val WHITESPACE = Regex("\\s+")
    private const val ACCEPT_LANGUAGE = "tr-TR,tr;q=0.9,en;q=0.8"
    private const val ACCEPT_HTML = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
    private const val MAX_REDIRECTS = 3

    private sealed interface Fetched {
        data class Ok(val response: HttpResult) : Fetched
        data class Failed(val result: DeezerLoginResult.Failed) : Fetched
    }

    /**
     * Email + password → account ARL via connect.deezer.com's own three calls.
     *
     * Every refusal and IO failure comes back as a staged [DeezerLoginResult.Failed] with a
     * structured reason (never the password, hash, token, sid, ARL, URL or raw body).
     * [onStage] is called as the flow enters each of the three calls.
     */
    fun login(
        email: String,
        password: String,
        http: HttpClient = OkHttpHttpClient(),
        onStage: (DeezerLoginStage) -> Unit = {},
    ): DeezerLoginResult {
        val jar = DeezerCookieJar()

        // Stage 1: auth.php — sets sid + bot-protection cookies (may redirect).
        onStage(DeezerLoginStage.AUTH_PAGE)
        val auth = when (
            val fetched = fetchFollowing(http, jar, AUTH_URL, DeezerLoginStage.AUTH_PAGE) {
                buildMap {
                    put("User-Agent", USER_AGENT)
                    put("Accept", ACCEPT_HTML)
                    put("Accept-Language", ACCEPT_LANGUAGE)
                    if (jar.header().isNotEmpty()) put("Cookie", jar.header())
                }
            }
        ) {
            is Fetched.Failed -> return fetched.result
            is Fetched.Ok -> fetched.response
        }
        if (auth.status == 429) return rateLimited(DeezerLoginStage.AUTH_PAGE)
        if (auth.status !in 200..299) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.AUTH_PAGE_HTTP,
                stage = DeezerLoginStage.AUTH_PAGE,
                code = auth.status.toString(),
                retryable = auth.status >= 500,
                webFallbackSuggested = auth.status >= 500,
            )
        }
        if (looksLikeChallenge(auth.bodyText())) return challenge(DeezerLoginStage.AUTH_PAGE)
        if (jar.sid() == null) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.NO_SESSION_COOKIE,
                stage = DeezerLoginStage.AUTH_PAGE,
                retryable = true,
                webFallbackSuggested = true,
            )
        }

        // Stage 2: user_auth.php — checks the e-mail + password hash.
        onStage(DeezerLoginStage.PASSWORD_CHECK)
        val passwordMd5 = Hash.md5Hex(password)
        val hash = Hash.md5Hex(APP_ID + email + passwordMd5 + APP_SALT)
        val query = "app_id=$APP_ID&login=${UrlCodec.percentEncode(email)}" +
            "&password=$passwordMd5&hash=$hash"
        val passwordResponse = when (
            val fetched = fetchFollowing(
                http, jar, "$USER_AUTH_URL?$query", DeezerLoginStage.PASSWORD_CHECK,
            ) {
                buildMap {
                    put("User-Agent", USER_AGENT)
                    put("Accept", "*/*")
                    put("Accept-Language", ACCEPT_LANGUAGE)
                    if (jar.header().isNotEmpty()) put("Cookie", jar.header())
                }
            }
        ) {
            is Fetched.Failed -> return fetched.result
            is Fetched.Ok -> fetched.response
        }
        val responseStage = DeezerLoginStage.PASSWORD_CHECK
        if (passwordResponse.status == 429) return rateLimited(responseStage)
        if (passwordResponse.status == 400 || passwordResponse.status == 401 || passwordResponse.status == 403) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.BAD_CREDENTIALS,
                stage = responseStage,
                code = passwordResponse.status.toString(),
            )
        }
        if (passwordResponse.status !in 200..299) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.PASSWORD_CHECK_HTTP,
                stage = responseStage,
                code = passwordResponse.status.toString(),
                retryable = passwordResponse.status >= 500,
            )
        }
        val passwordBody = passwordResponse.bodyText()
        val answer = parseJsonObject(passwordBody)
        if (answer == null) {
            return if (looksLikeChallenge(passwordBody)) {
                challenge(responseStage)
            } else {
                DeezerLoginResult.Failed(
                    reason = DeezerFailure.PASSWORD_RESPONSE_UNREADABLE,
                    stage = responseStage,
                    code = passwordResponse.status.toString(),
                    retryable = true,
                    webFallbackSuggested = true,
                )
            }
        }
        val token = answer.text("access_token")?.trim()?.takeIf { it.isNotEmpty() }
        if (token == null) return passwordRefusal(answer)

        // Stage 3: gw-light.php user.getArl — Bearer token + all cookies from stages 1-2.
        onStage(DeezerLoginStage.ARL_FETCH)
        val cid = 100000 + Random().nextInt(900000)
        val arlUrl = "$GW_LIGHT?api_version=1.0&api_token=null&input=3&method=user.getArl&cid=$cid"
        val arlResponse = when (
            val fetched = fetchFollowing(http, jar, arlUrl, DeezerLoginStage.ARL_FETCH) {
                buildMap {
                    put("User-Agent", USER_AGENT)
                    put("Accept", "*/*")
                    put("Accept-Language", ACCEPT_LANGUAGE)
                    put("Authorization", "Bearer $token")
                    put("Cookie", jar.header())
                    put("Origin", "https://connect.deezer.com")
                    put("Referer", "https://connect.deezer.com/")
                }
            }
        ) {
            is Fetched.Failed -> return fetched.result
            is Fetched.Ok -> fetched.response
        }
        val arlStage = DeezerLoginStage.ARL_FETCH
        if (arlResponse.status == 429) return rateLimited(arlStage)
        if (arlResponse.status !in 200..299) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.ARL_HTTP,
                stage = arlStage,
                code = arlResponse.status.toString(),
                retryable = arlResponse.status >= 500,
                webFallbackSuggested = true,
            )
        }
        val arlBody = arlResponse.bodyText()
        val arlAnswer = parseJsonObject(arlBody)
        if (arlAnswer == null) {
            return if (looksLikeChallenge(arlBody)) {
                challenge(arlStage)
            } else {
                DeezerLoginResult.Failed(
                    reason = DeezerFailure.ARL_NOT_RETURNED,
                    stage = arlStage,
                    webFallbackSuggested = true,
                )
            }
        }
        val errorElement = arlAnswer["error"]
        val hasError = errorElement != null && errorElement !is JsonNull &&
            errorElement.toString() !in setOf("{}", "[]", "\"\"")
        if (hasError) {
            val error = arlAnswer.obj("error")
            val errorCode = cleanCode(error.text("code"))
            val errorMessage = error.text("message")?.trim().orEmpty()
            if (errorMessage.contains("captcha", true) || errorMessage.contains("verif", true)) {
                return challenge(arlStage)
            }
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.ARL_NOT_RETURNED,
                stage = arlStage,
                code = errorCode,
                webFallbackSuggested = true,
            )
        }
        val arl = arlAnswer.text("results")?.trim().orEmpty()
        if (arl.isEmpty() || !ARL_SHAPE.matches(arl)) {
            return DeezerLoginResult.Failed(
                reason = DeezerFailure.ARL_MISSING,
                stage = arlStage,
                webFallbackSuggested = true,
            )
        }
        return DeezerLoginResult.Ok(arl)
    }

    private fun passwordRefusal(answer: JsonObject): DeezerLoginResult.Failed {
        val error = answer.obj("error")
        val said = error.text("message")?.trim().orEmpty()
        val code = cleanCode(error.text("code"))
        val stage = DeezerLoginStage.PASSWORD_CHECK
        return when {
            code == "160" || said.contains("authenticate user failed", ignoreCase = true) ->
                DeezerLoginResult.Failed(
                    reason = DeezerFailure.BAD_CREDENTIALS,
                    stage = stage,
                    code = code ?: "160",
                )
            code == "150" || said.contains("wrong hash", ignoreCase = true) ->
                DeezerLoginResult.Failed(
                    reason = DeezerFailure.CODE_150,
                    stage = stage,
                    code = "150",
                    webFallbackSuggested = true,
                )
            said.contains("captcha", ignoreCase = true) || said.contains("verif", ignoreCase = true) ->
                DeezerLoginResult.Failed(
                    reason = DeezerFailure.CAPTCHA,
                    stage = stage,
                    code = code,
                    captcha = true,
                    webFallbackSuggested = true,
                )
            code != null -> DeezerLoginResult.Failed(
                reason = DeezerFailure.PASSWORD_REFUSED_CODE,
                stage = stage,
                code = code,
                webFallbackSuggested = code == "150",
            )
            else -> DeezerLoginResult.Failed(
                reason = DeezerFailure.PASSWORD_REFUSED,
                stage = stage,
            )
        }
    }

    /**
     * GET with manual redirect handling: at most [MAX_REDIRECTS] hops, HTTPS and only
     * `deezer.com` / `*.deezer.com`, cookies collected at every hop, `Authorization`
     * stripped whenever the host changes. IO failures are mapped to safe staged failures.
     */
    private fun fetchFollowing(
        http: HttpClient,
        jar: DeezerCookieJar,
        startUrl: String,
        stage: DeezerLoginStage,
        headersFor: (String) -> Map<String, String>,
    ): Fetched {
        val originHost = hostOf(startUrl)
        var current = startUrl
        var hops = 0
        while (true) {
            val headers = headersFor(current).let { original ->
                if (hostOf(current) != originHost) {
                    original.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                } else {
                    original
                }
            }
            val response = try {
                http.get(current, headers, HttpClient.DEFAULT_MAX_BYTES, followRedirects = false)
            } catch (e: IOException) {
                return Fetched.Failed(failureFor(e, stage))
            }
            jar.absorb(listOfNotNull(response.header("set-cookie")))
            val status = response.status
            if (status !in 300..399) return Fetched.Ok(response)
            val location = response.header("location")?.trim().orEmpty()
            if (location.isEmpty()) {
                return Fetched.Failed(
                    DeezerLoginResult.Failed(
                        reason = DeezerFailure.REDIRECT_UNEXPECTED,
                        stage = stage,
                        code = status.toString(),
                        webFallbackSuggested = true,
                    ),
                )
            }
            if (hops >= MAX_REDIRECTS) {
                return Fetched.Failed(
                    DeezerLoginResult.Failed(
                        reason = DeezerFailure.TOO_MANY_REDIRECTS,
                        stage = stage,
                        code = status.toString(),
                        retryable = true,
                        webFallbackSuggested = true,
                    ),
                )
            }
            val target = resolveUrl(current, location)
            if (target == null || !isAllowedDeezerUrl(target)) {
                return Fetched.Failed(
                    DeezerLoginResult.Failed(
                        reason = DeezerFailure.UNSAFE_REDIRECT,
                        stage = stage,
                        code = status.toString(),
                        webFallbackSuggested = true,
                    ),
                )
            }
            current = target
            hops++
        }
    }

    private fun isAllowedDeezerUrl(url: String): Boolean {
        if (!url.startsWith("https://", ignoreCase = true)) return false
        val host = hostOf(url)
        return host.isNotEmpty() && (host == "deezer.com" || host.endsWith(".deezer.com"))
    }

    private fun failureFor(e: IOException, stage: DeezerLoginStage): DeezerLoginResult.Failed {
        val exceptionName = e.javaClass.simpleName.ifBlank {
            e.javaClass.name.substringAfterLast('.')
        }

        return when (e) {
            is UnknownHostException -> DeezerLoginResult.Failed(
                reason = DeezerFailure.DNS_FAILED,
                stage = stage,
                retryable = true,
                webFallbackSuggested = true,
                exception = exceptionName,
            )
            is SocketTimeoutException -> DeezerLoginResult.Failed(
                reason = DeezerFailure.TIMEOUT,
                stage = stage,
                retryable = true,
                webFallbackSuggested = true,
                exception = exceptionName,
            )
            is SSLException -> DeezerLoginResult.Failed(
                reason = DeezerFailure.TLS_FAILED,
                stage = stage,
                retryable = true,
                exception = exceptionName,
            )
            is ConnectException -> DeezerLoginResult.Failed(
                reason = DeezerFailure.CONNECT_FAILED,
                stage = stage,
                retryable = true,
                webFallbackSuggested = true,
                exception = exceptionName,
            )
            else -> DeezerLoginResult.Failed(
                reason = DeezerFailure.NETWORK_FAILED,
                stage = stage,
                retryable = true,
                webFallbackSuggested = true,
                exception = exceptionName,
            )
        }
    }

    private fun rateLimited(stage: DeezerLoginStage): DeezerLoginResult.Failed =
        DeezerLoginResult.Failed(
            reason = DeezerFailure.RATE_LIMITED,
            stage = stage,
            code = "429",
            retryable = true,
            webFallbackSuggested = true,
        )

    private fun challenge(stage: DeezerLoginStage): DeezerLoginResult.Failed =
        DeezerLoginResult.Failed(
            reason = DeezerFailure.BOT_CHALLENGE,
            stage = stage,
            captcha = true,
            webFallbackSuggested = true,
        )

    private fun looksLikeChallenge(body: String): Boolean {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return false
        if (trimmed.startsWith("<")) return true
        val lower = trimmed.lowercase()
        return lower.contains("captcha") || lower.contains("challenge") ||
            lower.contains("akamai") || lower.contains("just a moment") ||
            lower.contains("access denied")
    }

    private fun cleanCode(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= 16 }?.removeSuffix(".0")


    private fun hostOf(url: String): String =
        runCatching { URI(url).host?.lowercase().orEmpty() }.getOrDefault("")

    private fun resolveUrl(base: String, location: String): String? {
        val resolved = runCatching { URI(base).resolve(location) }.getOrNull() ?: return null
        if (!resolved.scheme.equals("https", ignoreCase = true)) return null
        if (resolved.host.isNullOrBlank()) return null
        return resolved.toString()
    }

    /** Validates the stored ARL and returns the non-secret account identity. */
    fun verify(secret: SecretSource, http: HttpClient = OkHttpHttpClient()): AccountInfo? {
        val arl = secret.get(SecretSource.DEEZER_ARL)?.trim().orEmpty()
        if (arl.isEmpty()) return null
        val session = when (val opened = open(arl, http)) {
            is DeezerOpen.Ok -> opened.session
            is DeezerOpen.Failed -> return null
        }
        val who = session.who.trim().takeIf { it.isNotEmpty() }
        val quality = when {
            session.canLossless -> QualitySummary.LOSSLESS
            session.canStream -> QualitySummary.MP3
            else -> null
        }
        return AccountInfo(
            displayName = who,
            plan = session.plan,
            country = session.country,
            qualitySummary = quality,
        )
    }

    /**
     * Opens an ARL with `deezer.getUserData`. A rejected ARL comes back as Deezer's
     * anonymous user (id 0) or HTTP 401/403; both are flagged [DeezerOpen.Failed.signedOut].
     */
    internal fun open(arl: String, http: HttpClient): DeezerOpen {
        val trimmed = arl.trim()
        if (trimmed.isEmpty()) {
            return DeezerOpen.Failed("No Deeza session.", signedOut = true)
        }
        val answer = gateway(http, trimmed, null, "deezer.getUserData", null, null)
        if (answer.status == 401 || answer.status == 403) {
            return DeezerOpen.Failed("Deeza session rejected (HTTP ${answer.status}).", "HTTP ${answer.status}", signedOut = true)
        }
        if (!answer.httpOk) {
            val refusal = answer.errors.ifBlank { "HTTP ${answer.status}" }
            return DeezerOpen.Failed("Could not reach Deeza ($refusal).", refusal)
        }
        val user = answer.result
            ?: return DeezerOpen.Failed(
                "Deeza session rejected${if (answer.errors.isNotBlank()) ": ${answer.errors}" else ""}.",
                answer.errors,
            )
        val validTokenRequired = user.text("VALID_TOKEN_REQUIRED").orEmpty()
        val token = user.text("checkForm")?.takeIf { it.isNotBlank() }
            ?: return DeezerOpen.Failed(
                "Deeza session could not be verified${if (validTokenRequired.isNotBlank()) ": $validTokenRequired" else ""}.",
                validTokenRequired,
            )
        val sid = user.text("SESSION_ID").orEmpty()
        val profile = user.obj("USER")
        val who = profile.text("BLOG_NAME")?.takeIf { it.isNotBlank() }
            ?: listOfNotNull(profile.text("FIRSTNAME"), profile.text("LASTNAME"))
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .takeIf { it.isNotBlank() }
            ?: ""
        val userId = profile.long("USER_ID") ?: 0L
        if (userId == 0L) {
            val offer = user.text("OFFER_NAME") ?: "no plan"
            return DeezerOpen.Failed(
                "Deeza sees this session as a guest ($offer). The ARL may be stale or the network looks anonymous.",
                "guest user 0",
                signedOut = true,
            )
        }
        val options = profile.obj("OPTIONS")
        val made = DeezerSession(
            apiToken = token,
            plan = user.text("OFFER_NAME").orEmpty().replace("Deezer ", "").ifBlank { "Deezer" },
            licenseToken = options.text("license_token").orEmpty(),
            canLossless = options.bool("web_lossless") || options.bool("mobile_lossless"),
            canStream = options.bool("web_streaming") || options.bool("mobile_streaming") ||
                options.bool("web_hq") || options.bool("mobile_hq"),
            country = user.text("COUNTRY")?.takeIf { it.isNotBlank() } ?: "US",
            who = who,
            sid = sid,
        )
        return DeezerOpen.Ok(made)
    }

    /**
     * One `gw-light.php` POST. [sid] is the session cookie from `getUserData` (null while
     * opening); [token] is the CSRF `api_token` (null → literal `null` while opening).
     */
    internal fun gateway(
        http: HttpClient,
        arl: String,
        sid: String?,
        method: String,
        args: JsonObject?,
        token: String?,
    ): GatewayAnswer {
        val url = "$GW_LIGHT?api_version=1.0&api_token=${UrlCodec.percentEncode(token ?: "null")}" +
            "&input=3&method=$method"
        val cookie = buildString {
            append("arl=").append(arl)
            if (!sid.isNullOrBlank()) append("; sid=").append(sid)
        }
        val body = (args ?: buildJsonObject { }).toString().toByteArray(Charsets.UTF_8)
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "Cookie" to cookie,
            "Origin" to "https://www.deezer.com",
            "Referer" to "https://www.deezer.com/",
        )
        val response = http.post(url, headers, body)
        if (response.status !in 200..299) {
            return GatewayAnswer(response.status, null, "")
        }
        val json = parseJsonObject(response.bodyText())
            ?: return GatewayAnswer(response.status, null, "")
        val errors = errorText(json)
        if (errors.isNotEmpty()) {
            return GatewayAnswer(response.status, null, errors)
        }
        return GatewayAnswer(response.status, json["results"] as? JsonObject, "")
    }

    private fun errorText(body: JsonObject): String {
        val error = body["error"] ?: return ""
        val values: List<String> = when (error) {
            is JsonObject -> error.values.map { valueText(it) }.filter { it.isNotBlank() }
            is kotlinx.serialization.json.JsonArray -> error.map { valueText(it) }.filter { it.isNotBlank() }
            else -> emptyList()
        }
        return values.joinToString("; ")
    }

    private fun valueText(element: kotlinx.serialization.json.JsonElement): String = when (element) {
        is JsonPrimitive -> if (element.isString) element.content else element.toString()
        else -> element.toString()
    }

    /** Search on Deezer's public catalog API (the session is checked by the caller). */
    internal fun search(http: HttpClient, query: String, limit: Int): JsonObject? {
        val url = "$SEARCH_URL?q=${UrlCodec.percentEncode(query)}&limit=$limit"
        val response = http.get(url, mapOf("User-Agent" to USER_AGENT))
        if (response.status !in 200..299) return null
        return parseJsonObject(response.bodyText())
    }

    /** Requests a full-file URL for one format; BF_CBC_STRIPE is mandatory (no plain streams). */
    internal fun licence(
        http: HttpClient,
        licenseToken: String,
        trackToken: String,
        format: String,
    ): DeezerLicence {
        val body = buildJsonObject {
            put("license_token", licenseToken)
            put(
                "media",
                buildJsonArray {
                    add(buildJsonObject {
                        put("type", "FULL")
                        put(
                            "formats",
                            buildJsonArray {
                                add(buildJsonObject {
                                    put("cipher", "BF_CBC_STRIPE")
                                    put("format", format)
                                })
                            },
                        )
                    })
                },
            )
            put("track_tokens", buildJsonArray { add(JsonPrimitive(trackToken)) })
        }
        val headers = mapOf(
            "Content-Type" to "application/json",
            "User-Agent" to USER_AGENT,
            "Origin" to "https://www.deezer.com",
            "Referer" to "https://www.deezer.com/",
        )
        val response = http.post(MEDIA_URL, headers, body.toString().toByteArray(Charsets.UTF_8))
        if (response.status !in 200..299) {
            return DeezerLicence.Failed("media api HTTP ${response.status}")
        }
        val json = parseJsonObject(response.bodyText()) ?: return DeezerLicence.Refused("refused")
        val errorText = json.array("errors")?.firstOrNull()?.let { error ->
            val o = error as? JsonObject ?: return@let null
            listOfNotNull(o.text("message"), o.text("code"))
                .filter { it.isNotBlank() }
                .joinToString(" ")
                .ifBlank { null }
        }
        val data = json.array("data")?.firstOrNull() as? JsonObject
        val mediaList = data?.array("media")?.mapNotNull { it as? JsonObject }.orEmpty()
        var url: String? = null
        var granted: String? = null
        for (media in mediaList) {
            for (source in media.array("sources")?.mapNotNull { it as? JsonObject }.orEmpty()) {
                val candidate = source.text("url")?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                url = candidate
                granted = source.text("format")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: media.text("format")?.trim()?.takeIf { it.isNotEmpty() }
                break
            }
            if (url != null) break
        }
        if (url != null) return DeezerLicence.Ok(url, granted)
        return DeezerLicence.Refused(errorText ?: "refused")
    }

    private fun compact(text: String): String =
        text.split(WHITESPACE).filter { it.isNotEmpty() }.joinToString(" ").take(160)
}
