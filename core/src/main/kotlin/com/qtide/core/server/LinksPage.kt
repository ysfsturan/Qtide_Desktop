package com.qtide.core.server

import com.qtide.core.model.Service
import com.qtide.core.util.UrlCodec

/**
 * The small HTML page served at `http://<host>:<port>/` (no path key required): it lists the
 * Mochy, BitChord and LastWave links for every service, built from the validated `Host` of the
 * request so a browser on the LAN gets LAN links. The page contains the `pathKey`, so it is
 * only reachable from hosts the server already accepts (`127.0.0.1` always, the phone's own
 * LAN IP only while LAN sharing binds `0.0.0.0`).
 */
object LinksPage {
    const val CONTENT_TYPE: String = "text/html; charset=utf-8"

    fun response(base: String, pathKey: String, language: String, version: String): HttpResponse =
        HttpResponse.bytes(
            status = 200,
            contentType = CONTENT_TYPE,
            bytes = render(base, pathKey, language, version).toByteArray(Charsets.UTF_8),
            extraHeaders = mapOf(
                "Cache-Control" to "no-store",
                "Referrer-Policy" to "no-referrer",
                "X-Content-Type-Options" to "nosniff",
                "X-Frame-Options" to "DENY",
                "Content-Security-Policy" to "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'",
            ),
        )

    fun mochyLink(base: String, pathKey: String, service: Service): String =
        "$base/$pathKey/${service.slug}"

    fun bitchordLink(base: String, pathKey: String, service: Service): String =
        "$base/$pathKey/bc/${service.slug}"

    fun lastwaveLink(base: String, pathKey: String, service: Service): String =
        "$base/$pathKey/lw/${service.slug}"

    fun render(base: String, pathKey: String, language: String, version: String): String {
        val tr = language.trim().lowercase().startsWith("tr")
        val t = if (tr) Tr else En
        val safeBase = escapeHtml(base)
        val safeVersion = escapeHtml(version)
        val sb = StringBuilder(8192)
        sb.append("<!DOCTYPE html>\n")
        sb.append("<html lang=\"").append(if (tr) "tr" else "en").append("\">\n<head>\n")
        sb.append("<meta charset=\"utf-8\">\n")
        sb.append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n")
        sb.append("<meta name=\"robots\" content=\"noindex\">\n")
        sb.append("<meta name=\"referrer\" content=\"no-referrer\">\n")
        sb.append("<title>").append(escapeHtml(t.title)).append("</title>\n")
        sb.append("<style>\n").append(CSS).append("</style>\n</head>\n<body>\n<main>\n")
        sb.append("<header class=\"head\">\n<h1>").append(escapeHtml(t.title)).append("</h1>\n")
        sb.append("<p class=\"lead\">").append(escapeHtml(t.lead)).append("</p>\n")
        sb.append("<p class=\"warn\">").append(escapeHtml(t.warning)).append("</p>\n")
        sb.append("<p class=\"meta\">Qtide ").append(safeVersion).append(" · ").append(safeBase).append("</p>\n")
        sb.append("</header>\n")

        var id = 0
        fun row(label: String, value: String) {
            id++
            val codeId = "v$id"
            sb.append("<li><span class=\"name\">").append(escapeHtml(label)).append("</span>")
            sb.append("<code id=\"").append(codeId).append("\">").append(escapeHtml(value)).append("</code>")
            sb.append("<button type=\"button\" class=\"copy\" data-copy=\"").append(codeId).append("\">")
                .append(escapeHtml(t.copy)).append("</button></li>\n")
        }

        sb.append("<section class=\"card\">\n<h2>Mochy</h2>\n")
        sb.append("<p class=\"hint\">").append(escapeHtml(t.mochyHint)).append("</p>\n<ul class=\"links\">\n")
        for (s in Service.entries) row(s.brandName, mochyLink(base, pathKey, s))
        sb.append("</ul>\n</section>\n")

        sb.append("<section class=\"card\">\n<h2>BitChord</h2>\n")
        sb.append("<p class=\"hint\">").append(escapeHtml(t.bitchordHint)).append("</p>\n<ul class=\"links\">\n")
        for (s in Service.entries) {
            val link = bitchordLink(base, pathKey, s)
            row(s.brandName, link)
            row("${s.brandName} · ${t.shareCode}", UrlCodec.shareCode(link))
        }
        sb.append("</ul>\n</section>\n")

        sb.append("<section class=\"card\">\n<h2>LastWave</h2>\n")
        sb.append("<p class=\"hint\">").append(escapeHtml(t.lastwaveHint)).append("</p>\n<ul class=\"links\">\n")
        for (s in Service.entries) row(s.brandName, lastwaveLink(base, pathKey, s))
        sb.append("</ul>\n</section>\n")

        sb.append("<footer>").append(escapeHtml(t.footer)).append("</footer>\n")
        sb.append("</main>\n<script>\n")
        sb.append("(function(){var copied=").append(jsString(t.copied)).append(";")
        sb.append("document.addEventListener('click',function(e){")
        sb.append("var b=e.target.closest?e.target.closest('button.copy'):null;if(!b)return;")
        sb.append("var el=document.getElementById(b.getAttribute('data-copy'));if(!el)return;")
        sb.append("var text=el.textContent;var label=b.textContent;")
        sb.append("function ok(){b.textContent=copied;b.classList.add('done');setTimeout(function(){b.textContent=label;b.classList.remove('done');},1500);}")
        sb.append("function fallback(){var ta=document.createElement('textarea');ta.value=text;ta.setAttribute('readonly','');ta.style.position='fixed';ta.style.opacity='0';document.body.appendChild(ta);ta.select();try{document.execCommand('copy');ok();}catch(err){}document.body.removeChild(ta);}")
        sb.append("if(navigator.clipboard&&navigator.clipboard.writeText){navigator.clipboard.writeText(text).then(ok,fallback);}else{fallback();}")
        sb.append("});})();\n</script>\n</body>\n</html>\n")
        return sb.toString()
    }

    private fun escapeHtml(value: String): String = buildString(value.length + 16) {
        for (c in value) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(c)
            }
        }
    }

    private fun jsString(value: String): String = buildString(value.length + 8) {
        append('"')
        for (c in value) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                else -> append(c)
            }
        }
        append('"')
    }

    private class Texts(
        val title: String,
        val lead: String,
        val warning: String,
        val mochyHint: String,
        val bitchordHint: String,
        val lastwaveHint: String,
        val shareCode: String,
        val copy: String,
        val copied: String,
        val footer: String,
    )

    private val En = Texts(
        title = "Qtide — add-on links",
        lead = "All links served by this phone, built from the address you opened this page with. Open it on the device you want to connect (same Wi‑Fi/Ethernet network) and copy the link for the app you use.",
        warning = "These links include your private path key. Anyone on this network who opens this page or has a link can stream through this phone. Keep LAN sharing off on public Wi‑Fi.",
        mochyHint = "Mochy → Settings → Modules → Add a module",
        bitchordHint = "BitChord → Settings → Sources → Add an addon (on mobile you can paste the share code instead of the URL)",
        lastwaveHint = "Desktop LastWave → Settings → Sources → Add addon · Android LastWave → Provider Modules → Addon URL → Test connection",
        shareCode = "share code",
        copy = "Copy",
        copied = "Copied",
        footer = "Generated by Qtide on this phone. Nothing leaves your network.",
    )

    private val Tr = Texts(
        title = "Qtide — eklenti bağlantıları",
        lead = "Bu telefonun sunduğu tüm bağlantılar, bu sayfayı açtığın adres kullanılarak oluşturuldu. Bağlanmak istediğin cihazda (aynı Wi‑Fi/Ethernet ağında) aç ve kullandığın uygulamanın bağlantısını kopyala.",
        warning = "Bu bağlantılar özel path key'ini içerir. Aynı ağda bu sayfayı açan ya da bir bağlantıya sahip olan herkes bu telefon üzerinden yayın yapabilir. Herkese açık Wi‑Fi'da LAN paylaşımını kapalı tut.",
        mochyHint = "Mochy → Settings → Modules → Add a module",
        bitchordHint = "BitChord → Settings → Sources → Add an addon (mobilde URL yerine paylaşım kodunu yapıştırabilirsin)",
        lastwaveHint = "Masaüstü LastWave → Settings → Sources → Add addon · Android LastWave → Provider Modules → Addon URL → Test connection",
        shareCode = "paylaşım kodu",
        copy = "Kopyala",
        copied = "Kopyalandı",
        footer = "Bu telefonunda Qtide tarafından oluşturuldu. Hiçbir veri ağının dışına çıkmaz.",
    )

    private val CSS = """
    :root { color-scheme: light dark; --bg:#f6f4fb; --card:#ffffff; --fg:#1c1b1f; --muted:#5d5a66; --line:#e3dfec; --accent:#6b4fd8; --warn-bg:#fff4e5; --warn-fg:#6b3d00; --code:#f1eef8; }
    @media (prefers-color-scheme: dark) { :root { --bg:#121116; --card:#1c1b22; --fg:#e8e5ef; --muted:#aaa5b8; --line:#2e2b38; --accent:#b7a4ff; --warn-bg:#3a2a12; --warn-fg:#ffd9a3; --code:#25232e; } }
    * { box-sizing: border-box; }
    body { margin:0; background:var(--bg); color:var(--fg); font:15px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,sans-serif; }
    main { max-width: 880px; margin: 0 auto; padding: 24px 16px 48px; }
    .head h1 { margin: 8px 0 6px; font-size: 1.6rem; letter-spacing: -0.01em; }
    .lead { margin: 0 0 10px; color: var(--muted); }
    .warn { margin: 0 0 8px; padding: 10px 12px; border-radius: 10px; background: var(--warn-bg); color: var(--warn-fg); font-size: 0.92rem; }
    .meta { margin: 0; color: var(--muted); font-size: 0.85rem; }
    .card { margin-top: 20px; background: var(--card); border: 1px solid var(--line); border-radius: 16px; padding: 16px; }
    .card h2 { margin: 0 0 4px; font-size: 1.15rem; }
    .hint { margin: 0 0 12px; color: var(--muted); font-size: 0.9rem; }
    .links { list-style: none; margin: 0; padding: 0; display: grid; gap: 8px; }
    .links li { display: grid; grid-template-columns: minmax(90px, 150px) 1fr auto; gap: 8px; align-items: center; padding: 8px 10px; border: 1px solid var(--line); border-radius: 10px; }
    .name { font-weight: 600; font-size: 0.9rem; }
    code { display: block; padding: 5px 8px; border-radius: 7px; background: var(--code); font: 0.85rem/1.4 ui-monospace,SFMono-Regular,Consolas,monospace; overflow-wrap: anywhere; user-select: all; }
    button.copy { border: 0; border-radius: 8px; padding: 7px 12px; background: var(--accent); color: #fff; font: inherit; font-size: 0.85rem; font-weight: 600; cursor: pointer; min-width: 74px; }
    @media (prefers-color-scheme: dark) { button.copy { color: #14121a; } }
    button.copy.done { background: #2e9e6b; color: #fff; }
    footer { margin-top: 22px; color: var(--muted); font-size: 0.82rem; text-align: center; }
    @media (max-width: 640px) { .links li { grid-template-columns: 1fr; } button.copy { justify-self: start; } }
    """.trimIndent() + "\n"
}
