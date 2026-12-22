package com.qtide.desktop

import com.qtide.core.util.QtideVersion
import com.qtide.desktop.server.ServerState
import com.qtide.desktop.ui.MainFrame
import com.qtide.desktop.ui.Strings
import com.qtide.desktop.ui.Theme
import java.util.concurrent.CountDownLatch
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * Qtide for Windows — desktop entry point.
 *
 * Flags:
 *  - `--demo`            use the dummy backends (embedded test tone), no accounts or Python needed
 *  - `--headless`        start only the HTTP server (no window) and block until interrupted
 *  - `--python-check`    print the detected Python runtime status and exit
 *  - `--python-setup`    create the app venv and pip-install the bridge packages, then exit
 *  - `--python-selftest` start both Python engines and call one function on each
 *  - `--version`         print the version and exit
 *
 * Without flags the Swing control panel opens and, when `server_autostart` is on (default),
 * the local server starts immediately with the saved settings.
 */
fun main(args: Array<String>) {
    if (args.contains("--version")) {
        println("Qtide ${QtideVersion.MANIFEST} (Windows desktop build)")
        return
    }
    val demo = args.contains("--demo") || System.getenv("QTIDE_DEMO") == "1"
    val headless = args.contains("--headless")
    val paths = DesktopPaths.system()
    val container = DesktopAppContainer(paths, demo)
    Strings.language = container.settings.language

    if (args.contains("--python-check")) {
        val status = container.python.probe()
        println("interpreter=${status.interpreter?.absolutePath ?: "-"}")
        println("version=${status.version ?: "-"}")
        println("missing=${status.missing.joinToString(",")}")
        println("ready=${status.ready}")
        println("detail=${status.detail}")
        exitProcess(if (status.ready) 0 else 1)
    }
    if (args.contains("--python-setup")) {
        val ok = container.python.createVenv { println(it) }
        exitProcess(if (ok) 0 else 1)
    }
    if (args.contains("--python-selftest")) {
        var ok = true
        try {
            val countries = container.amazonEngine.countries()
            println("amazon countries=${countries.size} (${countries.take(4).joinToString { it.code }})")
            val info = container.appleEngine.sessionInfo()
            println("apple session signedIn=${info.signedIn} country='${info.country}' storefront='${info.storefront}'")
        } catch (e: Exception) {
            println("python selftest failed: ${e.javaClass.simpleName}: ${e.message}")
            ok = false
        } finally {
            container.close()
        }
        exitProcess(if (ok) 0 else 1)
    }

    if (headless) {
        runHeadless(container, demo)
        return
    }

    Theme.install(container.settings.themeMode)
    val app = DesktopApp(container, demo)
    // --tab=<server|services|addons|settings|logs> opens the window on that tab (handy for shortcuts/tests).
    val initialTab = args.firstOrNull { it.startsWith("--tab=") }?.substringAfter("=")?.takeIf { it.isNotBlank() } ?: "server"
    SwingUtilities.invokeLater {
        val frame = MainFrame(app, initialTab)
        frame.isVisible = true
        app.startBackgroundWork()
        if (container.settings.serverAutostart) {
            Thread {
                app.server.start()
                SwingUtilities.invokeLater { frame.refreshNow() }
            }.apply { isDaemon = true; name = "qtide-server-start"; start() }
        }
    }
}

/** Runs the server without a window: prints the bound address, then waits for Ctrl+C. */
private fun runHeadless(container: DesktopAppContainer, demo: Boolean) {
    val app = DesktopApp(container, demo)
    container.log.info("service", "starting headless server (demo=$demo)")
    container.settings.serverShouldRun = true
    app.server.start()
    when (val state = app.server.state.value) {
        is ServerState.Running -> {
            val host = if (container.settings.lanSharingEnabled) "0.0.0.0" else "127.0.0.1"
            println("Qtide ${QtideVersion.MANIFEST} server listening on http://$host:${state.port}/ (LAN sharing: ${container.settings.lanSharingEnabled})")
            System.out.flush()
        }
        else -> {
            System.err.println("Qtide server failed to start: $state")
            exitProcess(1)
        }
    }
    val latch = CountDownLatch(1)
    Runtime.getRuntime().addShutdownHook(Thread {
        app.shutdown()
        latch.countDown()
    })
    latch.await()
}
