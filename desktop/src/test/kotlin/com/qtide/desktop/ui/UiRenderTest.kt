package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.DesktopAppContainer
import com.qtide.desktop.DesktopPaths
import com.qtide.desktop.data.SecretNames
import com.qtide.desktop.data.StoredAccount
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JFrame
import javax.swing.JPanel

/**
 * Renders every desktop panel (and the sign-in dialogs) offscreen into PNGs under
 * `desktop/build/screenshots`. This is a construction smoke test — it catches layout-time
 * exceptions and missing strings/colours — and produces images for visual review without
 * opening a window.
 */
class UiRenderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val outDir: File by lazy { File("build/screenshots").apply { mkdirs() } }

    private fun connectedContainer(): DesktopAppContainer {
        val paths = DesktopPaths(
            File(tmp.root, "data-${System.nanoTime()}"),
            File(tmp.root, "cache-${System.nanoTime()}"),
        )
        val container = DesktopAppContainer(paths, demo = false)
        container.putSecret(SecretNames.DEEZER_ARL, "a".repeat(160))
        container.putSecret(SecretNames.QOBUZ_USER_TOKEN, "qobuz-token-value")
        container.putSecret(SecretNames.TIDAL_REFRESH_TOKEN, "tidal-refresh-token")
        container.putSecret(SecretNames.AMAZON_CREDENTIALS, "{\"refresh_token\":\"x\"}")
        container.settings.saveAccount(Service.DEEZER, StoredAccount("Qtide Deeza · Ada · HiFi · DE", "HiFi", "DE", "FLAC"))
        container.settings.saveAccount(Service.QOBUZ, StoredAccount("Qtide Kobuz · Ada · Studio · TR", "Studio", "TR", "Hi-Res"))
        container.settings.saveAccount(Service.TIDAL, StoredAccount("Qtide Tydal · TR", null, "TR", "Hi-Res"))
        container.settings.saveAccount(Service.APPLE, StoredAccount("Qtide Appel Music · US", "Appel Music", "US", "Hi-Res"))
        container.settings.saveAccount(Service.AMAZON, StoredAccount("Qtide Amazin Music · US", "Amazin Music", "US", "HD/UHD"))
        return container
    }

    /**
     * Lays [component] out at the given size inside a peer-backed but never-shown frame
     * (Swing only validates and paints children of displayable hierarchies) and paints it
     * into a PNG. Nothing appears on the desktop.
     */
    private fun paint(component: JComponent, name: String, width: Int, height: Int): File {
        val holder = JPanel(BorderLayout())
        holder.add(component, BorderLayout.CENTER)
        val host = JFrame()
        host.isUndecorated = true
        host.contentPane = holder
        holder.preferredSize = Dimension(width, height)
        host.pack()
        host.setSize(width, height)
        host.validate()
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val g: Graphics2D = image.createGraphics()
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g.color = Theme.color("Qtide.page")
        g.fillRect(0, 0, width, height)
        holder.printAll(g)
        g.dispose()
        host.dispose()
        val file = File(outDir, "$name.png")
        ImageIO.write(image, "png", file)
        assertTrue("screenshot $name should not be empty", file.length() > 4000)
        return file
    }

    private fun render(component: JComponent, name: String, width: Int = 1180, height: Int = 820): File =
        paint(component, name, width, height)

    @Test
    fun rendersMainPanelsInDarkAndLightThemes() {
        for (mode in listOf("dark", "light")) {
            Theme.install(mode)
            Strings.language = "en"
            val container = connectedContainer()
            val app = DesktopApp(container, demo = false)
            container.log.info("service", "server started on 127.0.0.1:8765 (LAN sharing off)")
            container.log.info("http", "GET /***/deezer/search?q=test 200 1234 12")
            container.log.warn("service", "port 8765 is in use; server moved to 8766")
            container.log.error("apple", "download 123 failed [upstream_error]: network timeout")
            try {
                val server = ServerPanel(app)
                server.refresh()
                render(server, "$mode-server")

                val services = ServicesPanel(app)
                services.refresh()
                render(services, "$mode-services")

                val addons = AddonsPanel(app)
                addons.refresh()
                render(addons, "$mode-addons")

                app.refreshPythonStatus()
                val settings = SettingsPanel(app) {}
                settings.refresh()
                render(settings.component, "$mode-settings")

                val logs = LogsPanel(app)
                logs.refresh()
                render(logs.component, "$mode-logs")
            } finally {
                container.close()
            }
        }
    }

    @Test
    fun rendersTurkishServicesAndSettings() {
        Theme.install("dark")
        Strings.language = "tr"
        val container = connectedContainer()
        val app = DesktopApp(container, demo = false)
        try {
            val services = ServicesPanel(app)
            services.refresh()
            render(services, "tr-services")
            app.refreshPythonStatus()
            val settings = SettingsPanel(app) {}
            settings.refresh()
            render(settings.component, "tr-settings")
        } finally {
            container.close()
            Strings.language = "en"
        }
    }

    @Test
    fun rendersDemoBannerAndEmptyAddons() {
        Theme.install("dark")
        Strings.language = "en"
        val paths = DesktopPaths(File(tmp.root, "demo-data"), File(tmp.root, "demo-cache"))
        val container = DesktopAppContainer(paths, demo = true)
        val app = DesktopApp(container, demo = true)
        try {
            val server = ServerPanel(app)
            server.refresh()
            render(server, "demo-server")
            val services = ServicesPanel(app)
            services.refresh()
            render(services, "demo-services")
            val addons = AddonsPanel(app)
            addons.refresh()
            render(addons, "empty-addons")
        } finally {
            container.close()
        }
    }

    @Test
    fun signInDialogsConstructAndPaint() {
        if (GraphicsEnvironment.isHeadless()) return
        Theme.install("dark")
        Strings.language = "en"
        val container = connectedContainer()
        val app = DesktopApp(container, demo = false)
        try {
            val dialogs: List<Pair<String, JDialog>> = listOf(
                "deezer" to DeezerDialog(null, app) {},
                "qobuz" to QobuzDialog(null, app) {},
                "tidal" to TidalDialog(null, app) {},
                "apple" to AppleDialog(null, app) {},
                "amazon" to AmazonDialog(null, app) {},
            )
            for ((name, dialog) in dialogs) {
                dialog.pack()
                val width = dialog.width.coerceAtLeast(600)
                val height = dialog.height.coerceAtLeast(200)
                paint(dialog.contentPane as JComponent, "dialog-$name", width, height)
                dialog.dispose()
            }
        } finally {
            container.close()
        }
    }
}
