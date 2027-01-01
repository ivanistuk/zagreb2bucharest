package layover

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class Step { CITIES, FLIGHTS, BUSES, LONGER, TRAINS }

/**
 * [checked] is when the sites gave the prices, from the oldest to the newest. The [tight] trips would be clearly
 * better than [trips], but leave less time than asked for. If it's [incomplete], not every site answered, so there may be better ones.
 */
data class Result(
    val trips: List<Trip>, val notes: List<String>, val checked: ClosedRange<Instant>? = null, val tight: List<Trip> = emptyList(), val incomplete: Boolean = false,
) {
    /** Only the trips that leave in this [period]. */
    fun only(period: ClosedRange<LocalDate>) = keep { it.depart.toLocalDate() in period }

    /** All other trips. */
    fun without(period: ClosedRange<LocalDate>) = keep { it.depart.toLocalDate() !in period }

    private fun keep(which: (Trip) -> Boolean) = copy(trips = trips.filter(which), tight = tight.filter(which)).let { if (it.trips.isEmpty() && it.tight.isEmpty()) it.copy(checked = null) else it }

    /** Adds the trips of another search. If both have the same one, the cheaper offer stays. */
    operator fun plus(other: Result): Result {
        fun List<Trip>.cheapest() = groupBy { it.rides }.values.map { same -> same.minBy { it.price(false) } }
        val times = listOfNotNull(checked, other.checked)
        return Result(
            (trips + other.trips).cheapest(), (notes + other.notes).distinct(),
            if (times.isEmpty()) null else times.minOf { it.start }..times.maxOf { it.endInclusive }, (tight + other.tight).cheapest(),
            incomplete || other.incomplete,
        )
    }
}

private const val HUB_AIRPORT_KM = 65.0 // how far a layover city's airport may be from its bus stop, apart from those in [Airports.far]

/** A layover city: its airport plus the bus stops, or the station, that serve it. */
data class Hub(val airport: Airport, val stops: List<Stop>, val byTrain: Boolean = false) {
    data class Stop(val city: City, val km: Double) {
        /** In the city of a faraway airport, as in Paris for Beauvais. */
        val isFar: Boolean get() = km > HUB_AIRPORT_KM
    }

    /** Those near the airport, if there are any. */
    private val usual: List<Stop> get() = stops.filter { !it.isFar }.ifEmpty { stops }

    val isFar: Boolean get() = stops.all { it.isFar }
    val city: City get() = usual.maxBy { it.city.popularity }.city
    val name: String get() = city.name
    val rideMinutes: Int get() = usual.minOf { it.city.rideMinutes }
    val priceHint: Double get() = usual.mapNotNull { it.city.priceHint }.minOrNull() ?: 25.0

    /** The city where you change if the bus or train stops at this [stop]. */
    fun cityOf(stop: Stop): City = if (stop.isFar) stop.city else city

    /** Only a night train gets there in time. */
    val overnight: Boolean get() = stops.all { it.city.overnight }
}

/** A flight, and the layover cities that a bus or train would have to connect it to, before it, after it or both. */
data class Candidate(val flight: Leg, val rideFirst: Hub? = null, val rideLast: Hub? = null) {
    val hubs: List<Hub> get() = listOfNotNull(rideFirst, rideLast)
    val byTrain: Boolean get() = hubs.any { it.byTrain }
    val isFar: Boolean get() = hubs.any { it.isFar }
    val group: String get() = "${rideFirst?.airport?.iata}>${rideLast?.airport?.iata}"
}

/**
 * Finds one-way trips: straight there, or a bus or train combined with a flight.
 *
 * Flights through every layover city are compared first. Buses and trains are
 * looked up only for the best-looking ones, at the same time. After that it tries
 * longer ways: rides at both ends, and flights with a change from other cities.
 */
class Planner(
    private val ground: GroundSource,
    private val flights: FlightSource,
    private val fares: FareFinder,
    private val trains: TrainSource? = null,
) {
    /** [onPartial] gets the trips found so far and what is still being looked for. */
    suspend fun search(q: Query, onStep: (Step) -> Unit = {}, onPartial: (Result, Step) -> Unit = { _, _ -> }): Result = withContext(PriceCheck(q.pricesSince)) {
        val prices = coroutineContext[PriceCheck]!!
        val notes = Notes()
        fun goOn(next: Step, found: List<Trip>) {
            onStep(next)
            if (found.isNotEmpty()) onPartial(Result(found, notes.list(), prices.times, incomplete = true), next)
        }
        onStep(Step.CITIES)
        val home = localAirports(q.origin)
        val away = localAirports(q.destination)
        val nearHome = async { notes.orEmpty(NO_BUSES) { ground.reachable(q.origin) } }
        val nearAway = async { notes.orEmpty(NO_BUSES) { ground.reachable(q.destination) } }
        val small = if (trains == null) emptyList() else listOf(q.origin, q.destination).filter { it.isSmall }
        val withTrains = trains != null && (q.trains || small.isNotEmpty())
        if (withTrains && !q.trains) notes += "Only local buses, trains and ferries go to ${small.joinToString(" and ") { it.name }}, so there are trains as well."
        val lastTrains = async { if (withTrains) lastTrainDay(q, notes) else null }
        // A small place may have its station a few kilometres away.
        val stations = async { if (lastTrains.await() == null) emptyMap() else stationsNear(listOf(q.origin, q.destination), notes) }
        suspend fun City.atStation() = stations.await()[id]?.place ?: this
        // Some countries' timetables end weeks before the others'.
        val lastDays = async { lastTrains.await()?.let { last -> listOf(q.origin, q.destination).associate { it.id to lastTrainDay(it.atStation(), last) } }.orEmpty() }
        val railHome = async { lastDays.await()[q.origin.id]?.let { railCities(q.origin.atStation(), nearHome.await(), q.destination.atStation(), q, it, notes) }.orEmpty() }
        val railAway = async { lastDays.await()[q.destination.id]?.let { railCities(q.destination.atStation(), nearAway.await(), null, q, it, notes) }.orEmpty() }
        suspend fun railFirst() = hubs(railHome.await().filter { it.id != q.destination.id }, home + away, byTrain = true)
        suspend fun railLast() = hubs(railAway.await(), home + away, byTrain = true)
        fun List<City>.near() = filter { it.rideMinutes <= q.maxRideHours * 60 }
        val first = hubs(nearHome.await().near(), home + away)
        val last = hubs(nearAway.await().near(), home + away)

        onStep(Step.FLIGHTS)
        val halves = async { halves(q, home, away, notes) }
        val candidates = candidates(q, home, away, first, last, notes, halves)

        onStep(Step.BUSES)
        val rides = Rides(q, lastDays, stations, notes)
        // Flights that need no bus don't take the place of others.
        val (free, connected) = candidates.filter { it.flight.leavesTime(q) }.partition { it.hubs.isEmpty() }
        val best = (shortlist(free, q) + bestOfEachDay(free, q)).distinct() + shortlists(connected, q)
        val (viaFar, viaHubs) = best.partition { it.isFar }.toList().map { some -> some.map { async { assemble(it, q, rides) } } }
        val direct = nearHome.await().near().any { it.id == q.destination.id } && q.minNights == 0
        val byBus = if (direct) q.days.map { day -> async { rides.straight(day, byTrain = false) } } else emptyList()
        val stopovers = async { stopovers(halves.await(), q, rides) }
        val firstRound = async { tidy((viaHubs + viaFar + byBus).awaitAll().flatten() + stopovers.await().filter { it.squeezes.isEmpty() }, q) }
        val allWays = async {
            val found = firstRound.await()
            goOn(Step.LONGER, found)
            // Without any buses, trains have to do.
            val from = first.ifEmpty { railFirst() }
            val to = last.ifEmpty { railLast() }
            longerWays(q, home, away, from, to, notes)
        }
        val longer = async {
            val found = firstRound.await()
            val ways = allWays.await().filter { it.flight.leavesTime(q) }
            // With plenty of trips already, only the ways most likely to beat them are worth the wait. Those through faraway airports are often much alike, so they don't count.
            val plenty = found.size - tidy(viaFar.awaitAll().flatten(), q).size >= FEW_TRIPS && candidates.any { it.flight.changes == 0 }
            if (plenty) shortlist(ways.filter { couldBeat(it, found, q) }, q.copy(details = q.details / 2)) else ways
        }
        val triedByTrain = mutableListOf<Candidate>()
        val byTrain = async {
            if (!withTrains) return@async emptyList()
            // Trains run alike on most days, and their prices are mostly guesses, so a few days are enough.
            val direct = railHome.await().any { it.id == q.destination.id } && q.minNights == 0
            val straight = if (direct) q.days.take(3).flatMap { rides.straight(it, byTrain = true) } else emptyList()
            val railFirst = railFirst()
            val railLast = railLast()
            // Best first and one after the other, as only so many are looked up.
            suspend fun trips(candidates: List<Candidate>) = railShortlist(candidates, q).also { triedByTrain += it }.flatMap { assemble(it, q, rides) }
            straight + trips(railCandidates(q, home, away, railFirst, railLast, first + last, free + connected, notes)) +
                trips(longer.await().filter { it.byTrain } + onRails(longer.await(), railFirst, railLast))
        }
        val bestLonger = shortlists(longer.await().filter { !it.byTrain }, q)
        val viaLonger = bestLonger.map { async { assemble(it, q, rides) } }
        val trips = tidy(firstRound.await() + viaLonger.awaitAll().flatten(), q)
        val priced = async { withOffers(withTickets(trips, q), q, MOST_OFFERS) }
        // Flights with too little time to change, and those that take less time at the airport.
        val justMissed = async {
            val (alone, connected) = (candidates + allWays.await())
                .filter { !it.byTrain && (!it.flight.leavesTime(q) || !possible(it, q)) && couldBeat(it, trips, q.tight) }.partition { it.hubs.isEmpty() }
            val some = shortlist(connected, q.tight.copy(details = q.details / 3))
            (best + bestLonger + alone + some).map { async { squeezed(it, q, rides) } }.awaitAll().flatten() + stopovers.await()
        }
        if (withTrains && !byTrain.isCompleted) goOn(Step.TRAINS, trips)
        val fitting = tidy(priced.await() + byTrain.await(), q)
        val tight = tight(justMissed.await() + triedByTrain.flatMap { squeezed(it, q, rides.known) } + withTightTickets(trips, q), fitting, q)
        // Where Kiwi sells the same flights together for less, there's nothing to risk.
        val all = tidy(fitting + tight.filter { it.squeezes.isEmpty() }, q)

        // One site that can't be found may be gone for good, so that alone doesn't end the search.
        if (all.isEmpty() && notes.offline) throw OfflineException()
        for ((day, places) in (all + tight).flatMap { it.expectedAt(q) }.distinct().groupBy { lastDays.await().getValue(it.id) }) {
            val where = if (day == lastTrains.await()) "" else places.joinToString(" and ", prefix = " in and around ") { it.name }
            notes += "Trains$where after ${day.format(DATE)} are only expected. Their timetables aren't out yet, so they're shown as they run in the week before."
        }
        for (city in small.filter { city -> (all + tight).any { trip -> trip.legs.any { it.takesTaxi(city) } } }) {
            notes += "Where no bus or train ${if (city == q.origin) "from" else "to"} ${city.name} is known, that part is by taxi. There may be a bus after all, so look for one before you book."
        }
        val unknown = if (all.isNotEmpty() || lastTrains.await() == null) emptyList() else small.filter { (if (it == q.origin) railHome else railAway).await().isEmpty() }
        // If a site didn't answer, that's why.
        if (!notes.failed) for (city in unknown) notes += "No bus, train or ferry ${if (city == q.origin) "from" else "to"} ${city.name} is known. Try a bigger town nearby and look for the rest yourself."
        if (all.isEmpty() && (withTrains && lastTrains.await() == null || unknown.isNotEmpty())) {
            // It's already said what is missing, and nothing else would help.
        } else if (all.isEmpty() && q.avoidNight) {
            notes += "Nothing fits without travelling at night. Try allowing it, a longer ride or a night on the way."
        } else if (all.isEmpty() && (candidates + longer.await()).isNotEmpty()) {
            notes += "There are flights, but no bus or train fits them. Try a longer ride or a night on the way."
        }
        if (prices.incomplete) {
            val none = prices.times?.let { it.endInclusive < q.pricesSince } ?: true
            notes += if (none) "The prices couldn't be checked again, so they're the ones from before. Check your internet connection."
            else "Some prices couldn't be checked again, so they're the ones from before."
        }
        Result(all, notes.list(), prices.times, tight.filter { it.squeezes.isNotEmpty() }, notes.failed || prices.incomplete)
    }

    /** Those of the [trips] that are worth taking less time for. */
    private suspend fun tight(trips: List<Trip>, fitting: List<Trip>, q: Query): List<Trip> {
        val squeezed = trips.filter { allowed(it, q) }.groupBy { it.rides }.values.map { same -> same.minBy { it.price(false) }.marked(q) }
            .filter { it.squeezes.isNotEmpty() && !it.isBold }
        val others = fitting.groupBy { it.week }
        val worth = squeezed.groupBy { it.week }.flatMap { (week, some) ->
            listOf(true, false).flatMap { club -> worthIt(some, others[week].orEmpty(), club) }.distinct()
        }
        return withOffers(worth, q, MOST_OFFERS / 2).map { it.marked(q) }
    }

    /** The trips with a flight that only work with less time than asked for. */
    private suspend fun squeezed(c: Candidate, q: Query, rides: Rides): List<Trip> {
        val usual = assemble(c, q, rides).filter { allowed(it, q) }
        val known = usual.map { it.rides }.toSet()
        val hurried = assemble(c, q.tight, rides).filter { it.rides !in known }
        return if (c.flight.leavesTime(q)) hurried else usual + hurried
    }

    private fun tidy(trips: List<Trip>, q: Query): List<Trip> = trips.filter { allowed(it, q) }
        // Two sources can sell the same flight: keep the cheaper offer.
        .groupBy { trip -> trip.legs.map { listOf(it.mode, it.from, it.to, it.depart.toInstant(), it.arrive.toInstant()) } }
        .map { (_, same) -> same.minBy { it.price(false) } }

    private suspend fun candidates(
        q: Query, home: List<Airport>, away: List<Airport>, first: List<Hub>, last: List<Hub>, notes: Notes,
        halves: Deferred<Pair<List<Leg>, List<Leg>>>? = null,
    ): List<Candidate> = coroutineScope {
        val straight = halves != null && q.minNights == 0
        val firsts = first.associateBy { it.airport.iata }
        val lasts = last.associateBy { it.airport.iata }
        val ryanair = buildList {
            if (straight) for (a in home) for (b in away) add(Triple(a, b, null to null))
            for (h in first) for (b in away) add(Triple(h.airport, b, h to null))
            for (a in home) for (h in last) add(Triple(a, h.airport, null to h))
        }.map { (a, b, hubs) ->
            async {
                notes.orEmpty(NO_RYANAIR) { fares.cheapestPerDay(a, b, q) }
                    .map { Candidate(it, hubs.first, hubs.second) }
            }
        }
        // One after the other: Kiwi refuses searches that come too quickly.
        val kiwi = buildList {
            if (halves != null && straight) {
                val offers = atOwnFares(withOneChange(home, away, q, notes), q)
                val (there, onward) = halves.await()
                val joined = pairs(there, onward, 0..0, q.tight).map { (a, b) -> booked(listOf(a, b)) }
                addAll((offers + joined).distinctBy { it.flights to it.leavesTime(q) }.map { Candidate(it) })
            }
            addAll(atOwnFares(notes.orEmpty(NO_FLIGHTS) { flights.direct(first.map { it.airport }, away, q, varyOrigins = true) }, q)
                .mapNotNull { leg -> firsts[leg.from]?.let { Candidate(leg, rideFirst = it) } })
            addAll(atOwnFares(notes.orEmpty(NO_FLIGHTS) { flights.direct(home, last.map { it.airport }, q, varyOrigins = false) }, q)
                .mapNotNull { leg -> lasts[leg.to]?.let { Candidate(leg, rideLast = it) } })
        }
        kiwi + ryanair.awaitAll().flatten()
    }

    /** Kiwi's page for a whole week may only list its cheapest days. So if it's full, each day gets a page of its own. */
    private suspend fun withOneChange(home: List<Airport>, away: List<Airport>, q: Query, notes: Notes): List<Leg> {
        val found = notes.orEmpty(NO_FLIGHTS) { flights.withOneChange(home, away, q) }
        if (found.size < Kiwi.PAGE || !q.dayByDay) return found
        val daily = q.daysToLeave.flatMap { day -> notes.orEmpty(NO_FLIGHTS) { flights.cheapest(home, away, q.copy(start = day, end = day), changes = 1) } }
        return (found + daily).distinctBy { it.flights }
    }

    /** Flights that a train could connect: those already found through a city with buses, and those from new airports. */
    private suspend fun railCandidates(
        q: Query, home: List<Airport>, away: List<Airport>, first: List<Hub>, last: List<Hub>,
        busHubs: List<Hub>, known: List<Candidate>, notes: Notes,
    ): List<Candidate> {
        val firsts = first.associateBy { it.airport.iata }
        val lasts = last.associateBy { it.airport.iata }
        val covered = busHubs.map { it.airport }
        val (farFirst, nearFirst) = first.filter { it.airport !in covered }.partition { it.overnight }
        val (farLast, nearLast) = last.filter { it.airport !in covered }.partition { it.overnight }
        // Night trains reach many big airports. Searching each of them would be too much, so one search covers them all.
        val far = atOwnFares(notes.orEmpty(NO_FLIGHTS) { flights.cheapest(farFirst.map { it.airport }, away, q) }, q)
            .mapNotNull { leg -> firsts[leg.from]?.let { Candidate(leg, rideFirst = it) } } +
            atOwnFares(notes.orEmpty(NO_FLIGHTS) { flights.cheapest(home, farLast.map { it.airport }, q) }, q)
                .mapNotNull { leg -> lasts[leg.to]?.let { Candidate(leg, rideLast = it) } }
        return onRails(known, first, last) + far + candidates(q, home, away, nearFirst, nearLast, notes)
    }

    /** The same flights, with a train instead of the bus at one end or at both. */
    private fun onRails(known: List<Candidate>, first: List<Hub>, last: List<Hub>): List<Candidate> {
        fun options(hub: Hub?, trains: List<Hub>) = listOfNotNull(hub, trains.find { it.airport == hub?.airport }).distinct().ifEmpty { listOf(null) }
        return known.flatMap { c ->
            options(c.rideFirst, first).flatMap { a -> options(c.rideLast, last).map { b -> c.copy(rideFirst = a, rideLast = b) } }
                .filter { it != c && it.byTrain }
        }
    }

    /** Flights with a change from or to another city, and direct ones with a ride at both ends. */
    private suspend fun longerWays(
        q: Query, home: List<Airport>, away: List<Airport>, first: List<Hub>, last: List<Hub>, notes: Notes,
    ): List<Candidate> = coroutineScope {
        // A city that both ends reach needs no flight in between.
        val shared = first.map { it.airport }.intersect(last.map { it.airport }.toSet())
        val firsts = first.filter { it.airport !in shared }.associateBy { it.airport.iata }
        val lasts = last.filter { it.airport !in shared }.associateBy { it.airport.iata }
        val ryanair = firsts.values.flatMap { a -> lasts.values.map { b -> async { notes.orEmpty(NO_RYANAIR) { fares.cheapestPerDay(a.airport, b.airport, q) } } } }
        // Kiwi only lists the cheapest flights. Those to and from faraway airports would fill its page, so they get one of their own.
        fun Map<String, Hub>.pages() = values.partition { hub -> hub.stops.none { it.isFar } }.toList().map { some -> some.map { it.airport }.take(MOST_HUBS) }.filter { it.isNotEmpty() }
        suspend fun cheapest(from: List<Airport>, to: List<Airport>, changes: Int) = notes.orEmpty(NO_FLIGHTS) { flights.cheapest(from, to, q, changes) }
        val found = firsts.pages().flatMap { cheapest(it, away, changes = 1) } + lasts.pages().flatMap { cheapest(home, it, changes = 1) } +
            firsts.pages().flatMap { from -> lasts.pages().flatMap { to -> cheapest(from, to, changes = 0) } }
        // Kiwi may answer with an airport that nobody asked for, and with direct flights that are known already.
        (atOwnFares(found, q) + ryanair.awaitAll().flatten())
            .filter { leg -> (leg.from in firsts || home.any { it.iata == leg.from }) && (leg.to in lasts || away.any { it.iata == leg.to }) }
            .map { Candidate(it, firsts[it.from], lasts[it.to]) }.filter { it.hubs.size == 2 || it.flight.changes > 0 }
    }

    /**
     * Direct flights from [home] to cities on the way, and on from there to [away]. One of the two is Ryanair's, as its
     * fare finder knows where it flies. If there may be a night in between, the other one can be of any airline.
     */
    private suspend fun halves(q: Query, home: List<Airport>, away: List<Airport>, notes: Notes): Pair<List<Leg>, List<Leg>> = coroutineScope {
        fun List<Airport>.has(iata: String) = any { it.iata == iata }
        suspend fun lowest(from: List<Airport>) = from.map { a -> async { a to notes.orEmpty(NO_RYANAIR) { fares.lowest(a, q).toList() } } }.awaitAll()
        /** The cities on the way that Ryanair connects to one of the [ends], cheapest first. */
        suspend fun stops(ends: List<Airport>) = lowest(ends).flatMap { it.second }.filter { (iata, _) -> !(home + away).has(iata) }
            .groupBy({ it.first }, { it.second }).mapNotNull { (iata, prices) -> Airports[iata]?.let { it to prices.min() } }.sortedBy { it.second }.take(MOST_CHANGES)
        suspend fun ryanair(from: List<Airport>, to: List<Airport>) =
            from.flatMap { a -> to.map { b -> async { notes.orEmpty(NO_RYANAIR) { fares.cheapestPerDay(a, b, q) } } } }.awaitAll().flatten()
        suspend fun others(from: List<Airport>, to: List<Airport>) = notes.orEmpty(NO_FLIGHTS) { flights.cheapestOfOthers(from, to, q) }

        val near = stops(home).toMap()
        val night = q.maxNights > 0
        val othersOnward = async { if (night) others(near.keys.toList(), away).filter { away.has(it.to) } else emptyList() }
        // Ryanair flies its routes both ways.
        val othersThere = async { if (night) others(home, stops(away).map { it.first }).filter { home.has(it.from) } else emptyList() }
        val between = lowest(near.keys.toList()).mapNotNull { (a, on) -> on.filter { away.has(it.first) }.minOfOrNull { it.second }?.let { a to it + near.getValue(a) } }
            .sortedBy { it.second }.map { it.first }.take(BEST_CHANGES)
        val onward = async { ryanair((between + othersThere.await().mapNotNull { Airports[it.to] }).distinct(), away) + othersOnward.await() }
        ryanair(home, (between + othersOnward.await().mapNotNull { Airports[it.from] }).distinct()) + othersThere.await() to onward.await()
    }

    /**
     * The same flights at Ryanair's own fares, several of them booked one by one, where that's cheaper than on Kiwi.
     * If that leaves less time to change than asked for, Kiwi's offer stays as well.
     */
    private suspend fun atOwnFares(offers: List<Leg>, q: Query): List<Leg> = coroutineScope {
        suspend fun split(offer: Leg, q: Query) = separately(offer, offer.segments.mapNotNull { ownFare(it, q) }, q)
        offers.map { offer ->
            async {
                when {
                    !offer.segments.all { it.isRyanair } -> listOf(offer)
                    offer.segments.size == 1 -> listOf(ownFare(offer.segments[0], q)?.takeIf { it.fare <= offer.fare } ?: offer)
                    splits(offer, q) -> listOf(split(offer, q))
                    splits(offer, q.tight) -> listOf(offer, split(offer, q.tight)).distinct()
                    else -> listOf(offer)
                }
            }
        }.awaitAll().flatten()
    }

    /** What Ryanair itself asks for a flight. It lists the cheapest one of each day, and any other has to be asked for. */
    private suspend fun ownFare(flight: Segment, q: Query): Leg? {
        if (!flight.isRyanair) return null
        val from = Airports[flight.from] ?: return null
        val to = Airports[flight.to] ?: return null
        return try {
            fares.cheapestPerDay(from, to, q).find { it.depart.toInstant() == flight.depart.toInstant() } ?: fares.flightAt(from, to, flight.depart, q)
        } catch (_: SourceException) {
            null
        }?.copy(number = flight.number, segments = listOf(flight))
    }

    /** Two flights with a night or more in the city between them: the best through each city in each week and the best of each day, also with less time at an airport. */
    private suspend fun stopovers(halves: Pair<List<Leg>, List<Leg>>, q: Query, rides: Rides): List<Trip> = coroutineScope {
        val byCity = pairs(halves.first, halves.second, maxOf(1, q.minNights)..q.maxNights, q).groupBy { (a, _) -> a.to }.map { (iata, flights) ->
            async {
                val airport = Airports[iata] ?: return@async emptyList()
                // FlixBus may name a stop next to the airport, but for a night it's the town that counts.
                val km = maxOf(kmToCity(airport), LEAST_KM)
                flights.mapNotNull { (a, b) ->
                    val home = Airports[a.from] ?: return@mapNotNull null
                    val away = Airports[b.to] ?: return@mapNotNull null
                    // The time that's asked for at both airports, or else at one of them.
                    listOf(q to q, q.tight to q, q to q.tight, q.tight to q.tight).firstNotNullOfOrNull { (first, then) ->
                        val arrive = afterFlight(airport.city, a, km, q)
                        val leave = beforeFlight(airport.city, b, km, then)
                        val stay = Stay(airport.city, nightsBetween(a.arrive, b.depart), Duration.between(arrive.arrive, leave.depart), airport.cityCountry)
                        Trip(listOf(toAirport(q.origin, home, a, first), a, arrive, leave, b, fromAirport(q.destination, away, b, q)), q.adults, listOf(stay))
                            .takeIf { arrive.arrive <= leave.depart && allowed(it, q) }?.marked(q)
                    }
                }
            }
        }.awaitAll()
        fun List<Trip>.best(period: (Trip) -> LocalDate) = groupBy { Triple(it.nights, period(it), it.squeezes.isEmpty()) }.values.flatMap { unbeaten(it, wizzClub = false) }
        (byCity.flatMap { trips -> trips.best { it.week } } + byCity.flatten().best { it.depart.toLocalDate() }).distinct().mapNotNull { rides.ways.settle(it, q) }
    }

    private suspend fun kmToCity(airport: Airport): Double = try {
        ground.findCities(airport.city).map { distanceKm(it.lat, it.lon, airport.lat, airport.lon) }.firstOrNull { it <= FAR_KM }
    } catch (_: SourceException) {
        null
    } ?: CITY_KM

    /** Splits bookings with a change that Ryanair alone can't price, if that could make them one of the best trips. */
    private suspend fun withTickets(trips: List<Trip>, q: Query): List<Trip> {
        val tickets = tickets(trips, q, MOST_OFFERS, daily = true) { splits(it, q) }
        return trips.map { trip -> trip.copy(legs = trip.legs.map { tickets[it] ?: it }) }
    }

    /** The same for bookings that leave less time to change than asked for. */
    private suspend fun withTightTickets(trips: List<Trip>, q: Query): List<Trip> {
        // Ryanair's own have been split already.
        val tickets = tickets(trips, q.tight, MOST_OFFERS / 2) { offer -> !splits(offer, q) && splits(offer, q.tight) && !offer.segments.all { it.isRyanair } }
        return trips.filter { trip -> trip.legs.any { it in tickets } }.map { trip -> trip.copy(legs = trip.legs.map { tickets[it] ?: it }) }
    }

    /** What the best of the bookings that are worth [splitting] cost one by one, for [most] of them and maybe for some of each day. */
    private suspend fun tickets(trips: List<Trip>, q: Query, most: Int, daily: Boolean = false, splitting: (Leg) -> Boolean): Map<Leg, Leg> {
        fun Trip.offer() = legs.find(splitting)
        // Without Kiwi's fees, and with the club discount that only counts on Wizz Air's site.
        fun Trip.atBest() = price(false) - MOST_FEE * q.adults -
            if (offer()!!.segments.any { it.carrier.startsWith("Wizz Air") }) offer()!!.fare * (1 - 1 / KIWI_FEE) + WizzClub.DISCOUNT * minOf(q.adults, WizzClub.PEOPLE) else 0.0
        /** Those that could be among the best of these trips. */
        fun List<Trip>.chances() = filter { it.offer() != null }.filter { t ->
            none { it !== t && it.nights == t.nights && it.price(true) <= t.atBest() && it.travelTime <= t.travelTime }
        }.sortedBy { it.atBest() + q.valuePerHour * it.travelTime.toMinutes() / 60.0 }
        val best = trips.chances().mapNotNull { it.offer() }.distinct().take(most)
        // The best days would take all the places, so the best and the cheapest one of each day that needs no bus or train come on top.
        val ofEachDay = if (!daily || !q.dayByDay) emptyList() else trips.filter { t -> t.legs.none { it.isRide } }.groupBy { it.depart.toLocalDate() }.values
            .flatMap { day -> day.chances().let { listOfNotNull(it.firstOrNull(), it.minByOrNull { t -> t.atBest() }) } }.mapNotNull { it.offer() }
        return (best + ofEachDay).distinct().associateWith { offer ->
            val singles = offer.segments.flatMap { s ->
                val from = Airports[s.from] ?: return@flatMap emptyList()
                val to = Airports[s.to] ?: return@flatMap emptyList()
                val day = s.depart.toLocalDate()
                try {
                    ownFare(s, q)?.let(::listOf) ?: flights.cheapest(listOf(from), listOf(to), q.copy(start = day, end = day))
                } catch (_: SourceException) {
                    emptyList()
                }
            }
            separately(offer, singles, q)
        }.filterValues { it.tickets.isNotEmpty() }
    }

    /** Adds what Kiwi asks for the flights of the best trips, for [most] of them, where its own searches didn't list them. */
    private suspend fun withOffers(trips: List<Trip>, q: Query, most: Int): List<Trip> {
        val offers = trips.groupBy { it.nights }.values.flatMap { unbeaten(it, wizzClub = false) }.flatMap { it.legs }
            .filter { it.tickets.isNotEmpty() && it.together == null }.distinct().sortedBy { it.ownFare }.take(most)
            .associateWith { leg -> try { flights.together(leg, q) } catch (_: SourceException) { null } }
        return trips.map { trip -> trip.copy(legs = trip.legs.map { leg -> offers[leg]?.let(leg::with) ?: leg }) }
    }

    private suspend fun assemble(c: Candidate, q: Query, rides: Rides): List<Trip> {
        val flight = c.flight
        val a = Airports[flight.from] ?: return emptyList()
        val b = Airports[flight.to] ?: return emptyList()
        val both = c.hubs.size == 2
        // Any start goes with any end, so with rides at both, only the best of each are worth joining.
        fun List<Trip>.best() = if (!both) this
        else filter { allowed(it, q, part = true) }.groupBy { it.nights }.values.flatMap { unbeaten(it, wizzClub = false) }

        val starts = (c.rideFirst?.let { starts(flight, a, it, both, q, rides) }
            ?: listOf(Trip(listOf(toAirport(q.origin, a, flight, q), flight), q.adults))).best()
        if (starts.isEmpty()) return emptyList()
        val ends = (c.rideLast?.let { ends(flight, b, it, both, q, rides) }
            ?: listOf(Trip(listOf(flight, fromAirport(q.destination, b, flight, q)), q.adults))).best()
        return starts.flatMap { s -> ends.map { e -> Trip(s.legs + e.legs.drop(1), q.adults, s.stays + e.stays) } }.mapNotNull { rides.ways.settle(it, q) }
    }

    /** A ride to the [hub], then the flight. */
    private suspend fun starts(flight: Leg, airport: Airport, hub: Hub, both: Boolean, q: Query, rides: Rides): List<Trip> = hub.stops.flatMap { stop ->
        val town = town(stop, airport, hub, q)
        val city = hub.cityOf(stop)
        gaps(q, both).map { flight.depart.toLocalDate().minusDays(it) }.filter { it in q.start..q.end && couldLeave(it, stop, hub, flight, both, q) }
            .flatMap { day -> rides.trips(q.origin, stop.city, day, hub.byTrain, both) { ride ->
                val move = transfer(stop.city.name, airport.iata, ride.arrive, stop.km, q)
                val ready = move.arrive.plusMinutes(q.slackAfter(ride) + q.airportMinutes)
                val nights = nightsBetween(ride.arrive, flight.depart)
                // From a stop at the airport, it's into the city and back.
                if (nights > 0 && town != null) {
                    val into = transfer(airport.iata, town.name, ride.arrive, town.km, q)
                    val back = beforeFlight(town.name, flight, town.km, q)
                    if (into.arrive <= back.depart) return@trips Trip(listOf(ride, into, back, flight), q.adults, listOf(Stay(town.name, nights, Duration.between(into.arrive, back.depart), hub.city.country)))
                }
                // When staying the night, head for the airport on the day of the flight.
                val leave = if (nights == 0) move else beforeFlight(stop.city.name, flight, stop.km, q)
                if (ready > flight.depart) null
                else Trip(listOf(ride, leave, flight), q.adults, listOf(Stay(city.name, nights, Duration.between(ride.arrive, leave.depart), city.country)))
            } }
    }

    /** The flight, then a ride from the [hub]. */
    private suspend fun ends(flight: Leg, airport: Airport, hub: Hub, both: Boolean, q: Query, rides: Rides): List<Trip> = hub.stops.flatMap { stop ->
        val town = town(stop, airport, hub, q)
        val city = hub.cityOf(stop)
        gaps(q, both).map { flight.arrive.toLocalDate().plusDays(it) }.filter { it in q.start..q.end && couldFollow(it, stop, hub, flight, both, q) }
            .flatMap { day -> rides.trips(stop.city, q.destination, day, hub.byTrain, both) { ride ->
                val move = afterFlight(stop.city.name, flight, stop.km, q)
                val nights = nightsBetween(flight.arrive, ride.depart)
                if (nights > 0 && town != null) {
                    val into = afterFlight(town.name, flight, town.km, q)
                    val back = transfer(town.name, airport.iata, ride.depart.minusMinutes(BEFORE_RIDE + into.duration.toMinutes()), town.km, q)
                    if (into.arrive <= back.depart) return@trips Trip(listOf(flight, into, back, ride), q.adults, listOf(Stay(town.name, nights, Duration.between(into.arrive, back.depart), hub.city.country)))
                }
                if (move.arrive.plusMinutes(q.delayMinutes) > ride.depart) null
                else Trip(listOf(flight, move, ride), q.adults, listOf(Stay(city.name, nights, Duration.between(move.arrive, ride.depart), city.country)))
            } }
    }

    private class Town(val name: String, val km: Double)

    /** Where to spend a night if this [stop] of the [hub] is at the airport itself: the city, and how far that is. Null for a stop in the city. */
    private suspend fun town(stop: Hub.Stop, airport: Airport, hub: Hub, q: Query): Town? {
        if (stop.km >= LEAST_KM || q.maxNights == 0) return null
        val km = hub.stops.first { it.city == hub.city }.km
        return if (km >= LEAST_KM) Town(hub.name, km) else Town(airport.city, maxOf(kmToCity(airport), LEAST_KM))
    }

    /** The last day with a train timetable, or null if none shows how trains run on these dates. */
    private suspend fun lastTrainDay(q: Query, notes: Notes): LocalDate? {
        val last = notes.orEmpty(NO_TRAINS) { listOf(trains!!.lastDay(q)) }.firstOrNull() ?: return null
        val known = generateSequence(q.start) { it.plusDays(1) }.takeWhile { it <= q.end }.takeWhile { it.trainsLike(last) != null }.lastOrNull()
        if (known != q.end) {
            val missing = known?.let { "after ${it.format(DATE)}" } ?: "on these dates"
            // The first week of the new timetable is enough to go by.
            val week = (known?.plusDays(1) ?: q.start).timetable.plusDays(6)
            val soon = if (q.now == Instant.MIN) "" else " Search again from about ${q.now.atZone(q.origin.zone).toLocalDate().plusDays(ChronoUnit.DAYS.between(last, week)).format(DATE)}."
            notes += "Trains $missing are missing: Transitous doesn't have the new yearly timetable yet.$soon"
        }
        return last.takeIf { known != null }
    }

    private suspend fun lastTrainDay(city: City, last: LocalDate): LocalDate = try {
        trains!!.lastDay(city, last)
    } catch (_: SourceException) {
        last
    }

    private fun Leg.takesTaxi(place: City) =
        byTaxi && place.name in listOf(from, to) || segments.any { it.vehicle == Mode.TRANSFER && place.name in listOf(it.fromCity, it.toCity) }

    /** Where the trains of this trip are only expected: around the start, the destination or both. */
    private fun Trip.expectedAt(q: Query): List<City> = legs.withIndex().filter { it.value.expected }.flatMap { (i, _) ->
        fun flies(some: List<Leg>) = some.any { it.mode == Mode.FLIGHT }
        listOfNotNull(q.origin.takeIf { !flies(legs.take(i)) }, q.destination.takeIf { !flies(legs.drop(i)) })
    }

    /** The stations of those [cities] that have none of their own, by the ID of the city. */
    private suspend fun stationsNear(cities: List<City>, notes: Notes): Map<String, Station> =
        cities.flatMap { city -> notes.orEmpty(NO_TRAINS) { listOfNotNull(trains!!.stationNear(city)?.let { city.id to it }) } }.toMap()

    /** The big cities near airports that a train connects to [city], and the [goal] if it's one of them. Without a goal, it's trains to the city. */
    private suspend fun railCities(city: City, known: List<City>, goal: City?, q: Query, lastDay: LocalDate, notes: Notes): List<City> {
        // Trains also run where FlixBus doesn't go, as from Basel to Interlaken.
        val cities = Airports.all.values.mapNotNull { a ->
            known.filter { distanceKm(it.lat, it.lon, a.lat, a.lon) <= HUB_AIRPORT_KM }.maxByOrNull { it.popularity }
                ?: Airports.cities[a.iata]?.takeIf { distanceKm(it.lat, it.lon, city.lat, city.lon) > SAME_CITY_KM }
        }
        // A bus to a small place may stop at an airport and not in its city.
        val airports = if (city.isSmall) Airports.near(city.lat, city.lon, MOST_KM).map { (airport, _) -> airport.asStop() } else emptyList()
        return notes.orEmpty(NO_TRAINS) { trains!!.reachable(city, (cities + airports + listOfNotNull(goal)).distinctBy { it.id }, arriving = goal == null, q, lastDay) }
    }

    /** Buses and trains that suit the longest ride. */
    private inner class Rides(
        private val q: Query, private val lastDays: Deferred<Map<String, LocalDate>>, private val stations: Deferred<Map<String, Station>>, private val notes: Notes, private val all: Rides? = null,
    ) {
        private val byBus: MutableMap<List<Any>, List<Leg>> = all?.byBus ?: ConcurrentHashMap()
        private val byTrain: MutableMap<List<Any>, List<Leg>> = all?.byTrain ?: mutableMapOf()

        /** The timetables that were asked for. Several days may have to share one. */
        private val searched = mutableSetOf<List<Any>>()

        /** The same without looking up any more trains. */
        val known: Rides get() = Rides(q, lastDays, stations, notes, this)

        val ways: Ways = all?.ways ?: Ways(lastDays, notes)

        private val timetables = mutableMapOf<List<Any>, Pair<LocalDate, List<Leg>>>()

        /** The trips, or [part]s of one, that [make] builds from the rides of a day. */
        suspend fun trips(from: City, to: City, day: LocalDate, byTrain: Boolean, part: Boolean, make: (Leg) -> Trip?): List<Trip> {
            val whole = if (byTrain) withStations(from, to, make) else make
            return if (byTrain && !promising(from, to, day, part, whole)) emptyList() else get(from, to, day, byTrain).mapNotNull(whole)
        }

        /** Adds the ways to and from stations outside of the start and the destination to what [make] builds. */
        private suspend fun withStations(from: City, to: City, make: (Leg) -> Trip?): (Leg) -> Trip? {
            val first = stations.await()[q.origin.id]?.takeIf { from.id == q.origin.id }
            val last = stations.await()[q.destination.id]?.takeIf { to.id == q.destination.id }
            if (first == null && last == null) return make
            return { ride ->
                make(ride)?.let { trip ->
                    val before = first?.let { transfer(q.origin.name, ride.from, ride.depart.minusMinutes(BEFORE_RIDE + transferEstimate(it.km).minutes), it.km, q) }
                    val after = last?.let { transfer(ride.to, q.destination.name, ride.arrive, it.km, q) }
                    trip.copy(legs = listOfNotNull(before) + trip.legs + listOfNotNull(after))
                }
            }
        }

        /** Trains run alike on most days, so one workday and one weekend day show which others are worth a search. */
        private fun promising(from: City, to: City, day: LocalDate, part: Boolean, make: (Leg) -> Trip?): Boolean {
            val (known, rides) = timetables[timetable(from, to, day)] ?: return true
            val later = ChronoUnit.DAYS.between(known, day)
            return rides.filter(::fits).any { ride ->
                make(ride.copy(depart = ride.depart.plusDays(later), arrive = ride.arrive.plusDays(later), timesFrom = null))?.let { allowed(it, q, part) } == true
            }
        }

        private fun timetable(from: City, to: City, day: LocalDate) = listOf(from.id, to.id, day.dayOfWeek.value > 5)

        private fun fits(ride: Leg) = ride.awake.toMinutes() <= q.maxRideHours * 60

        private suspend fun get(from: City, to: City, day: LocalDate, byTrain: Boolean): List<Leg> =
            (if (byTrain) trains(from, to, day) else buses(from, to, day)).filter(::fits)

        private suspend fun buses(from: City, to: City, day: LocalDate): List<Leg> {
            val key = listOf(from.id, to.id, day)
            return byBus[key] ?: notes.orEmpty("Some buses are missing") { ground.rides(from, to, day, q.adults) }.also { byBus[key] = it }
        }

        suspend fun straight(day: LocalDate, byTrain: Boolean): List<Trip> {
            val alone = { ride: Leg -> Trip(listOf(ride), q.adults) }
            return get(q.origin, q.destination, day, byTrain).mapNotNull(if (byTrain) withStations(q.origin, q.destination, alone) else alone)
        }

        /** Transitous answers slowly after a few searches, so there's a limit to how many are worth the wait. */
        private suspend fun trains(from: City, to: City, day: LocalDate): List<Leg> {
            val key = listOf(from.id, to.id, day)
            byTrain[key]?.let { return it }
            if (all != null) return emptyList()
            val like = lastDays.await().let { listOfNotNull(it[from.id], it[to.id]).minOrNull() }?.let { day.trainsLike(it) } ?: return emptyList()
            val search = listOf(from.id, to.id, like)
            if (search !in searched && searched.size >= MOST_TRAIN_SEARCHES) return emptyList()
            searched += search
            val near = stations.await()
            return notes.orEmpty("Some trains are missing") { trains!!.rides(near[from.id]?.place ?: from, near[to.id]?.place ?: to, day, q.adults, like) }.also {
                byTrain[key] = it
                timetables.putIfAbsent(timetable(from, to, day), day to it)
            }
        }
    }

    /**
     * Gets from a small place to the airports next to it and back. In a city, a bus or train is never far away, so a guess is enough there.
     * Here only a real one counts, or else a taxi.
     */
    private inner class Ways(private val lastDays: Deferred<Map<String, LocalDate>>, private val notes: Notes) {
        /** One question after the other, and only once. */
        private val lock = Mutex()
        private val found = mutableMapOf<List<Any>, List<Leg>>()
        private val days = mutableMapOf<List<Any>, LocalDate>()
        private val roads = mutableMapOf<List<String>, Boolean>()

        /** The [trip] with real ways at its ends. Null if neither a ride nor a road goes there. */
        suspend fun settle(trip: Trip, q: Query): Trip? = start(trip, q)?.let { end(it, q) }

        private suspend fun start(trip: Trip, q: Query): Trip? {
            val way = trip.legs.first()
            val airport = Airports[way.to].takeIf { trains != null && q.origin.isSmall && way.mode == Mode.TRANSFER } ?: return trip
            val flight = trip.legs[1]
            val stop = airport.asStop()
            val starts = rides(q.origin, stop, way.arrive.toLocalDate(), q).mapNotNull { ride ->
                val move = transfer(stop.name, airport.iata, ride.arrive, 0.0, q)
                val early = Duration.between(move.arrive.plusMinutes(q.slackAfter(ride) + q.airportMinutes), flight.depart)
                if (early.isNegative || early > LONGEST_WAIT || nightsBetween(move.arrive, flight.depart) > 0) null
                else Trip(listOf(ride, move) + trip.legs.drop(1), trip.adults, listOf(Stay(stop.name, 0, Duration.between(ride.arrive, move.depart), stop.country)) + trip.stays)
            }
            return (starts + listOfNotNull(taxi(way, q.origin, airport, q)?.let { trip.copy(legs = listOf(it) + trip.legs.drop(1)) })).best(q)
        }

        private suspend fun end(trip: Trip, q: Query): Trip? {
            val way = trip.legs.last()
            val airport = Airports[way.from].takeIf { trains != null && q.destination.isSmall && way.mode == Mode.TRANSFER } ?: return trip
            val stop = airport.asStop()
            val move = transfer(airport.iata, stop.name, way.depart, 0.0, q)
            val ready = move.arrive.plusMinutes(q.delayMinutes)
            val ends = rides(stop, q.destination, ready.toLocalDate(), q).mapNotNull { ride ->
                if (ride.depart < ready || Duration.between(ready, ride.depart) > LONGEST_WAIT || nightsBetween(move.arrive, ride.depart) > 0) null
                else Trip(trip.legs.dropLast(1) + move + ride, trip.adults, trip.stays + Stay(stop.name, 0, Duration.between(move.arrive, ride.depart), stop.country))
            }
            return (ends + listOfNotNull(taxi(way, q.destination, airport, q)?.let { trip.copy(legs = trip.legs.dropLast(1) + it) })).best(q)
        }

        /** A taxi all the way is quick but dear, so it depends on the time it saves. */
        private fun List<Trip>.best(q: Query) = filter { allowed(it, q, part = true) }.minByOrNull { it.price(false) + q.valuePerHour * it.travelTime.toMinutes() / 60.0 }

        private suspend fun taxi(way: Leg, place: City, airport: Airport, q: Query): Leg? {
            val road = lock.withLock {
                roads.getOrPut(listOf(place.id, airport.iata)) { try { trains!!.hasRoad(airport.asStop(), place) } catch (_: SourceException) { false } }
            }
            return if (road) way.copy(fare = taxiFare(distanceKm(place.lat, place.lon, airport.lat, airport.lon), q), carrier = TAXI) else null
        }

        /** The rides of a [day]. As buses run alike every week, one week of them is enough. */
        private suspend fun rides(from: City, to: City, day: LocalDate, q: Query): List<Leg> {
            val last = lastDays.await().let { listOfNotNull(it[from.id], it[to.id]).minOrNull() } ?: return emptyList()
            val like = day.trainsLike(last) ?: return emptyList()
            val (known, rides) = lock.withLock {
                val key = listOf(from.id, to.id, if (like == day) day.dayOfWeek else day)
                val asked = days.getOrPut(key) { day }
                asked to found.getOrPut(key) { notes.orEmpty("Some trains are missing") { trains!!.rides(from, to, asked, q.adults, like) } }
            }
            return rides.filter { it.awake.toMinutes() <= q.maxRideHours * 60 }.map { it.later(ChronoUnit.DAYS.between(known, day)) }
        }
    }

    private class Notes {
        private val texts = ConcurrentHashMap.newKeySet<String>()

        @Volatile
        var offline = false
            private set

        /** Whether a site didn't answer. */
        @Volatile
        var failed = false
            private set

        operator fun plusAssign(text: String) {
            texts += text
        }

        fun list(): List<String> = texts.sorted()

        /** Carries on without a source that fails, but says so. */
        suspend fun <T> orEmpty(problem: String, ask: suspend () -> List<T>): List<T> = try {
            ask()
        } catch (e: SourceException) {
            failed = true
            if (e is OfflineException) offline = true
            this += "$problem: ${e.message}."
            emptyList()
        }
    }

    companion object {
        private const val HOME_AIRPORT_KM = 45.0 // airports this close belong to the city itself
        private const val MOST_TRAIN_SEARCHES = 20
        private const val FEW_TRIPS = 10 // with fewer, any longer way is welcome
        private const val MOST_HUBS = 25 // as many airports as fit in one search
        private const val MOST_CHANGES = 40 // cities to look for flights onward from
        private const val BEST_CHANGES = 15 // those with the lowest fares, to look at day by day
        private const val MOST_OFFERS = 4 // bookings to look into, one search or two for each
        private const val MOST_FEE = 25.0 // per person, for several flights in one booking on Kiwi
        private const val CITY_KM = 20.0 // roughly how far a city is from its airport, if it isn't known
        private const val LEAST_KM = 3.0
        private const val SAME_CITY_KM = 10.0
        private const val MOST_KM = 110.0 // from the farthest of the [Airports.far] to its city
        private const val FAR_KM = 100.0 // farther than that, it's another city with the same name
        private const val NO_FLIGHTS = "Some flights are missing"
        private const val NO_RYANAIR = "Ryanair's own fares are incomplete"
        private const val NO_BUSES = "Buses are missing"
        private const val NO_TRAINS = "Trains are missing"
        private val DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)
        private const val EXIT_MINUTES = 30L // from landing to leaving the airport
        private const val BEFORE_RIDE = 15L // at the stop before a bus leaves
        private val FIRST_BUS: LocalTime = LocalTime.of(4, 30) // from midnight until then, most airports have no bus or train
        private const val LISTED_UNTIL = 3 // FlixBus lists a day's buses until at least this hour of the next morning
        private const val MINUTES_PER_DAY = 24 * 60L
        private val LONGEST_WAIT = Duration.ofHours(3) // at an airport, for a bus that hardly ever runs

        private fun localAirports(city: City) = Airports.near(city.lat, city.lon, HOME_AIRPORT_KM).map { it.first }

        internal fun hubs(cities: List<City>, exclude: List<Airport>, byTrain: Boolean = false): List<Hub> =
            cities.flatMap { city ->
                Airports.near(city.lat, city.lon, MOST_KM)
                    .filter { (airport, km) -> km <= HUB_AIRPORT_KM || Airports.far[airport.iata]?.contains(city) == true }
                    .map { (airport, km) -> airport to Hub.Stop(city, km) }
            }
                // The stop at an airport is no use for the next one.
                .filter { (airport, stop) -> airport !in exclude && (!stop.city.isAirport || stop.km < LEAST_KM) }
                .groupBy({ it.first }, { it.second })
                .map { (airport, stops) ->
                    // For trains, the quickest station. For buses, the stop nearest the airport and the biggest city around it. And the faraway city that it serves.
                    val (far, near) = stops.partition { it.isFar }
                    if (byTrain) Hub(airport, listOf(near, far).mapNotNull { some -> some.minByOrNull { it.city.rideMinutes + transferEstimate(it.km, airport.iata).minutes } }, byTrain = true)
                    else Hub(airport, listOfNotNull(near.minByOrNull { it.km }, near.maxByOrNull { it.city.popularity }, far.maxByOrNull { it.city.popularity }).distinct())
                }
                .sortedWith(compareBy({ it.isFar }, { !it.airport.large }, { it.rideMinutes }))

        /** How many days before or after the flight a ride may be. One extra day catches night buses and sleepers. With rides at both ends, one alone needn't have all the nights. */
        private fun gaps(q: Query, both: Boolean) = (if (both) 0L else q.minNights.toLong())..q.maxNights + 1L

        /** About what a trip with this flight costs, and how many minutes it takes without the time at airports. */
        private fun roughly(c: Candidate, q: Query): Pair<Double, Long> {
            val transfers = airportTransfers(c, q).toList()
            return c.flight.ownFare + extras(c.flight, q) + c.hubs.sumOf { it.priceHint } * q.adults + transfers.sumOf { it.fare } to
                c.flight.duration.toMinutes() + c.hubs.sumOf { it.rideMinutes } + transfers.sumOf { it.duration.toMinutes() }
        }

        /**
         * The flights of each day that no other one of that day beats on both price and time, as the [shortlist] may only have those
         * of the cheapest days. Flights that may cost less one by one count without Kiwi's fee, as their own prices come later.
         */
        internal fun bestOfEachDay(candidates: List<Candidate>, q: Query): List<Candidate> =
            candidates.filter { possible(it, q) }.groupBy { it.flight.depart.toLocalDate() }.values.flatMap { day ->
                val best = mutableListOf<Pair<Double, Long>>()
                day.map { it to roughly(it, q) }.sortedWith(compareBy({ it.second.first }, { it.second.second })).filter { (c, rough) ->
                    val hoped = rough.first - if (splits(c.flight, q)) MOST_FEE * q.adults else 0.0
                    best.none { (price, minutes) -> price <= hoped && minutes <= rough.second }.also { if (it) best += rough }
                }.map { it.first }
            }

        /** The [shortlist], and another one for flights through faraway airports, so that they don't take the places of others. */
        internal fun shortlists(candidates: List<Candidate>, q: Query): List<Candidate> {
            val (far, near) = candidates.partition { it.isFar }
            return shortlist(near, q) + shortlist(far, q)
        }

        /** The [shortlist] for trains, best first. Far more flights have a ride at both ends, and few of those work out, so the others get places of their own. */
        internal fun railShortlist(candidates: List<Candidate>, q: Query): List<Candidate> =
            candidates.partition { it.hubs.size < 2 }.toList().flatMap { shortlist(it, q) }.sortedWith(bestFirst(q))

        /** By rough price and time. */
        private fun bestFirst(q: Query) = compareBy<Candidate>(
            { c -> roughly(c, q).let { (price, minutes) -> price + q.valuePerHour * minutes / 60.0 } }, { it.flight.depart })

        /** The best flights by rough price and time, at most a third of them through any one layover city. */
        internal fun shortlist(candidates: List<Candidate>, q: Query): List<Candidate> {
            val perGroup = mutableMapOf<String, Int>()
            // Two sources can offer the same flight: the cheaper one is enough.
            val different = candidates.sortedBy { it.flight.ownFare }
                .distinctBy { c -> c.flight.let { listOf(c.group, it.from, it.to, it.depart.toInstant(), it.arrive.toInstant()) } }
            return different.filter { possible(it, q) }.sortedWith(bestFirst(q)).filter {
                val taken = perGroup.getOrDefault(it.group, 0)
                (taken < maxOf(2, q.details / 3)).also { ok -> if (ok) perGroup[it.group] = taken + 1 }
            }.take(q.details)
        }

        /**
         * Whether any trip with this flight could be allowed: the quickest ride at the best moment must fit the dates,
         * and the flight, with getting to and from its airports, must leave the night free if asked for.
         */
        private fun possible(c: Candidate, q: Query): Boolean {
            val (leave, out) = airportTransfers(c, q)
            if (q.avoidNight && listOf(leave, c.flight, out).any { it.atNight }) return false
            // Times to a station include the wait for a train, so they don't tell how quick a ride can be.
            fun ride(hub: Hub) = q.delayMinutes + if (hub.byTrain) 0 else hub.stops.minOf { it.city.rideMinutes }
            return inDates(
                c.rideFirst?.let { leave.depart.minusMinutes(ride(it)) } ?: leave.depart,
                c.rideLast?.let { out.arrive.plusMinutes(ride(it)) } ?: out.arrive, q,
            )
        }

        /** Whether a trip with this flight, at its very best, could be cheaper or quicker than all [found] ones in that week with as many nights. */
        internal fun couldBeat(c: Candidate, found: List<Trip>, q: Query): Boolean {
            val transfers = airportTransfers(c, q).toList()
            val buses = c.hubs.filter { !it.byTrain }
            // Some buses cost half of what FlixBus names as the lowest price to a city, and a few are a fifth quicker.
            val price = c.flight.price(q.adults, wizzClub = true) + extras(c.flight, q) + transfers.filter { !it.byTaxi }.sumOf { it.fare } +
                buses.sumOf { hub -> hub.stops.minOf { it.city.priceHint ?: 0.0 } } * q.adults * 0.5
            val minutes = q.airportMinutes + c.flight.duration.toMinutes() + EXIT_MINUTES +
                transfers.sumOf { it.duration.toMinutes() } + buses.sumOf { it.rideMinutes } * 0.8
            val week = c.flight.depart.toLocalDate().week
            return (q.minNights..q.maxNights).any { nights ->
                found.none { it.nights == nights && it.week == week && it.price(false) <= price && it.travelTime.toMinutes() <= minutes }
            }
        }

        /** What any trip with this [flight] costs for travel permits and for getting to another airport, as in [Trip.ukPermits] and [Trip.airportRides]. */
        private fun extras(flight: Leg, q: Query): Double =
            flight.airportRides * q.adults + if (listOf(q.origin, q.destination).none { it.country == "GB" } && (flight.depart.inUk || flight.ukEntry != null)) UK_PERMIT * q.adults else 0.0

        /** Getting to the flight's first airport just in time, and away from its last one, with the nearest stop of a layover city. */
        private fun airportTransfers(c: Candidate, q: Query): Pair<Leg, Leg> {
            fun km(hub: Hub?, city: City, iata: String) = hub?.stops?.minOf { it.km }
                ?: Airports[iata]?.let { distanceKm(city.lat, city.lon, it.lat, it.lon) } ?: 0.0
            return beforeFlight("", c.flight, km(c.rideFirst, q.origin, c.flight.from), q) to
                afterFlight("", c.flight, km(c.rideLast, q.destination, c.flight.to), q)
        }

        /** When the rides listed for [day] leave: a day's list of buses goes on into the next morning, so the earliest ones needn't be looked up twice. */
        private fun departures(day: LocalDate, from: City, hub: Hub, q: Query): Pair<ZonedDateTime, ZonedDateTime> =
            day.atTime(if (hub.byTrain || day == q.start) 0 else LISTED_UNTIL, 0).atZone(from.zone) to
                day.plusDays(1).atTime(if (hub.byTrain) 0 else LISTED_UNTIL, 0).atZone(from.zone)

        private fun quickest(stop: Hub.Stop, hub: Hub) = if (hub.byTrain) 0 else stop.city.rideMinutes.toLong()

        /** Whether any ride listed for [day] could reach the flight and suit the nights and dates, so that it's worth a search. */
        private fun couldLeave(day: LocalDate, stop: Hub.Stop, hub: Hub, flight: Leg, both: Boolean, q: Query): Boolean {
            val (first, last) = departures(day, q.origin, hub, q)
            val zone = flight.depart.zone
            val arrive = first.plusMinutes(quickest(stop, hub)).withZoneSameInstant(zone)
            val slowest = last.plusMinutes(if (hub.byTrain) MINUTES_PER_DAY else (q.maxRideHours * 60).toLong()).withZoneSameInstant(zone)
            return arrive.plusMinutes(q.delayMinutes + transferEstimate(stop.km, hub.airport.iata).minutes + q.airportMinutes) <= flight.depart &&
                (both || nightsBetween(arrive, flight.depart) >= q.minNights) && nightsBetween(slowest, flight.depart) <= q.maxNights &&
                inDates(day.atTime(23, 59).atZone(q.origin.zone), flight.arrive, q)
        }

        /** The same for a ride after the flight. */
        private fun couldFollow(day: LocalDate, stop: Hub.Stop, hub: Hub, flight: Leg, both: Boolean, q: Query): Boolean {
            val (first, last) = departures(day, stop.city, hub, q)
            return flight.arrive.plusMinutes(EXIT_MINUTES + q.delayMinutes + transferEstimate(stop.km, hub.airport.iata).minutes) <= last &&
                (both || nightsBetween(flight.arrive, last) >= q.minNights) && nightsBetween(flight.arrive, first) <= q.maxNights &&
                inDates(flight.depart, first.plusMinutes(quickest(stop, hub)).withZoneSameInstant(q.destination.zone), q)
        }

        private val Trip.week: LocalDate get() = depart.toLocalDate().week

        /** Whether there's little time for a flight after a train that isn't in a timetable yet, which is too much of a risk. */
        private val Trip.isBold: Boolean
            get() = legs.withIndex().any { (i, leg) -> i >= 2 && leg.mode == Mode.FLIGHT && legs[i - 2].expected && squeezes.any { !it.change && it.airport == leg.from } }

        private fun Trip.marked(q: Query): Trip = copy(squeezes = squeezes(this, q))

        /** Where a trip leaves less time than asked for, at an airport or between two flights. */
        internal fun squeezes(trip: Trip, q: Query): List<Squeeze> = trip.legs.flatMapIndexed { i, leg ->
            val ready = trip.legs.getOrNull(i - 1)?.arrive
            if (leg.mode != Mode.FLIGHT || ready == null) return@flatMapIndexed emptyList()
            // After a ride on the same day, there has to be time for a delay as well.
            val late = if (i >= 2 && nightsBetween(ready, leg.depart) == 0 && trip.legs[i - 2].isRide && nightsBetween(trip.legs[i - 2].arrive, leg.depart) == 0) q.slackAfter(trip.legs[i - 2]) else 0
            listOf(Squeeze(leg.from, Duration.between(ready, leg.depart), Duration.ofMinutes(q.airportMinutes + late), change = false)) +
                leg.tickets.zipWithNext { a, b -> Squeeze(a.to, Duration.between(a.arrive, b.depart), Duration.ofMinutes(q.changeMinutes(a.to, b.from)), change = true, next = b.from) }
        }.filter { it.time < it.usual }

        /** With only [part] of a trip, the rest may still add nights. */
        internal fun allowed(trip: Trip, q: Query, part: Boolean = false): Boolean {
            if (q.avoidNight && trip.legs.any { it.atNight }) return false
            if (trip.stays.isNotEmpty() && trip.nights !in (if (part) 0 else q.minNights)..q.maxNights) return false
            return inDates(trip.depart, trip.arrive, q)
        }

        private fun inDates(depart: ZonedDateTime, arrive: ZonedDateTime, q: Query): Boolean {
            val leaves = depart.toLocalDate()
            val arrives = arrive.toLocalDate()
            if (leaves < q.start || arrives > q.end || depart.toInstant() < q.now) return false
            if (q.leaveBy != null && leaves > q.leaveBy) return false
            if (q.weekendOnly) {
                val friday = leaves.plusDays(5L - leaves.dayOfWeek.value)
                return depart.toLocalDateTime() >= friday.atTime(q.fridayFrom) && arrives <= friday.plusDays(2)
            }
            return true
        }

        /** Between a city and its airport by bus or train or, when none runs at night, by taxi. */
        private fun transfer(from: String, to: String, start: ZonedDateTime, km: Double, q: Query): Leg {
            val (minutes, price) = transferEstimate(km, listOf(from, to).find { it in Airports.all })
            val leg = Leg(Mode.TRANSFER, from, to, start, start.plusMinutes(minutes), price * q.adults)
            if (price == 0.0 || start.toLocalTime() >= FIRST_BUS || listOf(from, to).any { Airports[it]?.nightBus == true }) return leg
            return leg.copy(fare = taxiFare(km, q), carrier = TAXI)
        }

        /** For as many taxis as it takes. */
        private fun taxiFare(km: Double, q: Query) = taxiEstimate(km) * ((q.adults + TAXI_SEATS - 1) / TAXI_SEATS)

        /** The same ride some [days] later. */
        private fun Leg.later(days: Long): Leg = if (days == 0L) this else copy(
            depart = depart.plusDays(days), arrive = arrive.plusDays(days),
            segments = segments.map { it.copy(depart = it.depart.plusDays(days), arrive = it.arrive.plusDays(days)) },
        )

        private fun beforeFlight(city: String, flight: Leg, km: Double, q: Query): Leg =
            transfer(city, flight.from, flight.depart.minusMinutes(q.airportMinutes + transferEstimate(km, flight.from).minutes), km, q)

        private fun afterFlight(city: String, flight: Leg, km: Double, q: Query): Leg =
            transfer(flight.to, city, flight.arrive.plusMinutes(EXIT_MINUTES), km, q)

        private fun toAirport(city: City, airport: Airport, flight: Leg, q: Query): Leg =
            beforeFlight(city.name, flight, distanceKm(city.lat, city.lon, airport.lat, airport.lon), q)

        private fun fromAirport(city: City, airport: Airport, flight: Leg, q: Query): Leg =
            afterFlight(city.name, flight, distanceKm(city.lat, city.lon, airport.lat, airport.lon), q)
    }
}
