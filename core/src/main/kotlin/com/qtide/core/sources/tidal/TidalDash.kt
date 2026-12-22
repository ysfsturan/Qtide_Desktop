package com.qtide.core.sources.tidal

import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Tidal DASH manifests carry their audio as fMP4 segments (Hi-Res FLAC or E-AC-3 JOC
 * for Dolby Atmos). The XML mostly points at absolute CDN URLs, but relative `<BaseURL>`,
 * `media=` and `initialization=` values are resolved against the manifest's own URL
 * before it is served from `/audio/<token>.mpd` (a `data:` URL is never produced).
 *
 * [analyze] and [best] read the manifest instead of trusting its first representation:
 * codecs, sample rate, bit depth and channels come from the selected audio representation
 * and DRM-protected manifests ([ContentProtection]) are refused.
 */
object TidalDash {
    const val DEFAULT_RATE: Int = 96000
    const val MAX_MANIFEST_BYTES: Int = 4 * 1024 * 1024

    enum class CodecKind { FLAC, ALAC, EC3, AAC, OTHER, UNKNOWN }

    data class Representation(
        val id: String,
        val codec: String,
        val mimeType: String,
        val bandwidth: Long?,
        val sampleRate: Int?,
        val bitDepth: Int?,
        val channels: Int?,
        val codecKind: CodecKind,
    )

    data class Analysis(
        /** True when the manifest carries a `<ContentProtection>` (DRM) element. */
        val protected: Boolean,
        /** Audio representations only (video/non-audio sets are skipped). */
        val representations: List<Representation>,
    )

    private val ATTRIBUTE_RATE = Regex("audioSamplingRate=\"(\\d+)\"")
    private val ATTRIBUTE_DEPTH = Regex("(?:audio)?bitDepth=\"(\\d+)\"")
    private val ATTRIBUTE_INIT = Regex("(?<![A-Za-z])initialization=\"([^\"]+)\"")
    private val ATTRIBUTE_MEDIA = Regex("(?<![A-Za-z])media=\"([^\"]+)\"")
    private val BASE_URL = Regex("<((?:[A-Za-z0-9_.-]+:)?BaseURL)>([^<]+)</\\1>")
    private val SEGMENT_TIMELINE = Regex("<S d=\"\\d+\"(?: r=\"(\\d+)\")?")
    private val FLAC_REP_ID = Regex("FLAC(?:_[A-Z0-9]+)*,(\\d+),(\\d{1,2})", RegexOption.IGNORE_CASE)

    /** First `audioSamplingRate="NNNNN"` (Hz) in the manifest, or null when absent/invalid. */
    fun sampleRate(xml: String): Int? =
        ATTRIBUTE_RATE.find(xml)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in 8000..384000 }

    /**
     * `bitDepth` when the manifest names one; otherwise Hi-Res rates (above 48 kHz) are
     * 24-bit and CD rates 16-bit. Null when the sample rate is unknown too.
     */
    fun bitDepth(xml: String, sampleRate: Int?): Int? {
        ATTRIBUTE_DEPTH.find(xml)?.groupValues?.get(1)?.toIntOrNull()
            ?.takeIf { it in 8..32 }?.let { return it }
        val rate = sampleRate ?: return null
        return if (rate > 48000) 24 else 16
    }

    private fun isAbsolute(value: String): Boolean =
        value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true) ||
            value.startsWith("data:", ignoreCase = true)

    internal fun resolve(value: String, base: String?): String {
        val trimmed = value.trim()
        if (isAbsolute(trimmed)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val root = base?.trim()?.takeIf { it.isNotEmpty() } ?: return trimmed
        return try {
            URI(root).resolve(trimmed).toString()
        } catch (e: Exception) {
            trimmed
        }
    }

    /**
     * Returns the manifest with relative `<BaseURL>`, `media=` and `initialization=`
     * values made absolute against [baseUrl]. Absolute URLs and everything else are left
     * byte-for-byte untouched.
     */
    fun prepare(xml: String, baseUrl: String?): String {
        var effectiveBase = baseUrl
        val withBase = BASE_URL.replace(xml) { match ->
            val tag = match.groupValues[1]
            val raw = match.groupValues[2]
            val resolved = resolve(raw, effectiveBase)
            if (isAbsolute(resolved)) effectiveBase = resolved
            if (resolved == raw) match.value else "<$tag>$resolved</$tag>"
        }
        val withInit = ATTRIBUTE_INIT.replace(withBase) { match ->
            val raw = match.groupValues[1]
            val resolved = resolve(raw, effectiveBase)
            if (resolved == raw) match.value else "initialization=\"$resolved\""
        }
        return ATTRIBUTE_MEDIA.replace(withInit) { match ->
            val raw = match.groupValues[1]
            val resolved = resolve(raw, effectiveBase)
            if (resolved == raw) match.value else "media=\"$resolved\""
        }
    }

    /** Segment URL count is informational only (diagnostics): `media` templates + `<S>` rows. */
    fun segmentHints(xml: String): Int =
        ATTRIBUTE_MEDIA.findAll(xml).count() + SEGMENT_TIMELINE.findAll(xml).count()

    // ---- codec-aware manifest inspection -------------------------------------

    fun codecKind(codec: String?): CodecKind {
        val c = codec?.trim()?.lowercase().orEmpty()
        if (c.isEmpty()) return CodecKind.UNKNOWN
        return when {
            c.contains("flac") -> CodecKind.FLAC
            c.contains("alac") -> CodecKind.ALAC
            c.contains("ec-3") || c.contains("ec3") || c.contains("eac3") || c.contains("e-ac-3") -> CodecKind.EC3
            c.contains("mp4a") || c.contains("aac") -> CodecKind.AAC
            else -> CodecKind.OTHER
        }
    }

    /**
     * Parses the manifest securely (no DTD/external entities) and returns its audio
     * representations plus whether it is DRM protected. Null when the XML is malformed.
     */
    fun analyze(xml: String): Analysis? {
        val doc = parseSecurely(xml) ?: return null
        var protected = false
        val reps = ArrayList<Representation>()

        fun walk(node: Node, adaptation: Element?) {
            if (node !is Element) return
            val name = node.localName()
            var nextAdaptation = adaptation
            when (name) {
                "ContentProtection" -> protected = true
                "AdaptationSet" -> nextAdaptation = node
                "Representation" -> extractRepresentation(node, adaptation)?.let { reps += it }
            }
            val children = node.childNodes
            for (i in 0 until children.length) walk(children.item(i), nextAdaptation)
        }
        doc.documentElement?.let { walk(it, null) }

        return if (protected) Analysis(protected = true, representations = emptyList())
        else Analysis(protected = false, representations = reps)
    }

    /**
     * Picks the highest-fidelity audio representation. With [preferred] only that codec
     * kind is considered (e.g. [CodecKind.EC3] for an Atmos manifest, [CodecKind.FLAC] for
     * a FLAC manifest); null when there is none or the manifest is DRM protected.
     */
    fun best(analysis: Analysis?, preferred: CodecKind? = null): Representation? {
        if (analysis == null || analysis.protected) return null
        val pool = if (preferred == null) {
            analysis.representations
        } else {
            analysis.representations.filter { it.codecKind == preferred }
        }
        if (pool.isEmpty()) return null
        return pool.maxWithOrNull(
            compareBy<Representation> { if (it.codecKind == CodecKind.FLAC || it.codecKind == CodecKind.ALAC) 1 else 0 }
                .thenBy { it.bitDepth ?: 0 }
                .thenBy { it.sampleRate ?: 0 }
                .thenBy { it.bandwidth ?: 0L }
                .thenBy { it.channels ?: 0 },
        )
    }

    private fun extractRepresentation(rep: Element, adaptation: Element?): Representation? {
        val contentType = adaptation?.getAttribute("contentType")?.trim().orEmpty()
        val mime = attr(rep, "mimeType").ifBlank { attr(adaptation, "mimeType") }
        val audio = when {
            contentType.isNotBlank() -> contentType.equals("audio", ignoreCase = true)
            mime.isNotBlank() -> mime.startsWith("audio/", ignoreCase = true)
            else -> true
        }
        if (!audio) return null

        val id = attr(rep, "id")
        val codec = attr(rep, "codecs").ifBlank { attr(adaptation, "codecs") }
        val rateRaw = attr(rep, "audioSamplingRate").ifBlank { attr(adaptation, "audioSamplingRate") }
        var rate = rateRaw.toIntOrNull()?.takeIf { it in 8000..384000 }
        var depth = attr(rep, "audioBitDepth").ifBlank { attr(adaptation, "audioBitDepth") }
            .ifBlank { attr(rep, "bitDepth").ifBlank { attr(adaptation, "bitDepth") } }
            .toIntOrNull()?.takeIf { it in 8..32 }
        if (rate == null || depth == null) {
            FLAC_REP_ID.matchEntire(id)?.let { match ->
                if (rate == null) rate = match.groupValues[1].toIntOrNull()?.takeIf { it in 8000..384000 }
                if (depth == null) depth = match.groupValues[2].toIntOrNull()?.takeIf { it in 8..32 }
            }
        }
        val channels = channelValue(rep) ?: channelValue(adaptation)
        val kind = codecKind(codec).let { explicit ->
            if (explicit != CodecKind.UNKNOWN) explicit
            else when {
                mime.contains("flac", ignoreCase = true) -> CodecKind.FLAC
                mime.contains("ec-3", ignoreCase = true) || mime.contains("eac3", ignoreCase = true) -> CodecKind.EC3
                else -> CodecKind.UNKNOWN
            }
        }
        return Representation(
            id = id,
            codec = codec,
            mimeType = mime,
            bandwidth = attr(rep, "bandwidth").toLongOrNull()?.takeIf { it > 0 },
            sampleRate = rate,
            bitDepth = depth,
            channels = channels?.takeIf { it in 1..32 },
            codecKind = kind,
        )
    }

    private fun attr(element: Element?, name: String): String =
        element?.getAttribute(name)?.trim().orEmpty()

    private fun channelValue(element: Element?): Int? {
        if (element == null) return null
        val children = element.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i) as? Element ?: continue
            if (child.localName() == "AudioChannelConfiguration") {
                child.getAttribute("value").trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun Element.localName(): String {
        val local = localName
        if (!local.isNullOrBlank()) return local
        return tagName.substringAfter(':')
    }

    private fun parseSecurely(xml: String) = try {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = false
        factory.isValidating = false
        trySetFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true)
        trySetFeature(factory, "http://xml.org/sax/features/external-general-entities", false)
        trySetFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false)
        trySetFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        try {
            factory.isXIncludeAware = false
            factory.isExpandEntityReferences = false
        } catch (_: Exception) {
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        builder.parse(InputSource(StringReader(xml)))
    } catch (_: Exception) {
        null
    }

    private fun trySetFeature(factory: DocumentBuilderFactory, name: String, value: Boolean) {
        try {
            factory.setFeature(name, value)
        } catch (_: Exception) {
        }
    }
}
