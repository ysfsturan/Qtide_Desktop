package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.DesktopLinks
import com.qtide.desktop.server.ServerState
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import javax.swing.BorderFactory
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.border.LineBorder

/**
 * Add-ons tab: the copy-paste links for Mochy, BitChord (plus its share code) and LastWave
 * for every signed-in service. Links are rebuilt whenever the port, host, pathKey, target
 * selection or signed-in services change.
 */
class AddonsPanel(private val app: DesktopApp) : JPanel(BorderLayout()), Refreshable {
    private val settings get() = app.container.settings

    private val stoppedLabel = UiKit.label("", 12.5f, true, Theme.WARN)
    private val stoppedBanner = object : UiKit.CardPanel() {
        init {
            background = Theme.color("Qtide.card")
            border = BorderFactory.createCompoundBorder(
                LineBorder(Theme.WARN, 1, true),
                BorderFactory.createEmptyBorder(10, 14, 10, 14),
            )
            add(stoppedLabel, BorderLayout.CENTER)
            isVisible = false
        }
    }
    private val linksPageHint = UiKit.muted("", 12f)
    private val mochyCheck = JCheckBox("Mochy")
    private val bitchordCheck = JCheckBox("BitChord")
    private val lastwaveCheck = JCheckBox("LastWave")
    private val cardsPanel = UiKit.StackPanel(12)
    private var builtSignature = ""
    private var syncing = false

    init {
        for (check in listOf(mochyCheck, bitchordCheck, lastwaveCheck)) {
            check.isOpaque = false
            check.font = check.font.deriveFont(13f)
            check.addActionListener {
                if (syncing) return@addActionListener
                settings.targetMochy = mochyCheck.isSelected
                settings.targetBitchord = bitchordCheck.isSelected
                settings.targetLastWave = lastwaveCheck.isSelected
                builtSignature = ""
                refresh()
            }
        }
        val targetsCard = JPanel(FlowLayout(FlowLayout.LEFT, 14, 0)).apply {
            isOpaque = false
            add(UiKit.muted(Strings.t("addons.targets"), 12.5f))
            add(mochyCheck)
            add(bitchordCheck)
            add(lastwaveCheck)
        }
        val hints = UiKit.card(
            UiKit.stack(
                listOf(
                    UiKit.paragraph(Strings.t("addons.mochyHint")),
                    UiKit.paragraph(Strings.t("addons.bitchordHint")),
                    UiKit.paragraph(Strings.t("addons.lastwaveHint")),
                ),
                6,
            ),
        )
        val items = ArrayList<JComponent>()
        items += UiKit.header(Strings.t("addons.title"), Strings.t("addons.subtitle"))
        items += stoppedBanner
        items += UiKit.card(targetsCard)
        items += hints
        items += linksPageHint
        items += cardsPanel
        add(UiKit.page(UiKit.stack(items, 12)), BorderLayout.CENTER)
    }

    override fun refresh() {
        val running = app.server.state.value is ServerState.Running
        val connected = app.accounts.connectedServices()
        val port = app.server.actualPort
        val host = DesktopLinks.host(settings.lanSharingEnabled)
        val pageHost = DesktopLinks.host(settings.lanSharingEnabled)

        stoppedBanner.isVisible = !running
        stoppedLabel.text = Strings.t("addons.serverStopped", settings.port)
        linksPageHint.text = Strings.t("addons.linksPageHint", "$pageHost:$port")

        syncing = true
        mochyCheck.isSelected = settings.targetMochy
        bitchordCheck.isSelected = settings.targetBitchord
        lastwaveCheck.isSelected = settings.targetLastWave
        syncing = false

        val targets = "${settings.targetMochy},${settings.targetBitchord},${settings.targetLastWave}"
        val signature = "${connected.joinToString(",") { it.slug }}|$port|$host|${settings.pathKey()}|$targets|$running"
        if (signature == builtSignature) return
        builtSignature = signature
        rebuild(connected, port, host)
    }

    private fun rebuild(connected: List<Service>, port: Int, host: String) {
        cardsPanel.removeAll()
        if (connected.isEmpty()) {
            cardsPanel.add(UiKit.card(UiKit.paragraph(Strings.t("addons.none"), 13f)))
        } else {
            connected.forEach { service -> cardsPanel.add(serviceCard(service, port, host)) }
        }
        cardsPanel.revalidate()
        cardsPanel.repaint()
    }

    private fun serviceCard(service: Service, port: Int, host: String): JPanel {
        val pathKey = settings.pathKey()
        val rows = ArrayList<JComponent>()
        rows += UiKit.label(service.brandName, 15f, true)
        if (settings.targetMochy) {
            rows += linkRow("Mochy", DesktopLinks.mochyLink(pathKey, service, port, host))
        }
        if (settings.targetBitchord) {
            val bc = DesktopLinks.bitchordLink(pathKey, service, port, host)
            rows += linkRow("BitChord", bc)
            rows += linkRow(Strings.t("addons.shareCode"), DesktopLinks.shareCode(bc))
        }
        if (settings.targetLastWave) {
            rows += linkRow("LastWave", DesktopLinks.lastwaveLink(pathKey, service, port, host))
        }
        return UiKit.card(UiKit.stack(rows, 8))
    }

    private fun linkRow(caption: String, value: String): JPanel = JPanel(BorderLayout(10, 0)).apply {
        isOpaque = false
        val cap = UiKit.muted(caption, 12f).apply { preferredSize = Dimension(96, preferredSize.height) }
        add(cap, BorderLayout.WEST)
        add(UiKit.readOnlyField(value), BorderLayout.CENTER)
        add(UiKit.copyButton(caption) { value }, BorderLayout.EAST)
    }
}
