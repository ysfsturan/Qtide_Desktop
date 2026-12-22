package com.qtide.desktop.ui

import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Desktop
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.util.Locale
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JOptionPane
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTextField
import javax.swing.SwingConstants
import javax.swing.border.LineBorder

/** Small Swing building blocks shared by the desktop panels. */
object UiKit {
    fun label(text: String, size: Float = 13f, bold: Boolean = false, color: Color? = null): JLabel =
        JLabel(text).apply {
            font = font.deriveFont(if (bold) Font.BOLD else Font.PLAIN, size)
            if (color != null) foreground = color
        }

    fun title(text: String): JLabel = label(text, 22f, true)

    fun subtitle(text: String): JLabel = label(text, 13f, false, Theme.color("Qtide.muted"))

    fun muted(text: String, size: Float = 12f): JLabel = label(text, size, false, Theme.color("Qtide.muted"))

    /** Wrapping label for longer explanatory text (HTML gives automatic line wrapping). */
    fun paragraph(text: String, size: Float = 12f, color: Color? = null): JLabel {
        val safe = escapeHtml(text)
        return JLabel("<html><body style='width: 520px'>$safe</body></html>").apply {
            font = font.deriveFont(Font.PLAIN, size)
            foreground = color ?: Theme.color("Qtide.muted")
            verticalAlignment = SwingConstants.TOP
        }
    }

    fun escapeHtml(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\n", "<br>")

    fun accentButton(text: String, onClick: () -> Unit): JButton = JButton(text).apply {
        putClientProperty(
            "FlatLaf.style",
            "background: #2F6BFF; foreground: #FFFFFF; hoverBackground: #4A80FF; " +
                "pressedBackground: #1F55D6; borderWidth: 0; focusWidth: 0; font: bold; margin: 7,16,7,16",
        )
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addActionListener { onClick() }
    }

    fun button(text: String, onClick: () -> Unit): JButton = JButton(text).apply {
        putClientProperty("FlatLaf.style", "margin: 7,14,7,14")
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        addActionListener { onClick() }
    }

    /** Card container: rounded border, card background, comfortable padding. */
    fun card(content: JComponent): JPanel = CardPanel().apply {
        background = Theme.color("Qtide.card")
        border = BorderFactory.createCompoundBorder(
            LineBorder(Theme.color("Qtide.border"), 1, true),
            BorderFactory.createEmptyBorder(14, 16, 14, 16),
        )
        add(content, BorderLayout.CENTER)
    }

    /** Card panel that stretches to the available width inside a vertical stack. */
    open class CardPanel : JPanel(BorderLayout()) {
        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** Vertical stack of components: full width, natural height, fixed gap, never shrinks children. */
    fun stack(components: List<JComponent>, gap: Int = 14): JPanel = StackPanel(gap).apply {
        components.forEach { add(it) }
    }

    /**
     * Deterministic vertical layout used for every page and card body. Each child gets the
     * full width and exactly its preferred height, so cards and labels grow when their text
     * changes (a BoxLayout would cache stale maximum sizes and shrink children when tight).
     */
    class StackPanel(private val gap: Int = 14) : JPanel(null) {
        init {
            isOpaque = false
        }

        override fun doLayout() {
            var y = 0
            val w = width
            for (child in components) {
                if (!child.isVisible) continue
                val pref = child.preferredSize
                child.setBounds(0, y, w, pref.height)
                y += pref.height + gap
            }
        }

        override fun getPreferredSize(): Dimension {
            var height = 0
            var width = 0
            var count = 0
            for (child in components) {
                if (!child.isVisible) continue
                val pref = child.preferredSize
                height += pref.height
                width = maxOf(width, pref.width)
                count++
            }
            if (count > 1) height += gap * (count - 1)
            return Dimension(width, height)
        }

        override fun getMinimumSize(): Dimension = preferredSize

        override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
    }

    /** Wraps [content] in a borderless vertical scroll pane with page padding. */
    fun page(content: JComponent): JPanel = JPanel(BorderLayout()).apply {
        background = Theme.color("Qtide.page")
        border = BorderFactory.createEmptyBorder(22, 26, 22, 26)
        val scroll = JScrollPane(content)
        scroll.border = null
        scroll.isOpaque = false
        scroll.viewport.isOpaque = false
        scroll.verticalScrollBar.unitIncrement = 18
        scroll.horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        add(scroll, BorderLayout.CENTER)
    }

    /** Page header: large title with a muted subtitle underneath. */
    fun header(title: String, subtitle: String): JPanel = JPanel(BorderLayout(0, 4)).apply {
        isOpaque = false
        add(title(title), BorderLayout.NORTH)
        add(subtitle(subtitle), BorderLayout.CENTER)
    }

    fun card(title: String, content: JComponent): JPanel {
        val body = JPanel(BorderLayout(0, 10)).apply { isOpaque = false }
        body.add(label(title, 14f, true), BorderLayout.NORTH)
        body.add(content, BorderLayout.CENTER)
        return card(body)
    }

    /** Horizontal row: fixed-width caption on the left, control in the middle, optional hint below. */
    fun settingRow(caption: String, control: JComponent, hint: String? = null): JPanel {
        val row = JPanel(BorderLayout(12, 0)).apply { isOpaque = false }
        val name = label(caption, 13f).apply {
            preferredSize = Dimension(300, preferredSize.height)
            toolTipText = caption
        }
        row.add(name, BorderLayout.WEST)
        val right = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(alignLeft(control))
            if (!hint.isNullOrBlank()) {
                add(Box.createVerticalStrut(4))
                add(alignLeft(paragraph(hint, 11.5f)))
            }
        }
        row.add(right, BorderLayout.CENTER)
        return row
    }

    fun alignLeft(component: JComponent): JPanel = JPanel(FlowLayout(FlowLayout.LEFT, 0, 0)).apply {
        isOpaque = false
        add(component)
    }

    /** Read-only, selectable text field for links and codes. */
    fun readOnlyField(text: String): JTextField = JTextField(text).apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        putClientProperty("FlatLaf.style", "background: transparent; borderWidth: 0; margin: 0,0,0,0")
        cursor = Cursor.getPredefinedCursor(Cursor.TEXT_CURSOR)
    }

    /** Copy button that briefly shows "Copied" after a successful copy. */
    fun copyButton(what: String, text: () -> String): JButton {
        val button = JButton(Strings.t("common.copy"))
        button.putClientProperty("FlatLaf.style", "margin: 4,10,4,10")
        button.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        button.addActionListener {
            copyToClipboard(text())
            val original = Strings.t("common.copy")
            button.text = Strings.t("common.copied")
            javax.swing.Timer(1400) { button.text = original }.apply { isRepeats = false; start() }
        }
        button.toolTipText = what
        return button
    }

    fun copyToClipboard(text: String) {
        runCatching {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)
        }
    }

    /** Opens an http(s) URL in the default browser; false when no browser could be opened. */
    fun openUrl(url: String): Boolean = runCatching {
        if (!Desktop.isDesktopSupported()) return false
        val desktop = Desktop.getDesktop()
        if (!desktop.isSupported(Desktop.Action.BROWSE)) return false
        desktop.browse(URI(url))
        true
    }.getOrDefault(false)

    fun openFolder(dir: File): Boolean = runCatching {
        dir.mkdirs()
        if (!Desktop.isDesktopSupported()) return false
        Desktop.getDesktop().open(dir)
        true
    }.getOrDefault(false)

    fun confirm(parent: Component, title: String, message: String, okText: String): Boolean {
        val options = arrayOf<Any>(okText, Strings.t("common.cancel"))
        return JOptionPane.showOptionDialog(
            parent, message, title, JOptionPane.YES_NO_OPTION, JOptionPane.QUESTION_MESSAGE,
            null, options, options[1],
        ) == JOptionPane.YES_OPTION
    }

    fun info(parent: Component, title: String, message: String) {
        JOptionPane.showMessageDialog(parent, message, title, JOptionPane.INFORMATION_MESSAGE)
    }

    fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.lastIndex) {
            value /= 1024.0
            unit++
        }
        return String.format(Locale.US, if (value >= 100) "%.0f %s" else "%.1f %s", value, units[unit])
    }

    fun formatUptime(ms: Long): String {
        if (ms <= 0) return "—"
        val totalSeconds = ms / 1000
        val hours = totalSeconds / 3600
        val minutes = (totalSeconds % 3600) / 60
        val seconds = totalSeconds % 60
        return when {
            hours > 0 -> String.format(Locale.US, "%dh %02dm %02ds", hours, minutes, seconds)
            minutes > 0 -> String.format(Locale.US, "%dm %02ds", minutes, seconds)
            else -> "${seconds}s"
        }
    }
}
