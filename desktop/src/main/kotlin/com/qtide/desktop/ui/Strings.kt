package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.desktop.data.DesktopSettings
import java.util.Locale

/**
 * Tiny two-language string table for the desktop control panel (English default, Turkish
 * optional — the same languages the Android app ships). Keys are grouped by screen; every
 * entry is `key to (english to turkish)`.
 */
object Strings {
    @Volatile
    var language: String = "en"

    private val table: Map<String, Pair<String, String>> = mapOf(
        // ---- shell -----------------------------------------------------------------------
        "app.subtitle" to ("Music account bridge" to "Müzik hesabı köprüsü"),
        "nav.server" to ("Server" to "Sunucu"),
        "nav.services" to ("Services" to "Servisler"),
        "nav.addons" to ("Add-ons" to "Eklentiler"),
        "nav.settings" to ("Settings" to "Ayarlar"),
        "nav.logs" to ("Logs" to "Günlükler"),
        "common.copy" to ("Copy" to "Kopyala"),
        "common.copied" to ("Copied" to "Kopyalandı"),
        "common.signIn" to ("Sign in…" to "Giriş yap…"),
        "common.signOut" to ("Sign out" to "Çıkış yap"),
        "common.verify" to ("Verify" to "Doğrula"),
        "common.cancel" to ("Cancel" to "İptal"),
        "common.close" to ("Close" to "Kapat"),
        "common.apply" to ("Apply" to "Uygula"),
        "common.open" to ("Open" to "Aç"),
        "common.working" to ("Working…" to "Çalışıyor…"),
        "common.yes" to ("Yes" to "Evet"),
        "common.no" to ("No" to "Hayır"),
        "status.pythonReady" to ("Python %s · ready" to "Python %s · hazır"),
        "status.pythonNotReady" to ("Python runtime not set up" to "Python çalışma zamanı kurulmadı"),

        // ---- server ----------------------------------------------------------------------
        "server.title" to ("Server" to "Sunucu"),
        "server.subtitle" to ("Local HTTP bridge for Mochy, BitChord and LastWave." to "Mochy, BitChord ve LastWave için yerel HTTP köprüsü."),
        "server.status.running" to ("Server running" to "Sunucu çalışıyor"),
        "server.status.stopped" to ("Server stopped" to "Sunucu durduruldu"),
        "server.status.starting" to ("Starting…" to "Başlatılıyor…"),
        "server.status.portBusy" to ("Port %d is busy" to "Port %d kullanımda"),
        "server.status.error" to ("Server error: %s" to "Sunucu hatası: %s"),
        "server.status.runningDetail" to ("Listening on %s:%d · loopback only" to "%s:%d üzerinde dinliyor · yalnızca yerel"),
        "server.status.runningDetailLan" to ("Listening on %s:%d · LAN sharing is on" to "%s:%d üzerinde dinliyor · LAN paylaşımı açık"),
        "server.status.stoppedDetail" to ("Press Start to serve your accounts on 127.0.0.1:%d." to "Hesaplarınızı 127.0.0.1:%d üzerinde sunmak için Başlat'a basın."),
        "server.portBusyDetail" to ("Another app is using this port. Close it or pick another port in Settings." to "Bu portu başka bir uygulama kullanıyor. Kapatın veya Ayarlar'dan başka bir port seçin."),
        "server.errorDetail" to ("The server could not start. Check the Logs tab for details." to "Sunucu başlatılamadı. Ayrıntılar için Günlükler sekmesine bakın."),
        "server.start" to ("Start server" to "Sunucuyu başlat"),
        "server.stop" to ("Stop server" to "Sunucuyu durdur"),
        "server.restart" to ("Restart" to "Yeniden başlat"),
        "server.linksPage" to ("Open links page" to "Bağlantı sayfasını aç"),
        "server.address" to ("Local address" to "Yerel adres"),
        "server.lanAddress" to ("LAN address" to "LAN adresi"),
        "server.lanOff" to ("LAN sharing is off — only this PC can connect." to "LAN paylaşımı kapalı — yalnızca bu bilgisayar bağlanabilir."),
        "server.lanOn" to ("LAN sharing is on — links use %s." to "LAN paylaşımı açık — bağlantılar %s adresini kullanır."),
        "server.lanNoNetwork" to ("LAN sharing is on, but no Wi-Fi/Ethernet address was found." to "LAN paylaşımı açık, ancak Wi-Fi/Ethernet adresi bulunamadı."),
        "server.linksPageHint" to ("http://%s/ lists every add-on link with a Copy button (works in any browser on this PC)." to "http://%s/ adresi tüm eklenti bağlantılarını Kopyala düğmesiyle listeler (bu bilgisayardaki her tarayıcıda açılır)."),
        "server.stats" to ("Session statistics" to "Oturum istatistikleri"),
        "server.stat.uptime" to ("Uptime" to "Çalışma süresi"),
        "server.stat.requests" to ("Requests" to "İstek"),
        "server.stat.failed" to ("Failed" to "Hatalı"),
        "server.stat.sent" to ("Sent" to "Gönderilen"),
        "server.stat.active" to ("Active" to "Aktif"),
        "server.lastRequest" to ("Last request" to "Son istek"),
        "server.lastRequest.none" to ("No requests yet" to "Henüz istek yok"),
        "server.perService" to ("Per service" to "Servislere göre"),
        "server.col.service" to ("Service" to "Servis"),
        "server.col.requests" to ("Requests" to "İstek"),
        "server.col.failed" to ("Failed" to "Hatalı"),
        "server.col.sent" to ("Sent" to "Gönderilen"),
        "server.col.delivered" to ("Last delivered stream" to "Son sunulan akış"),
        "server.demoBanner" to ("Demo mode: dummy backends (embedded test tone). Sign-in is disabled." to "Demo modu: sahte arka uçlar (gömülü test sesi). Giriş devre dışı."),
        "server.started" to ("Server started on port %d" to "Sunucu %d portunda başladı"),
        "server.stopped" to ("Server stopped" to "Sunucu durduruldu"),
        "server.startFailed" to ("Could not start the server: %s" to "Sunucu başlatılamadı: %s"),

        // ---- services --------------------------------------------------------------------
        "services.title" to ("Services" to "Servisler"),
        "services.subtitle" to ("%1\$d of %2\$d connected" to "%2\$d servisten %1\$d tanesi bağlı"),
        "services.signedIn" to ("Signed in" to "Giriş yapıldı"),
        "services.notSignedIn" to ("Not signed in" to "Giriş yapılmadı"),
        "services.demo" to ("Demo backend" to "Demo arka uç"),
        "services.verifyOk" to ("Session verified: %s" to "Oturum doğrulandı: %s"),
        "services.verifyFailed" to ("Verification failed: %s" to "Doğrulama başarısız: %s"),
        "services.verifiedToast" to ("Session verified" to "Oturum doğrulandı"),
        "services.signOutTitle" to ("Sign out" to "Çıkış yap"),
        "services.signOutText" to ("Remove the %s account from Qtide?" to "%s hesabı Qtide'dan kaldırılsın mı?"),
        "services.signOutAction" to ("Remove" to "Kaldır"),
        "services.signedOut" to ("%s account removed" to "%s hesabı kaldırıldı"),
        "services.none" to ("No accounts yet. Sign in to the services you use." to "Henüz hesap yok. Kullandığınız servislere giriş yapın."),
        "services.appleSession" to ("Hiro session: %s" to "Hiro oturumu: %s"),
        "services.appleSessionNone" to ("no session" to "oturum yok"),
        "services.appleSessionActive" to ("signed in (%s)" to "giriş yapıldı (%s)"),

        // ---- add-ons ---------------------------------------------------------------------
        "addons.title" to ("Add-ons" to "Eklentiler"),
        "addons.subtitle" to ("Paste these links into Mochy, BitChord or LastWave." to "Bu bağlantıları Mochy, BitChord veya LastWave'e yapıştırın."),
        "addons.serverStopped" to ("Server is stopped — start it from the Server tab. Links below use the configured port %d." to "Sunucu durduruldu — Sunucu sekmesinden başlatın. Aşağıdaki bağlantılar ayarlı %d portunu kullanır."),
        "addons.targets" to ("Target apps" to "Hedef uygulamalar"),
        "addons.mochyHint" to ("Mochy → Settings → Security & privacy → Allow HTTP must be on. Then Settings → Modules → Add a module → paste the link." to "Mochy → Settings → Security & privacy → Allow HTTP açık olmalı. Sonra Settings → Modules → Add a module → bağlantıyı yapıştırın."),
        "addons.bitchordHint" to ("BitChord → Settings → Sources → Add an addon → paste the link or the share code." to "BitChord → Settings → Sources → Add an addon → bağlantıyı veya paylaşım kodunu yapıştırın."),
        "addons.lastwaveHint" to ("LastWave → Settings → Sources → Add addon → paste the link." to "LastWave → Settings → Sources → Add addon → bağlantıyı yapıştırın."),
        "addons.shareCode" to ("Share code" to "Paylaşım kodu"),
        "addons.notConnected" to ("%s isn't connected. Links appear here after you sign in." to "%s bağlı değil. Giriş yaptıktan sonra bağlantılar burada görünür."),
        "addons.none" to ("No signed-in services yet. Sign in from the Services tab." to "Henüz giriş yapılmış servis yok. Servisler sekmesinden giriş yapın."),
        "addons.linksPageHint" to ("Open http://%s/ in a browser to see every link with a Copy button." to "Tüm bağlantıları Kopyala düğmesiyle görmek için tarayıcıda http://%s/ adresini açın."),
        "addons.copied" to ("%s copied" to "%s kopyalandı"),

        // ---- settings --------------------------------------------------------------------
        "settings.title" to ("Settings" to "Ayarlar"),
        "settings.server" to ("Server" to "Sunucu"),
        "settings.port" to ("Server port" to "Sunucu portu"),
        "settings.portNote" to ("Port your add-ons connect to. If it is taken, the server moves to the next free port automatically." to "Eklentilerinizin bağlandığı port. Doluysa sunucu otomatik olarak sıradaki boş porta geçer."),
        "settings.portInvalid" to ("Enter a number between 1024 and 65535." to "1024 ile 65535 arasında bir sayı girin."),
        "settings.autostart" to ("Start server when Qtide opens" to "Qtide açıldığında sunucuyu başlat"),
        "settings.lan" to ("LAN sharing" to "LAN paylaşımı"),
        "settings.lanNote" to ("Off by default. When on, the server binds 0.0.0.0 and accepts this PC's LAN IP; links use the network address and anyone on the same network with a link can stream through this PC." to "Varsayılan olarak kapalı. Açıkken sunucu 0.0.0.0 adresine bağlanır ve bu bilgisayarın LAN IP'sini kabul eder; bağlantılar ağ adresini kullanır ve aynı ağdaki bağlantıya sahip herkes bu bilgisayar üzerinden akış alabilir."),
        "settings.idle" to ("Stop server when idle" to "Boştayken sunucuyu durdur"),
        "settings.idleNote" to ("Stops the server after this long without requests; active requests, transfers and downloads keep it running." to "Bu süre boyunca istek gelmezse sunucuyu durdurur; aktif istekler, transferler ve indirmeler sunucuyu çalışır tutar."),
        "settings.minutes" to ("%d minutes" to "%d dakika"),
        "settings.never" to ("Never" to "Asla"),
        "settings.bitchordAuth" to ("BitChord authentication (experimental)" to "BitChord kimlik doğrulaması (deneysel)"),
        "settings.bitchordAuthNote" to ("Off by default. When on, BitChord search/stream requests require signature verification; Mochy is not affected." to "Varsayılan olarak kapalı. Açıkken BitChord arama/akış istekleri imza doğrulaması ister; Mochy etkilenmez."),
        "settings.cache" to ("Cache" to "Önbellek"),
        "settings.cacheMaxMb" to ("Max size (MB)" to "En büyük boyut (MB)"),
        "settings.cacheMaxFiles" to ("Max files" to "En fazla dosya"),
        "settings.cacheUsage" to ("%s of %s used" to "%s / %s kullanılıyor"),
        "settings.clearCache" to ("Clear cache" to "Önbelleği temizle"),
        "settings.clearCacheConfirm" to ("Delete all cached audio files?" to "Önbellekteki tüm ses dosyaları silinsin mi?"),
        "settings.cacheCleared" to ("Cache cleared (%d files)" to "Önbellek temizlendi (%d dosya)"),
        "settings.general" to ("General" to "Genel"),
        "settings.explicit" to ("Explicit / clean versions" to "Explicit / clean sürümler"),
        "settings.explicitFirst" to ("Explicit first" to "Önce explicit"),
        "settings.cleanFirst" to ("Clean first" to "Önce clean"),
        "settings.explicitAny" to ("No preference" to "Fark etmez"),
        "settings.language" to ("Language" to "Dil"),
        "settings.theme" to ("Theme" to "Tema"),
        "settings.themeSystem" to ("System" to "Sistem"),
        "settings.themeLight" to ("Light" to "Açık"),
        "settings.themeDark" to ("Dark" to "Koyu"),
        "settings.logFile" to ("Write to log file" to "Günlük dosyasına yaz"),
        "settings.python" to ("Python runtime (Appel Music & Amazin Music)" to "Python çalışma zamanı (Appel Music ve Amazin Music)"),
        "settings.pythonNote" to ("Appel Music (Hiro) and Amazin Music run as local Python bridges inside a CPython 3.13 subprocess." to "Appel Music (Hiro) ve Amazin Music yerel Python köprüleri olarak bir CPython 3.13 alt sürecinde çalışır."),
        "settings.pythonReady" to ("Ready · Python %s · %s" to "Hazır · Python %s · %s"),
        "settings.pythonMissing" to ("Python %s found, but packages are missing: %s" to "Python %s bulundu, ancak paketler eksik: %s"),
        "settings.pythonNotFound" to ("Python 3 was not found (3.13 recommended). Install 64-bit Python or set QTIDE_PYTHON." to "Python 3 bulunamadı (3.13 önerilir). 64 bit Python kurun veya QTIDE_PYTHON ayarlayın."),
        "settings.pythonChecking" to ("Checking Python runtime…" to "Python çalışma zamanı denetleniyor…"),
        "settings.pythonSetup" to ("Set up Python environment" to "Python ortamını kur"),
        "settings.pythonSetupRunning" to ("Setting up the Python environment…" to "Python ortamı kuruluyor…"),
        "settings.pythonSetupDone" to ("Python runtime ready." to "Python çalışma zamanı hazır."),
        "settings.pythonSetupFailed" to ("Python setup failed — see the output above." to "Python kurulumu başarısız — yukarıdaki çıktıya bakın."),
        "settings.pythonSetupAlready" to ("The Python environment is already ready." to "Python ortamı zaten hazır."),
        "settings.openData" to ("Open data folder" to "Veri klasörünü aç"),
        "settings.dataDir" to ("Data folder: %s" to "Veri klasörü: %s"),
        "settings.about" to ("About" to "Hakkında"),
        "settings.aboutText" to ("Qtide %s · Windows desktop build · AGPLv3" to "Qtide %s · Windows masaüstü sürümü · AGPLv3"),
        "settings.aboutNote" to ("Your accounts stay on this PC. Secrets are encrypted with Windows DPAPI; logs mask secrets." to "Hesaplarınız bu bilgisayarda kalır. Gizli bilgiler Windows DPAPI ile şifrelenir; günlükler gizli değerleri maskeler."),
        "settings.portChanged" to ("Server port set to %d" to "Sunucu portu %d olarak ayarlandı"),
        "settings.portRestarted" to ("Server restarted on port %d" to "Sunucu %d portunda yeniden başlatıldı"),

        // ---- logs ------------------------------------------------------------------------
        "logs.title" to ("Logs" to "Günlükler"),
        "logs.subtitle" to ("Masked application and request log (pathKey, tokens and passwords are replaced with ***)." to "Maskelenmiş uygulama ve istek günlüğü (pathKey, token ve parolalar *** ile değiştirilir)."),
        "logs.clear" to ("Clear logs" to "Günlükleri temizle"),
        "logs.copy" to ("Copy logs" to "Günlükleri kopyala"),
        "logs.openFile" to ("Open log file" to "Günlük dosyasını aç"),
        "logs.empty" to ("No log entries yet" to "Henüz günlük kaydı yok"),
        "logs.col.time" to ("Time" to "Saat"),
        "logs.col.level" to ("Level" to "Düzey"),
        "logs.col.tag" to ("Tag" to "Etiket"),
        "logs.col.message" to ("Message" to "Mesaj"),

        // ---- sign-in: shared -------------------------------------------------------------
        "signin.working" to ("Signing in…" to "Giriş yapılıyor…"),
        "signin.done" to ("Signed in: %s" to "Giriş yapıldı: %s"),

        // ---- sign-in: Deeza --------------------------------------------------------------
        "signin.deezer.title" to ("Deeza sign-in" to "Deeza girişi"),
        "signin.deezer.email" to ("E-mail" to "E-posta"),
        "signin.deezer.password" to ("Password" to "Parola"),
        "signin.deezer.submit" to ("Sign in" to "Giriş yap"),
        "signin.deezer.hint" to ("Your password is only sent to Deeza and never stored." to "Parolanız yalnızca Deeza'ya gönderilir ve hiçbir zaman saklanmaz."),
        "signin.deezer.arlSection" to ("ARL fallback" to "ARL yedeği"),
        "signin.deezer.arlHint" to ("If Deeza blocks password sign-in (captcha, 2FA or bot check), sign in at deezer.com in your browser, open DevTools → Application → Cookies, copy the value of the arl cookie and paste it here." to "Deeza parola ile girişi engellerse (captcha, 2FA veya bot kontrolü), tarayıcıda deezer.com'a giriş yapın, DevTools → Application → Cookies bölümünden arl çerezini kopyalayıp buraya yapıştırın."),
        "signin.deezer.arlLabel" to ("ARL cookie" to "ARL çerezi"),
        "signin.deezer.arlSubmit" to ("Sign in with ARL" to "ARL ile giriş yap"),
        "signin.deezer.credentialsRequired" to ("Enter your Deeza e-mail and password." to "Deeza e-postanızı ve parolanızı girin."),
        "signin.deezer.arlRequired" to ("Paste the Deeza ARL cookie first." to "Önce Deeza ARL çerezini yapıştırın."),
        "signin.deezer.stage" to ("Signing in… (%s)" to "Giriş yapılıyor… (%s)"),
        "signin.deezer.stage.auth" to ("opening sign-in page" to "giriş sayfası açılıyor"),
        "signin.deezer.stage.password" to ("checking password" to "parola denetleniyor"),
        "signin.deezer.stage.arl" to ("fetching session" to "oturum alınıyor"),

        // ---- sign-in: Kobuz --------------------------------------------------------------
        "signin.qobuz.title" to ("Kobuz sign-in" to "Kobuz girişi"),
        "signin.qobuz.tokenLabel" to ("Kobuz user token" to "Kobuz kullanıcı token'ı"),
        "signin.qobuz.tokenHint" to ("Sign in to play.qobuz.com in your browser, open DevTools → Network, copy the value of the X-User-Auth-Token request header and paste it here." to "Tarayıcıda play.qobuz.com'a giriş yapın, DevTools → Network bölümünden X-User-Auth-Token istek başlığının değerini kopyalayıp buraya yapıştırın."),
        "signin.qobuz.pairLabel" to ("app id:secret (optional)" to "app id:secret (isteğe bağlı)"),
        "signin.qobuz.pairHint" to ("Leave blank to use the built-in app id and secret." to "Yerleşik app id ve secret'ı kullanmak için boş bırakın."),
        "signin.qobuz.submit" to ("Save token" to "Token'ı kaydet"),
        "signin.qobuz.privacy" to ("The token works like a password; it is stored encrypted on this PC only." to "Token bir parola gibi çalışır; yalnızca bu bilgisayarda şifreli olarak saklanır."),
        "signin.qobuz.tokenRequired" to ("Paste a Kobuz user token first." to "Önce Kobuz kullanıcı token'ını yapıştırın."),

        // ---- sign-in: Tydal --------------------------------------------------------------
        "signin.tidal.title" to ("Tydal sign-in" to "Tydal girişi"),
        "signin.tidal.intro" to ("Get a code, open link.tidal.com in your browser and approve the device." to "Bir kod alın, tarayıcıda link.tidal.com adresini açın ve cihazı onaylayın."),
        "signin.tidal.getCode" to ("Get Tydal code" to "Tydal kodu al"),
        "signin.tidal.codeLabel" to ("Your code" to "Kodunuz"),
        "signin.tidal.openLink" to ("Open link.tidal.com" to "link.tidal.com adresini aç"),
        "signin.tidal.waiting" to ("Waiting for approval… (expires in %s)" to "Onay bekleniyor… (%s içinde sona erer)"),
        "signin.tidal.tokenSection" to ("Refresh token fallback" to "Refresh token yedeği"),
        "signin.tidal.tokenLabel" to ("Tydal refresh token" to "Tydal refresh token'ı"),
        "signin.tidal.tokenSubmit" to ("Sign in with token" to "Token ile giriş yap"),
        "signin.tidal.expired" to ("The code expired. Request a new one." to "Kodun süresi doldu. Yeni bir kod isteyin."),
        "signin.tidal.denied" to ("The sign-in request was denied." to "Giriş isteği reddedildi."),
        "signin.tidal.recent" to ("Tydal asked us to wait a few seconds before requesting a new code." to "Tydal yeni kod istemeden önce birkaç saniye beklememizi istedi."),
        "signin.tidal.tokenRequired" to ("Paste a Tydal refresh token first." to "Önce Tydal refresh token'ını yapıştırın."),

        // ---- sign-in: Appel Music --------------------------------------------------------
        "signin.apple.title" to ("Appel Music sign-in" to "Appel Music girişi"),
        "signin.apple.email" to ("Appel ID e-mail" to "Appel ID e-postası"),
        "signin.apple.password" to ("Password" to "Parola"),
        "signin.apple.hint" to ("Uses the embedded Hiro runtime (Python). Your password and 2FA code are only sent to Apple and never stored." to "Gömülü Hiro çalışma zamanını (Python) kullanır. Parolanız ve 2FA kodunuz yalnızca Apple'a gönderilir ve hiçbir zaman saklanmaz."),
        "signin.apple.submit" to ("Sign in" to "Giriş yap"),
        "signin.apple.verify" to ("Verify code" to "Kodu doğrula"),
        "signin.apple.codeLabel" to ("6-digit verification code" to "6 haneli doğrulama kodu"),
        "signin.apple.twoFactor" to ("Appel Music sent a verification code to your devices. Enter it below." to "Appel Music cihazlarınıza bir doğrulama kodu gönderdi. Aşağıya girin."),
        "signin.apple.working" to ("Signing in to Appel Music…" to "Appel Music'e giriş yapılıyor…"),
        "signin.apple.verifying" to ("Verifying code…" to "Kod doğrulanıyor…"),
        "signin.apple.credentialsRequired" to ("Enter your Appel ID e-mail and password." to "Appel ID e-postanızı ve parolanızı girin."),
        "signin.apple.codeInvalid" to ("Enter the 6-digit verification code." to "6 haneli doğrulama kodunu girin."),
        "signin.apple.detail" to ("Details: %s" to "Ayrıntı: %s"),

        // ---- sign-in: Amazin Music -------------------------------------------------------
        "signin.amazon.title" to ("Amazin Music sign-in" to "Amazin Music girişi"),
        "signin.amazon.country" to ("Marketplace" to "Pazar yeri"),
        "signin.amazon.open" to ("Open Amazin sign-in page" to "Amazin giriş sayfasını aç"),
        "signin.amazon.openHint" to ("Your browser opens Amazon's sign-in page. After signing in, copy the full address bar URL of the page you land on (it contains openid.oa2.authorization_code) and paste it below." to "Tarayıcınız Amazon'un giriş sayfasını açar. Giriş yaptıktan sonra açılan sayfanın adres çubuğundaki URL'nin tamamını (openid.oa2.authorization_code içerir) kopyalayıp aşağıya yapıştırın."),
        "signin.amazon.callbackLabel" to ("Callback URL (maplanding page)" to "Geri dönüş URL'si (maplanding sayfası)"),
        "signin.amazon.finish" to ("Finish sign-in" to "Girişi tamamla"),
        "signin.amazon.restart" to ("New sign-in URL" to "Yeni giriş URL'si"),
        "signin.amazon.browserFailed" to ("Could not open the browser. Copy this URL manually: %s" to "Tarayıcı açılamadı. Bu URL'yi elle kopyalayın: %s"),
        "signin.amazon.starting" to ("Preparing sign-in URL…" to "Giriş URL'si hazırlanıyor…"),
        "signin.amazon.countriesFailed" to ("Could not load the marketplace list. Check your connection and try again." to "Pazar yeri listesi yüklenemedi. Bağlantınızı denetleyip tekrar deneyin."),
        "signin.amazon.callbackRequired" to ("Paste the full callback URL first." to "Önce geri dönüş URL'sinin tamamını yapıştırın."),
        "signin.amazon.finishing" to ("Finishing sign-in…" to "Giriş tamamlanıyor…"),
    )

    fun t(key: String, vararg args: Any?): String {
        val pair = table[key] ?: return if (args.isEmpty()) key else "$key ${args.joinToString(" ")}"
        val pattern = if (language == DesktopSettings.sanitizeLanguage("tr")) pair.second else pair.first
        if (args.isEmpty()) return pattern
        return try {
            String.format(Locale.forLanguageTag(if (language == "tr") "tr-TR" else "en-US"), pattern, *args)
        } catch (e: Exception) {
            pattern
        }
    }

    /** Localized one-line description for each service card. */
    fun serviceDescription(service: Service): String = when (service) {
        Service.DEEZER -> if (language == "tr") "Kendi Deeza hesabınız — HiFi planda FLAC." else "Your own Deeza account — FLAC on a HiFi plan."
        Service.QOBUZ -> if (language == "tr") "Kendi Kobuz hesabınız — Hi-Res ve CD kalitesinde FLAC." else "Your own Kobuz account — Hi-Res and CD-quality FLAC."
        Service.TIDAL -> if (language == "tr") "Kendi Tydal hesabınız — Hi-Res, CD ve Dolby Atmos." else "Your own Tydal account — Hi-Res, CD and Dolby Atmos."
        Service.APPLE -> if (language == "tr") "Kendi Appel Music hesabınız — Hi-Res ALAC, Lossless ve Dolby Atmos (Hiro)." else "Your own Appel Music account — Hi-Res ALAC, Lossless and Dolby Atmos (Hiro)."
        Service.AMAZON -> if (language == "tr") "Kendi Amazin Music hesabınız — HD/UHD FLAC, SD/LD ve Dolby Atmos." else "Your own Amazin Music account — HD/UHD FLAC, SD/LD and Dolby Atmos."
    }
}
