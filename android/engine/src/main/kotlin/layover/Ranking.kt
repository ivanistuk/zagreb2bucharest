package layover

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
 * The trips to show, by number of nights on the way. Those groups are compared
 * separately, because lodging isn't in the price.
 */
fun rank(trips: List<Trip>, valuePerHour: Double, wizzClub: Boolean, all: Boolean): Map<Int, List<Trip>> =
    trips.groupBy { it.nights }.toSortedMap().mapValues { (_, group) ->
        (if (all) group else unbeaten(group, wizzClub)).sortedBy { it.score(valuePerHour, wizzClub) }
    }
