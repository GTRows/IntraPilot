package ee.carlrobert.codegpt.settings.usage

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import ee.carlrobert.codegpt.CodeGPTBundle
import ee.carlrobert.codegpt.settings.service.FeatureType
import org.jetbrains.annotations.PropertyKey
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.CopyOnWriteArrayList

@Service
@State(name = "IntraPilotUsageHistory", storages = [Storage("IntraPilotUsageHistory.xml", roamingType = RoamingType.DISABLED)])
class UsageHistory : PersistentStateComponent<UsageHistoryState> {
    private val changes = CopyOnWriteArrayList<() -> Unit>()
    private val days = sortedMapOf<Long, UsageDay>()
    private val dimensions = linkedMapOf<UsageDimensions, UsageDay>()
    private var tracking = true
    private var streamUsage = true

    @Synchronized
    override fun getState() = UsageHistoryState(
        tracking, streamUsage, days.values.map { it.copy() }.toMutableList(),
        dimensions.map { (key, usage) -> UsageDimensionDay(key.model, key.feature, usage.copy()) }.toMutableList(),
        preferencesSaved = true
    )

    @Synchronized
    override fun loadState(state: UsageHistoryState) {
        tracking = state.tracking
        streamUsage = state.streamUsage
        days.clear()
        state.days.forEach { days[it.day] = it.copy() }
        dimensions.clear()
        state.dimensions.forEach { entry ->
            dimensions[UsageDimensions(entry.usage.day, entry.model, entry.feature)] = entry.usage.copy()
        }
    }

    @Synchronized
    fun setPreferences(tracking: Boolean, streamUsage: Boolean) {
        this.tracking = tracking
        this.streamUsage = streamUsage
    }

    @Synchronized
    internal fun preferences() = UsagePreferences(tracking, streamUsage)

    internal fun onResponse(listener: () -> Unit): () -> Unit {
        changes.add(listener)
        return { changes.remove(listener) }
    }

    internal fun record(
        date: LocalDate, input: Int?, output: Int?, total: Int?, model: String? = null, feature: FeatureType? = null,
        cached: Int? = null, reasoning: Int? = null, estimate: (() -> Long)? = null
    ) {
        if (!preferences().tracking) return
        val measured = UsageDay(day = date.toEpochDay(), responses = 1)
        measured.addReportedTokens(input, output, total)
        cached?.takeIf { it >= 0 }?.let {
            measured.cachedTokens = it.toLong()
            measured.cachedResponses = 1
        }
        reasoning?.takeIf { it >= 0 }?.let {
            measured.reasoningTokens = it.toLong()
            measured.reasoningResponses = 1
        }
        estimate?.invoke()?.takeIf { it > 0 }?.let { tokens ->
            if (measured.responsesWithUsage > 0) {
                measured.comparedReported = measured.totalTokens
                measured.comparedLocal = tokens
                measured.comparedResponses = 1
            } else {
                measured.estimatedTokens = tokens
                measured.responsesWithEstimate = 1
            }
        }
        synchronized(this) {
            if (!tracking) return
            val day = measured.day
            days.getOrPut(day) { UsageDay(day = day) }.add(measured)
            if (!model.isNullOrBlank() || feature != null) {
                val key = UsageDimensions(day, model.orEmpty(), feature?.name.orEmpty())
                dimensions.getOrPut(key) { UsageDay(day = day) }.add(measured)
            }
        }
        changes.forEach { it() }
    }

    private fun UsageDay.addReportedTokens(input: Int?, output: Int?, total: Int?) {
        val prompt = input?.takeIf { it >= 0 }?.toLong()
        val completion = output?.takeIf { it >= 0 }?.toLong()
        val reportedTotal = total?.takeIf { it >= 0 }?.toLong()
            ?: if (prompt != null && completion != null) prompt + completion else return
        responsesWithUsage++
        totalTokens += reportedTotal
        if (prompt != null && completion != null) {
            responsesWithBreakdown++
            inputTokens += prompt
            outputTokens += completion
        }
    }

    private data class UsageDimensions(val day: Long, val model: String, val feature: String)

    companion object {
        internal fun getInstance(): UsageHistory? =
            ApplicationManager.getApplication()?.getService(UsageHistory::class.java)

        internal fun recordCompletedResponse(
            input: Int?, output: Int?, total: Int?, model: String? = null, feature: FeatureType? = null,
            cached: Int? = null, reasoning: Int? = null, estimate: (() -> Long)? = null
        ) {
            getInstance()?.record(LocalDate.now(), input, output, total, model, feature, cached, reasoning, estimate)
        }
    }
}

// XML omitted false fields in older profiles. Keep their defaults and persist even an empty opt-out.
data class UsageHistoryState(
    var tracking: Boolean = false,
    var streamUsage: Boolean = false,
    var days: MutableList<UsageDay> = mutableListOf(),
    var dimensions: MutableList<UsageDimensionDay> = mutableListOf(),
    var preferencesSaved: Boolean = false
)

data class UsageDimensionDay(
    var model: String = "",
    var feature: String = "",
    var usage: UsageDay = UsageDay(),
)

data class UsageDay(
    var day: Long = 0,
    var responses: Long = 0,
    var responsesWithUsage: Long = 0,
    var responsesWithBreakdown: Long = 0,
    var totalTokens: Long = 0,
    var inputTokens: Long = 0,
    var outputTokens: Long = 0,
    var estimatedTokens: Long = 0,
    var responsesWithEstimate: Long = 0,
    var comparedResponses: Long = 0,
    var comparedReported: Long = 0,
    var comparedLocal: Long = 0,
    var cachedTokens: Long = 0,
    var cachedResponses: Long = 0,
    var reasoningTokens: Long = 0,
    var reasoningResponses: Long = 0,
) {
    internal val localTokens: Long get() = comparedLocal + estimatedTokens
    internal val relativeDifference: Double?
        get() = if (comparedReported > 0) (comparedLocal - comparedReported).toDouble() / comparedReported else null

    // Only unreported responses contribute estimates to the activity graph.
    internal val chartTokens: Long get() = totalTokens + estimatedTokens

    internal fun subtract(other: UsageDay) = UsageDay(
        comparedResponses = (comparedResponses - other.comparedResponses).coerceAtLeast(0),
        comparedReported = (comparedReported - other.comparedReported).coerceAtLeast(0),
        comparedLocal = (comparedLocal - other.comparedLocal).coerceAtLeast(0),
        cachedTokens = (cachedTokens - other.cachedTokens).coerceAtLeast(0),
        cachedResponses = (cachedResponses - other.cachedResponses).coerceAtLeast(0),
        reasoningTokens = (reasoningTokens - other.reasoningTokens).coerceAtLeast(0),
        reasoningResponses = (reasoningResponses - other.reasoningResponses).coerceAtLeast(0),
        estimatedTokens = (estimatedTokens - other.estimatedTokens).coerceAtLeast(0),
        responsesWithEstimate = (responsesWithEstimate - other.responsesWithEstimate).coerceAtLeast(0),
        responses = (responses - other.responses).coerceAtLeast(0),
        responsesWithUsage = (responsesWithUsage - other.responsesWithUsage).coerceAtLeast(0),
        responsesWithBreakdown = (responsesWithBreakdown - other.responsesWithBreakdown).coerceAtLeast(0),
        totalTokens = (totalTokens - other.totalTokens).coerceAtLeast(0),
        inputTokens = (inputTokens - other.inputTokens).coerceAtLeast(0),
        outputTokens = (outputTokens - other.outputTokens).coerceAtLeast(0),
    )

    internal fun add(other: UsageDay) {
        comparedResponses += other.comparedResponses
        comparedReported += other.comparedReported
        comparedLocal += other.comparedLocal
        cachedTokens += other.cachedTokens
        cachedResponses += other.cachedResponses
        reasoningTokens += other.reasoningTokens
        reasoningResponses += other.reasoningResponses
        estimatedTokens += other.estimatedTokens
        responsesWithEstimate += other.responsesWithEstimate
        responses += other.responses
        responsesWithUsage += other.responsesWithUsage
        responsesWithBreakdown += other.responsesWithBreakdown
        totalTokens += other.totalTokens
        inputTokens += other.inputTokens
        outputTokens += other.outputTokens
    }
}

internal data class UsagePreferences(val tracking: Boolean, val streamUsage: Boolean)

internal enum class UsagePeriod(@PropertyKey(resourceBundle = "messages.codegpt") private val labelKey: String) {
    DAY("ui.usage.day"), WEEK("ui.usage.week"), MONTH("ui.usage.month"), YEAR("ui.usage.year");

    override fun toString() = CodeGPTBundle.get(labelKey)

    fun starts(date: LocalDate): List<LocalDate> = when (this) {
        DAY -> listOf(date)
        WEEK -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .let { monday -> List(7) { monday.plusDays(it.toLong()) } }
        MONTH -> List(date.lengthOfMonth()) { date.withDayOfMonth(it + 1) }
        YEAR -> List(12) { date.withDayOfMonth(1).withMonth(it + 1) }
    }

    fun bins(date: LocalDate, history: List<UsageDay>): List<UsageDay> {
        val starts = starts(date)
        val entries = history.associateBy { it.day }
        return starts.map { start ->
            val bucket = UsageDay(day = start.toEpochDay())
            val numDays = if (this == YEAR) start.lengthOfMonth() else 1
            for (offset in 0 until numDays) {
                entries[bucket.day + offset]?.let(bucket::add)
            }
            bucket
        }
    }
}
