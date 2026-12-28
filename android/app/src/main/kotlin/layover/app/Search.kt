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

/**
 * The [periods] to search closely without being asked: all of them, or the ones with the lowest prices so far if they're
 * too many. In order, but the one with this [day] comes first.
 */
fun Result.worthALook(periods: List<Period>, club: Boolean, day: LocalDate?): List<Period> {
    if (periods.size < 2) return emptyList() // that would be the same search again
    fun lowest(period: Period) = only(period).trips.minOfOrNull { it.price(club) } ?: Double.MAX_VALUE
    val some = if (periods.size <= MOST_LOOKS) periods else periods.sortedBy(::lowest).take(MOST_LOOKS).sortedBy { it.start }
    return some.sortedByDescending { day != null && day in it }
}

/** Each takes up to half a minute and about 20 requests to Kiwi. */
const val MOST_LOOKS = 8

/** What to show of the search and of the [closer] searches of single periods: everything, or only one [period]. */
fun Search.Done.with(closer: Map<Period, Search.Done>, period: Period?): Search.Done {
    if (period == null) {
        // A period without trips only says why there are none, which matters there and not in the whole list.
        val problems = closer.values.filter { it.failed || it.finished && it.result.trips.isNotEmpty() }.flatMap { it.result.notes }
        return copy(result = closer.values.fold(result) { all, look -> all + look.result }.copy(notes = (result.notes + problems).distinct()))
    }
    val look = closer[period] ?: return copy(result = result.only(period))
    return look.copy(result = (result.only(period) + look.result).copy(notes = look.result.notes))
}
