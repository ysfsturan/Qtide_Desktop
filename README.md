<h1 align="center">Qtide Desktop</h1>

<p align="center">
  Standalone Windows desktop music service bridge (<code>127.0.0.1:8765</code>) built with Kotlin/JVM, Swing + FlatLaf, Windows DPAPI secret storage, and a CPython 3.13 bridge.<br />
  <em>Kotlin/JVM, Swing + FlatLaf arayüzü, Windows DPAPI şifreli kimlik deposu ve CPython 3.13 köprüsü ile geliştirilmiş yerel Windows müzik servisi köprü uygulaması (<code>127.0.0.1:8765</code>).</em>
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Windows%2010%2F11-x64-0078D4?style=flat-square&logo=windows11&logoColor=white" alt="Windows 10/11 x64" />
  <img src="https://img.shields.io/badge/Kotlin-JVM%2017-7F52FF?style=flat-square&logo=kotlin&logoColor=white" alt="Kotlin JVM 17" />
  <img src="https://img.shields.io/badge/UI-Swing%20%2B%20FlatLaf-5E81AC?style=flat-square" alt="Swing + FlatLaf" />
  <img src="https://img.shields.io/badge/Python-3.13%20Bridge-3776AB?style=flat-square&logo=python&logoColor=white" alt="Python 3.13 Bridge" />
  <img src="https://img.shields.io/badge/Gradle-Multi--Module-02303A?style=flat-square&logo=gradle&logoColor=white" alt="Gradle" />
  <img src="https://img.shields.io/badge/GitHub%20Actions-Windows%20CI-2088FF?style=flat-square&logo=githubactions&logoColor=white" alt="GitHub Actions" />
  <img src="https://img.shields.io/badge/License-AGPL--3.0-3B4252?style=flat-square" alt="License: AGPL-3.0" />
</p>

<p align="center">
  <a href="#english"><img src="https://img.shields.io/badge/Language-English-5E81AC?style=flat-square" alt="English" /></a>
  <a href="#türkçe"><img src="https://img.shields.io/badge/Dil-T%C3%BCrk%C3%A7e-3B4252?style=flat-square" alt="Türkçe" /></a>
</p>

---

## English

### ✨ Features
- **Native Windows Control Panel (`:desktop`):** Swing + FlatLaf UI with **Server**, **Services**, **Add-ons**, **Settings**, and **Logs** tabs, Light/Dark/System themes, and full **English / Türkçe** localization.
- **Local Loopback &amp; Optional LAN Server (`:core`):** Serves `127.0.0.1:8765` with automatic port fallback, 32-character `pathKey` protection, idle auto-stop, and optional Host-validated LAN sharing (`0.0.0.0`).
- **Multi-Service Music Accounts:** Sign in with your own **Deeza**, **Kobuz**, **Tydal**, **Appel Music**, and **Amazin Music** accounts and expose add-on links for **Mochy**, **BitChord**, and **LastWave**.
- **Windows DPAPI Encrypted Storage:** Stores tokens and credentials encrypted per user in `%APPDATA%\Qtide\secrets.dat`, settings in `%APPDATA%\Qtide\settings.properties`, and audio cache in `%LOCALAPPDATA%\Qtide\cache` with secret-masked logs.
- **CPython 3.13 Subprocess Bridge:** Bundles the **Hiro** (Appel Music) and **Amazin Music** Python bridges behind a stdio JSON bridge with one-click virtual environment setup (`--python-setup` or *Settings → Python runtime*).
- **Windows-Safe Audio Cache:** Maps variant cache keys containing `:` (`:play`, `:atmos`, `:atmos-play`) through `AudioCache.fileName()` to valid Windows filenames.
- **Headless &amp; Demo Modes:** Run as a console-only server (`--headless`) or test locally without accounts or Python (`--demo`).

> [!NOTE]
> **BitChord Desktop (PC) Status:** Integration with the PC version of **BitChord** is currently not working due to an issue on BitChord's side.

### 📋 Prerequisites
- **Windows 10 / 11 (x64)**
- **JDK 17+** (`JAVA_HOME`, `PATH`, or Android Studio's bundled JBR — auto-detected by `Qtide.cmd`)
- **Python 3.10+ (64-bit, 3.13 recommended)** — required only for **Appel Music** and **Amazin Music** (Deeza, Kobuz, and Tydal work without Python)

### 🚀 Quick Start
```powershell
git clone https://github.com/ysfsturan/Qtide_Desktop.git
cd Qtide_Desktop

# One-click launcher: detects JDK, builds on first run, opens the desktop window
.\Qtide.cmd
```

Or build and test manually with Gradle:
```powershell
# Run core and desktop unit tests (includes offscreen UI render tests)
.\gradlew.bat :core:test :desktop:test

# Build runnable distribution -> desktop\build\install\Qtide\bin\Qtide.bat
.\gradlew.bat :desktop:installDist

# Run directly from Gradle
.\gradlew.bat :desktop:run
```

> **Python Setup (Appel Music &amp; Amazin Music):** After first launch, open **Settings → Python runtime → Set up Python environment** or run `.\Qtide.cmd --python-setup`.

| Flag | Description |
| :--- | :--- |
| `--demo` | Starts with dummy backends (embedded test tone) — no accounts or Python needed |
| `--headless` | Runs only the HTTP bridge server in the console until `Ctrl+C` |
| `--tab=<server\|services\|addons\|settings\|logs>` | Opens directly on the specified tab |
| `--python-setup` | Creates `%APPDATA%\Qtide\python-env` and installs bridge dependencies |
| `--python-check` | Prints Python interpreter, version, and package readiness |
| `--python-selftest` | Starts both Python engines and runs basic bridge checks |
| `--version` | Prints the version and exits |

### 📚 Documentation
- **[Windows Desktop Guide](docs/WINDOWS.md)** — installation, Python setup, data paths, CLI flags &amp; troubleshooting
- **[Third-Party Notices](THIRD_PARTY_NOTICES.md)** — bundled Python bridges &amp; JVM library licenses

---

## Türkçe

### ✨ Özellikler
- **Yerel Windows Kontrol Paneli (`:desktop`):** **Sunucu**, **Servisler**, **Eklentiler**, **Ayarlar** ve **Günlükler** sekmelerine sahip Swing + FlatLaf arayüzü; Açık/Koyu/Sistem temaları ve tam **Türkçe / İngilizce** dil desteği.
- **Yerel Loopback &amp; İsteğe Bağlı LAN Sunucusu (`:core`):** `127.0.0.1:8765` üzerinde otomatik port yedeklemesi, 32 karakterlik `pathKey` koruması, boşta otomatik durdurma ve isteğe bağlı Host doğrulamalı LAN paylaşımı (`0.0.0.0`).
- **Çoklu Müzik Servisi Desteği:** Kendi **Deeza**, **Kobuz**, **Tydal**, **Appel Music** ve **Amazin Music** hesaplarınızla bağlanarak **Mochy**, **BitChord** ve **LastWave** için eklenti bağlantıları üretir.
- **Windows DPAPI Şifreli Depolama:** Token ve kimlik bilgilerini kullanıcı bazlı Windows DPAPI ile `%APPDATA%\Qtide\secrets.dat` içinde şifreler; ayarları `%APPDATA%\Qtide\settings.properties`, ses önbelleğini `%LOCALAPPDATA%\Qtide\cache` altında saklar ve günlüklerde gizli verileri maskeler.
- **CPython 3.13 Alt Süreç Köprüsü:** **Hiro** (Appel Music) ve **Amazin Music** Python köprülerini stdio JSON köprüsü ile çalıştırır; tek tıkla sanal ortam kurulumu (`--python-setup` veya *Ayarlar → Python çalışma zamanı*) sunar.
- **Windows Uyumlu Ses Önbelleği:** `:` içeren önbellek anahtarlarını (`:play`, `:atmos`, `:atmos-play`) `AudioCache.fileName()` üzerinden güvenli Windows dosya adlarına dönüştürür.
- **Başsız (Headless) &amp; Demo Modları:** Arayüzsüz yalnızca sunucu olarak çalıştırılabilir (`--headless`) veya hesap/Python olmadan test edilebilir (`--demo`).

> [!NOTE]
> **BitChord PC Sürümü Hakkında:** **BitChord**'un PC (masaüstü) sürümüyle bağlantı şu anda BitChord kaynaklı bir sorun nedeniyle aktif olarak çalışmamaktadır.

### 📋 Gereksinimler
- **Windows 10 / 11 (x64)**
- **JDK 17+** (`JAVA_HOME`, `PATH` veya Android Studio içindeki JBR — `Qtide.cmd` otomatik algılar)
- **Python 3.10+ (64-bit, 3.13 önerilir)** — yalnızca **Appel Music** ve **Amazin Music** için gereklidir (Deeza, Kobuz ve Tydal Python gerektirmez)

### 🚀 Kurulum ve Hızlı Başlangıç
```powershell
git clone https://github.com/ysfsturan/Qtide_Desktop.git
cd Qtide_Desktop

# Tek tıkla başlatıcı: JDK'yı bulur, ilk çalıştırmada derler ve pencereyi açar
.\Qtide.cmd
```

Gradle ile elle derlemek ve test etmek için:
```powershell
# Çekirdek ve masaüstü birim testleri (ekran dışı arayüz render testleri dahil)
.\gradlew.bat :core:test :desktop:test

# Çalıştırılabilir dağıtımı oluştur -> desktop\build\install\Qtide\bin\Qtide.bat
.\gradlew.bat :desktop:installDist

# Doğrudan Gradle üzerinden çalıştır
.\gradlew.bat :desktop:run
```

> **Python Kurulumu (Appel Music &amp; Amazin Music):** İlk açılıştan sonra **Ayarlar → Python çalışma zamanı → Python ortamını kur** seçeneğini kullanın veya `.\Qtide.cmd --python-setup` komutunu çalıştırın.

| Bayrak | Açıklama |
| :--- | :--- |
| `--demo` | Sahte arka uçlarla (gömülü test sesi) başlar — hesap veya Python gerekmez |
| `--headless` | Yalnızca HTTP köprü sunucusunu konsolda çalıştırır (`Ctrl+C` ile durur) |
| `--tab=<server\|services\|addons\|settings\|logs>` | Doğrudan belirtilen sekmede açılır |
| `--python-setup` | `%APPDATA%\Qtide\python-env` ortamını kurar ve bağımlılıkları yükler |
| `--python-check` | Algılanan Python yorumlayıcısını, sürümünü ve paket durumunu gösterir |
| `--python-selftest` | Her iki Python motorunu başlatıp temel kontrolleri çalıştırır |
| `--version` | Sürüm bilgisini yazdırıp çıkar |

### 📚 Dokümantasyon
- **[Windows Masaüstü Kılavuzu](docs/WINDOWS.md)** — kurulum, Python ortamı, veri yolları, komut satırı bayrakları ve sorun giderme
- **[Üçüncü Taraf Bildirimleri](THIRD_PARTY_NOTICES.md)** — gömülü Python köprüleri ve JVM kütüphane lisansları

---

## 📁 Proje Yapısı / Project Structure

```text
Qtide_Desktop/
├── .github/workflows/
│   └── windows-desktop.yml              # Windows x64 CI test & zip packaging
├── core/                                # Pure Kotlin/JVM HTTP bridge server, clients & AudioCache
├── desktop/                             # Windows desktop app (Swing/FlatLaf, DPAPI, Python bridge)
│   └── src/main/
│       ├── kotlin/com/qtide/desktop/    # Control panel UI, settings, DPAPI store & server wiring
│       ├── python/                      # Bundled Hiro & Amazin Music Python bridge sources
│       └── resources/bridge/            # qtide_desktop_bridge.py (stdio JSON bridge)
├── docs/
│   └── WINDOWS.md                       # Complete Windows desktop guide & troubleshooting
├── gradle/
│   ├── libs.versions.toml               # Pure JVM dependency catalog
│   └── wrapper/                         # Gradle wrapper
├── Qtide.cmd                            # One-click Windows launcher
├── build.gradle.kts
├── settings.gradle.kts
├── THIRD_PARTY_NOTICES.md               # Third-party licenses & notices
├── LICENSE                              # GNU Affero General Public License v3.0 (AGPL-3.0)
└── README.md
```

## 🙌 İlham Kaynağı / Inspired By

Bu proje [ggottes/qtide](https://github.com/ggottes/qtide) projesinden ilham alınarak Windows masaüstü ortamı için geliştirilmiştir.  
*(Inspired by [ggottes/qtide](https://github.com/ggottes/qtide), built as a standalone Windows desktop application.)*

## ⚠️ Yasal Uyarı / Disclaimer

Bu proje bağımsızdır ve herhangi bir müzik servisi ya da hedef uygulama ile bağlantılı değildir. Herhangi bir telifli medya, ses dosyası veya kullanıcı bilgisi barındırmaz; yalnızca kendi hesabınızla giriş yaptığınız servislere cihazınız üzerinden köprü görevi görür. Hesap kullanım koşullarına uyum tamamen kullanıcının sorumluluğundadır.  
*(This is an independent project not affiliated with any music service or target app. It does not host or distribute any media; it only bridges your own signed-in accounts locally. Compliance with service terms is the user's responsibility.)*

## 📄 Lisans / License

Bu proje [GNU Affero General Public License v3.0 (AGPL-3.0)](LICENSE) altında lisanslanmıştır. Üçüncü taraf bileşenler için [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) dosyasına bakın.  
*(This project is licensed under the [GNU Affero General Public License v3.0 (AGPL-3.0)](LICENSE). See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for third-party notices.)*

---

<p align="center">
  Made w/❤️ by <strong>Yusuf Sami Turan</strong> ·
  <a href="https://ysfsturan.github.io/">Portfolio</a> ·
  <a href="https://www.linkedin.com/in/yusufsamituran/">LinkedIn</a>
</p>
