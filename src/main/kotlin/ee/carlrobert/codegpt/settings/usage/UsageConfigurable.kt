package ee.carlrobert.codegpt.settings.usage

import com.intellij.DynamicBundle
import ee.carlrobert.codegpt.CodeGPTBundle
import com.intellij.openapi.options.Configurable
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.FlowLayout
import java.awt.GridLayout
import java.text.NumberFormat
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Date
import java.util.Locale
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JSpinner
import javax.swing.JTable
import javax.swing.JToggleButton
import javax.swing.SpinnerDateModel
import javax.swing.SwingConstants
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer

class UsageConfigurable : Configurable {
    private val history get() = checkNotNull(UsageHistory.getInstance())
    private var panel: UsagePanel? = null

    override fun getDisplayName() = CodeGPTBundle.get("settings.navigation.usage")

    override fun createComponent(): JComponent = UsagePanel(history).also {
        panel = it
        reset()
    }

    override fun isModified(): Boolean = panel?.preferences()?.let { it != history.preferences() } ?: false

    override fun apply() {
        panel?.preferences()?.let { history.setPreferences(it.tracking, it.streamUsage) }
    }

    override fun reset() {
        panel?.reset(history.preferences())
    }

    override fun disposeUIResources() {
        panel = null
    }
}

private class UsagePanel(private val history: UsageHistory) : JPanel(BorderLayout(0, JBUI.scale(12))) {
    private val number = NumberFormat.getIntegerInstance(DynamicBundle.getLocale())
    private val zone = ZoneId.systemDefault()
    private val range = JComboBox(UsagePeriod.entries.toTypedArray()).apply { selectedItem = UsagePeriod.MONTH }
    private val date = JSpinner(SpinnerDateModel()).apply { editor = JSpinner.DateEditor(this, "yyyy-MM-dd") }
    private val enabled = JBCheckBox(CodeGPTBundle.get("ui.usage.recordLocalTokenUsage"))
    private val requestStreaming = JBCheckBox(CodeGPTBundle.get("ui.usage.requestTokenCountsInStreamingResponses"))
    private val overview = JToggleButton(CodeGPTBundle.get("ui.usage.overview"), true)
    private val analytics = JToggleButton(CodeGPTBundle.get("ui.usage.analytics"))
    private val chartChoice = JToggleButton(CodeGPTBundle.get("ui.usage.chart"))
    private val tableChoice = JToggleButton(CodeGPTBundle.get("ui.usage.table"), true)
    private val modelChoice = JToggleButton(CodeGPTBundle.get("ui.usage.byModel"))
    private val featureChoice = JToggleButton(CodeGPTBundle.get("ui.usage.byFeature"))
    private val next = JButton(CodeGPTBundle.get("ui.usage.next"))
    private val todayButton = JButton(CodeGPTBundle.get("ui.usage.today"))
    private val refreshStatus = JBLabel()
    private val tokens = JBLabel()
    private val responses = JBLabel()
    private val input = JBLabel()
    private val output = JBLabel()
    private val coverage = JBLabel()
    private val graph = UsageGraphs(number)
    private val table = JBTable().apply {
        accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.usageData")
        rowHeight = JBUI.scale(25)
        fillsViewportHeight = true
        tableHeader.reorderingAllowed = false
        autoResizeMode = JTable.AUTO_RESIZE_ALL_COLUMNS
    }
    private val viewChoice = controls(chartChoice, tableChoice, modelChoice, featureChoice)
    private val displayLayout = CardLayout()
    private val display = JPanel(displayLayout).apply {
        add(graph, "chart")
        add(JBScrollPane(table), "table")
    }

    init {
        border = JBUI.Borders.empty(12)
        range.accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.usagePeriod")
        date.accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.calendarDate")
        ButtonGroup().apply {
            add(overview)
            add(analytics)
        }
        ButtonGroup().apply {
            add(chartChoice)
            add(tableChoice)
            add(modelChoice)
            add(featureChoice)
        }
        listOf(overview, analytics, chartChoice, tableChoice, modelChoice, featureChoice)
            .forEach { it.addActionListener { showView(); refresh() } }
        next.addActionListener { move(1) }

        todayButton.addActionListener { selectDate(LocalDate.now(zone)) }
        val navigation = controls(overview, analytics)
        val periods = controls(range, button(CodeGPTBundle.get("ui.usage.previous")) { move(-1) }, date, next, todayButton,
            button(CodeGPTBundle.get("conversation.refreshAction.title")) {
                refresh()
                refreshStatus.text = CodeGPTBundle.get("ui.usage.refreshedAt",
                    java.time.LocalTime.now(zone).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")))
            }, refreshStatus)
        val top = JPanel(GridLayout(0, 1, 0, JBUI.scale(3))).apply {
            add(navigation)
            add(periods)
        }
        val summary = JPanel(GridLayout(0, 2, JBUI.scale(10), JBUI.scale(8))).apply {
            add(metric(CodeGPTBundle.get("ui.usage.reportedTokens"), tokens))
            add(metric(CodeGPTBundle.get("ui.usage.completedResponses"), responses))
            add(metric(CodeGPTBundle.get("ui.usage.inputTokens"), input))
            add(metric(CodeGPTBundle.get("ui.usage.outputTokens"), output))
        }
        val content = JPanel(BorderLayout(0, JBUI.scale(9))).apply {
            add(JPanel(BorderLayout(0, JBUI.scale(6))).apply {
                add(summary, BorderLayout.NORTH)
                add(coverage, BorderLayout.CENTER)
                add(viewChoice, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(display, BorderLayout.CENTER)
        }
        val collection = JPanel(GridLayout(0, 1, 0, JBUI.scale(3))).apply {
            border = JBUI.Borders.emptyLeft(4)
            add(enabled)
            add(requestStreaming)
            add(JBLabel(CodeGPTBundle.get("ui.usage.requestStreamingCountsWhenTheConfiguredServerSupportsThem")))
            isVisible = false
        }
        val collectionToggle = JToggleButton(CodeGPTBundle.get("ui.usage.collectionSettings")).apply {
            addActionListener { collection.isVisible = isSelected }
        }
        add(top, BorderLayout.NORTH)
        add(content, BorderLayout.CENTER)
        add(JPanel(BorderLayout(0, JBUI.scale(4))).apply {
            add(controls(collectionToggle), BorderLayout.NORTH)
            add(collection, BorderLayout.CENTER)
        }, BorderLayout.SOUTH)
        range.addActionListener { refresh() }
        date.addChangeListener { refresh() }
        showView()
    }

    fun preferences() = UsagePreferences(enabled.isSelected, requestStreaming.isSelected)

    fun reset(preferences: UsagePreferences) {
        enabled.isSelected = preferences.tracking
        requestStreaming.isSelected = preferences.streamUsage
        refresh()
    }

    private fun showView() {
        viewChoice.isVisible = analytics.isSelected
        displayLayout.show(display, if (analytics.isSelected && !chartChoice.isSelected) "table" else "chart")
    }

    private fun selectDate(value: LocalDate) {
        date.value = Date.from(value.atStartOfDay(zone).toInstant())
    }

    private fun selectedDate(): LocalDate = (date.value as Date).toInstant().atZone(zone).toLocalDate()

    private fun selectedPeriod(): UsagePeriod = range.selectedItem as UsagePeriod

    private fun adjacentDate(current: LocalDate, period: UsagePeriod, direction: Long): LocalDate = when (period) {
        UsagePeriod.DAY -> current.plusDays(direction)
        UsagePeriod.WEEK -> current.plusWeeks(direction)
        UsagePeriod.MONTH -> current.plusMonths(direction)
        UsagePeriod.YEAR -> current.plusYears(direction)
    }

    private fun move(direction: Long) {
        val period = selectedPeriod()
        val target = adjacentDate(selectedDate(), period, direction)
        val today = LocalDate.now(zone)
        if (period.starts(target).first() <= today) selectDate(minOf(target, today))
    }

    private fun refresh() {
        val period = selectedPeriod()
        val selected = selectedDate()
        val today = LocalDate.now(zone)
        val state = history.getState()
        val days = state.days.filter { it.day <= today.toEpochDay() }
        val bins = period.bins(selected, days).takeWhile { it.day <= today.toEpochDay() }
        val totals = UsageDay().apply { bins.forEach(::add) }
        tokens.text = when {
            totals.responsesWithUsage > 0 -> number.format(totals.totalTokens)
            totals.responses > 0 -> CodeGPTBundle.get("ui.usage.unavailable")
            else -> CodeGPTBundle.get("ui.usage.noActivity")
        }
        responses.text = number.format(totals.responses)
        input.text = if (totals.responsesWithBreakdown > 0) number.format(totals.inputTokens) else "—"
        output.text = if (totals.responsesWithBreakdown > 0) number.format(totals.outputTokens) else "—"
        coverage.text = CodeGPTBundle.get("ui.usage.coverage", number.format(totals.responsesWithUsage),
            number.format(totals.responses), number.format(totals.responsesWithBreakdown))
        todayButton.isEnabled = selected != today
        next.isEnabled = period.starts(adjacentDate(selected, period, 1)).first() <= today
        if (analytics.isSelected && (modelChoice.isSelected || featureChoice.isSelected)) {
            val start = period.starts(selected).first().toEpochDay()
            val end = minOf(period.starts(adjacentDate(selected, period, 1)).first().toEpochDay() - 1, today.toEpochDay())
            val entries = state.dimensions.filter { it.usage.day in start..end }
            val label = if (modelChoice.isSelected) CodeGPTBundle.get("ui.usage.model") else CodeGPTBundle.get("ui.usage.feature")
            val classified = UsageDay()
            val grouped = entries.groupBy {
                if (modelChoice.isSelected) it.model else it.feature.lowercase(Locale.ROOT)
                    .split('_').joinToString(" ") { word -> word.replaceFirstChar(Char::uppercase) }
            }.mapValues { (_, items) ->
                UsageDay().apply { items.forEach { add(it.usage); classified.add(it.usage) } }
            }.toMutableMap()
            val older = totals.subtract(classified)
            if (older.responses > 0) grouped.getOrPut("") { UsageDay() }.add(older)
            updateTable(grouped.entries.sortedByDescending { it.value.totalTokens }.map {
                it.key.ifBlank { CodeGPTBundle.get("ui.usage.notRecorded") } to it.value
            }, label)
        } else {
            updateTable(bins.asReversed().map { entry ->
                val day = LocalDate.ofEpochDay(entry.day)
                val label = if (period == UsagePeriod.YEAR) day.month.getDisplayName(TextStyle.FULL, DynamicBundle.getLocale())
                    else day.toString()
                label to entry
            }, CodeGPTBundle.get("ui.usage.date"))
        }
        graph.update(period, bins, days, selected, today)
    }

    private fun updateTable(entries: List<Pair<String, UsageDay>>, firstColumn: String) {
        table.model = object : AbstractTableModel() {
            private val columns = listOf(firstColumn, CodeGPTBundle.get("ui.usage.reportedTokens"), CodeGPTBundle.get("ui.usage.input"), CodeGPTBundle.get("ui.usage.output"), CodeGPTBundle.get("ui.usage.responsesWithUsage"))
            override fun getRowCount() = entries.size
            override fun getColumnCount() = columns.size
            override fun getColumnName(column: Int) = columns[column]
            override fun getValueAt(row: Int, column: Int): Any {
                val (label, entry) = entries[row]
                return when (column) {
                    0 -> label
                    1 -> when {
                        entry.responsesWithUsage > 0 -> number.format(entry.totalTokens)
                        entry.responses > 0 -> CodeGPTBundle.get("ui.usage.notReported")
                        else -> "—"
                    }
                    2 -> if (entry.responsesWithBreakdown > 0) number.format(entry.inputTokens) else "—"
                    3 -> if (entry.responsesWithBreakdown > 0) number.format(entry.outputTokens) else "—"
                    else -> number.format(entry.responsesWithUsage) + " / " + number.format(entry.responses)
                }
            }
        }
        val numbers = DefaultTableCellRenderer().apply { horizontalAlignment = SwingConstants.RIGHT }
        for (column in 1 until table.columnCount) table.columnModel.getColumn(column).cellRenderer = numbers
        table.columnModel.getColumn(4).preferredWidth = JBUI.scale(135)
    }

    private fun metric(label: String, value: JBLabel) = JPanel(BorderLayout(0, JBUI.scale(2))).apply {
        border = JBUI.Borders.empty(5, 5)
        add(JBLabel(label).apply { labelFor = value }, BorderLayout.NORTH)
        value.font = value.font.deriveFont(value.font.size2D * 1.45f)
        add(value, BorderLayout.CENTER)
    }

    private fun controls(vararg components: JComponent) = JPanel(FlowLayout(FlowLayout.LEADING, JBUI.scale(4), 0)).apply {
        components.forEach { add(it) }
    }

    private fun button(text: String, action: () -> Unit) = JButton(text).apply {
        addActionListener { action() }
    }
}
