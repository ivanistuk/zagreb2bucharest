package layover

import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

enum class Step { CITIES, FLIGHTS, BUSES }

data class Result(val trips: List<Trip>, val notes: List<String>)

/** A layover city: its airport plus the bus stops, or the station, that serve it. */
data class Hub(val airport: Airport, val stops: List<Stop>, val byTrain: Boolean = false) {
    data class Stop(val city: City, val km: Double)

    val name: String get() = stops.maxBy { it.city.popularity }.city.name
    val rideMinutes: Int get() = stops.minOf { it.city.rideMinutes }
    val priceHint: Double get() = stops.mapNotNull { it.city.priceHint }.minOrNull() ?: 25.0

    /** Only a night train gets there in time. */
    val overnight: Boolean get() = stops.all { it.city.overnight }
}

/** A flight, and the layover city that a bus or train would have to connect it to. */
data class Candidate(val flight: Leg, val rideFirst: Hub? = null, val rideLast: Hub? = null) {
    val hub: Hub? get() = rideFirst ?: rideLast
    val group: String get() = "${rideFirst?.airport?.iata}>${rideLast?.airport?.iata}"
}

/**
 * Finds one-way trips: straight there, or a bus or train combined with a flight.
 *
 * Flights through every layover city are compared first. Buses and trains are
 * looked up only for the best-looking ones, at the same time.
 */
class Planner(
    private val ground: GroundSource,
    private val flights: FlightSource,
    private val fares: FareFinder,
    private val trains: TrainSource? = null,
) {
    /** [onPartial] gets everything but the trains, if those are still to come. */
    suspend fun search(q: Query, onStep: (Step) -> Unit = {}, onPartial: (Result) -> Unit = {}): Result = coroutineScope {
        val notes = Notes()
        onStep(Step.CITIES)
        val home = localAirports(q.origin)
        val away = localAirports(q.destination)
        val nearHome = async { notes.orEmpty(NO_BUSES) { ground.reachable(q.origin) } }
        val nearAway = async { notes.orEmpty(NO_BUSES) { ground.reachable(q.destination) } }
        val withTrains = trains != null && q.trains
        val railHome = async { if (withTrains) railCities(q.origin, nearHome.await(), arriving = false, q, notes) else emptyList() }
        val railAway = async { if (withTrains) railCities(q.destination, nearAway.await(), arriving = true, q, notes) else emptyList() }
        fun List<City>.near() = filter { it.rideMinutes <= q.maxRideHours * 60 }
        val first = hubs(nearHome.await().near(), home + away)
        val last = hubs(nearAway.await().near(), home + away)

        onStep(Step.FLIGHTS)
        val candidates = candidates(q, home, away, first, last, notes, straight = q.minNights == 0)

        onStep(Step.BUSES)
        val rides = Rides(q, notes)
        val viaHubs = shortlist(candidates, q).map { async { assemble(it, q, rides) } }
        val direct = nearHome.await().near().any { it.id == q.destination.id } && q.minNights == 0
        val byBus = if (direct) q.days.map { day -> async { rides.straight(day, byTrain = false) } } else emptyList()
        val byTrain = async {
            if (!withTrains) return@async emptyList()
            // Trains run alike on most days and cost about the same, so a few days are enough.
            val direct = railHome.await().any { it.id == q.destination.id } && q.minNights == 0
            val straight = if (direct) q.days.take(3).flatMap { rides.straight(it, byTrain = true) } else emptyList()
            val railFirst = hubs(railHome.await(), home + away, byTrain = true)
            val railLast = hubs(railAway.await(), home + away, byTrain = true)
            straight + railCandidates(q, home, away, railFirst, railLast, first + last, candidates, notes)
                .let { shortlist(it, q) }.flatMap { assemble(it, q, rides) } // best first, as only so many are looked up
        }
        val trips = tidy((viaHubs + byBus).awaitAll().flatten(), q)
        if (withTrains && !byTrain.isCompleted) onPartial(Result(trips, notes.list()))
        val all = tidy(trips + byTrain.await(), q)

        // One site that can't be found may be gone for good, so that alone doesn't end the search.
        if (all.isEmpty() && notes.offline) throw OfflineException()
        if (all.isEmpty() && q.avoidNight) {
            notes += "Nothing fits without travelling at night. Try allowing it, a longer ride or a night on the way."
        } else if (all.isEmpty() && candidates.isNotEmpty()) {
            notes += "There are flights, but no bus or train fits them. Try a longer ride or a night on the way."
        }
        Result(all, notes.list())
    }

    private fun tidy(trips: List<Trip>, q: Query): List<Trip> = trips.filter { allowed(it, q) }
        // Two sources can sell the same flight: keep the cheaper offer.
        .groupBy { trip -> trip.legs.map { listOf(it.mode, it.from, it.to, it.depart.toInstant(), it.arrive.toInstant()) } }
        .map { (_, same) -> same.minBy { it.price(false) } }

    private suspend fun candidates(
        q: Query, home: List<Airport>, away: List<Airport>, first: List<Hub>, last: List<Hub>, notes: Notes, straight: Boolean,
    ): List<Candidate> = coroutineScope {
        val firsts = first.associateBy { it.airport.iata }
        val lasts = last.associateBy { it.airport.iata }
        val ryanair = buildList {
            if (straight) for (a in home) for (b in away) add(Triple(a, b, null to null))
            for (h in first) for (b in away) add(Triple(h.airport, b, h to null))
            for (a in home) for (h in last) add(Triple(a, h.airport, null to h))
        }.map { (a, b, hubs) ->
            async {
                notes.orEmpty("Ryanair's own fares are incomplete") { fares.cheapestPerDay(a, b, q) }
                    .map { Candidate(it, hubs.first, hubs.second) }
            }
        }
        // One after the other: Kiwi refuses searches that come too quickly.
        val kiwi = buildList {
            if (straight) addAll(notes.orEmpty(NO_FLIGHTS) { flights.withOneChange(home, away, q) }.map { Candidate(it) })
            addAll(notes.orEmpty(NO_FLIGHTS) { flights.direct(first.map { it.airport }, away, q, varyOrigins = true) }
                .mapNotNull { leg -> firsts[leg.from]?.let { Candidate(leg, rideFirst = it) } })
            addAll(notes.orEmpty(NO_FLIGHTS) { flights.direct(home, last.map { it.airport }, q, varyOrigins = false) }
                .mapNotNull { leg -> lasts[leg.to]?.let { Candidate(leg, rideLast = it) } })
        }
        kiwi + ryanair.awaitAll().flatten()
    }

    /** Flights that a train could connect: those already found through a city with buses, and those from new airports. */
    private suspend fun railCandidates(
        q: Query, home: List<Airport>, away: List<Airport>, first: List<Hub>, last: List<Hub>,
        busHubs: List<Hub>, known: List<Candidate>, notes: Notes,
    ): List<Candidate> {
        val firsts = first.associateBy { it.airport.iata }
        val lasts = last.associateBy { it.airport.iata }
        val old = known.filter { it.hub != null }.mapNotNull { c ->
            if (c.rideFirst != null) firsts[c.flight.from]?.let { Candidate(c.flight, rideFirst = it) }
            else lasts[c.flight.to]?.let { Candidate(c.flight, rideLast = it) }
        }
        val covered = busHubs.map { it.airport }
        val (farFirst, nearFirst) = first.filter { it.airport !in covered }.partition { it.overnight }
        val (farLast, nearLast) = last.filter { it.airport !in covered }.partition { it.overnight }
        // Night trains reach many big airports. Searching each of them would be too much, so one search covers them all.
        val far = notes.orEmpty(NO_FLIGHTS) { flights.cheapest(farFirst.map { it.airport }, away, q) }
            .mapNotNull { leg -> firsts[leg.from]?.let { Candidate(leg, rideFirst = it) } } +
            notes.orEmpty(NO_FLIGHTS) { flights.cheapest(home, farLast.map { it.airport }, q) }
                .mapNotNull { leg -> lasts[leg.to]?.let { Candidate(leg, rideLast = it) } }
        return old + far + candidates(q, home, away, nearFirst, nearLast, notes, straight = false)
    }

    private suspend fun assemble(c: Candidate, q: Query, rides: Rides): List<Trip> {
        val flight = c.flight
        val a = Airports[flight.from] ?: return emptyList()
        val b = Airports[flight.to] ?: return emptyList()
        val before = if (c.rideFirst == null) listOf(toAirport(q.origin, a, flight, q)) else emptyList()
        val after = if (c.rideLast == null) listOf(fromAirport(q.destination, b, flight, q)) else emptyList()
        // One extra day on either side catches night buses and sleepers.
        val gaps = q.minNights.toLong()..q.maxNights + 1L

        c.rideFirst?.let { hub ->
            return hub.stops.flatMap { stop ->
                gaps.map { flight.depart.toLocalDate().minusDays(it) }.filter { it in q.start..q.end && couldConnect(it, stop, c, q) }
                    .flatMap { day -> rides.trips(q.origin, stop.city, day, hub.byTrain) { ride ->
                        val move = transfer(stop.city.name, a.iata, ride.arrive, stop.km, q)
                        val ready = move.arrive.plusMinutes(q.delayMinutes + q.airportMinutes)
                        // When staying the night, head for the airport on the day of the flight.
                        val leave = if (nightsBetween(ride.arrive, flight.depart) == 0) move
                        else transfer(stop.city.name, a.iata, flight.depart.minusMinutes(q.airportMinutes + move.duration.toMinutes()), stop.km, q)
                        if (ready > flight.depart) null
                        else trip(listOf(ride, leave, flight) + after, q, ride.arrive, flight.depart, hub.name)
                    } }
            }
        }
        c.rideLast?.let { hub ->
            return hub.stops.flatMap { stop ->
                gaps.map { flight.arrive.toLocalDate().plusDays(it) }.filter { it in q.start..q.end && couldConnect(it, stop, c, q) }
                    .flatMap { day -> rides.trips(stop.city, q.destination, day, hub.byTrain) { ride ->
                        val move = transfer(b.iata, stop.city.name, flight.arrive.plusMinutes(EXIT_MINUTES), stop.km, q)
                        if (move.arrive.plusMinutes(q.delayMinutes) > ride.depart) null
                        else trip(before + listOf(flight, move, ride), q, flight.arrive, ride.depart, hub.name)
                    } }
            }
        }
        return listOf(Trip(before + flight + after, q.adults))
    }

    /** The big cities near airports that a train connects to [city], and the destination if it's one of them. */
    private suspend fun railCities(city: City, known: List<City>, arriving: Boolean, q: Query, notes: Notes): List<City> {
        val cities = Airports.all.values.mapNotNull { a ->
            known.filter { distanceKm(it.lat, it.lon, a.lat, a.lon) <= HUB_AIRPORT_KM }.maxByOrNull { it.popularity }
        }
        val goal = if (arriving) emptyList() else listOf(q.destination)
        return notes.orEmpty("Trains are missing") { trains!!.reachable(city, (cities + goal).distinctBy { it.id }, arriving, q) }
    }

    /** Buses and trains that suit the longest ride. */
    private inner class Rides(private val q: Query, private val notes: Notes) {
        private val byTrain = mutableMapOf<List<Any>, List<Leg>>()
        private val timetables = mutableMapOf<List<Any>, Pair<LocalDate, List<Leg>>>()

        /** The trips that [make] builds from the rides of a day. */
        suspend fun trips(from: City, to: City, day: LocalDate, byTrain: Boolean, make: (Leg) -> Trip?): List<Trip> =
            if (byTrain && !promising(from, to, day, make)) emptyList() else get(from, to, day, byTrain).mapNotNull(make)

        /** Trains run alike on most days, so one workday and one weekend day show which others are worth a search. */
        private fun promising(from: City, to: City, day: LocalDate, make: (Leg) -> Trip?): Boolean {
            val (known, rides) = timetables[timetable(from, to, day)] ?: return true
            val later = ChronoUnit.DAYS.between(known, day)
            return rides.filter(::fits).any { ride ->
                make(ride.copy(depart = ride.depart.plusDays(later), arrive = ride.arrive.plusDays(later)))?.let { allowed(it, q) } == true
            }
        }

        private fun timetable(from: City, to: City, day: LocalDate) = listOf(from.id, to.id, day.dayOfWeek.value > 5)

        private fun fits(ride: Leg) = ride.awake.toMinutes() <= q.maxRideHours * 60

        private suspend fun get(from: City, to: City, day: LocalDate, byTrain: Boolean): List<Leg> =
            (if (byTrain) trains(from, to, day) else notes.orEmpty("Some buses are missing") { ground.rides(from, to, day, q.adults) })
                .filter(::fits)

        suspend fun straight(day: LocalDate, byTrain: Boolean): List<Trip> =
            get(q.origin, q.destination, day, byTrain).map { Trip(listOf(it), q.adults) }

        /** Transitous answers slowly after a few searches, so there's a limit to how many are worth the wait. */
        private suspend fun trains(from: City, to: City, day: LocalDate): List<Leg> {
            val key = listOf(from.id, to.id, day)
            byTrain[key]?.let { return it }
            if (byTrain.size >= MOST_TRAIN_SEARCHES) return emptyList()
            return notes.orEmpty("Some trains are missing") { trains!!.rides(from, to, day, q.adults) }.also {
                byTrain[key] = it
                timetables.putIfAbsent(timetable(from, to, day), day to it)
            }
        }
    }

    private class Notes {
        private val texts = ConcurrentHashMap.newKeySet<String>()

        @Volatile
        var offline = false
            private set

        operator fun plusAssign(text: String) {
            texts += text
        }

        fun list(): List<String> = texts.sorted()

        /** Carries on without a source that fails, but says so. */
        suspend fun <T> orEmpty(problem: String, ask: suspend () -> List<T>): List<T> = try {
            ask()
        } catch (e: SourceException) {
            if (e is OfflineException) offline = true
            this += "$problem: ${e.message}."
            emptyList()
        }
    }

    companion object {
        private const val HOME_AIRPORT_KM = 45.0 // airports this close belong to the city itself
        private const val HUB_AIRPORT_KM = 65.0 // how far a layover city's airport may be from its bus stop
        private const val MOST_TRAIN_SEARCHES = 10
        private const val NO_FLIGHTS = "Some flights are missing"
        private const val NO_BUSES = "Buses are missing"
        private const val EXIT_MINUTES = 30L // from landing to leaving the airport
        private const val LISTED_UNTIL = 3 // FlixBus lists a day's buses until at least this hour of the next morning
        private const val MINUTES_PER_DAY = 24 * 60L

        private fun localAirports(city: City) = Airports.near(city.lat, city.lon, HOME_AIRPORT_KM).map { it.first }

        internal fun hubs(cities: List<City>, exclude: List<Airport>, byTrain: Boolean = false): List<Hub> =
            cities.flatMap { city -> Airports.near(city.lat, city.lon, HUB_AIRPORT_KM).map { (a, km) -> a to Hub.Stop(city, km) } }
                .filter { it.first !in exclude }
                .groupBy({ it.first }, { it.second })
                .map { (airport, stops) ->
                    // For trains, the quickest station. For buses, the stop nearest the airport and the biggest city around it.
                    if (byTrain) Hub(airport, listOf(stops.minBy { it.city.rideMinutes + transferEstimate(it.km).minutes }), byTrain = true)
                    else Hub(airport, listOf(stops.minBy { it.km }, stops.maxBy { it.city.popularity }).distinct())
                }
                .sortedWith(compareBy({ !it.airport.large }, { it.rideMinutes }))

        /** The best flights by rough price and time, at most a third of them through any one layover city. */
        internal fun shortlist(candidates: List<Candidate>, q: Query): List<Candidate> {
            fun rough(c: Candidate): Double {
                val hours = c.flight.duration.toMinutes() / 60.0 + 4
                val hub = c.hub ?: return c.flight.fare + q.valuePerHour * hours
                val ride = hub.rideMinutes + transferEstimate(hub.stops.minOf { it.km }).minutes
                return c.flight.fare + hub.priceHint * q.adults + q.valuePerHour * (ride / 60.0 + hours)
            }
            val perGroup = mutableMapOf<String, Int>()
            // Two sources can offer the same flight: the cheaper one is enough.
            val different = candidates.sortedBy { it.flight.fare }
                .distinctBy { c -> c.flight.let { listOf(c.group, it.from, it.to, it.depart.toInstant(), it.arrive.toInstant()) } }
            return different.filter { possible(it, q) }.sortedWith(compareBy({ rough(it) }, { it.flight.depart })).filter {
                val taken = perGroup.getOrDefault(it.group, 0)
                (taken < maxOf(2, q.details / 3)).also { ok -> if (ok) perGroup[it.group] = taken + 1 }
            }.take(q.details)
        }

        /**
         * Whether any trip with this flight could be allowed: the quickest ride at the best moment must fit the dates,
         * and the flight, with getting to and from its airports, must leave the night free if asked for.
         */
        private fun possible(c: Candidate, q: Query): Boolean {
            fun km(hub: Hub?, city: City, iata: String) = hub?.stops?.minOf { it.km }
                ?: Airports[iata]?.let { distanceKm(city.lat, city.lon, it.lat, it.lon) } ?: 0.0
            val there = km(c.rideFirst, q.origin, c.flight.from)
            val back = km(c.rideLast, q.destination, c.flight.to)
            val leave = c.flight.depart.minusMinutes(q.airportMinutes + transferEstimate(there).minutes)
            val out = transfer("", "", c.flight.arrive.plusMinutes(EXIT_MINUTES), back, q)
            if (q.avoidNight && listOf(transfer("", "", leave, there, q), c.flight, out).any { it.atNight }) return false
            // Times to a station include the wait for a train, so they don't tell how quick a ride can be.
            fun ride(hub: Hub) = q.delayMinutes + if (hub.byTrain) 0 else hub.rideMinutes
            return inDates(
                c.rideFirst?.let { leave.minusMinutes(ride(it)) } ?: leave,
                c.rideLast?.let { out.arrive.plusMinutes(ride(it)) } ?: out.arrive, q,
            )
        }

        /** Whether any ride listed for [day] could connect to the flight and suit the nights and dates, so that it's worth a search. */
        private fun couldConnect(day: LocalDate, stop: Hub.Stop, c: Candidate, q: Query): Boolean {
            val flight = c.flight
            val train = c.hub?.byTrain == true
            val from = if (c.rideFirst != null) q.origin else stop.city
            // A day's list of buses goes on into the next morning, so the earliest ones needn't be looked up twice.
            val first = day.atTime(if (train || day == q.start) 0 else LISTED_UNTIL, 0).atZone(from.zone)
            val last = day.plusDays(1).atTime(if (train) 0 else LISTED_UNTIL, 0).atZone(from.zone)
            val quickest = first.plusMinutes(if (train) 0 else stop.city.rideMinutes.toLong())
            val slowest = last.plusMinutes(if (train) MINUTES_PER_DAY else (q.maxRideHours * 60).toLong())
            val change = q.delayMinutes + transferEstimate(stop.km).minutes
            return if (c.rideFirst != null) {
                val arrive = quickest.withZoneSameInstant(flight.depart.zone)
                arrive.plusMinutes(change + q.airportMinutes) <= flight.depart && nightsBetween(arrive, flight.depart) >= q.minNights &&
                    nightsBetween(slowest.withZoneSameInstant(flight.depart.zone), flight.depart) <= q.maxNights &&
                    inDates(day.atTime(23, 59).atZone(from.zone), flight.arrive, q)
            } else {
                flight.arrive.plusMinutes(EXIT_MINUTES + change) <= last && nightsBetween(flight.arrive, last) >= q.minNights &&
                    nightsBetween(flight.arrive, first) <= q.maxNights &&
                    inDates(flight.depart, quickest.withZoneSameInstant(q.destination.zone), q)
            }
        }

        internal fun allowed(trip: Trip, q: Query): Boolean {
            if (q.avoidNight && trip.legs.any { it.atNight }) return false
            if (trip.via.isNotEmpty() && trip.nights !in q.minNights..q.maxNights) return false
            return inDates(trip.depart, trip.arrive, q)
        }

        private fun inDates(depart: ZonedDateTime, arrive: ZonedDateTime, q: Query): Boolean {
            val leaves = depart.toLocalDate()
            val arrives = arrive.toLocalDate()
            if (leaves < q.start || arrives > q.end || depart.toInstant() < q.now) return false
            if (q.weekendOnly) {
                val friday = leaves.plusDays(5L - leaves.dayOfWeek.value)
                return depart.toLocalDateTime() >= friday.atTime(q.fridayFrom) && arrives <= friday.plusDays(2)
            }
            return true
        }

        private fun trip(legs: List<Leg>, q: Query, arrived: ZonedDateTime, leaves: ZonedDateTime, via: String) =
            Trip(legs, q.adults, via, nightsBetween(arrived, leaves), Duration.between(arrived, leaves))

        private fun transfer(from: String, to: String, start: ZonedDateTime, km: Double, q: Query): Leg {
            val (minutes, price) = transferEstimate(km)
            return Leg(Mode.TRANSFER, from, to, start, start.plusMinutes(minutes), price * q.adults)
        }

        private fun toAirport(city: City, airport: Airport, flight: Leg, q: Query): Leg {
            val km = distanceKm(city.lat, city.lon, airport.lat, airport.lon)
            val start = flight.depart.minusMinutes(q.airportMinutes + transferEstimate(km).minutes)
            return transfer(city.name, airport.iata, start, km, q)
        }

        private fun fromAirport(city: City, airport: Airport, flight: Leg, q: Query): Leg {
            val km = distanceKm(city.lat, city.lon, airport.lat, airport.lon)
            return transfer(airport.iata, city.name, flight.arrive.plusMinutes(EXIT_MINUTES), km, q)
        }
    }
}
