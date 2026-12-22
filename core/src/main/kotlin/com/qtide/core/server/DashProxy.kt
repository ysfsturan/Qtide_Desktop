package com.qtide.core.server

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.net.URI
import java.util.Locale
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult
import kotlin.math.roundToLong

/**
 * Rewrites a DASH manifest so that every initialization and media segment is fetched
 * through Qtide's own loopback server (`<localBase>/d/<index>`) instead of directly from
 * the upstream CDN.
 *
 * Why: client apps sandbox add-ons by host allowlist. Tidal serves its DASH segments from
 * rotating CloudFront hosts with signed query strings (`Policy`, `Signature`) that cannot
 * be declared in a manifest `domains` list and trip secret scanners, so ExoPlayer's segment
 * requests are refused and playback fails with "stream interrupted". Dolby Atmos is DASH
 * too, so it never played at all. Serving the manifest with same-origin segment URLs and
 * proxying the bytes through [UpstreamProxy] keeps every request on the loopback origin,
 * never exposes upstream URLs to clients, and lets signed URLs be refreshed on re-resolve.
 *
 * Supported addressing modes:
 *  - `SegmentTemplate` (`$Number$`, `$Time$`, `$Bandwidth$`, `$RepresentationID$`, `$$`;
 *    `<SegmentTimeline>` with positive/negative `r`, or fixed `duration` + period duration);
 *  - `SegmentList` (`<Initialization sourceURL>`, `<SegmentTimeline>`, `<SegmentURL media>`);
 *  - `SegmentBase` (single file as `<BaseURL>`, optional `<Initialization>`/`<RepresentationIndex>`).
 *
 * Every representation is expanded into an explicit `<SegmentList>` with absolute local
 * URLs. Remote `<BaseURL>` carriers and the original template elements are dropped so the
 * served XML contains no upstream host. Returns null when the manifest cannot be rewritten
 * completely; the caller then falls back to serving it unchanged.
 */
object DashProxy {
    /** Rewritten manifest bytes plus the upstream URL behind each `d/<index>` route. */
    data class Rewritten(
        val xml: ByteArray,
        val segments: List<String>,
        /** Per audio/video representation: attribute identity + its init/media upstream URLs. */
        val representations: List<Representation> = emptyList(),
    )

    /** One DASH representation's upstream segment plan (used to assemble native single files). */
    data class Representation(
        val codecs: String = "",
        val mimeType: String = "",
        val sampleRate: String = "",
        val initUrl: String? = null,
        val mediaUrls: List<String> = emptyList(),
        /** Total playable duration of the representation from the manifest (ms), when known. */
        val durationMs: Long? = null,
    )

    private class Built(
        val elements: List<Element>,
        val initUrl: String?,
        val mediaUrls: List<String>,
        val durationMs: Long? = null,
    )

    private const val MAX_SEGMENTS_PER_REPRESENTATION = 4096
    private const val MAX_TOTAL_SEGMENTS = 8192
    private val ADDRESSING = listOf("SegmentTemplate", "SegmentList", "SegmentBase")
    private val ISO_DURATION = Regex("^P(?:(\\d+)D)?(?:T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+(?:\\.\\d+)?)S)?)?$")
    private val TEMPLATE_TOKEN = Regex("^([A-Za-z]+)(%0?\\d+d)?$")

    private class TimelineSeg(val time: Long, val duration: Long)

    private class RepRewrite(val rep: Element, val append: List<Element>)

    fun rewrite(xml: ByteArray, localBase: String): Rewritten? = try {
        rewriteOrNull(xml, localBase.trimEnd('/'))
    } catch (_: Exception) {
        null
    }

    private fun rewriteOrNull(xml: ByteArray, localBase: String): Rewritten? {
        val doc = parseSecurely(xml) ?: return null
        val root = doc.documentElement ?: return null
        if (localName(root) != "MPD") return null
        val mpdDurationMs = parseIsoDurationMs(attr(root, "mediaPresentationDuration"))
        val periods = childElements(root, "Period")
        if (periods.isEmpty()) return null
        val segments = ArrayList<String>()
        val rewrites = ArrayList<RepRewrite>()
        val planned = ArrayList<Representation>()
        val mpdBase = firstBaseUrl(root, null)
        var repCount = 0
        for (period in periods) {
            val periodBase = firstBaseUrl(period, mpdBase)
            val periodDurationMs = parseIsoDurationMs(attr(period, "duration")) ?: mpdDurationMs
            for (adaptation in childElements(period, "AdaptationSet")) {
                val adaptationBase = firstBaseUrl(adaptation, periodBase)
                for (rep in childElements(adaptation, "Representation")) {
                    repCount++
                    val repBase = firstBaseUrl(rep, adaptationBase)
                    val generated = rewriteRepresentation(
                        doc = doc,
                        scopes = listOf(period, adaptation, rep),
                        rep = rep,
                        baseUrl = repBase,
                        periodDurationMs = periodDurationMs,
                        localBase = localBase,
                        segments = segments,
                    ) ?: return null
                    rewrites += RepRewrite(rep, generated.elements)
                    planned += Representation(
                        codecs = attr(rep, "codecs").ifBlank { attr(adaptation, "codecs") },
                        mimeType = attr(rep, "mimeType").ifBlank { attr(adaptation, "mimeType") },
                        sampleRate = attr(rep, "audioSamplingRate").ifBlank { attr(adaptation, "audioSamplingRate") },
                        initUrl = generated.initUrl,
                        mediaUrls = generated.mediaUrls,
                        durationMs = generated.durationMs,
                    )
                }
            }
        }
        if (repCount == 0 || segments.isEmpty()) return null

        // Every representation now carries absolute local URLs, so remote BaseURL carriers
        // and the original addressing elements can be dropped from the whole document.
        for (el in documentElements(root)) {
            when (localName(el)) {
                "MPD", "Period", "AdaptationSet", "Representation" -> {
                    removeDirectChildren(el, "BaseURL")
                    for (name in ADDRESSING) removeDirectChildren(el, name)
                }
                "Location" -> el.parentNode?.removeChild(el)
            }
        }
        for (r in rewrites) for (node in r.append) r.rep.appendChild(node)

        val bytes = serialize(doc) ?: return null
        return Rewritten(bytes, segments, planned)
    }

    private fun rewriteRepresentation(
        doc: Document,
        scopes: List<Element>,
        rep: Element,
        baseUrl: String?,
        periodDurationMs: Long?,
        localBase: String,
        segments: MutableList<String>,
    ): Built? {
        // The innermost scope that declares addressing decides the kind; same-kind elements
        // further out contribute inherited attributes and children (outermost first).
        var kind: String? = null
        for (scope in scopes) {
            for (name in ADDRESSING) {
                if (childElements(scope, name).isNotEmpty()) {
                    kind = name
                    break
                }
            }
        }
        val addressingKind = kind ?: return null
        val chain = ArrayList<Element>()
        for (scope in scopes) {
            val el = childElements(scope, addressingKind).lastOrNull() ?: continue
            chain += el
        }
        if (chain.isEmpty()) return null
        return when (addressingKind) {
            "SegmentTemplate" -> rewriteTemplate(doc, chain, rep, baseUrl, periodDurationMs, localBase, segments)
            "SegmentList" -> rewriteList(doc, chain, baseUrl, periodDurationMs, localBase, segments)
            "SegmentBase" -> rewriteBase(doc, chain, baseUrl, localBase, segments, periodDurationMs)
            else -> null
        }
    }

    private fun rewriteTemplate(
        doc: Document,
        chain: List<Element>,
        rep: Element,
        baseUrl: String?,
        periodDurationMs: Long?,
        localBase: String,
        segments: MutableList<String>,
    ): Built? {
        val timescale = mergedAttr(chain, "timescale")?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val pto = mergedAttr(chain, "presentationTimeOffset")?.toLongOrNull() ?: 0L
        val startNumber = mergedAttr(chain, "startNumber")?.toLongOrNull() ?: 1L
        val duration = mergedAttr(chain, "duration")?.toLongOrNull()?.takeIf { it > 0 }
        val mediaTemplate = mergedAttr(chain, "media") ?: return null
        val initTemplate = mergedAttr(chain, "initialization")
        val initEl = mergedChild(chain, "Initialization")
        val timelineEl = mergedChild(chain, "SegmentTimeline")
        val repId = attr(rep, "id")
        val bandwidth = attr(rep, "bandwidth").toLongOrNull()
            ?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0

        // urlTime feeds $Time$ the way ExoPlayer builds it; mpdTime is the <S t="..."> value.
        val segs: List<LongArray>
        if (timelineEl != null) {
            val expanded = expandTimeline(timelineEl, timescale, periodDurationMs) ?: return null
            segs = expanded.map { longArrayOf(it.time, it.time, it.duration) }
        } else {
            val d = duration ?: return null
            val period = periodDurationMs ?: return null
            if (period <= 0) return null
            val num = BigInteger.valueOf(period).multiply(BigInteger.valueOf(timescale))
            val den = BigInteger.valueOf(d).multiply(BigInteger.valueOf(1000))
            val count = num.add(den).subtract(BigInteger.ONE).divide(den).toLong()
            if (count <= 0 || count > MAX_SEGMENTS_PER_REPRESENTATION) return null
            segs = (0 until count.toInt()).map { i ->
                val t = i.toLong() * d
                longArrayOf(t, pto + t, d)
            }
        }
        if (segs.isEmpty() || segs.size > MAX_SEGMENTS_PER_REPRESENTATION) return null

        val list = doc.createElement("SegmentList")
        list.setAttribute("timescale", timescale.toString())
        list.setAttribute("presentationTimeOffset", pto.toString())
        list.setAttribute("startNumber", startNumber.toString())
        if (duration != null) list.setAttribute("duration", duration.toString())

        var initUrl: String? = null
        if (initTemplate != null) {
            val raw = expandTemplate(initTemplate, repId, bandwidth, 0L, 0L) ?: return null
            val url = resolveUrl(raw, baseUrl) ?: return null
            val idx = addSegment(segments, url) ?: return null
            initUrl = url
            val init = doc.createElement("Initialization")
            init.setAttribute("sourceURL", segmentUrl(localBase, idx))
            list.appendChild(init)
        } else if (initEl != null) {
            val (initOut, url) = rewriteInitialization(doc, initEl, baseUrl, localBase, segments) ?: return null
            initUrl = url
            list.appendChild(initOut)
        }

        val timelineOut = doc.createElement("SegmentTimeline")
        for (seg in segs) {
            val s = doc.createElement("S")
            s.setAttribute("d", seg[2].toString())
            s.setAttribute("t", seg[1].toString())
            timelineOut.appendChild(s)
        }
        list.appendChild(timelineOut)

        val mediaUrls = ArrayList<String>(segs.size)
        for ((i, seg) in segs.withIndex()) {
            val raw = expandTemplate(mediaTemplate, repId, bandwidth, startNumber + i, seg[0]) ?: return null
            val url = resolveUrl(raw, baseUrl) ?: return null
            val idx = addSegment(segments, url) ?: return null
            mediaUrls += url
            val su = doc.createElement("SegmentURL")
            su.setAttribute("media", segmentUrl(localBase, idx))
            list.appendChild(su)
        }
        val timelineMs = segs.sumOf { it[2] }.let { if (timescale > 0) it * 1000L / timescale else 0L }
        return Built(listOf(list), initUrl, mediaUrls, timelineMs.takeIf { it > 0 } ?: periodDurationMs)
    }

    private fun rewriteList(
        doc: Document,
        chain: List<Element>,
        baseUrl: String?,
        periodDurationMs: Long?,
        localBase: String,
        segments: MutableList<String>,
    ): Built? {
        val timescale = mergedAttr(chain, "timescale")?.toLongOrNull()?.takeIf { it > 0 } ?: 1L
        val pto = mergedAttr(chain, "presentationTimeOffset")?.toLongOrNull() ?: 0L
        val startNumber = mergedAttr(chain, "startNumber")?.toLongOrNull() ?: 1L
        val duration = mergedAttr(chain, "duration")?.toLongOrNull()?.takeIf { it > 0 }
        val initEl = mergedChild(chain, "Initialization")
        val timelineEl = mergedChild(chain, "SegmentTimeline")
        val segmentHost = chain.lastOrNull { childElements(it, "SegmentURL").isNotEmpty() } ?: return null
        val segmentEls = childElements(segmentHost, "SegmentURL")
        if (segmentEls.isEmpty() || segmentEls.size > MAX_SEGMENTS_PER_REPRESENTATION) return null
        val expanded = if (timelineEl != null) {
            expandTimeline(timelineEl, timescale, periodDurationMs) ?: return null
        } else {
            if (duration == null) return null
            null
        }
        if (expanded != null && expanded.size != segmentEls.size) return null

        val list = doc.createElement("SegmentList")
        list.setAttribute("timescale", timescale.toString())
        list.setAttribute("presentationTimeOffset", pto.toString())
        list.setAttribute("startNumber", startNumber.toString())
        if (duration != null) list.setAttribute("duration", duration.toString())

        var initUrl: String? = null
        if (initEl != null) {
            val (initOut, url) = rewriteInitialization(doc, initEl, baseUrl, localBase, segments) ?: return null
            initUrl = url
            list.appendChild(initOut)
        }
        if (expanded != null) {
            val timelineOut = doc.createElement("SegmentTimeline")
            for (seg in expanded) {
                val s = doc.createElement("S")
                s.setAttribute("d", seg.duration.toString())
                s.setAttribute("t", seg.time.toString())
                timelineOut.appendChild(s)
            }
            list.appendChild(timelineOut)
        }
        val mediaUrls = ArrayList<String>(segmentEls.size)
        for (se in segmentEls) {
            val media = attr(se, "media")
            val url = (if (media.isBlank()) baseUrl else resolveUrl(media, baseUrl)) ?: return null
            val idx = addSegment(segments, url) ?: return null
            mediaUrls += url
            val out = doc.createElement("SegmentURL")
            out.setAttribute("media", segmentUrl(localBase, idx))
            val range = attr(se, "mediaRange").takeIf { it.isNotEmpty() }
            if (range != null) out.setAttribute("mediaRange", range)
            list.appendChild(out)
        }
        val listMs = expanded?.sumOf { it.duration }
            ?.let { if (timescale > 0) it * 1000L / timescale else 0L }
            ?.takeIf { it > 0 }
        return Built(listOf(list), initUrl, mediaUrls, listMs ?: periodDurationMs)
    }

    private fun rewriteBase(
        doc: Document,
        chain: List<Element>,
        baseUrl: String?,
        localBase: String,
        segments: MutableList<String>,
        periodDurationMs: Long? = null,
    ): Built? {
        val rawBase = baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val mediaUrl = resolveUrl(rawBase, null) ?: return null
        val idx = addSegment(segments, mediaUrl) ?: return null

        val out = doc.createElement("SegmentBase")
        for (name in listOf("timescale", "presentationTimeOffset", "indexRange")) {
            val value = mergedAttr(chain, name) ?: continue
            out.setAttribute(name, value)
        }
        var initUrl: String? = null
        val initEl = mergedChild(chain, "Initialization")
        if (initEl != null) {
            val initOut = doc.createElement("Initialization")
            val src = initEl.getAttribute("sourceURL").ifBlank { initEl.getAttribute("sourceUrl") }
            if (src.isNotBlank()) {
                val initUrlResolved = resolveUrl(src, rawBase) ?: return null
                val initIdx = addSegment(segments, initUrlResolved) ?: return null
                initUrl = initUrlResolved
                initOut.setAttribute("sourceURL", segmentUrl(localBase, initIdx))
            }
            val range = attr(initEl, "range")
            if (range.isNotEmpty()) initOut.setAttribute("range", range)
            out.appendChild(initOut)
        }
        val repIndex = mergedChild(chain, "RepresentationIndex")
        if (repIndex != null) {
            val riOut = doc.createElement("RepresentationIndex")
            val src = repIndex.getAttribute("sourceURL").ifBlank { repIndex.getAttribute("sourceUrl") }
            if (src.isNotBlank()) {
                val riUrl = resolveUrl(src, rawBase) ?: return null
                val riIdx = addSegment(segments, riUrl) ?: return null
                riOut.setAttribute("sourceURL", segmentUrl(localBase, riIdx))
            }
            val range = attr(repIndex, "range")
            if (range.isNotEmpty()) riOut.setAttribute("range", range)
            out.appendChild(riOut)
        }

        val localBaseEl = doc.createElement("BaseURL")
        localBaseEl.appendChild(doc.createTextNode(segmentUrl(localBase, idx)))
        return Built(listOf(localBaseEl, out), initUrl, listOf(mediaUrl), periodDurationMs)
    }

    private fun rewriteInitialization(
        doc: Document,
        source: Element,
        baseUrl: String?,
        localBase: String,
        segments: MutableList<String>,
    ): Pair<Element, String>? {
        val raw = source.getAttribute("sourceURL").ifBlank { source.getAttribute("sourceUrl") }.trim()
        val target = if (raw.isEmpty()) baseUrl?.trim() else resolveUrl(raw, baseUrl)
        val url = target?.takeIf { it.isNotEmpty() } ?: return null
        val idx = addSegment(segments, url) ?: return null
        val out = doc.createElement("Initialization")
        out.setAttribute("sourceURL", segmentUrl(localBase, idx))
        val range = attr(source, "range")
        if (range.isNotEmpty()) out.setAttribute("range", range)
        return out to url
    }

    private fun expandTimeline(el: Element, timescale: Long, periodDurationMs: Long?): List<TimelineSeg>? {
        val rows = childElements(el, "S")
        if (rows.isEmpty()) return null
        val out = ArrayList<TimelineSeg>()
        var startTime = 0L
        var prevD = 0L
        var prevR = 0
        var havePrev = false

        fun emit(endTime: Long?): Boolean {
            val count: Long = if (prevR >= 0) {
                1L + prevR
            } else {
                val end = endTime ?: return false
                val diff = end - startTime
                if (diff <= 0) 0L else (diff + prevD - 1) / prevD
            }
            if (count < 0 || count > MAX_SEGMENTS_PER_REPRESENTATION) return false
            if (out.size + count > MAX_SEGMENTS_PER_REPRESENTATION) return false
            var t = startTime
            for (i in 0 until count.toInt()) {
                out += TimelineSeg(time = t, duration = prevD)
                t += prevD
            }
            startTime = t
            return true
        }

        for (row in rows) {
            val newStart = attr(row, "t").toLongOrNull()
            if (havePrev) {
                if (!emit(if (prevR < 0) newStart else null)) return null
            }
            if (newStart != null) startTime = newStart
            val d = attr(row, "d").toLongOrNull() ?: return null
            if (d <= 0) return null
            prevD = d
            prevR = attr(row, "r").toIntOrNull() ?: 0
            havePrev = true
        }
        if (havePrev) {
            val end = if (periodDurationMs != null && periodDurationMs > 0) {
                periodDurationMs * timescale / 1000
            } else {
                null
            }
            if (!emit(if (prevR < 0) end else null)) return null
        }
        return out
    }

    private fun expandTemplate(template: String, repId: String, bandwidth: Int, number: Long, time: Long): String? {
        val sb = StringBuilder(template.length + 16)
        var i = 0
        while (i < template.length) {
            val ch = template[i]
            if (ch != '$') {
                sb.append(ch)
                i++
                continue
            }
            val end = template.indexOf('$', i + 1)
            if (end < 0) return null
            if (end == i + 1) {
                sb.append('$')
                i = end + 1
                continue
            }
            val match = TEMPLATE_TOKEN.matchEntire(template.substring(i + 1, end)) ?: return null
            val name = match.groupValues[1]
            val format = match.groupValues[2].takeIf { it.isNotEmpty() }
            when (name) {
                "RepresentationID" -> {
                    if (format != null) return null
                    sb.append(repId)
                }
                "Number", "Bandwidth", "Time" -> {
                    val value = when (name) {
                        "Number" -> number
                        "Bandwidth" -> bandwidth.toLong()
                        else -> time
                    }
                    if (format != null) sb.append(String.format(Locale.US, format, value)) else sb.append(value)
                }
                else -> return null
            }
            i = end + 1
        }
        return sb.toString()
    }

    private fun addSegment(segments: MutableList<String>, url: String): Int? {
        if (!isHttpUrl(url)) return null
        if (segments.size >= MAX_TOTAL_SEGMENTS) return null
        segments += url
        return segments.size - 1
    }

    private fun segmentUrl(localBase: String, index: Int): String = "$localBase/d/$index"

    private fun resolveUrl(value: String, baseUrl: String?): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        if (isHttpUrl(trimmed)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        val base = baseUrl?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            URI(base).resolve(trimmed).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun isHttpUrl(url: String): Boolean =
        url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)

    private fun parseIsoDurationMs(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val m = ISO_DURATION.matchEntire(text) ?: return null
        var ms = 0L
        m.groupValues[1].toLongOrNull()?.let { ms += it * 86_400_000L }
        m.groupValues[2].toLongOrNull()?.let { ms += it * 3_600_000L }
        m.groupValues[3].toLongOrNull()?.let { ms += it * 60_000L }
        val seconds = m.groupValues[4]
        if (seconds.isNotEmpty()) {
            val s = seconds.toDoubleOrNull() ?: return null
            ms += (s * 1000.0).roundToLong()
        }
        return ms.takeIf { it > 0 }
    }

    private fun firstBaseUrl(scope: Element, parentBase: String?): String? {
        val text = childElements(scope, "BaseURL").firstOrNull()?.textContent?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return parentBase
        if (isHttpUrl(text)) return text
        if (text.startsWith("//")) return "https:$text"
        if (parentBase == null) return text
        return try {
            URI(parentBase).resolve(text).toString()
        } catch (_: Exception) {
            text
        }
    }

    private fun mergedAttr(chain: List<Element>, name: String): String? {
        for (el in chain.asReversed()) {
            if (el.hasAttribute(name)) {
                val v = el.getAttribute(name).trim()
                if (v.isNotEmpty()) return v
            }
        }
        return null
    }

    private fun mergedChild(chain: List<Element>, name: String): Element? {
        for (el in chain.asReversed()) {
            val c = childElements(el, name).lastOrNull()
            if (c != null) return c
        }
        return null
    }

    private fun localName(el: Element): String = el.tagName.substringAfter(':')

    private fun attr(el: Element, name: String): String =
        try {
            el.getAttribute(name).orEmpty()
        } catch (_: Exception) {
            ""
        }

    private fun childElements(parent: Element, name: String): List<Element> {
        val out = ArrayList<Element>()
        val nodes = parent.childNodes
        for (i in 0 until nodes.length) {
            val child = nodes.item(i) as? Element ?: continue
            if (localName(child) == name) out += child
        }
        return out
    }

    private fun documentElements(root: Element): List<Element> {
        val out = ArrayList<Element>()
        fun walk(el: Element) {
            out += el
            val nodes = el.childNodes
            for (i in 0 until nodes.length) {
                val child = nodes.item(i) as? Element ?: continue
                walk(child)
            }
        }
        walk(root)
        return out
    }

    private fun removeDirectChildren(parent: Element, name: String) {
        for (c in childElements(parent, name)) parent.removeChild(c)
    }

    private fun parseSecurely(xml: ByteArray): Document? = try {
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
        builder.setEntityResolver { _, _ -> InputSource(ByteArrayInputStream(ByteArray(0))) }
        builder.parse(InputSource(ByteArrayInputStream(xml)))
    } catch (_: Exception) {
        null
    }

    private fun trySetFeature(factory: DocumentBuilderFactory, name: String, value: Boolean) {
        try {
            factory.setFeature(name, value)
        } catch (_: Exception) {
        }
    }

    private fun serialize(doc: Document): ByteArray? = try {
        val factory = TransformerFactory.newInstance()
        try {
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        } catch (_: Exception) {
        }
        try {
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        } catch (_: Exception) {
        }
        try {
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "")
        } catch (_: Exception) {
        }
        val transformer = factory.newTransformer()
        transformer.setOutputProperty(OutputKeys.ENCODING, "UTF-8")
        transformer.setOutputProperty(OutputKeys.INDENT, "no")
        val out = ByteArrayOutputStream()
        transformer.transform(DOMSource(doc), StreamResult(out))
        out.toByteArray()
    } catch (_: Exception) {
        null
    }
}
