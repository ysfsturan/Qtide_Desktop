package com.qtide.desktop.ui

import com.qtide.core.util.QtideVersion
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.DesktopLinks
import com.qtide.desktop.server.ServerState
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import javax.swing.Timer
import kotlin.system.exitProcess

/**
 * Main window of the Windows control panel: sidebar navigation (Server, Services, Add-ons,
 * Settings, Logs), a card area and a status bar showing the live server state and Python
 * runtime readiness. A one-second Swing timer refreshes the visible panel, mirroring the
 * reactive StateFlow updates of the Android Compose UI.
 */
class MainFrame(private val app: DesktopApp, initialTab: String = KEY_SERVER) : JFrame() {
    private val cards = JPanel(CardLayout())
    private val navButtons = LinkedHashMap<String, NavButton>()
    private val refreshables = LinkedHashMap<String, Refreshable>()
    private val statusDot = StatusDot(10)
    private val statusText = JLabel(" ")
    private val pythonText = JLabel(" ")
    private var currentKey = if (NAV_ITEMS.any { it.first == initialTab }) initialTab else KEY_SERVER
    private var ticker: Timer? = null

    init {
        title = "Qtide"
        defaultCloseOperation = DO_NOTHING_ON_CLOSE
        minimumSize = Dimension(1000, 680)
        setSize(1180, 780)
        setLocationRelativeTo(null)
        addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                shutdown()
            }
        })
        buildUi()
        ticker = Timer(1000) {
            refreshCurrent()
            refreshStatusBar()
        }.apply { start() }
    }

    /** Rebuilds every panel (used after a language or theme change). */
    fun rebuildUi() {
        Strings.language = app.container.settings.language
        buildUi()
    }

    /** Refreshes the visible panel and the status bar immediately. */
    fun refreshNow() {
        refreshCurrent()
        refreshStatusBar()
    }

    private fun buildUi() {
        cards.removeAll()
        navButtons.clear()
        refreshables.clear()

        val serverPanel = ServerPanel(app)
        val servicesPanel = ServicesPanel(app)
        val addonsPanel = AddonsPanel(app)
        val settingsPanel = SettingsPanel(app) { rebuildUi() }
        val logsPanel = LogsPanel(app)

        addCard(KEY_SERVER, serverPanel, serverPanel)
        addCard(KEY_SERVICES, servicesPanel, servicesPanel)
        addCard(KEY_ADDONS, addonsPanel, addonsPanel)
        addCard(KEY_SETTINGS, settingsPanel.component, settingsPanel)
        addCard(KEY_LOGS, logsPanel.component, logsPanel)

        val root = JPanel(BorderLayout())
        root.add(buildSidebar(), BorderLayout.WEST)
        root.add(cards, BorderLayout.CENTER)
        root.add(buildStatusBar(), BorderLayout.SOUTH)
        contentPane = root
        revalidate()
        repaint()
        select(currentKey)
    }

    private fun addCard(key: String, component: JComponent, refreshable: Refreshable) {
        cards.add(component, key)
        refreshables[key] = refreshable
    }

    private fun buildSidebar(): JPanel {
        val bar = JPanel(BorderLayout()).apply {
            background = Theme.color("Qtide.sidebar")
            preferredSize = Dimension(212, 0)
            border = BorderFactory.createEmptyBorder(24, 14, 16, 14)
        }
        val column = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            val brand = UiKit.label("Qtide", 26f, true).apply { alignmentX = Component.LEFT_ALIGNMENT }
            val subtitle = UiKit.muted(Strings.t("app.subtitle"), 12f).apply { alignmentX = Component.LEFT_ALIGNMENT }
            add(brand)
            add(Box.createVerticalStrut(2))
            add(subtitle)
            add(Box.createVerticalStrut(24))
            val group = ButtonGroup()
            for ((key, labelKey) in NAV_ITEMS) {
                val button = NavButton(Strings.t(labelKey))
                button.alignmentX = Component.LEFT_ALIGNMENT
                button.maximumSize = Dimension(Int.MAX_VALUE, 40)
                button.isSelected = key == currentKey
                button.addActionListener { select(key) }
                group.add(button)
                navButtons[key] = button
                add(button)
                add(Box.createVerticalStrut(4))
            }
            add(Box.createVerticalGlue())
            val version = UiKit.muted("v${QtideVersion.MANIFEST}", 11f).apply { alignmentX = Component.LEFT_ALIGNMENT }
            add(version)
        }
        bar.add(column, BorderLayout.CENTER)
        return bar
    }

    private fun buildStatusBar(): JPanel = JPanel(BorderLayout()).apply {
        background = Theme.color("Qtide.sidebar")
        border = BorderFactory.createEmptyBorder(8, 16, 8, 16)
        statusText.font = statusText.font.deriveFont(12f)
        pythonText.font = pythonText.font.deriveFont(12f)
        pythonText.foreground = Theme.color("Qtide.muted")
        val left = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(statusDot)
            add(statusText)
        }
        val right = JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(pythonText)
        }
        add(left, BorderLayout.WEST)
        add(right, BorderLayout.EAST)
    }

    private fun select(key: String) {
        currentKey = key
        (cards.layout as CardLayout).show(cards, key)
        navButtons.forEach { (navKey, button) -> button.isSelected = navKey == key }
        refreshCurrent()
        refreshStatusBar()
    }

    private fun refreshCurrent() {
        refreshables[currentKey]?.refresh()
    }

    private fun refreshStatusBar() {
        val state = app.server.state.value
        val settings = app.container.settings
        when (state) {
            is ServerState.Running -> {
                statusDot.color = Theme.OK
                statusText.text = "${Strings.t("server.status.running")} · ${DesktopLinks.host(settings.lanSharingEnabled)}:${state.port}"
            }
            ServerState.Stopped -> {
                statusDot.color = if (Theme.dark) Color(0x6B7078) else Color(0xB4BAC2)
                statusText.text = Strings.t("server.status.stopped")
            }
            ServerState.Starting -> {
                statusDot.color = Theme.WARN
                statusText.text = Strings.t("server.status.starting")
            }
            is ServerState.PortBusy -> {
                statusDot.color = Theme.WARN
                statusText.text = Strings.t("server.status.portBusy", state.port)
            }
            is ServerState.Error -> {
                statusDot.color = Theme.ERROR
                statusText.text = Strings.t("server.status.error", state.message)
            }
        }
        pythonText.text = when {
            app.demo -> Strings.t("services.demo")
            app.pythonStatus?.ready == true -> Strings.t("status.pythonReady", app.pythonStatus?.version ?: "?")
            else -> Strings.t("status.pythonNotReady")
        }
    }

    private fun shutdown() {
        ticker?.stop()
        isEnabled = false
        Thread {
            app.shutdown()
            SwingUtilities.invokeLater {
                dispose()
                exitProcess(0)
            }
        }.apply { isDaemon = true; name = "qtide-shutdown"; start() }
    }

    /** Sidebar navigation entry: rounded highlight when selected, subtle hover otherwise. */
    private class NavButton(text: String) : JToggleButton(text) {
        private var hover = false

        init {
            isOpaque = false
            isContentAreaFilled = false
            isBorderPainted = false
            isFocusPainted = false
            isRolloverEnabled = true
            horizontalAlignment = SwingConstants.LEFT
            cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
            border = BorderFactory.createEmptyBorder(8, 14, 8, 12)
            addItemListener { updateStyle() }
            addMouseListener(object : MouseAdapter() {
                override fun mouseEntered(e: MouseEvent) {
                    hover = true
                    repaint()
                }

                override fun mouseExited(e: MouseEvent) {
                    hover = false
                    repaint()
                }
            })
            updateStyle()
        }

        private fun updateStyle() {
            foreground = if (isSelected) {
                Theme.color("Qtide.navSelectedText")
            } else if (Theme.dark) {
                Color(0xC9CDD3)
            } else {
                Color(0x3A3F47)
            }
            font = font.deriveFont(if (isSelected) Font.BOLD else Font.PLAIN, 14f)
        }

        override fun paintComponent(g: Graphics) {
            val g2 = g.create() as Graphics2D
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
                if (isSelected) {
                    g2.color = Theme.color("Qtide.navSelected")
                    g2.fillRoundRect(0, 0, width, height, 12, 12)
                } else if (hover) {
                    g2.color = if (Theme.dark) Color(255, 255, 255, 18) else Color(0, 0, 0, 14)
                    g2.fillRoundRect(0, 0, width, height, 12, 12)
                }
            } finally {
                g2.dispose()
            }
            super.paintComponent(g)
        }
    }

    private companion object {
        const val KEY_SERVER = "server"
        const val KEY_SERVICES = "services"
        const val KEY_ADDONS = "addons"
        const val KEY_SETTINGS = "settings"
        const val KEY_LOGS = "logs"
        val NAV_ITEMS: List<Pair<String, String>> = listOf(
            KEY_SERVER to "nav.server",
            KEY_SERVICES to "nav.services",
            KEY_ADDONS to "nav.addons",
            KEY_SETTINGS to "nav.settings",
            KEY_LOGS to "nav.logs",
        )
    }
}
