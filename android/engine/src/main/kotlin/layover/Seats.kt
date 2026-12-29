package layover

import kotlin.math.abs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable

/**
 * So few seats at the price of a leg that it's worth knowing: only [left] of them, which can be fewer than you need. Without one of
 * those, each person pays about [more] on top. That's null if it isn't known.
 */
@Serializable
data class Seats(val left: Int, val more: Double? = null)

/** The rides and flights with a price of their own. */
val Trip.priced: List<Leg> get() = legs.flatMap { it.tickets.ifEmpty { listOf(it) } }.filter { it.mode != Mode.TRANSFER }

/** The ride or flight of the trip with the fewest seats left at its price, or null if there are enough of them everywhere. */
val Trip.scarcest: Leg? get() = priced.filter { it.seats != null }.minByOrNull { it.seats!!.left }

/**
 * Finds out how many seats are left at the price of a flight. Neither Kiwi nor Ryanair says that, but Kiwi's price per person goes up
 * as soon as a group is too large for the seats at the lowest fare. So this asks for more people than there are.
 */
internal class SeatFinder(private val flights: FlightSource) {

    /**
     * Null if there are plenty, or if Kiwi doesn't sell the flight at that price. Mostly that takes a single search, and up to five more if there are few.
     * It's worth asking little, because Kiwi refuses some searches when there are more than about 40 in a minute.
     */
    suspend fun find(flight: Leg, adults: Int, q: Query): Seats? = coroutineScope {
        suspend fun prices(people: Iterable<Int>): Map<Int, Double?> =
            people.distinct().map { n -> async { n to flights.together(flight, q.copy(adults = n))?.fare } }.awaitAll().toMap()

        /** How much more so many [people] pay than at the [price] for [few] of them, or 0 if that may only come from rounding. If Kiwi has none for them, there aren't enough seats. */
        fun Map<Int, Double?>.over(people: Int, price: Double, few: Int): Double {
            val more = (this[people] ?: return Double.POSITIVE_INFINITY) - people * price / few
            // Kiwi rounds all prices to a euro. Up to a euro more for each, or two for each seat on top, isn't worth telling.
            return if (more > maxOf(0.5 * people / few + 0.5, if (flight.isWizz) 2.0 * (people - few) else 1.0 * people)) more else 0.0
        }

        // Ryanair's own fare is the one for a single person, so there may not even be enough seats for all of you.
        val own = if (RYANAIR in flight.url) 1 else adults
        val most = minOf(adults + MORE, MOST_PEOPLE)
        // What Kiwi should ask for [own] people, going by the price that you see.
        val shown = if (RYANAIR in flight.url) flight.fare / adults * own * KIWI_FEE else flight.fare
        val group = prices(listOf(most))
        if (group.over(most, shown, own) == 0.0) return@coroutineScope null
        val ends = group + prices(listOf(own, adults).filter { it != most })
        val lowest = ends[own] ?: return@coroutineScope null
        // One of the two sites is behind, so it's not the seats at your price that would be counted.
        if (abs(lowest - shown) > maxOf(SAME_PRICE * own, shown * .05)) return@coroutineScope null
        // The seats are to be had at the airline's own price.
        val fee = if (RYANAIR in flight.url || flight.fromKiwi) KIWI_FEE else 1.0
        val yours = ends.over(adults, lowest, own)
        if (yours > 0) {
            val all = ends + prices(own + 1 until adults)
            val left = (own + 1..adults).first { all.over(it, lowest, own) > 0 } - 1
            return@coroutineScope Seats(left, (yours / adults / fee).takeIf { it.isFinite() })
        }
        val price = ends[adults]!!
        if (ends.over(most, price, adults) == 0.0) return@coroutineScope null
        val all = ends + prices(adults + 1 until most)
        val next = (adults + 1..most).first { all.over(it, price, adults) > 0 }
        // Wizz Air sells the last cheap seats to some of a group and the next ones to the others. Elsewhere, all of them pay more.
        val more = all.over(next, price, adults).let { if (flight.isWizz) it else it / next }
        Seats(next - 1, (more / fee).takeIf { it.isFinite() })
    }

    private companion object {
        const val RYANAIR = "www.ryanair.com"
        const val SAME_PRICE = 3.0 // euros for each person, because what Kiwi adds to a price varies
        const val MORE = 4 // people to ask for on top, so it's few if there are fewer seats than that left for others
        const val MOST_PEOPLE = 9 // in one booking
    }
}
