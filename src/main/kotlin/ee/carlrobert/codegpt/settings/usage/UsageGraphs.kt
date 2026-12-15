package ee.carlrobert.codegpt.settings.usage

import com.intellij.DynamicBundle
import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Graphics
import java.awt.GridLayout
import java.awt.event.MouseEvent
import java.text.NumberFormat
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JScrollPane
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

internal class UsageGraphs(private val number: NumberFormat) : JPanel(BorderLayout(0, JBUI.scale(6))) {
    private val heading = JBLabel()
    private val details = JBLabel()
    private val plot = JPanel(BorderLayout())

    init {
        border = JBUI.Borders.empty(8, 4)
        add(JPanel(BorderLayout(0, JBUI.scale(6))).apply {
            add(heading, BorderLayout.NORTH)
            add(plot, BorderLayout.CENTER)
            add(details, BorderLayout.SOUTH)
        }, BorderLayout.NORTH)
    }

    fun update(period: UsagePeriod, bins: List<UsageDay>, days: List<UsageDay>, date: LocalDate, today: LocalDate) {
        heading.text = if (period == UsagePeriod.YEAR) CodeGPTBundle.get("ui.usage.dailyActivityYear", date.year.toString()) else CodeGPTBundle.get("ui.usage.reportedTokensOverTime")
        plot.removeAll()
        details.text = when {
            date.isAfter(today) -> "Select a date up to today."
            else -> describe(days.firstOrNull { it.day == date.toEpochDay() } ?: UsageDay(day = date.toEpochDay()))
        }
        if (bins.isNotEmpty()) {
            when (period) {
                UsagePeriod.DAY -> heading.text = CodeGPTBundle.get("ui.usage.dailyActivity")
                UsagePeriod.WEEK, UsagePeriod.MONTH -> plot.add(createBars(bins), BorderLayout.NORTH)
                UsagePeriod.YEAR -> plot.add(createYear(date, today, days), BorderLayout.NORTH)
            }
        }
        if (bins.any { it.responsesWithEstimate > 0 }) {
            heading.text = CodeGPTBundle.get("ui.usage.estimateLegend")
        }
        revalidate()
        repaint()
    }

    private fun createBars(bins: List<UsageDay>): JScrollPane {
        val maximum = bins.maxOf { it.chartTokens }.coerceAtLeast(1)
        val bars = JPanel(GridLayout(1, bins.size, JBUI.scale(3), 0)).apply {
            preferredSize = JBUI.size(maxOf(290, bins.size * 16), 124)
            isOpaque = false
        }
        bins.forEach { entry ->
            val day = LocalDate.ofEpochDay(entry.day)
            val caption = day.dayOfMonth.takeIf { bins.size <= 7 || it == 1 || it % 5 == 0 }?.toString().orEmpty()
            val description = describe(entry)
            bars.add(Bar(entry, maximum, caption).apply {
                accessibleContext.accessibleName = description
                toolTipText = description
                addActionListener { details.text = description }
            })
        }
        return scroll(bars)
    }

    private fun createYear(date: LocalDate, today: LocalDate, days: List<UsageDay>): JScrollPane {
        val first = date.withDayOfYear(1)
        val end = first.plusYears(1).minusDays(1)
        val gridStart = first.minusDays(first.dayOfWeek.value - 1L)
        val weeks = ChronoUnit.DAYS.between(gridStart, end).toInt() / 7 + 1
        val highlightEnd = minOf(end, today)
        val amounts = days.associateBy { it.day }
        val cells = List(weeks * 7) { index ->
            val day = gridStart.plusDays(index.toLong())
            if (day < first || day > highlightEnd) null else {
                val entry = amounts[day.toEpochDay()] ?: UsageDay(day = day.toEpochDay())
                ActivityCell(entry, describe(entry))
            }
        }
        val maximum = cells.mapNotNull { it?.entry?.chartTokens }.maxOrNull()?.coerceAtLeast(1) ?: 1
        val step = JBUI.scale(14)
        val grid = object : JBTable() {
            override fun getToolTipText(event: MouseEvent): String? {
                val row = rowAtPoint(event.point)
                val column = columnAtPoint(event.point)
                return if (row >= 0 && column >= 0) getValueAt(row, column)?.toString() else null
            }

            override fun changeSelection(rowIndex: Int, columnIndex: Int, toggle: Boolean, extend: Boolean) {
                super.changeSelection(rowIndex, columnIndex, toggle, extend)
                details.text = getValueAt(rowIndex, columnIndex)?.toString() ?: "No date selected."
            }
        }.apply {
            accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.annualActivity")
            toolTipText = CodeGPTBundle.get("ui.usage.annualActivity")
            model = object : AbstractTableModel() {
                override fun getRowCount() = 7
                override fun getColumnCount() = weeks
                override fun getValueAt(row: Int, column: Int) = cells[column * 7 + row]
            }
            autoResizeMode = JTable.AUTO_RESIZE_OFF
            tableHeader = null
            rowHeight = step
            setCellSelectionEnabled(true)
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            setShowGrid(false)
            setIntercellSpacing(JBUI.size(0, 0))
            setDefaultRenderer(Any::class.java, ActivityRenderer(maximum))
            for (index in 0 until weeks) {
                columnModel.getColumn(index).apply {
                    minWidth = step
                    maxWidth = step
                    preferredWidth = step
                }
            }
            preferredScrollableViewportSize = JBUI.size(520, 98)
        }
        val monthLabels = (1..12).associate { month ->
            val start = first.withMonth(month)
            ChronoUnit.DAYS.between(gridStart, start).toInt() / 7 to
                start.month.getDisplayName(TextStyle.SHORT, DynamicBundle.getLocale())
        }
        val months = object : JComponent() {
            override fun paintComponent(graphics: Graphics) {
                graphics.font = heading.font
                graphics.color = heading.foreground
                val y = JBUI.scale(13)
                monthLabels.forEach { (week, label) -> graphics.drawString(label, week * step + JBUI.scale(2), y) }
            }
        }.apply {
            preferredSize = Dimension(weeks * step, JBUI.scale(18))
        }
        return scroll(grid).apply { setColumnHeaderView(months) }
    }

    private fun describe(entry: UsageDay): String {
        val date = LocalDate.ofEpochDay(entry.day).toString()
        if (entry.responses == 0L) return "$date · ${CodeGPTBundle.get("ui.usage.noResponses")}"
        val amount = if (entry.responsesWithUsage > 0) CodeGPTBundle.get("ui.usage.tokenCount", number.format(entry.totalTokens))
            else CodeGPTBundle.get("ui.usage.tokenCountUnavailable")
        val counts = CodeGPTBundle.get("ui.usage.responsesCounted", number.format(entry.responsesWithUsage), number.format(entry.responses))
        val breakdown = if (entry.responsesWithBreakdown > 0)
            " · " + CodeGPTBundle.get("ui.usage.breakdown", number.format(entry.inputTokens), number.format(entry.outputTokens)) else ""
        val estimate = if (entry.responsesWithEstimate > 0)
            " · " + CodeGPTBundle.get("ui.usage.estimateCount", number.format(entry.estimatedTokens)) else ""
        return "$date · $amount$estimate · $counts$breakdown"
    }

    private fun scroll(content: Component) = JBScrollPane(
        content, JScrollPane.VERTICAL_SCROLLBAR_NEVER, JScrollPane.HORIZONTAL_SCROLLBAR_AS_NEEDED
    ).apply { border = JBUI.Borders.empty() }

    private data class ActivityCell(val entry: UsageDay, val description: String) {
        override fun toString() = description
    }

    private class Bar(private val entry: UsageDay, private val maximum: Long, private val caption: String) : JButton() {
        init {
            border = JBUI.Borders.empty()
            isContentAreaFilled = false
            isFocusPainted = false
        }

        override fun paintComponent(graphics: Graphics) {
            super.paintComponent(graphics)
            val gap = JBUI.scale(3)
            val axis = height - JBUI.scale(20)
            val width = (this.width / 2).coerceAtLeast(1)
            val left = (this.width - width) / 2
            graphics.color = axisColor
            graphics.drawLine(0, axis, this.width, axis)
            val barHeight = ((axis - gap) * (entry.chartTokens.toDouble() / maximum)).toInt().coerceAtLeast(2)
            if (entry.responsesWithEstimate > 0) {
                graphics.color = estimateColor
                graphics.fillRoundRect(left, axis - barHeight, width, barHeight, gap, gap)
            }
            if (entry.responsesWithUsage > 0 && (entry.totalTokens > 0 || entry.responsesWithEstimate == 0L)) {
                val reported = ((axis - gap) * (entry.totalTokens.toDouble() / maximum)).toInt().coerceAtLeast(2)
                graphics.color = activityColors.last()
                graphics.fillRoundRect(left, axis - reported, width, reported, gap, gap)
            }
            if (entry.responses > entry.responsesWithUsage + entry.responsesWithEstimate) {
                graphics.color = foreground
                graphics.fillOval((this.width - gap) / 2, axis + gap, gap, gap)
            }
            graphics.color = foreground
            graphics.font = font
            graphics.drawString(caption, (this.width - graphics.fontMetrics.stringWidth(caption)) / 2,
                height - JBUI.scale(2))
            if (hasFocus()) {
                graphics.color = activityColors.last()
                graphics.drawRect(0, 0, this.width - 1, height - 1)
            }
        }
    }

    private class ActivityRenderer(private val maximum: Long) : DefaultTableCellRenderer() {
        private var cell: ActivityCell? = null
        private var selected = false

        override fun getTableCellRendererComponent(
            table: JTable, value: Any?, isSelected: Boolean, hasFocus: Boolean, row: Int, column: Int
        ): Component {
            super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            cell = value as? ActivityCell
            selected = isSelected
            background = table.background
            foreground = table.foreground
            text = ""
            accessibleContext.accessibleName = cell?.description.orEmpty()
            return this
        }

        override fun paintComponent(graphics: Graphics) {
            super.paintComponent(graphics)
            val entry = cell?.entry ?: return
            val inset = JBUI.scale(2)
            val size = (minOf(width, height) - inset * 2).coerceAtLeast(1)
            val level = ((entry.chartTokens.toDouble() / maximum) * activityColors.size).toInt()
                .coerceIn(0, activityColors.lastIndex)
            graphics.color = when {
                entry.responsesWithUsage > 0 -> activityColors[level]
                else -> axisColor
            }
            graphics.fillRoundRect(inset, inset, size, size, inset, inset)
            if (entry.responsesWithEstimate > 0) {
                val portion = ((entry.estimatedTokens.toDouble() / entry.chartTokens.coerceAtLeast(1)) * size)
                    .toInt().coerceAtLeast(1)
                graphics.color = estimateColor
                graphics.fillRoundRect(inset, inset, size, portion, inset, inset)
            }
            if (entry.responses > entry.responsesWithUsage + entry.responsesWithEstimate) {
                val dot = JBUI.scale(3)
                graphics.color = foreground
                graphics.fillOval((width - dot) / 2, (height - dot) / 2, dot, dot)
            }
            if (selected) {
                graphics.color = foreground
                graphics.drawRoundRect(inset - 1, inset - 1, size + 1, size + 1, inset, inset)
            }
        }
    }

    private companion object {
        val estimateColor = JBColor(Color(189, 106, 15), Color(236, 168, 75))
        val axisColor = JBColor(Color(222, 227, 231), Color(70, 75, 82))
        val activityColors = listOf(
            JBColor(Color(134, 217, 189), Color(39, 108, 91)),
            JBColor(Color(74, 176, 143), Color(52, 145, 121)),
            JBColor(Color(28, 137, 108), Color(66, 182, 149)),
            JBColor(Color(13, 106, 88), Color(103, 215, 181))
        )
    }
}
