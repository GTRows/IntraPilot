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
import java.awt.FlowLayout
import com.intellij.ui.components.JBCheckBox
import javax.swing.JComboBox
import javax.swing.JSeparator
import javax.swing.BoxLayout
import kotlin.math.roundToInt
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
    private val values = JBCheckBox(CodeGPTBundle.get("ui.usage.showValues"))
    private val activity = JBCheckBox(CodeGPTBundle.get("ui.usage.tools"))
    private val responses = JBCheckBox(CodeGPTBundle.get("ui.usage.modelResponses"))
    private val modelTable = JBCheckBox(CodeGPTBundle.get("ui.usage.modelUsage"))
    private val byFeature = CodeGPTBundle.get("ui.usage.byFeature")
    private val byModel = CodeGPTBundle.get("ui.usage.byModel")
    private val split = JComboBox(arrayOf(byFeature, byModel, CodeGPTBundle.get("ui.usage.split")))
    private val responseSplit = JComboBox(arrayOf(byModel, byFeature))
    private val scope = JComboBox(arrayOf(CodeGPTBundle.get("ui.usage.allAgents"),
        CodeGPTBundle.get("ui.usage.mainAgent"), CodeGPTBundle.get("ui.usage.children")))
    private val actions = JPanel(FlowLayout(FlowLayout.TRAILING, JBUI.scale(6), 0)).apply {
        add(values)
        add(split)
    }
    private val metrics = JPanel(GridLayout(1, 4, JBUI.scale(6), 0))
    private val panels = JPanel().apply { layout = BoxLayout(this, BoxLayout.Y_AXIS) }
    private val percentages = NumberFormat.getPercentInstance(DynamicBundle.getLocale()).apply { maximumFractionDigits = 1 }
    private val unknown = CodeGPTBundle.get("ui.usage.notRecorded")
    private val other = CodeGPTBundle.get("ui.usage.other")
    private var reload: (() -> Unit)? = null

    init {
        border = JBUI.Borders.empty(8, 4)
        heading.font = heading.font.deriveFont(java.awt.Font.BOLD, heading.font.size2D * 1.2f)
        add(JPanel(BorderLayout(0, JBUI.scale(14))).apply {
            add(JPanel(BorderLayout()).apply {
                add(heading, BorderLayout.CENTER)
                add(actions, BorderLayout.EAST)
            }, BorderLayout.NORTH)
            add(metrics, BorderLayout.CENTER)
        }, BorderLayout.NORTH)
        add(panels, BorderLayout.CENTER)
        listOf(values, activity, responses, modelTable).forEach { it.addActionListener { reload?.invoke() } }
        listOf(split, responseSplit, scope).forEach { it.addActionListener { reload?.invoke() } }
        split.accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.history")
        responseSplit.accessibleContext.accessibleName = responses.text
        scope.accessibleContext.accessibleName = activity.text
    }

    fun options() = listOf(activity, responses, modelTable)

    fun preferences() = UsageDisplay(values.isSelected, activity.isSelected, responses.isSelected, modelTable.isSelected)

    fun reset(options: UsageDisplay) {
        values.isSelected = options.values
        activity.isSelected = options.toolActivity
        responses.isSelected = options.responses
        modelTable.isSelected = options.modelTable
    }

    private fun metric(label: String, value: String) = JPanel(BorderLayout(0, JBUI.scale(5))).apply {
        border = JBUI.Borders.empty(4)
        add(JBLabel(label), BorderLayout.NORTH)
        add(JBLabel(value).apply {
            font = font.deriveFont(java.awt.Font.BOLD, font.size2D * 1.5f)
            toolTipText = value
        }, BorderLayout.CENTER)
    }

    private fun section(title: String, control: JComponent? = null): JPanel {
        val header = JPanel(BorderLayout()).apply {
            border = JBUI.Borders.emptyTop(18)
            add(JBLabel(title).apply { font = font.deriveFont(java.awt.Font.BOLD, font.size2D * 1.18f) }, BorderLayout.WEST)
            if (control != null) add(control, BorderLayout.EAST)
        }
        return JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            border = JBUI.Borders.emptyBottom(20)
            add(header, BorderLayout.NORTH)
            panels.add(JSeparator())
            panels.add(this)
        }
    }

    private fun legend(series: List<Pair<String, List<Long>>>, shares: Boolean): JPanel {
        val sum = series.sumOf { it.second.sum() }.coerceAtLeast(1)
        return JPanel(GridLayout(1, 0, JBUI.scale(6), 0)).apply {
            series.forEachIndexed { i, (name, counts) ->
                val count = counts.sum()
                val text = (if (shares) percentages.format(count.toDouble() / sum) + "   " else "") + number.format(count)
                add(JPanel(BorderLayout(0, JBUI.scale(3))).apply {
                    border = javax.swing.BorderFactory.createCompoundBorder(
                        javax.swing.BorderFactory.createMatteBorder(0, JBUI.scale(3), 0, 0, palette[i]),
                        JBUI.Borders.emptyLeft(7))
                    add(JBLabel().apply {
                        putClientProperty("html.disable", true)
                        this.text = name
                        toolTipText = text + " · " + name
                    }, BorderLayout.NORTH)
                    add(JBLabel(text).apply { toolTipText = text }, BorderLayout.SOUTH)
                })
            }
        }
    }

    private fun series(rows: List<Map<String, Long>>, label: (String) -> String): List<Pair<String, List<Long>>> {
        val all = rows.flatMap { it.keys }.distinct().map { key -> key to rows.map { it[key] ?: 0L } }
            .filter { it.second.sum() > 0L }.sortedByDescending { it.second.sum() }
        if (all.size <= palette.size) return all.map { label(it.first) to it.second }
        val leading = all.take(palette.size - 1)
        val rest = all.drop(leading.size)
        return leading.map { label(it.first) to it.second } + (other to rows.indices.map { i -> rest.sumOf { it.second[i] } })
    }

    private fun name(key: String, model: Boolean) = when {
        key.isBlank() -> unknown
        model -> key
        else -> key.lowercase(java.util.Locale.ROOT).split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) }
    }

    fun update(period: UsagePeriod, state: UsageHistoryState, date: LocalDate, today: LocalDate, total: UsageDay) {
        reload = { update(period, state, date, today, total) }
        panels.removeAll()
        plot.removeAll()
        metrics.removeAll()
        val year = period == UsagePeriod.YEAR
        val byHour = period == UsagePeriod.DAY
        val slots = state.slots(period, date)
        val timed = if (byHour) UsageDay().apply { slots.forEach { add(it.total) } } else total
        val dailyOnly = byHour && total.responses > 0 && timed.responses == 0L
        heading.text = when {
            year -> CodeGPTBundle.get("ui.usage.monthsOfYear", date.year.toString())
            dailyOnly -> CodeGPTBundle.get("ui.usage.dayTotal", date.toString())
            else -> CodeGPTBundle.get("ui.usage.history")
        }
        metrics.add(metric(CodeGPTBundle.get("ui.usage.total"), if (total.responses > 0 && total.responsesWithUsage + total.responsesWithEstimate == 0L) "-" else number.format(total.chartTokens)))
        metrics.add(metric(CodeGPTBundle.get("ui.usage.input"), if (total.responsesWithBreakdown > 0) number.format(total.inputTokens) else "-"))
        metrics.add(metric(CodeGPTBundle.get("ui.usage.output"), if (total.responsesWithBreakdown > 0) number.format(total.outputTokens) else "-"))
        metrics.add(metric(CodeGPTBundle.get("ui.usage.completedResponses"), number.format(total.responses)))
        val labels = slots.map {
            when (period) {
                UsagePeriod.DAY -> it.hour.toString().padStart(2, '0')
                UsagePeriod.WEEK -> it.date.dayOfWeek.getDisplayName(TextStyle.SHORT, DynamicBundle.getLocale())
                UsagePeriod.MONTH -> it.date.dayOfMonth.toString()
                UsagePeriod.YEAR -> it.date.month.getDisplayName(TextStyle.SHORT, DynamicBundle.getLocale())
            }
        }
        val captions = slots.mapIndexed { i, slot ->
            if (byHour) labels[i] + ":00" else if (year) java.time.YearMonth.from(slot.date).toString() else slot.date.toString()
        }
        val footer = JPanel(GridLayout(0, 1, 0, JBUI.scale(4)))
        panels.add(JPanel(BorderLayout(0, JBUI.scale(12))).apply {
            add(plot, BorderLayout.CENTER)
            add(footer, BorderLayout.SOUTH)
            border = JBUI.Borders.emptyBottom(18)
        })
        val tokenSlots = if (dailyOnly) listOf(UsageSlot(date, null, total, state.dimensions, emptyList())) else slots
        val tokenLabels = if (dailyOnly) listOf(date.toString()) else labels
        val groupByModel = split.selectedIndex == 1
        val data = if (split.selectedIndex == 2) {
            series(tokenSlots.map { it.tokenSplit() }) {
                when (it) {
                    "input" -> CodeGPTBundle.get("ui.usage.input")
                    "output" -> CodeGPTBundle.get("ui.usage.output")
                    "estimate" -> CodeGPTBundle.get("ui.usage.estimatedTokens")
                    else -> CodeGPTBundle.get("ui.usage.unclassified")
                }
            }
        } else series(tokenSlots.map { it.breakdown(groupByModel).mapValues { part -> part.value.chartTokens } }) { name(it, groupByModel) }
        val descriptions = tokenSlots.mapIndexed { i, slot ->
            when {
                year -> describe(slot.total, captions[i])
                dailyOnly -> describe(total)
                byHour -> captions[i] + " · " + describe(slot.total)
                else -> describe(slot.total)
            }
        }
        details.text = CodeGPTBundle.get("ui.usage.coverage", number.format(total.responsesWithUsage),
            number.format(total.responses), number.format(total.responsesWithBreakdown))
        plot.add(UsagePlot(tokenLabels, descriptions, data, false, values.isSelected, number) {
            details.text = it
            details.toolTipText = it
        }, BorderLayout.CENTER)
        if (data.isNotEmpty()) plot.add(legend(data, true), BorderLayout.SOUTH)
        if (dailyOnly) {
            footer.add(JBLabel(CodeGPTBundle.get("ui.usage.noHours")))
        } else if (byHour && total.responses > timed.responses) {
            val untimed = total.subtract(timed)
            val note = CodeGPTBundle.get("ui.usage.partialHours", number.format(timed.responses),
                number.format(total.responses), number.format(untimed.chartTokens))
            footer.add(JBLabel(note).apply { toolTipText = note })
        }
        footer.add(details)
        val reported = if (total.responses > 0 && total.responsesWithUsage == 0L)
            CodeGPTBundle.get("ui.usage.notReported") else number.format(total.totalTokens)
        footer.add(JBLabel(CodeGPTBundle.get("ui.usage.sources", reported,
            number.format(total.estimatedTokens), number.format(total.responsesWithEstimate))))
        if (year) {
            val calendar = section(CodeGPTBundle.get("ui.usage.dailyActivityYear", date.year.toString()))
            val selected = JBLabel(describe(state.days.firstOrNull { it.day == date.toEpochDay() }
                ?: UsageDay(day = date.toEpochDay())))
            calendar.add(createYear(date, today, state.days, selected), BorderLayout.CENTER)
            calendar.add(JPanel(GridLayout(0, 1)).apply {
                add(selected)
                if (total.responsesWithEstimate > 0) add(JBLabel(CodeGPTBundle.get("ui.usage.estimateLegend")))
            }, BorderLayout.SOUTH)
        }
        fun lines(title: String, filter: JComboBox<String>, data: List<Pair<String, List<Long>>>) {
            val count = data.sumOf { it.second.sum() }
            val container = section(if (data.isEmpty()) title else title + "    " + number.format(count), filter)
            if (data.isEmpty()) {
                container.add(JBLabel(CodeGPTBundle.get("ui.usage.noActivity")), BorderLayout.CENTER)
                return
            }
            val legend = legend(data, false)
            val hint = JBLabel(" ")
            container.add(UsagePlot(labels, captions, data, true, false, number) {
                hint.text = it
                hint.toolTipText = it
            }, BorderLayout.CENTER)
            container.add(JPanel(BorderLayout()).apply {
                add(legend, BorderLayout.CENTER)
                add(hint, BorderLayout.SOUTH)
            }, BorderLayout.SOUTH)
        }
        if (activity.isSelected) {
            val child = when (scope.selectedIndex) { 1 -> false; 2 -> true; else -> null }
            if (slots.all { it.tools.isEmpty() }) {
                section(activity.text, scope).add(JBLabel(CodeGPTBundle.get("ui.usage.noToolCounts")), BorderLayout.CENTER)
            } else {
                lines(activity.text, scope, series(slots.map { it.toolCounts(child) }) { it.ifEmpty { other } })
            }
        }
        if (responses.isSelected) {
            val model = responseSplit.selectedIndex == 0
            if (dailyOnly) {
                val counts = series(tokenSlots.map { it.breakdown(model).mapValues { part -> part.value.responses } }) { name(it, model) }
                section(responses.text + "    " + number.format(total.responses), responseSplit)
                    .add(legend(counts, false), BorderLayout.CENTER)
            } else {
                lines(responses.text, responseSplit,
                    series(slots.map { it.breakdown(model).mapValues { part -> part.value.responses } }) { name(it, model) })
            }
        }
        if (modelTable.isSelected) {
            val rows = UsageSlot(date, null, total, state.dimensions, emptyList()).breakdown(true)
            section(modelTable.text).add(models(rows, total.chartTokens), BorderLayout.CENTER)
        }
        details.toolTipText = details.text
        revalidate()
        repaint()
    }

    private fun models(rows: Map<String, UsageDay>, sum: Long): JScrollPane {
        val entries = rows.entries.sortedByDescending { it.value.chartTokens }
        val columns = listOf(CodeGPTBundle.get("ui.usage.model"), CodeGPTBundle.get("ui.usage.responses"),
            CodeGPTBundle.get("ui.usage.input"), CodeGPTBundle.get("ui.usage.output"),
            CodeGPTBundle.get("ui.usage.estimatedTokens"), CodeGPTBundle.get("ui.usage.total"), CodeGPTBundle.get("ui.usage.share"))
        val table = JBTable().apply {
            accessibleContext.accessibleName = modelTable.text
            model = object : AbstractTableModel() {
                override fun getColumnCount() = columns.size
                override fun getRowCount() = entries.size
                override fun getColumnName(column: Int) = columns[column]
                override fun getColumnClass(column: Int): Class<*> = when (column) {
                    0 -> String::class.java
                    6 -> Double::class.javaObjectType
                    else -> Long::class.javaObjectType
                }
                override fun getValueAt(row: Int, column: Int): Any? {
                    val (model, usage) = entries[row]
                    val known = usage.responsesWithUsage + usage.responsesWithEstimate > 0
                    return when (column) {
                        0 -> model.ifBlank { unknown }
                        1 -> usage.responses
                        2 -> usage.inputTokens.takeIf { usage.responsesWithBreakdown > 0 }
                        3 -> usage.outputTokens.takeIf { usage.responsesWithBreakdown > 0 }
                        4 -> usage.estimatedTokens.takeIf { usage.responsesWithEstimate > 0 }
                        5 -> usage.chartTokens.takeIf { known }
                        else -> if (sum > 0 && known) usage.chartTokens.toDouble() / sum else null
                    }
                }
            }
            autoCreateRowSorter = true
            rowHeight = JBUI.scale(30)
            setShowGrid(false)
            tableHeader.reorderingAllowed = false
            setDefaultRenderer(String::class.java, DefaultTableCellRenderer().apply { putClientProperty("html.disable", true) })
            for (index in columns.indices) {
                val col = columnModel.getColumn(index)
                col.preferredWidth = if (index == 0) JBUI.scale(155) else JBUI.scale(94)
                if (index > 0) col.cellRenderer = object : DefaultTableCellRenderer() {
                    init { horizontalAlignment = RIGHT }
                    override fun setValue(value: Any?) {
                        text = when (value) {
                            is Double -> percentages.format(value)
                            is Long -> number.format(value)
                            else -> "-"
                        }
                    }
                }
            }
            preferredScrollableViewportSize = Dimension(JBUI.scale(480), rowHeight * entries.size.coerceIn(1, 7))
        }
        return JBScrollPane(table).apply { border = JBUI.Borders.empty() }
    }

    private fun createYear(date: LocalDate, today: LocalDate, days: List<UsageDay>, selected: JBLabel): JScrollPane {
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
                selected.text = getValueAt(rowIndex, columnIndex)?.toString().orEmpty()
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

    private fun describe(entry: UsageDay, date: String = LocalDate.ofEpochDay(entry.day).toString()): String {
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
            getAccessibleContext().accessibleName = cell?.description.orEmpty()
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

private val palette = listOf(
    JBColor(0x2864C6, 0x6B9FF8), JBColor(0xB85513, 0xF39B58),
    JBColor(0x168057, 0x69CE95), JBColor(0xB63D80, 0xE68BC0)
)

internal class UsagePlot(
    private val labels: List<String>, private val descriptions: List<String>,
    private val series: List<Pair<String, List<Long>>>, private val lines: Boolean,
    private val values: Boolean, private val number: NumberFormat, private val pick: (String) -> Unit
) : JPanel(null) {
    private val totals = labels.indices.map { i -> series.sumOf { it.second[i] } }
    private val peak = if (lines) series.maxOfOrNull { it.second.maxOrNull() ?: 0L } ?: 0L
        else totals.maxOrNull() ?: 0L
    private val unit = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(maxOf(1.0, peak / 4.0))))
    private val step = maxOf(1L, (kotlin.math.ceil(peak / (4 * unit)) * unit).toLong())
    private val compact = NumberFormat.getCompactNumberInstance(DynamicBundle.getLocale(), NumberFormat.Style.SHORT)
    private val gutter get() = JBUI.scale(54)

    init {
        isOpaque = false
        preferredSize = JBUI.size(360, if (lines) 166 else 221)
        descriptions.forEachIndexed { i, description ->
            val text = listOf(description, series.joinToString("  ") { (name, amounts) ->
                name + " " + number.format(amounts[i])
            }).filter { it.isNotBlank() }.joinToString(" · ")
            add(JButton().apply {
                isContentAreaFilled = false
                isBorderPainted = false
                isRolloverEnabled = true
                isFocusPainted = false
                isOpaque = false
                accessibleContext.accessibleName = text
                toolTipText = text
                addActionListener { pick(text) }
                model.addChangeListener { this@UsagePlot.repaint() }
            })
        }
    }

    override fun doLayout() {
        val span = (width - gutter - JBUI.scale(10)).coerceAtLeast(1)
        labels.indices.forEach { i ->
            val x = span * i / labels.size
            getComponent(i).setBounds(gutter + x, 0, span * (i + 1) / labels.size - x, height)
        }
    }

    override fun paintComponent(graphics: Graphics) {
        super.paintComponent(graphics)
        val g = graphics.create() as java.awt.Graphics2D
        try {
            g.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING, java.awt.RenderingHints.VALUE_ANTIALIAS_ON)
            g.font = font.deriveFont(font.size2D * 0.9f)
            val fm = g.fontMetrics
            val axis = height - fm.height - JBUI.scale(6)
            val slot = (width - gutter - JBUI.scale(10)).toDouble() / labels.size
            val rotate = !lines && values && slot < fm.stringWidth("100M") + JBUI.scale(5)
            val top = if (rotate) fm.stringWidth("100M") + fm.height else fm.height + JBUI.scale(7)
            if (axis <= top || slot <= 0) return
            fun x(i: Int) = gutter + ((i + 0.5) * slot).toInt()
            fun y(value: Long) = axis - ((axis - top) * (value.toDouble() / (step * 4))).roundToInt()
            fun short(value: Long): String {
                compact.maximumFractionDigits = if (value in 1000..9999 || value in 1000000..9999999) 1 else 0
                return compact.format(value)
            }
            for (i in 0..4) {
                val pos = y(step * i)
                g.color = JBColor.border()
                g.drawLine(gutter, pos, width - JBUI.scale(10), pos)
                g.color = foreground
                val text = short(step * i)
                g.drawString(text, gutter - fm.stringWidth(text) - JBUI.scale(6), pos + fm.ascent / 2)
            }
            val stride = kotlin.math.ceil((labels.maxOf { fm.stringWidth(it) } + JBUI.scale(5)) / slot).toInt().coerceAtLeast(1)
            val bar = minOf(JBUI.scale(48), (slot * 0.63).toInt()).coerceAtLeast(1)
            val dot = JBUI.scale(5)
            g.stroke = java.awt.BasicStroke(JBUI.scale(2).toFloat())
            labels.forEachIndexed { i, label ->
                val center = x(i)
                val button = getComponent(i) as JButton
                g.color = foreground
                if (i % stride == 0) g.drawString(label, center - fm.stringWidth(label) / 2, height - fm.descent)
                if (button.hasFocus() || button.model.isRollover) {
                    g.color = JBColor.border()
                    g.drawLine(center, top, center, axis)
                }
                var stack = 0L
                series.forEachIndexed { k, (_, amounts) ->
                    g.color = palette[k]
                    val amount = amounts[i]
                    if (lines) {
                        if (i > 0) g.drawLine(x(i - 1), y(amounts[i - 1]), center, y(amount))
                        if (amount > 0) g.fillOval(center - dot / 2, y(amount) - dot / 2, dot, dot)
                    } else if (amount > 0) {
                        val bottom = y(stack)
                        stack += amount
                        val pos = y(stack)
                        g.fillRect(center - bar / 2, minOf(pos, axis - 1), bar, maxOf(1, bottom - pos))
                    }
                }
                if (!lines && values && stack > 0 && (!rotate || i % maxOf(1, kotlin.math.ceil(fm.height / slot).toInt()) == 0)) {
                    val text = short(stack)
                    val pos = y(stack) - JBUI.scale(5)
                    g.color = foreground
                    if (rotate) {
                        val transform = g.transform
                        g.rotate(-Math.PI / 2, center.toDouble(), pos.toDouble())
                        g.drawString(text, center, pos + fm.ascent / 2)
                        g.transform = transform
                    } else g.drawString(text, center - fm.stringWidth(text) / 2, pos)
                }
            }
        } finally {
            g.dispose()
        }
    }
}
