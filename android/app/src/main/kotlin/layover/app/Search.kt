package layover.app

import java.time.Instant
import java.time.LocalDate
import layover.Result
import layover.Step

/** A weekend or a week. */
typealias Period = ClosedRange<LocalDate>

sealed interface Search {
    data class Running(val step: Step) : Search
    /** [next] is what the search is still looking for. While [refreshing], the prices are being checked again. If it [failed], these are the trips from before. */
    data class Done(val result: Result, val next: Step? = null, val refreshing: Boolean = false, val failed: Boolean = false) : Search {
        val finished: Boolean get() = next == null && !refreshing
    }
    data class Failed(val message: String) : Search
}

/** Those of the periods whose prices were checked again [since] the oldest ones here. */
fun Result.outdated(since: Map<Period, Instant>): Set<Period> = since.filterValues { time -> checked?.let { it.start < time } ?: false }.keys

fun Result.without(periods: Set<Period>): Result = periods.fold(this) { rest, period -> rest.without(period) }

/** What to show of the search and of the [closer] searches of single periods: everything, or only one [period]. */
fun Search.Done.with(closer: Map<Period, Search.Done>, period: Period?): Search.Done {
    if (period == null) return copy(result = closer.values.fold(result) { all, look -> all + look.result }.copy(notes = result.notes))
    val look = closer[period] ?: return copy(result = result.only(period))
    return look.copy(result = (result.only(period) + look.result).copy(notes = look.result.notes))
}
