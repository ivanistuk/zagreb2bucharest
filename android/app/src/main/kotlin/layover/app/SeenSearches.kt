@file:UseSerializers(InstantText::class, LocalDateText::class)

package layover.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import layover.InstantText
import layover.LocalDateText
import layover.OfflineException
import layover.Query
import layover.Result
import layover.SourceException
import layover.Trip
import layover.week

/**
 * The lowest price of a weekend or week when you last saw it, or null if there was no trip. Until it [changed], it was [before].
 * If it was [told] in a message, you may not have looked since.
 */
@Serializable
data class Low(val price: Double?, val before: Double? = null, val changed: Instant? = null, val told: Boolean = false) {
    fun with(now: Double?, at: Instant): Low = if (now?.let(::euroCount) == price?.let(::euroCount)) this else Low(now, price, at)

    /** "was €96" for a day after the change, if [shown] is the price that it changed to. */
    fun was(shown: Double?, now: Instant): String? =
        before?.takeIf { shown != null && price != null && euroCount(shown) == euroCount(price) && changed != null && changed + SHOWN > now }?.let { "was ${euros(it)}" }

    /** Whether a [cheapest] price is clearly lower. */
    fun isNews(cheapest: Double): Boolean = price == null || euroCount(price) - euroCount(cheapest) >= WORTH_TELLING

    /** Whether the last message is still right, but you may not have seen it. */
    fun isStillNews(cheapest: Double): Boolean = told && price != null && euroCount(price) == euroCount(cheapest)
}

/** A [period] that got cheaper, and how: "22–24 Jan: €79, was €90" */
data class Cheaper(val period: Period, val price: Double, val text: String)

/** How long a price from before is shown next to the new one. */
private val SHOWN = Duration.ofDays(1)

/**
 * A search with the [lows] of its weekends or weeks, by their Monday. They count with or without the [club] discount
 * and with the time at airports that was asked for. If it's [watched], a message says when one of them gets cheaper.
 * [checked] is when all of them were last looked at, by you or by the phone.
 */
@Serializable
data class SeenSearch(
    val form: Form, val club: Boolean, val airportMinutes: Int,
    val lows: Map<LocalDate, Low> = emptyMap(), val watched: Boolean = false, val checked: Instant? = null,
) {
    /** Prices for other settings can't be compared, so they're forgotten. */
    fun under(settings: Settings): SeenSearch = if (fits(settings)) this else SeenSearch(form, settings.wizzClub, settings.airportMinutes, watched = watched)

    fun fits(settings: Settings): Boolean = club == settings.wizzClub && airportMinutes == settings.airportMinutes
}

/**
 * The recent searches and the watched ones with their lowest prices, for the screens and for [PriceWatch]. Only for the
 * main thread. [ask] does a search.
 */
class SeenSearches(
    saved: List<SeenSearch>, private val save: (List<SeenSearch>) -> Unit, private val today: () -> LocalDate = LocalDate::now, private val ask: suspend (Query) -> Result,
) {
    var all by mutableStateOf(saved)
        private set

    /** A search goes on from today, so it's still the same one when some of its days are over. */
    operator fun get(form: Form): SeenSearch? = form.fromToday(today()).let { now -> all.find { it.form.fromToday(today()) == now } }

    private fun put(seen: SeenSearch) = this[seen.form].let { old -> keep(if (old == null) all + seen else all.map { if (it === old) seen else it }) }

    private fun keep(searches: List<SeenSearch>) {
        all = searches
        save(all)
    }

    /** Forgets what is neither watched nor one of the [recent] ones, and all that are over. */
    fun tidy(recent: List<Form>) {
        val known = recent.map { it.fromToday(today()) }
        val left = all.filter { it.form.endDate >= today() && (it.watched || it.form.fromToday(today()) in known) }
        if (left.size < all.size) keep(left)
    }

    /** Turns messages about the search on screen on or off. */
    fun watch(settings: Settings, on: Boolean) = put(of(settings).copy(watched = on))

    private fun of(settings: Settings) = (this[settings.form] ?: SeenSearch(settings.form, settings.wizzClub, settings.airportMinutes)).under(settings)

    /** You see the [result] of a closer search of this [period]. With the [last] one of them, the whole search is up to date. */
    fun saw(settings: Settings, period: Period, result: Result, last: Boolean, now: Instant = Instant.now()) {
        val seen = of(settings)
        val old = seen.lows[period.start.week]
        val price = result.trips.minOfOrNull { it.price(settings.wizzClub) }
        val low = when {
            // If a site didn't answer, only a lower price is sure to be right.
            result.incomplete && (price == null || old?.price != null && price > old.price) -> old
            else -> old?.with(price, now) ?: Low(price)
        }?.copy(told = false)
        val checked = if (last) result.checked?.start ?: now else seen.checked
        put(seen.copy(lows = if (low == null) seen.lows else seen.lows + (period.start.week to low), checked = checked))
    }

    /** Does the watched searches again that weren't done for [SavedTrips.DAILY], just as the screens do. Can [tell] which weekends or weeks got cheaper, the cheapest first. */
    suspend fun check(settings: Settings, now: Instant, tell: (SeenSearch, List<Cheaper>) -> Unit) {
        for (seen in all.filter { it.watched && it.form.endDate >= today() && (it.checked == null || it.checked < now - SavedTrips.DAILY) }) {
            try {
                check(seen, settings, now, tell)
            } catch (e: SourceException) {
                if (e is OfflineException) return // the others have to wait for the next time, too
            }
        }
    }

    private suspend fun check(due: SeenSearch, settings: Settings, now: Instant, tell: (SeenSearch, List<Cheaper>) -> Unit) {
        val club = settings.wizzClub
        val query = due.form.fromToday(today()).toQuery(settings) ?: return
        val news = mutableListOf<Cheaper>()
        var isNew = false
        try {
            val whole = ask(query)
            for (period in whole.worthALook(query.periods, club, null).ifEmpty { query.periods }) {
                val result = if (query.periods.size == 1) whole else whole.only(period) + ask(query.only(period))
                // You may have turned it off in the meantime.
                val seen = this[due.form]?.takeIf { it.watched }?.under(settings) ?: return news.clear()
                val cheapest = result.trips.minByOrNull { it.price(club) } ?: continue
                val price = cheapest.price(club)
                val old = seen.lows[period.start.week]
                val after = when {
                    // The first price has to be a sure one.
                    old == null -> if (result.incomplete) continue else Low(price)
                    old.isNews(price) -> old.with(price, now).copy(told = true).also { isNew = true }
                    old.isStillNews(price) -> old
                    // Tomorrow's price is still compared with the one that you last saw.
                    else -> continue
                }
                put(seen.copy(lows = seen.lows + (period.start.week to after)))
                if (after.told) news += Cheaper(period, price, "${period.text()}: ${cheapest.priceText(club)}, " + (after.before?.let { "was ${euros(it)}" } ?: "there was no trip before"))
            }
            this[due.form]?.let { put(it.copy(checked = now)) }
        } finally {
            // Also if it couldn't be finished.
            if (isNew && news.isNotEmpty()) tell(due, news.sortedBy { it.price })
        }
    }
}
