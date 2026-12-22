package com.qtide.core.sources.qobuz

import com.qtide.core.model.AccountInfo
import com.qtide.core.model.Quality
import com.qtide.core.model.ResolvedStream
import com.qtide.core.model.SecretSource
import com.qtide.core.model.Service
import com.qtide.core.model.ServiceBackend
import com.qtide.core.model.ServiceException
import com.qtide.core.model.StreamMeta
import com.qtide.core.model.TrackCandidate
import com.qtide.core.net.HttpClient
import com.qtide.core.net.OkHttpHttpClient
import com.qtide.core.search.ExplicitEditions
import com.qtide.core.util.Hash
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import java.util.Locale
import kotlin.math.roundToInt

/** The MD5 request signature Qobuz's web player uses for `track/getFileUrl`. */
object QobuzSign {
    fun message(format: Int, trackId: String, ts: Long): String =
        "trackgetFileUrlformat_id${format}intentstreamtrack_id$trackId$ts"

    fun signature(secret: String, format: Int, trackId: String, ts: Long): String =
        Hash.md5Hex(message(format, trackId, ts) + secret)
}

/**
 * Qobuz backend: account token + fixed (or overridden) app pair, track search and a
 * signed progressive FLAC URL. Every request walks the full best-first ladder
 * [HIRES_LADDER] (`27` → `7` → `6`) and starts with 192 kHz Hi-Res, so the highest
 * quality Qobuz grants for the track and the account is played; the requested tier is
 * only a floor, never a cap. The label reflects the granted `bit_depth`/`sampling_rate`.
 */
class QobuzClient(
    private val secrets: SecretSource,
    private val http: HttpClient = OkHttpHttpClient(),
    private val clock: () -> Long = System::currentTimeMillis,
) : ServiceBackend {

    override val service: Service = Service.QOBUZ

    override fun verify(secret: SecretSource): AccountInfo? = QobuzAuth.verify(secret, http)

    override fun search(query: String, quality: Quality): List<TrackCandidate> {
        val q = ExplicitEditions.cleanQuery(query)
        if (q.isEmpty()) return emptyList()
        val session = sessionOrThrow()
        val answer = try {
            QobuzAuth.call(
                http,
                session.appId,
                "track/search",
                mapOf(
                    "query" to q,
                    "limit" to SEARCH_LIMIT.toString(),
                    "app_id" to session.appId,
                ),
                session.userToken,
            )
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        val body = answer.body ?: throw errorFor(answer)
        val items = body.obj("tracks")?.array("items") ?: return emptyList()
        return items.mapNotNull { candidateOf(it) }
    }

    override fun resolveStream(trackId: String, quality: Quality): ResolvedStream? {
        val session = sessionOrThrow()
        val ladder = formatLadder(quality)
        var last: QobuzAnswer? = null
        for (format in ladder) {
            for (secret in session.secrets) {
                val (found, answer) = one(session, secret, trackId, format)
                if (found != null) {
                    return ResolvedStream.Proxy(
                        upstreamUrl = found.url,
                        headers = emptyMap(),
                        meta = StreamMeta(
                            format = "flac",
                            codec = "flac",
                            container = "flac",
                            manifest = "none",
                            quality = found.label,
                            sampleRate = found.sampleRate,
                            bitDepth = found.bitDepth,
                            contentType = "audio/flac",
                        ),
                    )
                }
                last = answer
                if (answer != null) {
                    when {
                        answer.refusal.contains("app_id", ignoreCase = true) -> throw errorFor(answer)
                        answer.status == 401 || answer.status == 429 -> throw errorFor(answer)
                    }
                }
            }
        }
        val finalAnswer = last
        if (finalAnswer != null && finalAnswer.status !in 200..299) {
            // Only a 404 on every rung means the track itself is unknown; a 404 on one
            // format must not skip cheaper rungs (a CD-only track can refuse the hi-res ones).
            if (finalAnswer.status == 404) return null
            throw errorFor(finalAnswer)
        }
        throw ServiceException("upstream_error", 502)
    }

    private fun one(
        session: QobuzSession,
        secret: String,
        trackId: String,
        format: Int,
    ): Pair<QobuzFound?, QobuzAnswer?> {
        val ts = clock() / 1000
        val signature = QobuzSign.signature(secret, format, trackId, ts)
        val answer = try {
            QobuzAuth.call(
                http,
                session.appId,
                "track/getFileUrl",
                mapOf(
                    "app_id" to session.appId,
                    "request_ts" to ts.toString(),
                    "request_sig" to signature,
                    "track_id" to trackId,
                    "format_id" to format.toString(),
                    "intent" to "stream",
                ),
                session.userToken,
            )
        } catch (e: IOException) {
            throw ServiceException("upstream_error", 502, cause = e)
        }
        val body = answer.body ?: return null to answer
        val url = body.text("url")?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null to answer.copy(body = null, refusal = "missing url")
        val bits = body.double("bit_depth")?.toInt()?.takeIf { it > 0 } ?: if (format == 6) 16 else 24
        val rawRate = body.double("sampling_rate")?.takeIf { it > 0.0 } ?: if (format == 6) 44.0 else 96.0
        val rate = if (rawRate < 1000.0) (rawRate * 1000.0).roundToInt() else rawRate.roundToInt()
        val khz = if (rate % 1000 == 0) "${rate / 1000}" else String.format(Locale.US, "%.1f", rate / 1000.0)
        val label = "$bits-bit · $khz kHz · FLAC"
        return QobuzFound(url, label, rate, bits) to answer
    }

    private fun sessionOrThrow(): QobuzSession {
        val token = secrets.get(SecretSource.QOBUZ_USER_TOKEN)?.trim().orEmpty()
        if (token.isEmpty()) throw ServiceException("signed_out", 404)
        val credentials = QobuzAuth.parseAppPair(secrets.get(SecretSource.QOBUZ_APP_PAIR))
        return QobuzSession(
            userToken = token,
            appId = credentials.appId,
            secrets = credentials.secrets,
        )
    }

    private fun candidateOf(element: JsonElement): TrackCandidate? {
        val o = element as? JsonObject ?: return null
        val id = o.text("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val album = o.obj("album")
        val artist = o.obj("performer")?.text("name")
            ?: album?.obj("artist")?.text("name")
        val artwork = pickImage(o.obj("image")) ?: pickImage(album?.obj("image"))
        val bitDepth = o.long("maximum_bit_depth")?.toInt()?.takeIf { it > 0 }
        val hires = o.bool("hires") || o.bool("hires_streamable") || (bitDepth ?: 0) >= 24
        val rawRate = o.double("maximum_sampling_rate") ?: o.double("sampling_rate")
        val sampleRate = rawRate?.takeIf { it > 0.0 }?.let { if (it < 1000.0) (it * 1000.0).roundToInt() else it.roundToInt() }
        val explicit = explicitOf(o)
        return TrackCandidate(
            id = id,
            title = o.text("title").orEmpty(),
            artist = artist?.takeIf { it.isNotBlank() },
            album = album?.text("title")?.takeIf { it.isNotBlank() },
            durationSec = o.double("duration") ?: o.long("duration")?.toDouble(),
            isrc = o.text("isrc")?.takeIf { it.isNotBlank() },
            artworkUrl = normalizeArtwork(artwork),
            format = "flac",
            audioQuality = when {
                hires -> "HIRES"
                (bitDepth ?: 0) >= 16 -> "LOSSLESS"
                else -> null
            },
            bitDepth = bitDepth,
            sampleRate = sampleRate,
            explicit = explicit,
        )
    }

    /** `explicit` / `parental_warning` as true/false when present, null when absent. */
    private fun explicitOf(o: JsonObject): Boolean? {
        for (key in listOf("explicit", "parental_warning")) {
            val value = o[key] as? kotlinx.serialization.json.JsonPrimitive ?: continue
            if (value.content.equals("null", ignoreCase = true)) continue
            when (value.content.trim().lowercase()) {
                "true", "1" -> return true
                "false", "0" -> return false
            }
        }
        return null
    }

    /** Qobuz image objects carry thumbnail (50), small (230) and large (600) variants. */
    private fun pickImage(image: JsonObject?): String? {
        if (image == null) return null
        return image.text("large")?.takeIf { it.isNotBlank() }
            ?: image.text("small")?.takeIf { it.isNotBlank() }
            ?: image.text("thumbnail")?.takeIf { it.isNotBlank() }
    }

    private fun normalizeArtwork(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            trimmed.startsWith("//") -> "https:$trimmed"
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring("http://".length)
            else -> null
        }
    }

    private fun errorFor(answer: QobuzAnswer): ServiceException = when (answer.status) {
        401 -> ServiceException("signed_out", 404)
        429 -> ServiceException("rate_limited", 429, retryAfterSeconds = answer.retryAfterSeconds)
        else -> ServiceException("upstream_error", 502)
    }

    companion object {
        const val SEARCH_LIMIT: Int = 20
        private val HIRES_LADDER = listOf(27, 7, 6)

        /**
         * Best-first format ladder (`27` 24-bit/192 kHz → `7` 24-bit/96 kHz → `6` CD).
         * The caller's tier never shortens it: "lossless" is a minimum, not a ceiling.
         */
        @Suppress("UNUSED_PARAMETER")
        internal fun formatLadder(quality: Quality): List<Int> = HIRES_LADDER
    }
}
