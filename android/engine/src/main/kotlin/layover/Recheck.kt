package layover

import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/**
 * A [trip] at the prices of now. The oldest of them was [checked] then, or null if none of them come from a site that
 * sells tickets. If a ride or flight isn't for sale any more, the first one is [missing] and still has its price from before.
 */
data class Recheck(val trip: Trip, val checked: Instant?, val missing: Leg? = null)

/** Finds out what a trip from an earlier search costs now. That only takes a request or two for each ride and flight. */
class Rechecker(
    private val ground: GroundSource,
    private val flights: FlightSource,
    private val fares: FareFinder,
    private val today: () -> LocalDate = LocalDate::now,
) {
    /** Prices from before [since] are asked for again. [cabinBag] says whether the search was for flights with one. */
    suspend fun check(trip: Trip, cabinBag: Boolean, since: Instant): Recheck = withContext(PriceCheck(since)) {
        val prices = coroutineContext[PriceCheck]!!
        val found = trip.legs.map { async { again(it, trip.adults, cabinBag) } }.awaitAll()
        // Then some of them are older prices, which would look like new ones.
        if (prices.unreachable.isNotEmpty()) throw OfflineException()
        if (prices.incomplete) throw SourceException("Not every site answered")
        val legs = trip.legs.zip(found) { before, now -> now ?: before }
        // In one booking, the time to change between the flights isn't yours to worry about.
        val squeezes = trip.squeezes.filter { squeeze -> !squeeze.change || legs.any { it.tickets.isNotEmpty() } }
        Recheck(trip.copy(legs = legs, squeezes = squeezes), prices.times?.start, trip.legs.zip(found).find { it.second == null }?.first)
    }

    /** The same leg at its price now, or null if it isn't for sale any more. */
    private suspend fun again(leg: Leg, adults: Int, cabinBag: Boolean): Leg? = when (leg.mode) {
        Mode.BUS -> ground.again(leg, adults)
        Mode.TRAIN -> Hzpp.again(leg, adults, today())
        Mode.FLIGHT -> flight(leg, adults, cabinBag)
        Mode.TRANSFER -> leg
    }

    private suspend fun flight(leg: Leg, adults: Int, cabinBag: Boolean): Leg? {
        val from = Airports[leg.from] ?: return null
        val to = Airports[leg.to] ?: return null
        val q = Query(from.toCity(), to.toCity(), leg.depart.toLocalDate(), leg.depart.toLocalDate(), adults, cabinBag = cabinBag)
        if (leg.tickets.isEmpty()) {
            val own = if (leg.segments.singleOrNull()?.isRyanair == true) fares.flightAt(from, to, leg.depart, q) else null
            return own?.let { leg.copy(fare = it.fare, url = it.url) } ?: flights.together(leg, q)?.let { leg.copy(fare = it.fare, url = it.url) }
        }
        val offer = flights.together(leg, q)
        val tickets = leg.tickets.map { flight(it, adults, cabinBag) }
        if (null in tickets) return offer?.let { leg.copy(fare = it.fare, url = it.url, tickets = emptyList(), together = null) }
        val alone = leg.copy(fare = tickets.sumOf { it!!.fare }, tickets = tickets.filterNotNull(), together = null)
        return offer?.let(alone::with) ?: alone
    }

    private fun Airport.toCity() = City(iata, city, country, lat, lon)
}
