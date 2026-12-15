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
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities
import javax.swing.ButtonGroup
import javax.swing.JButton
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

    override fun createComponent(): JComponent = panel ?: UsagePanel(history).also {
        panel = it
        reset()
    }

    override fun isModified(): Boolean = panel?.let { it.preferences() != history.preferences() || it.viewOptions() != history.viewOptions() } ?: false

    override fun apply() {
        panel?.preferences()?.let {
            history.setPreferences(it.tracking, it.streamUsage)
            panel?.let { view -> history.setViewOptions(view.viewOptions()) }
            panel?.reset(it)
        }
    }

    override fun reset() {
        panel?.reset(history.preferences())
    }

    override fun disposeUIResources() {
        panel?.dispose()
        panel = null
    }
}

private class UsagePanel(private val history: UsageHistory) : JPanel(BorderLayout(0, JBUI.scale(12))) {
    private val number = NumberFormat.getIntegerInstance(DynamicBundle.getLocale())
    private val zone = ZoneId.systemDefault()
    private val ranges = UsagePeriod.entries.associateWith { period ->
        JToggleButton(period.toString(), period == UsagePeriod.DAY).apply {
            name = "usage." + period.name
            addActionListener { refresh() }
        }
    }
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
    private val recordingStatus = JBLabel()
    private val refreshPending = AtomicBoolean()
    private var disposed = false
    private var lastToday = LocalDate.now(zone)
    private val unsubscribe: () -> Unit
    private val tokens = JBLabel()
    private val local = JBLabel()
    private val difference = JBLabel()
    private val cached = JBLabel()
    private val reasoning = JBLabel()
    private val comparison = JBLabel()
    private val percent = NumberFormat.getPercentInstance(DynamicBundle.getLocale()).apply {
        maximumFractionDigits = 1
    }
    private val responses = JBLabel()
    private val input = JBLabel()
    private val output = JBLabel()
    private val coverage = JBLabel()
    private val graph = UsageGraphs(number)
    private val summaryPanel = JPanel(BorderLayout(0, JBUI.scale(6)))
    private val graphScroll = JBScrollPane(object : JPanel(BorderLayout()), javax.swing.Scrollable {
        init { add(graph, BorderLayout.NORTH) }
        override fun getPreferredScrollableViewportSize() = JBUI.size(550, 390)
        override fun getScrollableTracksViewportWidth() = true
        override fun getScrollableTracksViewportHeight() = false
        override fun getScrollableUnitIncrement(rect: java.awt.Rectangle, orientation: Int, direction: Int) = JBUI.scale(18)
        override fun getScrollableBlockIncrement(rect: java.awt.Rectangle, orientation: Int, direction: Int) = rect.height
    }).apply { border = JBUI.Borders.empty() }
    private val table = JBTable().apply {
        accessibleContext.accessibleName = CodeGPTBundle.get("ui.usage.usageData")
        rowHeight = JBUI.scale(25)
        fillsViewportHeight = true
        tableHeader.reorderingAllowed = false
        autoResizeMode = JTable.AUTO_RESIZE_OFF
    }
    private val viewChoice = controls(chartChoice, tableChoice, modelChoice, featureChoice)
    private val displayLayout = CardLayout()
    private val display = JPanel(displayLayout).apply {
        add(graphScroll, "chart")
        add(JBScrollPane(table), "table")
    }

    init {
        border = JBUI.Borders.empty(12)
        ButtonGroup().apply { ranges.values.forEach { add(it) } }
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
        val navigation = JPanel(BorderLayout()).apply {
            add(controls(overview, analytics), BorderLayout.WEST)
            add(controls(refreshStatus, button(CodeGPTBundle.get("conversation.refreshAction.title")) { refreshCurrentDate() }), BorderLayout.EAST)
        }
        val previous = button(CodeGPTBundle.get("ui.usage.previous")) { move(-1) }
        listOf(previous to "<", next to ">").forEach { (button, symbol) ->
            button.toolTipText = button.text
            button.accessibleContext.accessibleName = button.text
            button.text = symbol
        }
        val periods = JPanel(BorderLayout()).apply {
            add(controls(*ranges.values.toTypedArray()), BorderLayout.WEST)
            add(controls(previous, date, next, todayButton), BorderLayout.EAST)
        }
        val top = JPanel(GridLayout(0, 1, 0, JBUI.scale(3))).apply {
            add(navigation)
            add(periods)
        }
        val summary = JPanel(GridLayout(0, 3, JBUI.scale(10), JBUI.scale(8))).apply {
            add(metric(CodeGPTBundle.get("ui.usage.reportedTokens"), tokens))
            add(metric(CodeGPTBundle.get("ui.usage.local"), local))
            add(metric(CodeGPTBundle.get("ui.usage.difference"), difference))
            add(metric(CodeGPTBundle.get("ui.usage.inputTokens"), input))
            add(metric(CodeGPTBundle.get("ui.usage.outputTokens"), output))
            add(metric(CodeGPTBundle.get("ui.usage.completedResponses"), responses))
            add(metric(CodeGPTBundle.get("ui.usage.cached"), cached))
            add(metric(CodeGPTBundle.get("ui.usage.reasoning"), reasoning))
            add(metric(CodeGPTBundle.get("ui.usage.account"), JBLabel(CodeGPTBundle.get("ui.usage.unavailable")).apply {
                toolTipText = CodeGPTBundle.get("ui.usage.accountHelp")
            }))
        }
        summaryPanel.add(summary, BorderLayout.NORTH)
        summaryPanel.add(JPanel(GridLayout(0, 1)).apply {
            add(coverage)
            add(comparison)
        }, BorderLayout.CENTER)
        val content = JPanel(BorderLayout(0, JBUI.scale(9))).apply {
            add(JPanel(BorderLayout()).apply {
                add(summaryPanel, BorderLayout.NORTH)
                add(viewChoice, BorderLayout.SOUTH)
            }, BorderLayout.NORTH)
            add(display, BorderLayout.CENTER)
        }
        val collection = JPanel(GridLayout(0, 1, 0, JBUI.scale(3))).apply {
            border = JBUI.Borders.emptyLeft(4)
            add(controls(*graph.options().toTypedArray()))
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
            add(controls(enabled, collectionToggle), BorderLayout.NORTH)
            add(collection, BorderLayout.CENTER)
            add(recordingStatus, BorderLayout.SOUTH)
        }, BorderLayout.SOUTH)
        date.addChangeListener { refresh() }
        enabled.addItemListener { updateRecordingStatus() }
        requestStreaming.addItemListener { updateRecordingStatus() }
        showView()
        unsubscribe = history.onResponse {
            if (refreshPending.compareAndSet(false, true)) {
                SwingUtilities.invokeLater {
                    refreshPending.set(false)
                    if (!disposed) refreshCurrentDate()
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        unsubscribe()
    }

    private fun refreshCurrentDate() {
        val today = LocalDate.now(zone)
        val followToday = selectedDate() == lastToday
        lastToday = today
        if (followToday && selectedDate() != today) selectDate(today) else refresh()
    }

    private fun updateRecordingStatus() {
        requestStreaming.isEnabled = enabled.isSelected
        recordingStatus.text = when {
            preferences() != history.preferences() -> CodeGPTBundle.get("ui.usage.applyChanges")
            !enabled.isSelected -> CodeGPTBundle.get("ui.usage.recordingOff")
            !requestStreaming.isSelected -> CodeGPTBundle.get("ui.usage.streamCountsOff")
            else -> CodeGPTBundle.get("ui.usage.recordingOn")
        }
    }

    fun viewOptions() = graph.preferences()

    fun preferences() = UsagePreferences(enabled.isSelected, requestStreaming.isSelected)

    fun reset(preferences: UsagePreferences) {
        graph.reset(history.viewOptions())
        enabled.isSelected = preferences.tracking
        requestStreaming.isSelected = preferences.streamUsage
        updateRecordingStatus()
        refreshCurrentDate()
    }

    private fun showView() {
        summaryPanel.isVisible = analytics.isSelected && !chartChoice.isSelected
        viewChoice.isVisible = analytics.isSelected
        displayLayout.show(display, if (analytics.isSelected && !chartChoice.isSelected) "table" else "chart")
    }

    private fun selectDate(value: LocalDate) {
        date.value = Date.from(value.atStartOfDay(zone).toInstant())
    }

    private fun selectedDate(): LocalDate = (date.value as Date).toInstant().atZone(zone).toLocalDate()

    private fun selectedPeriod(): UsagePeriod = ranges.entries.first { it.value.isSelected }.key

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
        val start = period.starts(selected).first().toEpochDay()
        val end = minOf(period.starts(adjacentDate(selected, period, 1)).first().toEpochDay() - 1, today.toEpochDay())
        val state = history.snapshot(start..end, period == UsagePeriod.DAY)
        val days = state.days.filter { it.day <= today.toEpochDay() }
        val bins = period.bins(selected, days).takeWhile { it.day <= today.toEpochDay() }
        val totals = UsageDay().apply { bins.forEach(::add) }
        tokens.text = when {
            totals.responsesWithUsage > 0 -> number.format(totals.totalTokens)
            totals.responses > 0 -> CodeGPTBundle.get("ui.usage.unavailable")
            !state.tracking -> CodeGPTBundle.get("ui.usage.disabled")
            else -> CodeGPTBundle.get("ui.usage.noActivity")
        }
        local.text = localValue(totals)
        difference.text = differenceValue(totals)
        cached.text = detail(totals.cachedTokens, totals.cachedResponses)
        reasoning.text = detail(totals.reasoningTokens, totals.reasoningResponses)
        val matched = CodeGPTBundle.get("ui.usage.matched", number.format(totals.comparedResponses),
            number.format(totals.comparedReported), number.format(totals.comparedLocal))
        comparison.text = matched
        difference.toolTipText = CodeGPTBundle.get("ui.usage.differenceHelp")
        local.toolTipText = CodeGPTBundle.get("ui.usage.responsesCounted",
            number.format(totals.responsesWithEstimate + totals.comparedResponses), number.format(totals.responses))
        cached.toolTipText = CodeGPTBundle.get("ui.usage.responsesCounted",
            number.format(totals.cachedResponses), number.format(totals.responses))
        reasoning.toolTipText = CodeGPTBundle.get("ui.usage.responsesCounted",
            number.format(totals.reasoningResponses), number.format(totals.responses))
        responses.text = number.format(totals.responses)
        input.text = if (totals.responsesWithBreakdown > 0) number.format(totals.inputTokens) else "—"
        output.text = if (totals.responsesWithBreakdown > 0) number.format(totals.outputTokens) else "—"
        coverage.text = CodeGPTBundle.get("ui.usage.coverage", number.format(totals.responsesWithUsage),
            number.format(totals.responses), number.format(totals.responsesWithBreakdown))
        todayButton.isEnabled = selected != today
        next.isEnabled = period.starts(adjacentDate(selected, period, 1)).first() <= today
        if (analytics.isSelected && (modelChoice.isSelected || featureChoice.isSelected)) {
            val entries = state.dimensions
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
            updateTable(grouped.entries.sortedByDescending { it.value.chartTokens }.map {
                it.key.ifBlank { CodeGPTBundle.get("ui.usage.notRecorded") } to it.value
            }, label)
        } else if (period == UsagePeriod.DAY && bins.isNotEmpty()) {
            val hours = state.slots(period, selected)
            val unassigned = totals.subtract(UsageDay().apply { hours.forEach { add(it.total) } })
            val currentHour = java.time.LocalTime.now(zone).hour
            val rows = buildList {
                add(selected.toString() to totals)
                if (unassigned.responses > 0 && unassigned.responses < totals.responses) {
                    add(CodeGPTBundle.get("ui.usage.unknownHour") to unassigned)
                }
                if (unassigned.responses > 0 && unassigned.responses == totals.responses) return@buildList
                for (slot in hours.asReversed()) {
                    val hour = checkNotNull(slot.hour)
                    if (selected != today || hour <= currentHour || slot.total.responses > 0) {
                        add(hour.toString().padStart(2, '0') + ":00" to slot.total)
                    }
                }
            }
            updateTable(rows, if (rows.size == 1) CodeGPTBundle.get("ui.usage.dayOnly") else CodeGPTBundle.get("ui.usage.date"))
        } else {
            updateTable(bins.asReversed().map { entry ->
                val day = LocalDate.ofEpochDay(entry.day)
                val label = if (period == UsagePeriod.YEAR) day.month.getDisplayName(TextStyle.FULL, DynamicBundle.getLocale())
                    else day.toString()
                label to entry
            }, CodeGPTBundle.get("ui.usage.date"))
        }
        if (overview.isSelected || chartChoice.isSelected) graph.update(period, state, selected, today, totals)
        refreshStatus.text = CodeGPTBundle.get("ui.usage.refreshedAt",
            java.time.LocalTime.now(zone).format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")))
    }

    private fun detail(value: Long, count: Long) = if (count > 0) number.format(value) else "—"

    private fun localValue(entry: UsageDay) =
        detail(entry.localTokens, entry.responsesWithEstimate + entry.comparedResponses)

    private fun differenceValue(entry: UsageDay) = entry.relativeDifference?.let { percent.format(it) } ?: "—"

    private fun updateTable(entries: List<Pair<String, UsageDay>>, firstColumn: String) {
        table.setDefaultRenderer(Any::class.java, DefaultTableCellRenderer().apply { putClientProperty("html.disable", true) })
        table.model = object : AbstractTableModel() {
            private val columns = listOf(firstColumn, CodeGPTBundle.get("ui.usage.reportedTokens"), CodeGPTBundle.get("ui.usage.input"), CodeGPTBundle.get("ui.usage.output"), CodeGPTBundle.get("ui.usage.responsesWithUsage"),
                CodeGPTBundle.get("ui.usage.local"), CodeGPTBundle.get("ui.usage.difference"),
                CodeGPTBundle.get("ui.usage.cached"), CodeGPTBundle.get("ui.usage.reasoning"),
                CodeGPTBundle.get("ui.usage.pairs"))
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
                    4 -> number.format(entry.responsesWithUsage) + " / " + number.format(entry.responses)
                    5 -> localValue(entry)
                    6 -> differenceValue(entry)
                    7 -> detail(entry.cachedTokens, entry.cachedResponses)
                    8 -> detail(entry.reasoningTokens, entry.reasoningResponses)
                    else -> number.format(entry.comparedResponses)
                }
            }
        }
        val numbers = DefaultTableCellRenderer().apply { horizontalAlignment = SwingConstants.RIGHT }
        for (column in 1 until table.columnCount) table.columnModel.getColumn(column).cellRenderer = numbers
        val metrics = table.tableHeader.getFontMetrics(table.tableHeader.font)
        for (column in 0 until table.columnCount) {
            val width = metrics.stringWidth(table.getColumnName(column)) + JBUI.scale(24)
            table.columnModel.getColumn(column).preferredWidth = maxOf(width, JBUI.scale(108))
        }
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
