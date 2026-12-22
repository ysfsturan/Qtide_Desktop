package com.qtide.desktop

import com.qtide.desktop.accounts.AccountService
import com.qtide.desktop.python.PythonStatus
import com.qtide.desktop.server.DesktopServer

/**
 * Non-UI application object shared by the window and its panels: the server host, the
 * account service and a cached Python runtime status (probed on a background thread so the
 * Settings tab can show it without blocking the event loop).
 */
class DesktopApp(
    val container: DesktopAppContainer,
    val demo: Boolean,
) {
    val server: DesktopServer = DesktopServer(container)
    val accounts: AccountService = AccountService(container)

    @Volatile
    var pythonStatus: PythonStatus? = null
        private set

    @Volatile
    var pythonCheckedAt: Long = 0L
        private set

    private var probeThread: Thread? = null

    /** Starts the background Python probe (skipped in demo mode, which never uses Python). */
    fun startBackgroundWork() {
        if (demo || probeThread != null) return
        probeThread = Thread({
            while (!Thread.currentThread().isInterrupted) {
                refreshPythonStatus()
                try {
                    Thread.sleep(15_000)
                } catch (e: InterruptedException) {
                    return@Thread
                }
            }
        }, "qtide-python-probe").apply {
            isDaemon = true
            start()
        }
    }

    /** Probes the Python runtime synchronously (call from a background thread). */
    fun refreshPythonStatus() {
        pythonStatus = container.python.probe()
        pythonCheckedAt = System.currentTimeMillis()
    }

    /** Stops the server, idle timer and any Python bridge processes. */
    fun shutdown() {
        server.shutdown()
        container.close()
    }
}
