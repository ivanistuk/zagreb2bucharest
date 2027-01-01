package layover

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZonedDateTime
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext

/**
 * A [trip] at the prices of now, and at its new times if a bus or flight was moved. The oldest price was [checked] then, or null if
 * none of them come from a site that sells tickets. If a ride or flight isn't for sale any more, the first one is [missing] and still
 * as it was before.
 */
data class Recheck(val trip: Trip, val checked: Instant?, val missing: Leg? = null)

/** Finds out what a trip from an earlier search costs now. That only takes a request or two for each ride and flight. */
class Rechecker(
    private val ground: GroundSource,
    private val flights: FlightSource,
    private val fares: FareFinder,
    private val trains: TrainSource? = null,
    private val today: () -> LocalDate = LocalDate::now,
) {
    private val seatFinder = SeatFinder(flights)

    /** Prices from before [since] are asked for again. [cabinBag] says whether the search was for flights with one. */
    suspend fun check(trip: Trip, cabinBag: Boolean, since: Instant): Recheck = withContext(PriceCheck(since)) {
        val prices = coroutineContext[PriceCheck]!!
        val found = trip.legs.map { async { again(it, trip.adults, cabinBag) } }.awaitAll()
        // Then some of them are older prices, which would look like new ones.
        if (prices.unreachable.isNotEmpty()) throw OfflineException()
        if (prices.incomplete) throw SourceException("Not every site answered")
        val missing = trip.legs.zip(found).find { it.second == null }?.first
        val now = trip.moved(trip.legs.zip(found) { before, now -> now ?: before })
        Recheck(if (missing == null) withSeats(now, cabinBag, since) else now, prices.times?.start, missing)
    }

    /** The trip with how many seats are left at the price of each flight, as far as that can be found out. Answers from before [since] are asked for again. */
    suspend fun withSeats(trip: Trip, cabinBag: Boolean, since: Instant): Trip = withContext(PriceCheck(since)) {
        suspend fun Leg.counted(): Leg = copy(seats = try {
            query(this, trip.adults, cabinBag)?.let { seatFinder.find(this, trip.adults, it) }
        } catch (_: SourceException) {
            null
        })
        trip.copy(legs = trip.legs.map { leg ->
            async {
                if (leg.mode != Mode.FLIGHT) leg
                else if (leg.tickets.isEmpty()) leg.counted()
                else leg.copy(tickets = leg.tickets.map { async { it.counted() } }.awaitAll())
            }
        }.awaitAll())
    }

    /** A search for just this [flight], or null if one of its airports isn't known. */
    private fun query(flight: Leg, adults: Int, cabinBag: Boolean): Query? {
        val (from, to) = listOf(flight.from, flight.to).map { (Airports[it] ?: return null).toCity() }
        val day = flight.depart.toLocalDate()
        return Query(from, to, day, day, adults, cabinBag = cabinBag)
    }

    /** The same leg as it's sold now, or null if it isn't for sale any more. */
    private suspend fun again(leg: Leg, adults: Int, cabinBag: Boolean): Leg? = when (leg.mode) {
        Mode.BUS -> ground.again(leg, adults)
        Mode.TRAIN -> (if (trains == null) leg else trains.again(leg, adults))?.let { Hzpp.again(it, adults, today()) }
        Mode.FLIGHT -> flight(leg, adults, cabinBag)
        Mode.TRANSFER, Mode.FERRY -> leg
    }

    private suspend fun flight(leg: Leg, adults: Int, cabinBag: Boolean): Leg? {
        val from = Airports[leg.from] ?: return null
        val to = Airports[leg.to] ?: return null
        val q = query(leg, adults, cabinBag) ?: return null
        if (leg.tickets.isEmpty()) {
            // It's cheaper at Ryanair itself, but there it can only be found by its time.
            suspend fun own(depart: ZonedDateTime) = if (leg.segments.singleOrNull()?.isRyanair == true) fares.flightAt(from, to, depart, q) else null
            own(leg.depart)?.let { return leg.soldAs(it) }
            val sold = flights.again(leg, q) ?: return null
            return leg.soldAs(if (sold.flights == leg.flights) sold else own(sold.depart) ?: sold)
        }
        val together = flights.again(leg, q)
        val tickets = leg.tickets.map { flight(it, adults, cabinBag) }
        if (null in tickets) return together?.let { leg.soldAs(it).copy(tickets = emptyList(), together = null) }
        val alone = booked(tickets.filterNotNull())
        return if (together?.flights == alone.flights) alone.with(Offer(together.fare, together.url)) else alone
    }

    private fun Airport.toCity() = City(iata, city, country, lat, lon)
}

/** This leg with the price, the times and the flight numbers that it's sold with [now]. */
private fun Leg.soldAs(now: Leg): Leg = numbered(now).run {
    copy(depart = now.depart, arrive = now.arrive, fare = now.fare, url = now.url, seats = now.seats, segments = segments.zip(now.segments) { a, b -> a.copy(depart = b.depart, arrive = b.arrive) })
}

/** The trip with the flight numbers and the IDs of buses that a [later] check of it has found out, because only they tell where one went when it's moved. */
fun Trip.numbered(later: Trip): Trip = copy(legs = legs.zip(later.legs) { leg, other -> leg.numbered(other) })

private fun Leg.numbered(later: Leg): Leg {
    if (mode == Mode.BUS) return copy(id = later.id.ifEmpty { id })
    val by = later.segments
    if (mode != Mode.FLIGHT || segments.size != by.size || segments.none { it.number.isEmpty() }) return this
    val known = segments.zip(by) { a, b -> if (a.number.isEmpty()) a.copy(number = b.number) else a }
    return copy(
        number = known.map { it.number }.filter { it.isNotEmpty() }.joinToString(" + "), segments = known,
        tickets = tickets.zip(known) { ticket, segment -> ticket.copy(number = segment.number, segments = listOf(segment)) },
    )
}

/**
 * The trip with its legs as they are [now]. If a bus or flight was moved, the ways to and from the airports, the stays and the
 * times to change move along.
 */
internal fun Trip.moved(now: List<Leg>): Trip {
    val all = now.mapIndexed { i, leg ->
        if (leg.mode != Mode.TRANSFER) return@mapIndexed leg
        val before = legs.getOrNull(i - 1)
        val later = when {
            // You leave an airport after landing, and for one as soon as the bus is there. After a night, it's in time for the flight.
            before != null && before.mode != Mode.TRANSFER && (before.mode == Mode.FLIGHT || before.arrive.toInstant() == leg.depart.toInstant()) -> Duration.between(before.arrive, now[i - 1].arrive)
            i < legs.lastIndex -> Duration.between(legs[i + 1].depart, now[i + 1].depart)
            else -> Duration.ZERO
        }
        leg.copy(depart = leg.depart + later, arrive = leg.arrive + later)
    }
    fun pauses(legs: List<Leg>) = legs.filter { it.mode != Mode.TRANSFER }.zipWithNext { a, b -> Duration.between(a.arrive, b.depart) }
    val longer = pauses(all).zip(pauses(legs)) { after, before -> after - before }
    val waits = all.waits()
    return copy(
        legs = all,
        stays = stays.mapIndexed { i, stay -> stay.copy(time = maxOf(Duration.ZERO, stay.time + longer.getOrElse(i) { Duration.ZERO })) },
        squeezes = squeezes.mapNotNull { squeeze ->
            val wait = waits.find { it.next.from == squeeze.next && it.change == squeeze.change }
            // In one booking, the time to change between the flights isn't yours to worry about.
            if (wait == null) squeeze.takeIf { !it.change } else squeeze.copy(time = wait.time)
        }.filter { it.time < it.usual },
    )
}

/**
 * The [time] between getting somewhere and the [next] ride or flight. [change] says whether that's between two flights booked one by one.
 * If those use different airports, the [way] from one to the other takes a part of it.
 */
data class Wait(val next: Leg, val time: Duration, val change: Boolean, val way: Duration = Duration.ZERO)

/** Everything you have to catch, in order. Between flights in one booking, that isn't yours to worry about. */
private fun List<Leg>.waits(): List<Wait> = flatMapIndexed { i, leg ->
    val ready = getOrNull(i - 1)?.arrive.takeIf { leg.mode != Mode.TRANSFER }
    listOfNotNull(ready?.let { Wait(leg, Duration.between(it, leg.depart), change = false) }) +
        leg.tickets.zipWithNext { a, b -> Wait(b, Duration.between(a.arrive, b.depart), change = true, way = Duration.ofMinutes(wayBetween(a.to, b.from).minutes)) }
}

/** What you'd probably miss, because less than an hour is left for a flight, or hardly any time for a bus or train, and there was more [before]. */
fun Trip.missed(before: Trip): List<Wait> {
    val planned = before.legs.waits()
    return legs.waits().filter { wait ->
        val least = if (wait.next.mode == Mode.FLIGHT) Query.SHORTEST_CHANGE else TIME_FOR_RIDE
        (wait.time - wait.way).toMinutes() < least && planned.any { it.next.from == wait.next.from && it.change == wait.change && it.time > wait.time }
    }
}

private const val TIME_FOR_RIDE = 15L
