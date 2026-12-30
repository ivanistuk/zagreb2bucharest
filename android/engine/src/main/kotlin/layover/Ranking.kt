package layover

import java.time.Duration
import kotlin.math.roundToInt

/** Lower is better: price plus what the travel time is worth to you. */
fun Trip.score(valuePerHour: Double, wizzClub: Boolean): Double =
    price(wizzClub) + valuePerHour * travelTime.toMinutes() / 60.0

/** Between equal trips, less time on a bus or train is better. */
private val Trip.rideTime: Duration get() = legs.filter { it.isRide }.fold(Duration.ZERO) { sum, ride -> sum + ride.duration }

/** Trips that no other trip beats on both price and travel time. In [wholeEuros], as prices are shown, a longer one isn't better for being a few cents cheaper. */
fun unbeaten(trips: List<Trip>, wizzClub: Boolean, wholeEuros: Boolean = false): List<Trip> {
    val best = mutableListOf<Trip>()
    fun price(trip: Trip) = trip.price(wizzClub).let { if (wholeEuros) it.roundToInt().toDouble() else it }
    for (trip in trips.sortedWith(compareBy(::price, { it.travelTime }, { it.price(wizzClub) }, { it.depart }, { it.rideTime }))) {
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
 * The [trips] by what there is to choose from: a flight, or a bus or train all the way. Several buses can fit the same flight,
 * and one bus can have several stops near an airport. Here, each bus is only listed with its best stop.
 */
class Options(private val trips: List<Trip>, private val valuePerHour: Double, private val wizzClub: Boolean) {
    private val choices: Map<Any, List<Trip>> = trips.groupBy { it.choice }.mapValues { (_, same) -> same.groupBy { it.buses }.values.map(::best) }

    /** The best trip with each flight. */
    val best: List<Trip> = choices.values.map(::best)

    /** The trips with the same flight but other buses or trains, in the order they leave. */
    fun besides(trip: Trip): List<Trip> = choices[trip.choice].orEmpty().filter { it.buses != trip.buses }.sortedWith(compareBy({ it.depart }, { it.arrive }))

    /**
     * The trips to show, by number of nights on the way: [all] flights, or only the trips that no other one beats. Those
     * groups are compared separately, because lodging isn't in the price.
     */
    fun ranked(all: Boolean): Map<Int, List<Trip>> {
        val shown = if (all) best else trips.groupBy { it.nights }.values.flatMap { unbeaten(it, wizzClub, wholeEuros = true) }
        return shown.groupBy { it.nights }.toSortedMap().mapValues { (_, group) -> group.sortedBy { it.score(valuePerHour, wizzClub) } }
    }

    private fun best(some: List<Trip>): Trip = some.minWith(compareBy({ it.score(valuePerHour, wizzClub) }, { it.rideTime }))

    private val Trip.choice: Any get() = nights to legs.filter { it.mode == Mode.FLIGHT }.flatMap { it.flights }.ifEmpty { buses }

    /** The same bus leaves home at the same time wherever you get off, and arrives at the same time wherever you got on. */
    private val Trip.buses: List<Any>
        get() = legs.mapIndexedNotNull { i, leg -> if (leg.isRide) leg.mode to (if (i == 0) leg.depart else leg.arrive).toInstant() else null }
}
