package layover

import java.time.Duration

/** Lower is better: price plus what the travel time is worth to you. */
fun Trip.score(valuePerHour: Double, wizzClub: Boolean): Double =
    price(wizzClub) + valuePerHour * travelTime.toMinutes() / 60.0

/** Trips that no other trip beats on both price and travel time. */
fun unbeaten(trips: List<Trip>, wizzClub: Boolean): List<Trip> {
    val best = mutableListOf<Trip>()
    for (trip in trips.sortedWith(compareBy({ it.price(wizzClub) }, { it.travelTime }, { it.depart }))) {
        if (best.isEmpty() || trip.travelTime < best.last().travelTime) best += trip
    }
    return best
}

/**
 * The [tight] trips that are worth a risk: clearly cheaper or quicker than each of the [others] with as many nights.
 * Those with less time at the airport leave later, so being a bit quicker isn't enough.
 */
fun worthIt(tight: List<Trip>, others: List<Trip>, wizzClub: Boolean): List<Trip> = tight.groupBy { it.nights }.flatMap { (nights, some) ->
    val rest = others.filter { it.nights == nights }
    unbeaten(some, wizzClub).filter { t ->
        rest.none { it.price(wizzClub) <= t.price(wizzClub) + CLEARLY_CHEAPER && it.travelTime <= t.travelTime + CLEARLY_QUICKER }
    }
}

/**
 * The best few of the [tight] trips to show: clearly cheaper than all [others] with as many nights, or clearly better
 * for what an hour is worth to you. The same flights are listed once for as many nights.
 */
fun rankTight(tight: List<Trip>, others: List<Trip>, valuePerHour: Double, wizzClub: Boolean): List<Trip> = worthIt(tight, others, wizzClub).filter { t ->
    fun beats(cost: (Trip) -> Double) = others.none { it.nights == t.nights && cost(it) <= cost(t) + CLEARLY_CHEAPER }
    beats { it.price(wizzClub) } || beats { it.score(valuePerHour, wizzClub) }
}.sortedBy { it.score(valuePerHour, wizzClub) }.distinctBy { trip -> trip.nights to trip.legs.filter { it.mode == Mode.FLIGHT }.map { it.flights } }.take(MOST_TIGHT)

private const val MOST_TIGHT = 3
private const val CLEARLY_CHEAPER = 5.0
private val CLEARLY_QUICKER = Duration.ofMinutes(30)

/**
 * The trips to show, by number of nights on the way. Those groups are compared
 * separately, because lodging isn't in the price.
 */
fun rank(trips: List<Trip>, valuePerHour: Double, wizzClub: Boolean, all: Boolean): Map<Int, List<Trip>> =
    trips.groupBy { it.nights }.toSortedMap().mapValues { (_, group) ->
        (if (all) group else unbeaten(group, wizzClub)).sortedBy { it.score(valuePerHour, wizzClub) }
    }
