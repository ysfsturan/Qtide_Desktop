package com.qtide.desktop.ui

import java.awt.Color
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import javax.swing.JComponent

/** Small filled status indicator (green = running, grey = stopped, orange = busy, red = error). */
class StatusDot(private val size: Int = 16) : JComponent() {
    var color: Color = Theme.OK
        set(value) {
            field = value
            repaint()
        }

    init {
        preferredSize = Dimension(size, size)
        minimumSize = Dimension(size, size)
        maximumSize = Dimension(size, size)
    }

    override fun paintComponent(g: Graphics) {
        val g2 = g.create() as Graphics2D
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            val inset = size / 5
            g2.color = Color(color.red, color.green, color.blue, 55)
            g2.fillOval(0, 0, size, size)
            g2.color = color
            g2.fillOval(inset, inset, size - 2 * inset, size - 2 * inset)
        } finally {
            g2.dispose()
        }
    }
}
