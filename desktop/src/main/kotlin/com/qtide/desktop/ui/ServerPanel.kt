package com.qtide.desktop.ui

import com.qtide.core.model.Service
import com.qtide.core.server.LastRequest
import com.qtide.core.server.ServerStatsSnapshot
import com.qtide.core.server.ServiceRequestStats
import com.qtide.desktop.DesktopApp
import com.qtide.desktop.DesktopLinks
import com.qtide.desktop.server.ServerState
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.GridLayout
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.JTextField
import javax.swing.SwingUtilities
import javax.swing.table.AbstractTableModel

/** Server tab: status, start/stop/restart, addresses and live session statistics. */
class ServerPanel(private val app: DesktopApp) : JPanel(BorderLayout()), Refreshable {
    private val container get() = app.container
    private val settings get() = app.container.settings

    private val dot = StatusDot(22)
    private val statusTitle = UiKit.label("", 20f, true)
    private val statusDetail = UiKit.muted("", 12.5f)
    private val startBtn = UiKit.accentButton(Strings.t("server.start")) { startServer() }
    private val stopBtn = UiKit.button(Strings.t("server.stop")) { stopServer() }
    private val restartBtn = UiKit.button(Strings.t("server.restart")) { restartServer() }
    private val linksPageBtn = UiKit.button(Strings.t("server.linksPage")) { openLinksPage() }
    private val addressField = UiKit.readOnlyField("")
    private val lanField = UiKit.readOnlyField("")
    private val lanHint = UiKit.muted("", 12f)
    private val uptimeValue = UiKit.label("—", 18f, true)
    private val requestsValue = UiKit.label("0", 18f, true)
    private val failedValue = UiKit.label("0", 18f, true)
    private val sentValue = UiKit.label("0 B", 18f, true)
    private val activeValue = UiKit.label("0", 18f, true)
    private val lastRequestLabel = UiKit.muted(Strings.t("server.lastRequest.none"), 12.5f)
    private val statsModel = ServiceStatsModel()

    init {
        val items = ArrayList<JComponent>()
        if (app.demo) items += demoBanner()
        items += UiKit.header(Strings.t("server.title"), Strings.t("server.subtitle"))
        items += buildStatusCard()
        items += buildAddressCard()
        items += buildStatsCard()
        items += buildServiceCard()
        add(UiKit.page(UiKit.stack(items, 14)), BorderLayout.CENTER)
    }

    private fun demoBanner(): JPanel = JPanel(BorderLayout()).apply {
        background = Theme.color("Qtide.card")
        border = BorderFactory.createCompoundBorder(
            javax.swing.border.LineBorder(Theme.WARN, 1, true),
            BorderFactory.createEmptyBorder(10, 14, 10, 14),
        )
        add(UiKit.label(Strings.t("server.demoBanner"), 12.5f, true, Theme.WARN), BorderLayout.CENTER)
    }

    private fun buildStatusCard(): JPanel {
        val left = JPanel(BorderLayout(14, 0)).apply {
            isOpaque = false
            add(dot, BorderLayout.WEST)
            val texts = JPanel(BorderLayout(0, 3)).apply {
                isOpaque = false
                add(statusTitle, BorderLayout.NORTH)
                add(statusDetail, BorderLayout.CENTER)
            }
            add(texts, BorderLayout.CENTER)
        }
        val buttons = JPanel(FlowLayout(FlowLayout.LEFT, 8, 0)).apply {
            isOpaque = false
            add(startBtn)
            add(stopBtn)
            add(restartBtn)
            add(linksPageBtn)
        }
        val body = JPanel(BorderLayout(0, 14)).apply {
            isOpaque = false
            add(left, BorderLayout.CENTER)
            add(buttons, BorderLayout.SOUTH)
        }
        return UiKit.card(body)
    }

    private fun buildAddressCard(): JPanel {
        val rows = UiKit.stack(
            listOf(
                addressRow(Strings.t("server.address"), addressField),
                addressRow(Strings.t("server.lanAddress"), lanField),
                lanHint,
            ),
            8,
        )
        return UiKit.card(rows)
    }

    private fun addressRow(caption: String, field: JTextField): JPanel = JPanel(BorderLayout(10, 0)).apply {
        isOpaque = false
        val cap = UiKit.muted(caption, 12f).apply { preferredSize = Dimension(110, preferredSize.height) }
        add(cap, BorderLayout.WEST)
        add(field, BorderLayout.CENTER)
        add(UiKit.copyButton(caption) { field.text }, BorderLayout.EAST)
    }

    private fun buildStatsCard(): JPanel {
        val grid = JPanel(GridLayout(1, 5, 10, 0)).apply { isOpaque = false }
        grid.add(statTile(Strings.t("server.stat.uptime"), uptimeValue))
        grid.add(statTile(Strings.t("server.stat.requests"), requestsValue))
        grid.add(statTile(Strings.t("server.stat.failed"), failedValue))
        grid.add(statTile(Strings.t("server.stat.sent"), sentValue))
        grid.add(statTile(Strings.t("server.stat.active"), activeValue))
        val body = JPanel(BorderLayout(0, 12)).apply {
            isOpaque = false
            add(grid, BorderLayout.CENTER)
            add(lastRequestLabel, BorderLayout.SOUTH)
        }
        return UiKit.card(Strings.t("server.stats"), body)
    }

    private fun statTile(caption: String, value: JLabel): JPanel = JPanel(BorderLayout(0, 2)).apply {
        isOpaque = false
        add(UiKit.muted(caption, 11.5f), BorderLayout.NORTH)
        add(value, BorderLayout.CENTER)
    }

    private fun buildServiceCard(): JPanel {
        val table = JTable(statsModel).apply {
            setShowGrid(false)
            rowHeight = 28
            intercellSpacing = Dimension(0, 0)
            tableHeader.reorderingAllowed = false
            isFocusable = false
            columnModel.getColumn(0).preferredWidth = 130
            columnModel.getColumn(1).preferredWidth = 80
            columnModel.getColumn(2).preferredWidth = 80
            columnModel.getColumn(3).preferredWidth = 100
            columnModel.getColumn(4).preferredWidth = 240
        }
        val scroll = JScrollPane(table).apply {
            preferredSize = Dimension(620, 28 * 6 + 26)
            border = BorderFactory.createEmptyBorder()
            viewport.background = Theme.color("Qtide.card")
        }
        return UiKit.card(Strings.t("server.perService"), scroll)
    }

    override fun refresh() {
        val state = app.server.state.value
        val running = state is ServerState.Running
        when (state) {
            is ServerState.Running -> {
                dot.color = Theme.OK
                statusTitle.text = Strings.t("server.status.running")
                val bind = if (settings.lanSharingEnabled) "0.0.0.0" else "127.0.0.1"
                statusDetail.text = Strings.t(
                    if (settings.lanSharingEnabled) "server.status.runningDetailLan" else "server.status.runningDetail",
                    bind, state.port,
                )
            }
            ServerState.Stopped -> {
                dot.color = if (Theme.dark) java.awt.Color(0x8A9099) else java.awt.Color(0xA0A6AE)
                statusTitle.text = Strings.t("server.status.stopped")
                statusDetail.text = Strings.t("server.status.stoppedDetail", settings.port)
            }
            ServerState.Starting -> {
                dot.color = Theme.WARN
                statusTitle.text = Strings.t("server.status.starting")
                statusDetail.text = "…"
            }
            is ServerState.PortBusy -> {
                dot.color = Theme.WARN
                statusTitle.text = Strings.t("server.status.portBusy", state.port)
                statusDetail.text = Strings.t("server.portBusyDetail")
            }
            is ServerState.Error -> {
                dot.color = Theme.ERROR
                statusTitle.text = Strings.t("server.status.error", state.message)
                statusDetail.text = Strings.t("server.errorDetail")
            }
        }
        val starting = state is ServerState.Starting
        startBtn.isEnabled = !starting && state !is ServerState.Running
        stopBtn.isEnabled = state is ServerState.Running || state is ServerState.PortBusy || state is ServerState.Error
        restartBtn.isEnabled = !starting
        linksPageBtn.isEnabled = running

        val port = app.server.actualPort
        val lanHost = DesktopLinks.lanAddress()
        addressField.text = "http://127.0.0.1:$port/"
        if (settings.lanSharingEnabled && lanHost != null) {
            lanField.text = "http://$lanHost:$port/"
            lanHint.text = Strings.t("server.lanOn", "$lanHost:$port")
        } else {
            lanField.text = "—"
            lanHint.text = if (settings.lanSharingEnabled) Strings.t("server.lanNoNetwork") else Strings.t("server.lanOff")
        }

        val snap = container.serverStats.state.value
        uptimeValue.text = if (running) UiKit.formatUptime(snap.uptimeMs()) else "—"
        requestsValue.text = snap.totalRequests.toString()
        failedValue.text = snap.failedRequests.toString()
        sentValue.text = UiKit.formatBytes(snap.bytesSent)
        activeValue.text = snap.activeRequests.toString()
        lastRequestLabel.text = formatLastRequest(snap.lastRequest)
        statsModel.update(snap)
    }

    private fun formatLastRequest(last: LastRequest?): String {
        if (last == null) return Strings.t("server.lastRequest.none")
        val service = last.serviceSlug?.let { Service.fromSlug(it)?.brandName ?: it } ?: "—"
        return "${Strings.t("server.lastRequest")}: ${last.endpoint} · $service · HTTP ${last.status}"
    }

    private fun startServer() = runServerAction {
        settings.serverShouldRun = true
        app.server.start()
    }

    private fun stopServer() = runServerAction {
        settings.serverShouldRun = false
        app.server.stop()
    }

    private fun restartServer() = runServerAction {
        settings.serverShouldRun = true
        app.server.restart()
    }

    private fun runServerAction(action: () -> Unit) {
        Thread {
            action()
            SwingUtilities.invokeLater { refresh() }
        }.apply { isDaemon = true; start() }
    }

    private fun openLinksPage() {
        val url = "http://${DesktopLinks.host(settings.lanSharingEnabled)}:${app.server.actualPort}/"
        if (!UiKit.openUrl(url)) UiKit.info(this, Strings.t("server.linksPage"), url)
    }

    private class ServiceStatsModel : AbstractTableModel() {
        data class Row(val service: Service, val requests: Long, val failed: Long, val bytes: Long, val delivered: String)

        private var rows: List<Row> = emptyList()

        fun update(snapshot: ServerStatsSnapshot) {
            val next = Service.entries.map { svc ->
                val stats = snapshot.perService[svc] ?: ServiceRequestStats()
                Row(
                    service = svc,
                    requests = stats.requests,
                    failed = stats.failed,
                    bytes = stats.bytesSent,
                    delivered = snapshot.lastDelivered[svc]?.label().orEmpty().ifBlank { "—" },
                )
            }
            if (next != rows) {
                rows = next
                fireTableDataChanged()
            }
        }

        override fun getRowCount(): Int = rows.size

        override fun getColumnCount(): Int = 5

        override fun getColumnName(column: Int): String = Strings.t(
            listOf(
                "server.col.service",
                "server.col.requests",
                "server.col.failed",
                "server.col.sent",
                "server.col.delivered",
            )[column],
        )

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val row = rows[rowIndex]
            return when (columnIndex) {
                0 -> row.service.brandName
                1 -> row.requests
                2 -> row.failed
                3 -> UiKit.formatBytes(row.bytes)
                else -> row.delivered
            }
        }
    }
}
