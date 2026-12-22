# Qtide Desktop — Windows Guide

Qtide Desktop is a standalone Windows desktop application (Kotlin/JVM, Swing/FlatLaf) that runs a local HTTP music service bridge on `127.0.0.1:8765` (with optional Host-validated LAN sharing) for **Mochy**, **BitChord**, and **LastWave**.

## Architecture

| Module | Role |
| :--- | :--- |
| `:core` | Pure Kotlin/JVM local HTTP server, routing, manifests, quality ladder, audio cache (Windows-safe filenames), Deeza/Kobuz/Tydal clients, and BitChord addon authentication |
| `:desktop` | Swing + FlatLaf control panel (Server, Services, Add-ons, Settings, Logs; English & Türkçe), Windows DPAPI secret storage via JNA, `%APPDATA%` / `%LOCALAPPDATA%` paths, and the CPython 3.13 stdio JSON bridge for Hiro (Appel Music) and Amazin Music |

## Requirements

- **Windows 10 / 11 (x64)**
- **JDK 17 or newer** (`JAVA_HOME`, on `PATH`, or Android Studio's bundled JBR — automatically detected by `Qtide.cmd`)
- **Python 3.10+ (64-bit, 3.13 recommended)** — required only for **Appel Music** and **Amazin Music**. Deeza, Kobuz, and Tydal work without Python.
- Internet access on the first Gradle build and for the one-time Python package setup.

## Build and Run

Run from the repository root (`Qtide_Desktop`):

```powershell
# One-click launcher: detects JDK, builds on first run, opens the window without a console
.\Qtide.cmd

# Run all core and desktop unit tests (includes offscreen UI render tests)
.\gradlew.bat :core:test :desktop:test

# Build the runnable distribution: desktop\build\install\Qtide\bin\Qtide.bat + lib\
.\gradlew.bat :desktop:installDist

# Run directly from Gradle
.\gradlew.bat :desktop:run

# Package the distribution as a zip archive
.\gradlew.bat :desktop:distZip
```

The app opens on the **Server** tab and starts the local bridge automatically when **Settings → Start server when Qtide opens** is enabled (default).

## Python Runtime (Appel Music & Amazin Music)

The Appel Music (Hiro) and Amazin Music bridges run inside a local CPython 3.13 subprocess using a stdio JSON bridge (`desktop/src/main/resources/bridge/qtide_desktop_bridge.py`). Set up the virtual environment once:

- **From the UI:** Open **Settings → Python runtime → Set up Python environment**. It creates `%APPDATA%\Qtide\python-env` and installs `cryptography`, `httpx[http2]`, `loguru` (plus optional `truststore` and `pycryptodome`).
- **From the CLI:** Run `.\Qtide.cmd --python-setup`.
- **Verify status:** Run `.\Qtide.cmd --python-check` to print the resolved interpreter, version, missing packages, and readiness.

Interpreter lookup order:
1. `QTIDE_PYTHON` environment variable (or `-Dqtide.python`)
2. App virtual environment `%APPDATA%\Qtide\python-env`
3. `python` / `python3` / `py -3` on `PATH` (prefers Python 3.13)

Bundled bridge sources are unpacked into `%LOCALAPPDATA%\Qtide\cache\python-bundle`.

## Command Line Flags

| Flag | Effect |
| :--- | :--- |
| `--demo` *(or `QTIDE_DEMO=1`)* | Runs with dummy backends (embedded test tone) — no accounts or Python needed |
| `--headless` | Runs only the HTTP bridge server in the console until `Ctrl+C` |
| `--tab=<server\|services\|addons\|settings\|logs>` | Opens the window on the specified tab |
| `--python-check` | Prints Python runtime status and exits (`0` = ready) |
| `--python-setup` | Creates the app venv and installs bridge packages, then exits |
| `--python-selftest` | Starts both Python engines and runs basic bridge checks |
| `--version` | Prints the version and exits |

## Data & Cache Paths

| Path | Contents |
| :--- | :--- |
| `%APPDATA%\Qtide\settings.properties` | Application settings (port, `pathKey`, LAN sharing, account summaries) |
| `%APPDATA%\Qtide\secrets.dat` | Windows DPAPI-encrypted secrets (user scope: ARL, tokens, credentials) |
| `%APPDATA%\Qtide\logs\qtide.log` | Optional masked log file (*Write to log file*) |
| `%APPDATA%\Qtide\apple_state\` | Appel Music session and persistent local device identity |
| `%APPDATA%\Qtide\python-env\` | Managed Python virtual environment |
| `%LOCALAPPDATA%\Qtide\cache\audio\` | Audio cache (safe to clear via **Settings → Clear cache**) |
| `%LOCALAPPDATA%\Qtide\cache\python-bundle\` | Extracted Python bridge sources |

Portable overrides: `QTIDE_DATA_DIR`, `QTIDE_CACHE_DIR`, `QTIDE_PYTHON`.

## Control Panel Tabs

1. **Server** — Start / Stop / Restart, local address (`http://127.0.0.1:8765/`), LAN address when enabled, session statistics, per-service stream table, and *Open links page*.
2. **Services** — Manage sign-ins, verification, and sign-outs for:
   - **Deeza:** e-mail + password, or *ARL fallback* cookie from your browser.
   - **Kobuz:** `X-User-Auth-Token` from `play.qobuz.com` (optional `app id:secret`).
   - **Tydal:** device code approval at `link.tidal.com`, or refresh token.
   - **Appel Music:** e-mail + password (with 6-digit 2FA prompt when requested).
   - **Amazin Music:** browser OAuth sign-in, then paste the full `maplanding` redirect URL.
3. **Add-ons** — Copy per-service URLs for **Mochy**, **BitChord** (plus share code), and **LastWave**.
4. **Settings** — Server port, auto-start, LAN sharing, idle auto-stop, BitChord auth, cache limits, explicit/clean preference, language (`EN`/`TR`), theme (Light/Dark/System), log file, Python runtime, and data folder.
5. **Logs** — Secret-masked ring buffer (`pathKey`, tokens, and passwords replaced with `***`) with copy, clear, and open-file actions.

## Troubleshooting

- **Port busy:** If `8765` is occupied, the server automatically moves to the next free port (up to 16 tries) and updates the UI and add-on links.
- **`Python runtime not ready` / `Missing packages`:** Run `.\Qtide.cmd --python-setup` or use **Settings → Python runtime → Set up Python environment**, then verify with `--python-check`.
- **`Python 3 was not found`:** Install 64-bit Python 3.13 (or newer) and verify `py -3 --version` works, or set `QTIDE_PYTHON` to the full path of `python.exe`.
- **Empty log file:** Enable **Settings → Write to log file**; the in-memory **Logs** tab is always active.
- **Background startup:** Create a Windows shortcut to `Qtide.cmd` or a Task Scheduler entry running `Qtide.cmd --headless` if you want the server running automatically at login.
