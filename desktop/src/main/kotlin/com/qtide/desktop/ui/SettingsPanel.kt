package com.qtide.desktop.ui

import com.qtide.core.search.ExplicitPolicy
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.data.DesktopSettings
import com.qtide.desktop.server.ServerState
import java.awt.BorderLayout
import java.awt.Dialog
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.GridLayout
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.BorderFactory
import javax.swing.JButton
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JDialog
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JSpinner
import javax.swing.JTextArea
import javax.swing.SpinnerNumberModel
import javax.swing.SwingUtilities

/**
 * Settings tab: every server/cache/general option of the Android `SettingsScreen`, plus the
 * Windows-only Python runtime section (interpreter status and one-click venv + pip setup).
 */
class SettingsPanel(
    private val app: DesktopApp,
    private val onApplyLook: () -> Unit,
) : Refreshable {
    private val container get() = app.container
    private val settings get() = app.container.settings

    private val panel = JPanel(BorderLayout())
    val component: JComponent get() = panel

    private val portSpinner = JSpinner(
        SpinnerNumberModel(settings.port, DesktopSettings.MIN_PORT, DesktopSettings.MAX_PORT, 1),
    )
    private val cacheMbSpinner = JSpinner(
        SpinnerNumberModel(settings.cacheMaxMb, DesktopSettings.MIN_CACHE_MB, DesktopSettings.MAX_CACHE_MB, 50),
    )
    private val cacheFilesSpinner = JSpinner(
        SpinnerNumberModel(settings.cacheMaxFiles, DesktopSettings.MIN_CACHE_FILES, DesktopSettings.MAX_CACHE_FILES, 1),
    )
    private val idleCombo = JComboBox(idleLabels())
    private val explicitCombo = JComboBox(explicitLabels())
    private val languageCombo = JComboBox(arrayOf("English", "Türkçe"))
    private val themeCombo = JComboBox(themeLabels())
    private val autostartCheck = JCheckBox(Strings.t("settings.autostart"))
    private val lanCheck = JCheckBox(Strings.t("settings.lan"))
    private val bitchordAuthCheck = JCheckBox(Strings.t("settings.bitchordAuth"))
    private val logFileCheck = JCheckBox(Strings.t("settings.logFile"))
    private val portNote = UiKit.muted("", 12f)
    private val cacheUsageLabel = UiKit.muted("", 12f)
    private val pythonStatusLabel = UiKit.label("", 13f, true)
    private val pythonDetailLabel = UiKit.muted("", 12f)
    private val pythonSetupBtn = UiKit.button(Strings.t("settings.pythonSetup")) { setupPython() }
    private val pythonSetupRunning = AtomicBoolean(false)
    private var syncing = false

    init {
        panel.background = Theme.color("Qtide.page")

        // Plain integers: the default NumberEditor would show "8,765" with a grouping separator.
        portSpinner.editor = JSpinner.NumberEditor(portSpinner, "0")
        cacheMbSpinner.editor = JSpinner.NumberEditor(cacheMbSpinner, "0")
        cacheFilesSpinner.editor = JSpinner.NumberEditor(cacheFilesSpinner, "0")

        // initial values before listeners are attached
        idleCombo.selectedIndex = DesktopSettings.IDLE_AUTO_STOP_OPTIONS.indexOf(settings.idleAutoStopMinutes).coerceAtLeast(0)
        explicitCombo.selectedIndex = ExplicitPolicy.entries.indexOf(ExplicitPolicy.fromKey(settings.explicitPolicy)).coerceAtLeast(0)
        languageCombo.selectedIndex = if (settings.language == "tr") 1 else 0
        themeCombo.selectedIndex = THEME_MODES.indexOf(settings.themeMode).coerceAtLeast(0)
        autostartCheck.isSelected = settings.serverAutostart
        lanCheck.isSelected = settings.lanSharingEnabled
        bitchordAuthCheck.isSelected = settings.bitchordAuthEnabled
        logFileCheck.isSelected = settings.logToFile
        for (check in listOf(autostartCheck, lanCheck, bitchordAuthCheck, logFileCheck)) {
            check.isOpaque = false
            check.font = check.font.deriveFont(13f)
        }

        // ---- server ------------------------------------------------------------------------
        val portApply = UiKit.button(Strings.t("common.apply")) { applyPort() }
        val portRow = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(portSpinner.apply { preferredSize = Dimension(110, preferredSize.height) })
            add(portApply)
        }
        val serverCard = UiKit.card(
            Strings.t("settings.server"),
            UiKit.stack(
                listOf(
                    UiKit.settingRow(Strings.t("settings.port"), portRow, Strings.t("settings.portNote")),
                    portNote,
                    UiKit.settingRow(Strings.t("settings.autostart"), autostartCheck),
                    UiKit.settingRow(Strings.t("settings.lan"), lanCheck, Strings.t("settings.lanNote")),
                    UiKit.settingRow(Strings.t("settings.idle"), idleCombo, Strings.t("settings.idleNote")),
                    UiKit.settingRow(Strings.t("settings.bitchordAuth"), bitchordAuthCheck, Strings.t("settings.bitchordAuthNote")),
                ),
                10,
            ),
        )

        // ---- cache -------------------------------------------------------------------------
        val clearBtn = UiKit.button(Strings.t("settings.clearCache")) { clearCache() }
        val cacheCard = UiKit.card(
            Strings.t("settings.cache"),
            UiKit.stack(
                listOf(
                    UiKit.settingRow(Strings.t("settings.cacheMaxMb"), cacheMbSpinner),
                    UiKit.settingRow(Strings.t("settings.cacheMaxFiles"), cacheFilesSpinner),
                    UiKit.stack(
                        listOf(
                            cacheUsageLabel,
                            JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(clearBtn) },
                        ),
                        6,
                    ),
                ),
                10,
            ),
        )

        // ---- general -----------------------------------------------------------------------
        val generalCard = UiKit.card(
            Strings.t("settings.general"),
            UiKit.stack(
                listOf(
                    UiKit.settingRow(Strings.t("settings.explicit"), explicitCombo),
                    UiKit.settingRow(Strings.t("settings.language"), languageCombo),
                    UiKit.settingRow(Strings.t("settings.theme"), themeCombo),
                    UiKit.settingRow(Strings.t("settings.logFile"), logFileCheck),
                ),
                10,
            ),
        )

        // ---- python runtime ----------------------------------------------------------------
        val pythonBody = UiKit.stack(
            listOf(
                UiKit.paragraph(Strings.t("settings.pythonNote"), 12f),
                pythonStatusLabel,
                pythonDetailLabel,
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(pythonSetupBtn) },
            ),
            8,
        )
        val pythonCard = UiKit.card(Strings.t("settings.python"), pythonBody)

        // ---- about -------------------------------------------------------------------------
        val openDataBtn = UiKit.button(Strings.t("settings.openData")) {
            if (!UiKit.openFolder(container.paths.dataDir)) {
                UiKit.info(panel, Strings.t("settings.openData"), container.paths.dataDir.absolutePath)
            }
        }
        val aboutBody = UiKit.stack(
            listOf(
                UiKit.label(Strings.t("settings.aboutText", com.qtide.core.util.QtideVersion.MANIFEST), 13f, true),
                UiKit.paragraph(Strings.t("settings.aboutNote"), 12f),
                UiKit.muted(Strings.t("settings.dataDir", container.paths.dataDir.absolutePath), 12f),
                JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply { isOpaque = false; add(openDataBtn) },
            ),
            8,
        )
        val aboutCard = UiKit.card(Strings.t("settings.about"), aboutBody)

        val items = ArrayList<JComponent>()
        items += UiKit.header(Strings.t("settings.title"), "")
        items += serverCard
        items += cacheCard
        items += generalCard
        if (!app.demo) items += pythonCard
        items += aboutCard
        panel.add(UiKit.page(UiKit.stack(items, 14)), BorderLayout.CENTER)

        attachListeners()
    }

    private fun attachListeners() {
        autostartCheck.addActionListener {
            if (!syncing) settings.serverAutostart = autostartCheck.isSelected
        }
        lanCheck.addActionListener {
            if (syncing) return@addActionListener
            settings.lanSharingEnabled = lanCheck.isSelected
            container.log.info("settings", "LAN sharing ${if (lanCheck.isSelected) "enabled" else "disabled"}")
            if (app.server.state.value is ServerState.Running) restartServerAsync { }
        }
        bitchordAuthCheck.addActionListener {
            if (!syncing) settings.bitchordAuthEnabled = bitchordAuthCheck.isSelected
        }
        logFileCheck.addActionListener {
            if (!syncing) settings.logToFile = logFileCheck.isSelected
        }
        idleCombo.addActionListener {
            if (syncing) return@addActionListener
            val index = idleCombo.selectedIndex.coerceAtLeast(0)
            settings.idleAutoStopMinutes = DesktopSettings.IDLE_AUTO_STOP_OPTIONS[index]
        }
        explicitCombo.addActionListener {
            if (syncing) return@addActionListener
            val index = explicitCombo.selectedIndex.coerceAtLeast(0)
            settings.explicitPolicy = ExplicitPolicy.entries[index].key
        }
        languageCombo.addActionListener {
            if (syncing) return@addActionListener
            val lang = if (languageCombo.selectedIndex == 1) "tr" else "en"
            if (lang == settings.language) return@addActionListener
            settings.language = lang
            onApplyLook()
        }
        themeCombo.addActionListener {
            if (syncing) return@addActionListener
            val mode = THEME_MODES[themeCombo.selectedIndex.coerceAtLeast(0)]
            if (mode == settings.themeMode) return@addActionListener
            settings.themeMode = mode
            Theme.apply(mode)
            onApplyLook()
        }
        cacheMbSpinner.addChangeListener {
            if (syncing) return@addChangeListener
            settings.cacheMaxMb = (cacheMbSpinner.value as Number).toInt()
            app.server.updateCacheLimits()
        }
        cacheFilesSpinner.addChangeListener {
            if (syncing) return@addChangeListener
            settings.cacheMaxFiles = (cacheFilesSpinner.value as Number).toInt()
            app.server.updateCacheLimits()
        }
    }

    private fun applyPort() {
        val port = (portSpinner.value as Number).toInt()
        if (port !in DesktopSettings.MIN_PORT..DesktopSettings.MAX_PORT) {
            portNote.text = Strings.t("settings.portInvalid")
            portNote.foreground = Theme.ERROR
            return
        }
        settings.serverPort = port
        container.log.info("settings", "server port set to $port")
        portNote.foreground = Theme.OK
        portNote.text = Strings.t("settings.portChanged", port)
        if (app.server.state.value is ServerState.Running) {
            portNote.text = Strings.t("common.working")
            restartServerAsync {
                portNote.text = Strings.t("settings.portRestarted", app.server.actualPort)
            }
        }
    }

    private fun restartServerAsync(onDone: () -> Unit) {
        Thread {
            app.server.restart()
            SwingUtilities.invokeLater {
                if (panel.isDisplayable) {
                    onDone()
                    refresh()
                }
            }
        }.apply { isDaemon = true; start() }
    }

    private fun clearCache() {
        if (!UiKit.confirm(panel, Strings.t("settings.clearCache"), Strings.t("settings.clearCacheConfirm"), Strings.t("settings.clearCache"))) {
            return
        }
        val removed = container.clearAudioCache()
        container.log.info("settings", "audio cache cleared ($removed files)")
        refresh()
        UiKit.info(panel, Strings.t("settings.clearCache"), Strings.t("settings.cacheCleared", removed))
    }

    private fun setupPython() {
        if (!pythonSetupRunning.compareAndSet(false, true)) return
        val owner = SwingUtilities.getWindowAncestor(panel)
        val dialog = JDialog(owner, Strings.t("settings.pythonSetup"), Dialog.ModalityType.APPLICATION_MODAL)
        val output = JTextArea(16, 78).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 12)
            background = Theme.color("Qtide.page")
            foreground = Theme.color("Qtide.navSelectedText").let { if (Theme.dark) java.awt.Color(0xD5D8DD) else java.awt.Color(0x1F2328) }
            border = BorderFactory.createEmptyBorder(8, 10, 8, 10)
        }
        val status = UiKit.label(Strings.t("settings.pythonSetupRunning"), 13f, true)
        val closeBtn = JButton(Strings.t("common.close")).apply { isEnabled = false }
        closeBtn.addActionListener { dialog.dispose() }
        val content = JPanel(BorderLayout(0, 10)).apply {
            background = Theme.color("Qtide.card")
            border = BorderFactory.createEmptyBorder(16, 16, 16, 16)
            add(status, BorderLayout.NORTH)
            add(JScrollPane(output).apply { border = BorderFactory.createLineBorder(Theme.color("Qtide.border")) }, BorderLayout.CENTER)
            add(JPanel(FlowLayout(FlowLayout.RIGHT, 0, 0)).apply { isOpaque = false; add(closeBtn) }, BorderLayout.SOUTH)
        }
        dialog.contentPane = content
        dialog.setSize(760, 460)
        dialog.setLocationRelativeTo(owner)
        dialog.defaultCloseOperation = JDialog.DO_NOTHING_ON_CLOSE
        dialog.addWindowListener(object : java.awt.event.WindowAdapter() {
            override fun windowClosing(e: java.awt.event.WindowEvent) {
                if (closeBtn.isEnabled) dialog.dispose()
            }
        })

        Thread {
            val ok = container.python.createVenv { line ->
                SwingUtilities.invokeLater {
                    output.append(line + "\n")
                    output.caretPosition = output.document.length
                }
            }
            SwingUtilities.invokeLater {
                status.text = Strings.t(if (ok) "settings.pythonSetupDone" else "settings.pythonSetupFailed")
                status.foreground = if (ok) Theme.OK else Theme.ERROR
                closeBtn.isEnabled = true
                pythonSetupRunning.set(false)
            }
            app.refreshPythonStatus()
            SwingUtilities.invokeLater { if (panel.isDisplayable) refresh() }
        }.apply { isDaemon = true; name = "qtide-python-setup"; start() }

        dialog.isVisible = true
    }

    override fun refresh() {
        syncing = true
        try {
            autostartCheck.isSelected = settings.serverAutostart
            lanCheck.isSelected = settings.lanSharingEnabled
            bitchordAuthCheck.isSelected = settings.bitchordAuthEnabled
            logFileCheck.isSelected = settings.logToFile
            // The port spinner is intentionally not overwritten here: the one-second refresh tick
            // would otherwise reset a value the user is about to apply.
        } finally {
            syncing = false
        }
        cacheUsageLabel.text = Strings.t(
            "settings.cacheUsage",
            UiKit.formatBytes(container.audioCacheBytes()),
            UiKit.formatBytes(settings.cacheMaxMb.toLong() * 1024L * 1024L),
        )
        if (app.demo) return
        pythonSetupBtn.isEnabled = !pythonSetupRunning.get()
        val status = app.pythonStatus
        when {
            status == null -> {
                pythonStatusLabel.text = Strings.t("settings.pythonChecking")
                pythonStatusLabel.foreground = Theme.color("Qtide.muted")
                pythonDetailLabel.text = ""
            }
            status.ready -> {
                pythonStatusLabel.text = Strings.t("settings.pythonReady", status.version ?: "?", status.interpreter?.absolutePath ?: "")
                pythonStatusLabel.foreground = Theme.OK
                pythonDetailLabel.text = status.detail
            }
            status.interpreter == null -> {
                pythonStatusLabel.text = Strings.t("settings.pythonNotFound")
                pythonStatusLabel.foreground = Theme.WARN
                pythonDetailLabel.text = status.detail
            }
            else -> {
                pythonStatusLabel.text = Strings.t(
                    "settings.pythonMissing",
                    status.version ?: "?",
                    status.missing.joinToString(", "),
                )
                pythonStatusLabel.foreground = Theme.WARN
                pythonDetailLabel.text = status.interpreter.absolutePath
            }
        }
    }

    private companion object {
        fun idleLabels(): Array<String> = DesktopSettings.IDLE_AUTO_STOP_OPTIONS
            .map { if (it == 0) Strings.t("settings.never") else Strings.t("settings.minutes", it) }
            .toTypedArray()

        fun explicitLabels(): Array<String> = arrayOf(
            Strings.t("settings.explicitFirst"),
            Strings.t("settings.cleanFirst"),
            Strings.t("settings.explicitAny"),
        )

        fun themeLabels(): Array<String> = arrayOf(
            Strings.t("settings.themeSystem"),
            Strings.t("settings.themeLight"),
            Strings.t("settings.themeDark"),
        )

        val THEME_MODES: List<String> = listOf(
            DesktopSettings.THEME_SYSTEM,
            DesktopSettings.THEME_LIGHT,
            DesktopSettings.THEME_DARK,
        )
    }
}
