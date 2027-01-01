@file:UseSerializers(DurationText::class, LocalDateText::class, ZonedDateTimeText::class)

package layover

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers

/** The hours when a trip that avoids the night may not be on the move. */
const val NIGHT_FROM = 1
const val NIGHT_TO = 5

/** The carrier of a transfer by taxi. */
const val TAXI = "Taxi"

/** No leg is a [FERRY], but one of several vehicles can be: see [Leg.look]. */
enum class Mode { BUS, TRAIN, FLIGHT, TRANSFER, FERRY }

/** One vehicle within a leg, so a change on the way can be shown. */
@Serializable
data class Segment(
    val carrier: String,
    val number: String,
    val from: String,
    val to: String,
    val fromCity: String,
    val toCity: String,
    val depart: ZonedDateTime,
    val arrive: ZonedDateTime,
    /** A night train, where you can lie down. */
    val sleeper: Boolean = false,
    /** A bus or a ferry in a ride from a timetable, or a [Mode.TRANSFER] by taxi. Null for what the leg itself says. */
    val vehicle: Mode? = null,
)

/** A price that a railway publishes, last [checked] on its site. The ticket has to be bought at least [daysAhead] days before the ride. */
@Serializable
data class Tariff(val checked: LocalDate, val daysAhead: Int)

/** What several flights cost in one booking, and where. */
@Serializable
data class Offer(val fare: Double, val url: String)

/** One stage of a trip. [fare] is in EUR for the whole party, before any discount. For a train without a [tariff] it's a guess. */
@Serializable
data class Leg(
    val mode: Mode,
    val from: String,
    val to: String,
    val depart: ZonedDateTime,
    val arrive: ZonedDateTime,
    val fare: Double,
    val carrier: String = "",
    val number: String = "",
    val changes: Int = 0,
    val segments: List<Segment> = emptyList(),
    /** Whether [fare] includes a cabin bag for everyone, not just a small one under the seat. */
    val cabinBag: Boolean = false,
    val url: String = "",
    val tariff: Tariff? = null,
    /** Direct flights to book one by one. [fare] is for all of them. */
    val tickets: List<Leg> = emptyList(),
    /** The same flights in one booking, if a price for that is known. */
    val together: Offer? = null,
    /** What FlixBus knows a bus by, between these stops. It tells where the bus went if it's moved. For a train that's only [expected], it's where to look for it again. */
    val id: String = "",
    /** Null if there are enough of them at this price, or if it isn't known. For a flight, only a [Rechecker] finds that out. */
    val seats: Seats? = null,
    /** The day that a train has its times from, if there's no timetable yet for its own. */
    val timesFrom: LocalDate? = null,
) {
    /** Only a train that probably runs like this. */
    val expected: Boolean get() = timesFrom != null

    val duration: Duration get() = Duration.between(depart, arrive)

    /** The part of a ride that counts towards the longest one you accept: all but the night train. */
    val awake: Duration
        get() = segments.filter { it.sleeper }.fold(duration) { rest, s -> rest - Duration.between(s.depart, s.arrive) }

    /** What to call it. A ride from a timetable, which is a [Mode.TRAIN], can also be mostly by bus or ferry. */
    val look: Mode
        get() {
            val minutes = segments.groupBy { it.vehicle ?: mode }.mapValues { (_, all) -> all.sumOf { Duration.between(it.depart, it.arrive).toMinutes() } } - Mode.TRANSFER
            if (mode != Mode.TRAIN || minutes.isEmpty()) return mode
            return listOf(Mode.TRAIN, Mode.BUS, Mode.FERRY).first { 2 * (minutes[it] ?: -1) >= minutes.values.max() }
        }

    /** A bus or a train, not the way to an airport. */
    val isRide: Boolean get() = mode == Mode.BUS || mode == Mode.TRAIN

    /** Getting to or from an airport when nothing cheaper runs. */
    val byTaxi: Boolean get() = mode == Mode.TRANSFER && carrier == TAXI

    /** Whether any of it, changes included, falls between 1:00 and 5:00 local time. */
    val atNight: Boolean
        get() {
            val leaves = depart.toLocalDateTime()
            val arrives = arrive.toLocalDateTime()
            return generateSequence(leaves.toLocalDate()) { it.plusDays(1) }.takeWhile { it <= arrives.toLocalDate() }
                .any { leaves < it.atTime(NIGHT_TO, 0) && arrives > it.atTime(NIGHT_FROM, 0) }
        }

    /** What each of you pays to get to another airport, where the next flight doesn't leave from the one you land at. No airline's price has that. */
    val airportRides: Double get() = if (mode == Mode.FLIGHT) segments.zipWithNext().sumOf { (a, b) -> wayBetween(a.to, b.from).pricePerPerson } else 0.0

    /** Only a non-stop Wizz Air flight has a known Wizz fare to discount. */
    val isWizz: Boolean get() = mode == Mode.FLIGHT && changes == 0 && carrier.startsWith("Wizz Air")
}

/** A stop in a [city] on the way, between a ride and a flight or between two flights. Its [time] leaves out getting to and from the airport and the wait there. Trips saved before 1.17 have no [country]. */
@Serializable
data class Stay(val city: String, val nights: Int, val time: Duration, val country: String = "") {
    /** Long enough to sleep there, so it's a visit. A shorter one is part of the travelling, even at night. */
    val isVisit: Boolean get() = nights > 0 && time >= VISIT_FROM

    companion object {
        val VISIT_FROM: Duration = Duration.ofHours(7)
    }
}

/** Less [time] than [usual] at an [airport]: before a flight, or to [change] between two that are booked one by one. The [next] one may leave from another airport. */
@Serializable
data class Squeeze(val airport: String, val time: Duration, val usual: Duration, val change: Boolean, val next: String = airport)

/** [stays] has one wherever a ride or a flight follows another. [squeezes] says where there's less time than asked for. */
@Serializable
data class Trip(val legs: List<Leg>, val adults: Int, val stays: List<Stay> = emptyList(), val squeezes: List<Squeeze> = emptyList()) {
    val depart: ZonedDateTime get() = legs.first().depart
    val arrive: ZonedDateTime get() = legs.last().arrive
    val elapsed: Duration get() = Duration.between(depart, arrive)

    val via: String get() = stays.joinToString(" and ") { it.city }
    val nights: Int get() = stays.sumOf { it.nights }

    /** Without the visits on the way. */
    val travelTime: Duration get() = stays.filter { it.isVisit }.fold(elapsed) { rest, stay -> rest - stay.time }

    /** The nights that are too short to be a visit. */
    val shortNights: List<Stay> get() = stays.filter { it.nights > 0 && !it.isVisit }

    val byTrain: Boolean get() = legs.any { it.mode == Mode.TRAIN }

    /** Whether it counts on a train that isn't in a timetable yet. */
    val expected: Boolean get() = legs.any { it.expected }

    /** The rides and flights, to tell whether two trips are the same apart from getting to and from airports. */
    internal val rides: List<Any>
        get() = legs.filter { it.mode != Mode.TRANSFER }.map { listOf(it.mode, it.from, it.to, it.depart.toInstant(), it.arrive.toInstant()) }

    /** Whether the price holds a guess that matters. A bus or train to an airport is too cheap to count. */
    val estimated: Boolean get() = legs.any { it.mode == Mode.TRAIN && it.tariff == null || it.byTaxi }

    /** When it gets to the UK only to go on from there, which takes a travel permit. Null for a trip that starts or ends there. */
    val ukEntry: ZonedDateTime? get() = if (depart.inUk || arrive.inUk) null else legs.firstNotNullOfOrNull { it.ukEntry }

    /** What the travel permits for the UK cost. Whoever goes there anyway needs one for that already. */
    val ukPermits: Double get() = if (ukEntry == null) 0.0 else UK_PERMIT * adults

    /** What it costs to get from one airport to another between two flights. */
    val airportRides: Double get() = legs.sumOf { it.airportRides } * adults

    fun price(wizzClub: Boolean): Double = legs.sumOf { it.price(adults, wizzClub) } + ukPermits + airportRides
}

/**
 * Kiwi asks about this much more for a flight than the airline does. It's the same for Ryanair, whose own fares are known, and Wizz
 * Air: in December 2026, most of its flights cost about 22, 25.25, 27.10 or 32.70 each, which are fares of 19.99, 22.99, 24.99 and 29.99.
 */
const val KIWI_FEE = 1.09

/** What Kiwi asks for a Wizz Air flight, which can be had for less at Wizz Air itself. Not with a cabin bag, as nobody knows what that costs there. */
val Leg.fromKiwi: Boolean get() = isWizz && !cabinBag

/** What all of you pay to the airline itself. For Wizz Air that's a guess, because only Kiwi's price is known. */
val Leg.ownFare: Double get() = if (tickets.isNotEmpty()) tickets.sumOf { it.ownFare } else if (fromKiwi) fare / KIWI_FEE else fare

/** Wizz Discount Club Standard: EUR 10 off fares from EUR 29.99, for the member and one companion. */
object WizzClub {
    const val DISCOUNT = 10.0
    const val FARE_FROM = 29.99
    const val PEOPLE = 2

    /** None with a cabin bag: Wizz Air sells it on top, and how much of the price is the fare isn't known. */
    fun discount(leg: Leg, adults: Int): Double =
        if (leg.tickets.isNotEmpty()) leg.tickets.sumOf { discount(it, adults) }
        // Kiwi rounds the price for all of you to a euro, and its fee isn't always the same to the cent.
        else if (leg.fromKiwi && (leg.fare + 0.5) / KIWI_FEE / adults > FARE_FROM - 0.15) DISCOUNT * minOf(adults, PEOPLE) else 0.0
}

fun Leg.price(adults: Int, wizzClub: Boolean): Double =
    if (wizzClub) ownFare - WizzClub.discount(this, adults) else ownFare

data class City(
    val id: String,
    val name: String,
    val country: String,
    val lat: Double,
    val lon: Double,
    /** Shortest ride to or from the city it was looked up for. */
    val rideMinutes: Int = 0,
    /** Rough EUR per person. */
    val priceHint: Double? = null,
    val popularity: Long = 0,
    /** Only a night train gets there. */
    val overnight: Boolean = false,
)

data class Query(
    val origin: City,
    val destination: City,
    /** Earliest departure. */
    val start: LocalDate,
    /** Latest arrival. */
    val end: LocalDate,
    val adults: Int = 1,
    val maxRideHours: Double = 5.0,
    val minNights: Int = 0,
    val maxNights: Int = 0,
    val weekendOnly: Boolean = false,
    val trains: Boolean = true,
    /** Nothing on the move between [NIGHT_FROM] and [NIGHT_TO]. Staying in a city overnight is fine. */
    val avoidNight: Boolean = false,
    /** Flight prices with a cabin bag for each adult. */
    val cabinBag: Boolean = false,
    val fridayFrom: LocalTime = LocalTime.of(16, 0),
    val airportMinutes: Long = 120,
    /** Slack after a bus or train, in case it's late. */
    val delayMinutes: Long = 45,
    val valuePerHour: Double = 10.0,
    /** How many flights to look up buses for. */
    val details: Int = 45,
    /** Trips that leave before this moment are gone. */
    val now: Instant = Instant.MIN,
    /** Prices that were checked before this moment are asked for again. */
    val pricesSince: Instant = Instant.MIN,
    /** The least time between two flights booked one by one, if it isn't the usual. */
    val shortestChange: Long? = null,
    /** Latest departure, if it's earlier than the latest arrival. */
    val leaveBy: LocalDate? = null,
) {
    /** Days a trip may involve a flight. */
    val days: List<LocalDate>
        get() = generateSequence(start) { it.plusDays(1) }.takeWhile { it <= end }
            .filter { !weekendOnly || it.dayOfWeek.value >= 5 }.toList()

    /** Days a trip may leave on. */
    val daysToLeave: List<LocalDate> get() = days.filter { leaveBy == null || it <= leaveBy }

    /** Whether to look at each day alone. A longer search has too many of them, but a closer one of each week follows it. */
    val dayByDay: Boolean get() = daysToLeave.size in 2..7

    /** The least time between two flights that are booked one by one, for a change at this [airport]. */
    fun changeMinutes(airport: String): Long = shortestChange ?: timeToChange(airportMinutes, inUk = Airports[airport]?.country == "GB")

    /** The same if the next flight may leave from another airport. The bus or train there can be late, too. */
    fun changeMinutes(from: String, to: String): Long = changeMinutes(from) + if (from == to) 0 else wayBetween(from, to).minutes + delayMinutes

    /** The slack after a [ride] that a flight follows. A train that isn't in a timetable yet may turn out to run a bit later. */
    fun slackAfter(ride: Leg): Long = delayMinutes + if (ride.expected) UNCERTAIN else 0

    /** The same search for trips that only just miss it: with less time at airports and between flights. */
    val tight: Query
        get() = copy(
            airportMinutes = minOf(airportMinutes, maxOf(LEAST_AT_AIRPORT, airportMinutes - LESS_AT_AIRPORT)),
            shortestChange = minOf(shortestChange ?: timeToChange(airportMinutes), SHORTEST_CHANGE),
        )

    /** The weekends of the search, or its weeks if it isn't only about weekends. */
    val periods: List<ClosedRange<LocalDate>>
        get() = days.groupBy { it.week }.values.map { it.first()..it.last() }

    /** The same search, only for trips that leave in one of the [periods]. */
    fun only(period: ClosedRange<LocalDate>): Query = copy(
        start = period.start, leaveBy = period.endInclusive,
        end = if (weekendOnly) period.endInclusive else minOf(end, period.endInclusive.plusDays(maxNights + 1L)),
    )

    companion object {
        /** Enough to change between two flights at the same airport with hand luggage only, as long as the first one is on time. */
        const val SHORTEST_CHANGE = 60L
        private const val FLIGHT_DELAY = 15L
        private const val UK_BORDER = 30L // everyone who changes there queues for passport control

        /** Time to get to the next flight with [airportMinutes] before it, and still be fine if the first one is a bit late. */
        fun timeToChange(airportMinutes: Long, inUk: Boolean = false): Long = airportMinutes + FLIGHT_DELAY + if (inUk) UK_BORDER else 0

        private const val UNCERTAIN = 30L
        private const val LEAST_AT_AIRPORT = 60L
        private const val LESS_AT_AIRPORT = 30L
    }
}

/** The Monday of the week, which stands for the week and its weekend. */
val LocalDate.week: LocalDate get() = minusDays(dayOfWeek.value - 1L)

/** How many nights you'd need a bed for: the number of 03:00s in the gap. */
fun nightsBetween(start: ZonedDateTime, end: ZonedDateTime): Int {
    var mark = start.with(LocalTime.of(3, 0))
    if (mark <= start) mark = mark.plusDays(1)
    var nights = 0
    while (mark < end) {
        nights++
        mark = mark.plusDays(1)
    }
    return nights
}
