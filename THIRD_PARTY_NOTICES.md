# Third-Party Notices

Qtide Desktop is licensed under the **GNU Affero General Public License v3.0 (AGPL-3.0)** ([LICENSE](LICENSE)). This file lists the third-party components and libraries bundled or used by the Windows desktop build.

## Bundled Python Bridge Components

The Python bridge sources under `desktop/src/main/python/` are unpacked at runtime into `%LOCALAPPDATA%\Qtide\cache\python-bundle` and executed in a local CPython subprocess. Their full license texts are stored in `desktop/src/main/python/licenses/`.

| Component | Version | Source | License | Location |
| :--- | :--- | :--- | :--- | :--- |
| Hiro | 0.1.0 | <https://github.com/SyngUp/Hiro> | AGPL-3.0-only | `desktop/src/main/python/hiro/` (`licenses/hiro-AGPL-3.0.txt`) |
| Kotone | 0.2.0 | WorldObservationLog | MIT | `desktop/src/main/python/kotone/` (`licenses/kotone-MIT.txt`) |

## Python Runtime Packages (Installed into App Venv)

Installed on demand by `--python-setup` (or **Settings → Python runtime → Set up Python environment**) into `%APPDATA%\Qtide\python-env`:

| Package | License |
| :--- | :--- |
| `cryptography` | Apache-2.0 OR BSD-3-Clause |
| `httpx` (with `http2`) | BSD-3-Clause |
| `loguru` | MIT |
| `truststore` *(optional)* | MIT |
| `pycryptodome` *(optional)* | BSD-2-Clause / Public Domain |

## JVM Libraries

Managed via Gradle (`gradle/libs.versions.toml`):

| Library | Version | License |
| :--- | :--- | :--- |
| Kotlin / `kotlin-jvm` / `kotlin-serialization` | 2.3.10 | Apache-2.0 |
| `kotlinx-serialization-json` | 1.11.0 | Apache-2.0 |
| `kotlinx-coroutines-core` | 1.11.0 | Apache-2.0 |
| OkHttp / MockWebServer | 5.3.2 | Apache-2.0 |
| BouncyCastle (`bcprov-jdk18on`) | 1.79 | MIT-style Bouncy Castle License |
| FlatLaf | 3.8 | Apache-2.0 |
| JNA Platform | 5.19.1 | Apache-2.0 / LGPL-2.1 |
| JUnit | 4.13.2 | EPL-1.0 |

Their respective license notices remain available from their upstream projects.
