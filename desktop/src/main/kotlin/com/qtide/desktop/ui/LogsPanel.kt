package com.qtide.desktop.ui

import com.qtide.desktop.DesktopApp
import com.qtide.desktop.data.LogEntry
import com.qtide.desktop.data.LogLevel
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import javax.swing.BorderFactory
import javax.swing.JTable
import javax.swing.SwingUtilities
import javax.swing.border.LineBorder
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

/** Logs tab: masked in-memory ring buffer with copy / clear / open-file actions. */
class LogsPanel(private val app: DesktopApp) : Refreshable {
    private val model = LogTableModel()
    private val table = JTable(model)
    private val panel = javax.swing.JPanel(BorderLayout())
    private var lastCount = -1
    private var lastStamp = -1L

    /** The Swing component to add to the window. */
    val component: javax.swing.JComponent get() = panel

    init {
        panel.background = Theme.color("Qtide.page")
        panel.border = BorderFactory.createEmptyBorder(22, 26, 22, 26)

        val buttons = javax.swing.JPanel(FlowLayout(FlowLayout.RIGHT, 8, 0)).apply {
            isOpaque = false
            add(UiKit.button(Strings.t("logs.copy")) {
                UiKit.copyToClipboard(app.container.log.formatAll())
            })
            add(UiKit.button(Strings.t("logs.openFile")) {
                val file = app.container.paths.logFile
                val opened = runCatching {
                    if (file.isFile) {
                        Desktop.getDesktop().open(file)
                        true
                    } else {
                        UiKit.openFolder(file.parentFile)
                    }
                }.getOrDefault(false)
                if (!opened) UiKit.info(panel, Strings.t("logs.openFile"), file.absolutePath)
            })
            add(UiKit.button(Strings.t("logs.clear")) {
                app.container.log.clear()
                lastCount = -1
                lastStamp = -1L
                refresh()
            })
        }
        // Title and buttons share the first line; the long subtitle gets its own full-width line
        // so it is never squeezed between the title and the buttons.
        val headerRow = javax.swing.JPanel(BorderLayout(0, 4)).apply {
            isOpaque = false
            val titleRow = javax.swing.JPanel(BorderLayout()).apply {
                isOpaque = false
                add(UiKit.title(Strings.t("logs.title")), BorderLayout.WEST)
                add(buttons, BorderLayout.EAST)
            }
            add(titleRow, BorderLayout.NORTH)
            add(UiKit.subtitle(Strings.t("logs.subtitle")), BorderLayout.SOUTH)
        }

        table.apply {
            setShowGrid(false)
            rowHeight = 26
            intercellSpacing = Dimension(0, 0)
            tableHeader.reorderingAllowed = false
            fillsViewportHeight = true
            autoResizeMode = JTable.AUTO_RESIZE_LAST_COLUMN
            columnModel.getColumn(0).preferredWidth = 70
            columnModel.getColumn(0).maxWidth = 80
            columnModel.getColumn(1).preferredWidth = 60
            columnModel.getColumn(1).maxWidth = 70
            columnModel.getColumn(2).preferredWidth = 70
            columnModel.getColumn(2).maxWidth = 90
            columnModel.getColumn(3).cellRenderer = MessageRenderer()
            columnModel.getColumn(1).cellRenderer = LevelRenderer()
        }
        val scroll = javax.swing.JScrollPane(table).apply {
            border = LineBorder(Theme.color("Qtide.border"), 1, true)
            viewport.background = Theme.color("Qtide.card")
            verticalScrollBar.unitIncrement = 24
        }
        val wrapper = javax.swing.JPanel(BorderLayout(0, 12)).apply {
            isOpaque = false
            add(headerRow, BorderLayout.NORTH)
            add(scroll, BorderLayout.CENTER)
        }
        panel.add(wrapper, BorderLayout.CENTER)
    }

    override fun refresh() {
        val entries = app.container.log.entries.value
        val stamp = entries.lastOrNull()?.timestampMs ?: 0L
        if (entries.size == lastCount && stamp == lastStamp) return
        lastCount = entries.size
        lastStamp = stamp
        val bar = table.parent?.parent?.let { (it as? javax.swing.JScrollPane)?.verticalScrollBar }
        val atBottom = bar == null || bar.value + bar.visibleAmount >= bar.maximum - 4
        model.setEntries(entries)
        if (atBottom && bar != null) {
            SwingUtilities.invokeLater { bar.value = bar.maximum }
        }
    }

    private inner class LevelRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            if (c is javax.swing.JLabel && !isSelected) {
                c.foreground = when (model.entryAt(row)?.level) {
                    LogLevel.ERROR -> Theme.ERROR
                    LogLevel.WARN -> Theme.WARN
                    LogLevel.INFO -> Theme.OK
                    else -> Theme.color("Qtide.muted")
                }
                c.font = c.font.deriveFont(Font.BOLD, 12f)
            }
            return c
        }
    }

    private inner class MessageRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int,
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            if (c is javax.swing.JLabel) {
                c.font = Font(Font.MONOSPACED, Font.PLAIN, 12)
                c.toolTipText = value?.toString()
            }
            return c
        }
    }

    private class LogTableModel : AbstractTableModel() {
        private var entries: List<LogEntry> = emptyList()

        fun setEntries(next: List<LogEntry>) {
            entries = next
            fireTableDataChanged()
        }

        fun entryAt(row: Int): LogEntry? = entries.getOrNull(row)

        override fun getRowCount(): Int = entries.size

        override fun getColumnCount(): Int = 4

        override fun getColumnName(column: Int): String = Strings.t(
            listOf("logs.col.time", "logs.col.level", "logs.col.tag", "logs.col.message")[column],
        )

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val entry = entries[rowIndex]
            return when (columnIndex) {
                0 -> entry.time()
                1 -> entry.level.name
                2 -> entry.tag
                else -> entry.message
            }
        }
    }
}
