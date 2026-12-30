package ee.carlrobert.codegpt.ui

import com.intellij.ui.JBColor
import com.intellij.util.ui.JBUI
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Graphics
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Path2D
import javax.swing.Icon

enum class PilotIcon : Icon {
    SIDEBAR, DETAILS, WINDOW, SEND, STOP, AGENT, CHAT, HISTORY, NEW, CATEGORY, FOLDER, TASKS, MORE, SEARCH, EDIT, UP, DOWN, RUN, PERSON, SETTINGS, DONE, ERROR;

    override fun getIconWidth() = JBUI.scale(16)
    override fun getIconHeight() = iconWidth

    override fun paintIcon(c: Component?, graphics: Graphics, x: Int, y: Int) {
        val g = graphics.create() as Graphics2D
        try {
            g.translate(x, y)
            g.scale(iconWidth / 16.0, iconHeight / 16.0)
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            g.stroke = BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            g.color = when (this) {
                RUN, AGENT, NEW -> JBColor(0x315FDB, 0x83ACFF)
                ERROR -> JBColor(0xC53A3A, 0xFF8585)
                DONE -> JBColor(0x218356, 0x69C493)
                else -> JBColor(0x515B69, 0xBEC5D2)
            }
            fun line(vararg points: Int) {
                val path = Path2D.Float()
                path.moveTo(points[0].toFloat(), points[1].toFloat())
                for (i in 2 until points.size step 2) path.lineTo(points[i].toFloat(), points[i + 1].toFloat())
                g.draw(path)
            }
            when (this) {
                SIDEBAR, DETAILS -> {
                    g.drawRoundRect(1, 2, 14, 12, 3, 3)
                    val divider = if (this == SIDEBAR) 6 else 10
                    line(divider, 3, divider, 13)
                }
                WINDOW -> { g.drawRoundRect(1, 4, 11, 10, 2, 2); line(5, 2, 14, 2, 14, 11) }
                SEND, STOP -> {
                    g.color = if (c?.isEnabled == false) JBColor(0x999EA8, 0x656B76)
                        else if (this == STOP) JBColor(0xC53A3A, 0xCD4D4D) else JBColor(0x315FDB, 0x4573DB)
                    g.fillOval(0, 0, 16, 16)
                    g.color = java.awt.Color.WHITE
                    if (this == STOP) g.fillRoundRect(5, 5, 6, 6, 2, 2)
                    else { line(8, 4, 8, 12); line(4, 8, 8, 4, 12, 8) }
                }
                AGENT -> { line(3, 13, 8, 2, 13, 13, 8, 10, 3, 13); line(8, 8, 8, 10) }
                CHAT -> line(2, 3, 14, 3, 14, 11, 8, 11, 4, 14, 4, 11, 2, 11, 2, 3)
                HISTORY -> { g.drawArc(2, 2, 12, 12, 150, -300); line(2, 2, 2, 6, 5, 6); line(8, 5, 8, 8, 11, 10) }
                NEW -> { line(8, 3, 8, 13); line(3, 8, 13, 8) }
                CATEGORY, FOLDER -> {
                    line(2, 13, 2, 3, 6, 3, 8, 5, 14, 5, 14, 13, 2, 13)
                    if (this == CATEGORY) { line(8, 7, 8, 11); line(6, 9, 10, 9) }
                }
                TASKS -> for (v in listOf(5, 11)) { line(2, v, 4, v + 2, 7, v - 2); line(9, v, 14, v) }
                MORE -> for (v in listOf(2, 7, 12)) g.fillOval(v, 7, 2, 2)
                SEARCH -> { g.drawOval(2, 2, 9, 9); line(10, 10, 14, 14) }
                EDIT -> line(2, 14, 3, 10, 11, 2, 14, 5, 6, 13, 2, 14)
                UP -> line(4, 10, 8, 6, 12, 10)
                DOWN -> line(4, 6, 8, 10, 12, 6)
                RUN -> line(4, 2, 13, 8, 4, 14, 4, 2)
                PERSON -> { g.drawOval(5, 2, 6, 6); g.drawArc(2, 10, 12, 8, 0, 180) }
                SETTINGS -> { line(2, 5, 14, 5); line(2, 11, 14, 11); line(6, 3, 6, 7); line(10, 9, 10, 13) }
                DONE -> line(3, 8, 7, 12, 13, 4)
                ERROR -> { g.drawOval(2, 2, 12, 12); line(8, 5, 8, 9); line(8, 11, 8, 11) }
            }
        } finally { g.dispose() }
    }
}
