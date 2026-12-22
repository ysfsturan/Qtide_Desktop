package com.qtide.desktop.python

import com.qtide.core.util.QtideVersion
import com.qtide.desktop.DesktopPaths
import com.qtide.desktop.data.AppLog
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.util.concurrent.TimeUnit

/** Result of probing the Python runtime that backs Appel Music (Hiro) and Amazin Music. */
data class PythonStatus(
    val interpreter: File? = null,
    val version: String? = null,
    val missing: List<String> = emptyList(),
    val ready: Boolean = false,
    val detail: String = "",
)

/** Outcome of an external command run (venv creation, pip, probe). */
data class CommandResult(val exitCode: Int, val output: String)

/**
 * Locates and prepares the CPython runtime that replaces Chaquopy on Windows.
 *
 * The Android build embeds Python 3.13 with Chaquopy. Desktop JVMs cannot host Chaquopy, so
 * the same unmodified bridge modules (`qtide_apple.py`, `qtide_amazon*.py`, vendored `hiro/`
 * and `kotone/`) run in a regular CPython 3.13 process:
 *
 *  1. interpreter lookup: `QTIDE_PYTHON` (env or `-Dqtide.python`) → the app's own venv at
 *     `%APPDATA%\Qtide\python-env` → `python` / `python3` / `py -3` on PATH;
 *  2. the bundled Python sources (packed into the desktop jar from `app/src/main/python`) are
 *     unpacked once into `%LOCALAPPDATA%\Qtide\cache\python-bundle`;
 *  3. pip packages (`cryptography`, `httpx[http2]`, `loguru` + optional `truststore`,
 *     `pycryptodome`) are installed into the app venv on demand from Settings → Python runtime.
 */
class PythonRuntime(
    private val paths: DesktopPaths,
    private val log: AppLog,
    private val env: Map<String, String> = System.getenv(),
    private val osName: String = System.getProperty("os.name").orEmpty(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val windows: Boolean get() = osName.startsWith("Windows", ignoreCase = true)

    /** `Scripts/python.exe` inside a venv on Windows, `bin/python` elsewhere. */
    fun venvPython(): File =
        if (windows) File(paths.pythonEnvDir, "Scripts/python.exe") else File(paths.pythonEnvDir, "bin/python")

    /** Interpreter requested explicitly by the user (`QTIDE_PYTHON` or `-Dqtide.python`). */
    fun configuredInterpreter(): File? {
        val raw = System.getProperty("qtide.python")?.takeIf { it.isNotBlank() }
            ?: env["QTIDE_PYTHON"]?.takeIf { it.isNotBlank() }
            ?: return null
        val file = File(raw.trim().trim('"'))
        if (file.isDirectory) {
            val candidates = if (windows) {
                listOf("python.exe", "python3.exe", "Scripts/python.exe")
            } else {
                listOf("python3", "python", "bin/python3", "bin/python")
            }
            return candidates.map { File(file, it) }.firstOrNull { it.isFile }
                ?: File(file, candidates.first())
        }
        // No File.isFile() check: Windows app-execution aliases (for example the WindowsApps
        // python.exe / py.exe shims) cannot be stat'ed by java.io.File but can be executed.
        // Invalid paths fail the --version probe with a readable message instead.
        return file
    }

    /** Interpreter used to create the venv: explicit override, else the best Python on PATH. */
    fun baseInterpreter(): File? {
        configuredInterpreter()?.let { return it }
        return bestPathInterpreter()
    }

    /** Best interpreter to run the bridge with: the app venv first, then explicit/PATH Python. */
    fun resolveInterpreter(): File? {
        venvPython().takeIf { it.isFile }?.let { return it }
        configuredInterpreter()?.let { return it }
        return bestPathInterpreter()
    }

    /**
     * Picks the newest usable Python on PATH, preferring 3.13 (the version the Android build
     * embeds and the bridges are tested with), then any 3.10+, then any Python 3.
     */
    private fun bestPathInterpreter(): File? {
        var best: Pair<File, Double>? = null
        var fallback: File? = null
        for (candidate in candidates()) {
            val output = run(listOf(candidate.first) + candidate.second + listOf("--version"), 20).output
            val version = VERSION_RE.find(output)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
            val file = File(candidate.first)
            if (fallback == null) fallback = file
            if (version >= 3.10 && (best == null || score(version) > score(best.second))) {
                best = file to version
            }
        }
        val chosen = best?.first ?: fallback ?: return null
        return resolveLauncher(chosen)
    }

    /**
     * `py.exe -3` is a launcher, not the interpreter itself: resolve it to the real
     * `python.exe` so later probes, venv creation and the bridge process never depend on the
     * launcher's default version. Any other executable is returned unchanged.
     */
    private fun resolveLauncher(exe: File): File {
        if (!windows || !exe.name.equals("py.exe", ignoreCase = true)) return exe
        val output = run(listOf(exe.absolutePath, "-3", "-c", "import sys; print(sys.executable)"), 20).output
        val path = output.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        val resolved = path?.let { File(it) }
        return if (resolved != null && resolved.name.startsWith("python", ignoreCase = true)) resolved else exe
    }

    /** 3.13 ranks highest, then newer 3.x versions, so a 3.13 install always wins. */
    private fun score(version: Double): Double = if (version == 3.13) 100.0 else version

    /**
     * Python executables to try, in order: `python`/`python3` and the `py` launcher from PATH,
     * then the well-known Windows install locations. Entries are NOT filtered with
     * `File.isFile()`: the WindowsApps `python.exe`/`py.exe` app-execution aliases (Python
     * Install Manager, Microsoft Store) cannot be stat'ed by java.io.File yet run normally.
     * Every candidate is validated by running `--version` and matching its output, which also
     * skips the Store placeholder stub ("Python was not found; run without arguments...").
     */
    private fun candidates(): List<Pair<String, List<String>>> {
        val out = ArrayList<Pair<String, List<String>>>()
        val pathVar = env["PATH"].orEmpty()
        val exeNames = if (windows) listOf("python.exe", "python3.exe") else listOf("python3", "python")
        for (rawDir in pathVar.split(File.pathSeparatorChar)) {
            val dir = rawDir.trim().trim('"')
            if (dir.isEmpty() || !File(dir).isDirectory) continue
            for (name in exeNames) out += File(dir, name).absolutePath to emptyList()
        }
        if (windows) {
            for (rawDir in pathVar.split(File.pathSeparatorChar)) {
                val dir = rawDir.trim().trim('"')
                if (dir.isEmpty() || !File(dir).isDirectory) continue
                out += File(dir, "py.exe").absolutePath to listOf("-3")
            }
            for (path in wellKnownWindowsPaths()) out += path.absolutePath to emptyList()
            for (py in wellKnownWindowsLaunchers()) out += py.absolutePath to listOf("-3")
        }
        return out.distinctBy { it.first to it.second }
    }

    /**
     * Standard Windows install folders that are frequently missing from PATH: the Python Install
     * Manager shims (`%LOCALAPPDATA%\Python\bin`), per-user python.org installs and the
     * machine-wide Python 3.x folders.
     */
    private fun wellKnownWindowsPaths(): List<File> {
        val out = ArrayList<File>()
        val local = env["LOCALAPPDATA"].orEmpty()
        if (local.isNotBlank()) {
            val managerRoot = File(local, "Python")
            out += File(managerRoot, "bin/python.exe")
            // pythoncore-3.13-64, pythoncore-3.15-64, ... (newest first; 3.13 still wins in scoring)
            managerRoot.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("pythoncore-3.") }
                ?.sortedByDescending { it.name }
                ?.forEach { out += File(it, "python.exe") }
            val userPrograms = File(local, "Programs/Python")
            userPrograms.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("Python3") }
                ?.sortedByDescending { it.name }
                ?.forEach { out += File(it, "python.exe") }
        }
        val programFiles = env["ProgramFiles"].orEmpty()
        if (programFiles.isNotBlank()) {
            val pf = File(programFiles)
            pf.listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("Python3") }
                ?.sortedByDescending { it.name }
                ?.forEach { out += File(it, "python.exe") }
        }
        for (version in listOf("313", "312", "311", "310")) {
            out += File("C:/Python$version/python.exe")
        }
        return out
    }

    /** `py.exe` launchers that may not be on PATH (python.org launcher, Windows py.exe). */
    private fun wellKnownWindowsLaunchers(): List<File> {
        val out = ArrayList<File>()
        val local = env["LOCALAPPDATA"].orEmpty()
        if (local.isNotBlank()) out += File(local, "Programs/Python/Launcher/py.exe")
        val windir = env["WINDIR"]?.takeIf { it.isNotBlank() } ?: "C:/Windows"
        out += File(windir, "py.exe")
        return out
    }

    /** Probes the resolved interpreter and checks the Python packages the bridges import. */
    fun probe(): PythonStatus {
        val exe = resolveInterpreter()
            ?: return PythonStatus(detail = "Python 3 was not found (3.13 recommended). Install 64-bit Python or set QTIDE_PYTHON.")
        val result = run(listOf(exe.absolutePath, "-c", PROBE_CODE), 40)
        val parsed = result.output.lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("{") }
            .lastOrNull()
            ?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }
            ?: return PythonStatus(exe, detail = "Python probe failed: ${result.output.trim().takeLast(200)}")
        val version = parsed["version"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val missing = (parsed["missing"] as? JsonArray)
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            .orEmpty()
        val majorMinor = version.split('.').take(2).joinToString(".").toDoubleOrNull() ?: 0.0
        val versionOk = majorMinor >= 3.10
        val ready = versionOk && missing.isEmpty()
        val detail = when {
            !versionOk -> "Python $version is too old (3.13 recommended)."
            missing.isNotEmpty() -> "Missing packages: ${missing.joinToString(", ")}"
            else -> "Ready"
        }
        return PythonStatus(exe, version, missing, ready, detail)
    }

    /**
     * Creates `%APPDATA%\Qtide\python-env` and installs the bridge requirements into it.
     * Blocking; call from a background thread. [onLine] receives pip/venv output lines.
     */
    fun createVenv(onLine: (String) -> Unit = {}): Boolean {
        val base = baseInterpreter()
        if (base == null) {
            onLine(
                "No Python 3 interpreter was found (checked PATH, %LOCALAPPDATA%\\Python, " +
                    "Program Files and C:////Python3xx). Install 64-bit Python 3.13 or newer, or set " +
                    "QTIDE_PYTHON to the full path of python.exe.",
            )
            return false
        }
        val envDir = paths.pythonEnvDir
        if (!venvPython().isFile) {
            envDir.parentFile?.mkdirs()
            onLine("Creating virtual environment: ${envDir.absolutePath}")
            val venv = runStreaming(listOf(base.absolutePath, "-m", "venv", envDir.absolutePath), 300, onLine)
            if (venv.exitCode != 0 || !venvPython().isFile) {
                onLine("python -m venv failed (exit ${venv.exitCode}).")
                return false
            }
        }
        val req = File(envDir, "requirements.txt")
        req.writeText(REQUIREMENTS)
        onLine("Installing bridge packages (cryptography, httpx[http2], loguru, truststore, pycryptodome)...")
        var install = runStreaming(
            listOf(venvPython().absolutePath, "-m", "pip", "install", "--disable-pip-version-check", "-r", req.absolutePath),
            900,
            onLine,
        )
        if (install.exitCode != 0) {
            onLine("Full install failed; retrying with the three required packages only...")
            req.writeText(REQUIREMENTS_MINIMAL)
            install = runStreaming(
                listOf(venvPython().absolutePath, "-m", "pip", "install", "--disable-pip-version-check", "-r", req.absolutePath),
                900,
                onLine,
            )
        }
        if (install.exitCode != 0) {
            onLine("pip install failed (exit ${install.exitCode}).")
            onLine("If the environment is broken, delete ${envDir.absolutePath} and run the setup again.")
            return false
        }
        onLine("Python runtime ready: ${venvPython().absolutePath}")
        log.info("python", "desktop Python runtime installed at ${venvPython().absolutePath}")
        return true
    }

    /**
     * Unpacks the bundled Python bridge sources to `%LOCALAPPDATA%\Qtide\cache\python-bundle`
     * and returns that directory. Extraction is skipped while the bundle stamp matches.
     */
    @Synchronized
    fun materializeBridge(): File {
        val dir = paths.pythonBundleDir
        val index = readResource("/python-bundle/python-index.txt")
            ?: error("desktop jar is missing the bundled Python bridge index")
        val entries = index.lines().map { it.trim() }.filter { it.isNotEmpty() }
        // Read every bundled file once: the content hash changes the stamp whenever any bridge
        // file changes, even if the app version and the file list stay the same.
        val files = LinkedHashMap<String, ByteArray>()
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        digest.update(index.toByteArray(Charsets.UTF_8))
        for (rel in entries) {
            val bytes = javaClass.getResourceAsStream("/python/$rel")?.use { it.readBytes() }
                ?: error("desktop jar is missing bundled Python file: $rel")
            files[rel] = bytes
            digest.update(rel.toByteArray(Charsets.UTF_8))
            digest.update(bytes)
        }
        val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val stamp = QtideVersion.MANIFEST + ":" + entries.size + ":" + hash
        val stampFile = File(dir, ".stamp")
        val complete = dir.isDirectory && entries.all { File(dir, it).isFile }
        if (complete && stampFile.isFile && stampFile.readText() == stamp) return dir
        if (dir.exists()) dir.deleteRecursively()
        dir.mkdirs()
        for ((rel, bytes) in files) {
            val target = File(dir, rel)
            target.parentFile?.mkdirs()
            target.writeBytes(bytes)
        }
        stampFile.writeText(stamp)
        log.info("python", "Python bridge unpacked (${entries.size} files) to ${dir.absolutePath}")
        return dir
    }

    /** Path of the stdio JSON bridge script inside the unpacked bundle. */
    fun bridgeScript(): File = File(materializeBridge(), BRIDGE_SCRIPT)

    private fun readResource(path: String): String? =
        javaClass.getResourceAsStream(path)?.use { it.readBytes().toString(Charsets.UTF_8) }

    private fun run(command: List<String>, timeoutSec: Long): CommandResult = runStreaming(command, timeoutSec) {}

    private fun runStreaming(command: List<String>, timeoutSec: Long, onLine: (String) -> Unit): CommandResult {
        val output = StringBuilder()
        return try {
            val pb = ProcessBuilder(command).redirectErrorStream(true)
            val process = pb.start()
            val reader = Thread {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.forEach { line ->
                            synchronized(output) { output.appendLine(line) }
                            onLine(line)
                        }
                    }
                }
            }.apply { isDaemon = true; start() }
            val finished = process.waitFor(timeoutSec, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                reader.join(2000)
                return CommandResult(-1, synchronized(output) { output.toString() } + "\n(timed out)")
            }
            reader.join(5000)
            CommandResult(process.exitValue(), synchronized(output) { output.toString() })
        } catch (e: Exception) {
            CommandResult(-1, "failed to run ${command.firstOrNull()}: ${e.message}")
        }
    }

    companion object {
        const val BRIDGE_SCRIPT = "qtide_desktop_bridge.py"

        /** Packages the bridges import; `truststore` and `pycryptodome` are optional extras. */
        val REQUIRED_MODULES: List<String> = listOf("cryptography", "httpx", "loguru")

        const val REQUIREMENTS_MINIMAL = "cryptography>=41.0\nhttpx[http2]>=0.27\nloguru>=0.7\n"

        /** Full set: required packages plus Windows-friendly TLS trust and a pure-Python AES fallback. */
        const val REQUIREMENTS = REQUIREMENTS_MINIMAL + "truststore>=0.9\npycryptodome>=3.20\n"

        private val VERSION_RE = Regex("Python\\s+(\\d+\\.\\d+)")

        private const val PROBE_CODE =
            "import importlib.util,json,sys\n" +
                "mods=['cryptography','httpx','loguru','truststore','Crypto']\n" +
                "missing=[m for m in mods[:3] if importlib.util.find_spec(m) is None]\n" +
                "print(json.dumps({'version':sys.version.split()[0],'missing':missing,'exe':sys.executable}))"
    }
}
