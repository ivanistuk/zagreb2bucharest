package layover

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val CET = ZoneId.of("Europe/Zagreb")
private val MONDAY = LocalDate.of(2027, 1, 1).with(TemporalAdjusters.next(DayOfWeek.MONDAY))
private val FRIDAY = MONDAY.plusDays(4)
private val ZAGREB = City("zag", "Zagreb", "HR", 45.803, 15.992)
private val BUCHAREST = City("buh", "Bucharest", "RO", 44.433, 26.103)
private val BUDAPEST = City("bud", "Budapest", "HU", 47.474, 19.098, 235, 16.0, 900)

private fun at(day: LocalDate, time: String): ZonedDateTime = day.atTime(LocalTime.parse(time)).atZone(CET)
private fun bus(day: LocalDate, start: String, end: String, price: Double = 17.0) =
    Leg(Mode.BUS, "Zagreb", "Budapest Népliget", at(day, start), at(day, end), price, "FlixBus")
private fun flight(day: LocalDate, start: String, end: String, price: Double = 30.0, carrier: String = "Wizz Air") =
    Leg(Mode.FLIGHT, "BUD", "BBU", at(day, start), at(day, end), price, carrier, "W63292")
private fun single(from: String, to: String, day: LocalDate, start: String, end: String, price: Double, carrier: String = "Ryanair"): Leg {
    val segment = Segment(carrier, "", from, to, Airports[from]!!.city, Airports[to]!!.city, at(day, start), at(day, end))
    return Leg(Mode.FLIGHT, from, to, segment.depart, segment.arrive, price, carrier, segments = listOf(segment))
}
private fun trip(price: Double, hours: Long, start: ZonedDateTime = at(FRIDAY, "08:00"), nights: Int = 0) =
    Trip(listOf(Leg(Mode.BUS, "a", "b", start, start.plusHours(hours), price)), 1, if (nights > 0) listOf(Stay("c", nights, Duration.ZERO)) else emptyList())
/** All legs, with 2 hours before each flight and 30 minutes after it. */
private fun moving(trip: Trip) = trip.legs.fold(Duration.ZERO) { sum, leg -> sum + leg.duration + Duration.ofMinutes(if (leg.mode == Mode.FLIGHT) 150 else 0) }
private val Trip.flights: List<Leg> get() = legs.filter { it.mode == Mode.FLIGHT }
private val Trip.flight: Leg get() = flights.single()
private fun query(change: Query.() -> Query = { this }) = Query(ZAGREB, BUCHAREST, MONDAY, MONDAY.plusDays(6)).change()

private class FakeGround(val rides: List<Leg>, val error: SourceException? = null) : GroundSource {
    val asked = mutableListOf<LocalDate>()
    override suspend fun findCities(text: String) = listOf(ZAGREB)
    override suspend fun reachable(city: City) = if (error != null) throw error else if (city == ZAGREB) listOf(BUDAPEST) else emptyList()
    override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int) =
        rides.filter { from == ZAGREB && to == BUDAPEST && it.depart.toLocalDate() == day }.also { asked += day }
    override suspend fun again(ride: Leg, adults: Int) = if (error != null) throw error else rides.find { it.depart == ride.depart && it.to == ride.to }
}

private class FakeFlights(val legs: List<Leg>, val error: SourceException? = null, val offer: Offer? = null) : FlightSource {
    val priced = mutableListOf<Leg>()
    override suspend fun together(leg: Leg, q: Query) = offer.also { priced += leg }
    override suspend fun again(leg: Leg, q: Query) = together(leg, q)?.let { leg.copy(fare = it.fare, url = it.url) }
    override suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean): List<Leg> {
        if (error != null) throw error
        return cheapest(from, to, q)
    }
    override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int): List<Leg> {
        if (error != null) throw error
        return legs.filter { leg -> from.any { it.iata == leg.from } && to.any { it.iata == leg.to } && leg.changes <= changes }
    }
    override suspend fun cheapestOfOthers(from: List<Airport>, to: List<Airport>, q: Query) = cheapest(from, to, q).filter { leg -> leg.segments.none { it.isRyanair } }
    override suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query) = cheapest(from, to, q, 1)
}

private class FakeFares(val legs: List<Leg> = emptyList(), val others: List<Leg> = emptyList()) : FareFinder {
    val asked = mutableListOf<String>()
    override suspend fun flightAt(from: Airport, to: Airport, depart: ZonedDateTime, q: Query): Leg? {
        asked += "${from.iata}-${to.iata} ${depart.toLocalTime()}"
        return others.find { it.from == from.iata && it.to == to.iata && it.depart == depart }
    }
    override suspend fun lowest(from: Airport, q: Query) = legs.filter { it.from == from.iata }.groupBy { it.to }.mapValues { (_, all) -> all.minOf { it.fare } }
    override suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query) =
        legs.filter { it.from == from.iata && it.to == to.iata }
}

private class FakeTrains(
    val cities: List<City>, val rides: List<Leg>, val homeOnly: Boolean = true, val last: LocalDate = LocalDate.MAX, val stations: Map<City, Station> = emptyMap(),
) : TrainSource {
    override suspend fun stationNear(city: City) = stations[city]
    val asked = mutableListOf<LocalDate>()
    override suspend fun lastDay(q: Query) = last
    override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate) = if (arriving && homeOnly) emptyList() else cities
    override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate): List<Leg> {
        asked += like
        delay(1000)
        val later = ChronoUnit.DAYS.between(like, day)
        val found = rides.filter { it.depart.toLocalDate() == like }
        return if (later == 0L) found else found.map { it.copy(depart = it.depart.plusDays(later), arrive = it.arrive.plusDays(later), timesFrom = like) }
    }
}

private suspend fun search(rides: List<Leg>, flights: List<Leg>, fares: List<Leg> = emptyList(), q: Query = query()) =
    Planner(FakeGround(rides), FakeFlights(flights), FakeFares(fares)).search(q)

class PlannerTest {
    @Test
    fun `the result says when its prices were checked, and which are still the old ones`() = runTest {
        val old = Instant.parse("2026-12-28T08:00:00Z")
        val new = Instant.parse("2026-12-28T12:00:00Z")
        val fares = object : FareFinder by FakeFares() {
            override suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query): List<Leg> {
                val check = currentCoroutineContext()[PriceCheck]!!
                listOf(old, new).forEach(check::add)
                check.incomplete = check.since >= new
                return emptyList()
            }
        }
        suspend fun search(q: Query) = Planner(FakeGround(listOf(bus(FRIDAY, "07:30", "12:20"))), FakeFlights(listOf(flight(FRIDAY, "18:00", "19:30"))), fares).search(q)
        assertEquals(old..new, search(query()).checked)
        assertFalse(search(query()).notes.any { "checked again" in it })
        assertTrue(search(query { copy(pricesSince = new) }).notes.any { it.startsWith("Some prices couldn't be checked again") })
        assertTrue(search(query { copy(pricesSince = new.plusSeconds(1)) }).notes.any { it.startsWith("The prices couldn't be checked again") })
    }

    @Test
    fun `finds bus plus flight via Budapest`() = runTest {
        val trip = search(listOf(bus(FRIDAY, "07:30", "12:20")), listOf(flight(FRIDAY, "18:00", "19:30"))).trips.single()
        assertEquals("Budapest", trip.via)
        assertEquals(0, trip.nights)
        assertEquals(listOf(Mode.BUS, Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER), trip.legs.map { it.mode })
        assertTrue(trip.price(false) > 47)
    }

    @Test
    fun `a connection that is too tight is dropped`() = runTest {
        // Arrives 12:20, plus ~45 min transfer, 45 min slack and 2 h at the airport.
        assertTrue(search(listOf(bus(FRIDAY, "07:30", "12:20")), listOf(flight(FRIDAY, "15:00", "16:30"))).trips.isEmpty())
    }

    @Test
    fun `respects the longest ride and says why nothing fits`() = runTest {
        val rides = listOf(bus(FRIDAY, "07:30", "13:00"))
        val flights = listOf(flight(FRIDAY, "20:00", "21:30"))
        val result = search(rides, flights)
        assertTrue(result.trips.isEmpty())
        assertTrue("longer ride" in result.notes.single())
        assertEquals(1, search(rides, flights, q = query { copy(maxRideHours = 6.0) }).trips.size)
    }

    @Test
    fun `nights in the layover city`() = runTest {
        val rides = listOf(bus(MONDAY, "07:30", "12:20"), bus(MONDAY.plusDays(1), "07:30", "12:20"))
        val flights = listOf(flight(MONDAY.plusDays(2), "18:00", "19:30"))
        val one = search(rides, flights, q = query { copy(minNights = 1, maxNights = 1) }).trips.single()
        assertEquals(1, one.nights)
        assertEquals("HU", one.stays.single().country)
        // Only the time in the city isn't travel: getting to the airport and waiting there is.
        assertEquals(moving(one), one.travelTime)
        assertTrue(one.elapsed > Duration.ofHours(30))
        // Leaves for the airport on the day of the flight, not when the bus arrives.
        assertEquals(at(MONDAY.plusDays(2), "16:00"), one.legs.single { it.mode == Mode.TRANSFER && it.to == "BUD" }.arrive)
        val upToTwo = search(rides, flights, q = query { copy(minNights = 1, maxNights = 2) }).trips
        assertEquals(setOf(1, 2), upToTwo.map { it.nights }.toSet())
        assertTrue(search(rides, flights).trips.isEmpty())
    }

    @Test
    fun `a night after a bus to the airport takes the way into the city and back`() = runTest {
        val airport = Airports["BUD"]!!
        val stop = City("bud2", "Budapest Airport", "HU", airport.lat + 0.005, airport.lon, 220, 16.0, 50)
        /** Buses that only go to the airport itself. With [town], the city has a stop, too. */
        fun ground(town: Boolean, vararg rides: Leg) = object : GroundSource by FakeGround(emptyList()) {
            override suspend fun reachable(city: City) = listOfNotNull(stop, BUDAPEST.takeIf { town })
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int) = rides.filter { stop in listOf(from, to) && it.depart.toLocalDate() == day }
        }
        val there = bus(MONDAY.plusDays(1), "07:30", "12:20").copy(to = "Budapest Airport")
        val out = flight(MONDAY.plusDays(2), "18:00", "19:30")
        suspend fun trips(town: Boolean, change: Query.() -> Query, vararg rides: Leg = arrayOf(there)) =
            Planner(ground(town, *rides), FakeFlights(listOf(out, flight(MONDAY.plusDays(1), "18:00", "19:30"))), FakeFares()).search(query { copy(maxNights = 1).change() }).trips
        val (night, day) = trips(town = true, { this }).sortedByDescending { it.nights }
        assertEquals(listOf("Zagreb-Budapest Airport", "BUD-Budapest", "Budapest-BUD", "BUD-BBU", "BBU-Bucharest").joinToString(), night.legs.joinToString { "${it.from}-${it.to}".replace("Népliget", "").trim() })
        val (into, back) = night.legs.subList(1, 3)
        // Both cost what people pay there, and take as long as each other.
        assertEquals(listOf(6.8, 6.8), listOf(into.fare, back.fare))
        assertEquals(into.duration, back.duration)
        assertTrue(into.duration.toMinutes() in 30..50)
        assertEquals(at(MONDAY.plusDays(1), "12:20") to at(MONDAY.plusDays(2), "16:00"), into.depart to back.arrive)
        assertEquals(listOf(Stay("Budapest", 1, Duration.between(into.arrive, back.depart), "HU")), night.stays)
        assertEquals(moving(night), night.travelTime)
        // On the same day, it's only a walk.
        assertEquals(listOf("Budapest Airport-BUD" to 0.0), day.legs.subList(1, 2).map { "${it.from}-${it.to}" to it.fare })
        // If FlixBus doesn't go to the city itself, that's as far as cities usually are.
        assertEquals(listOf("BUD-Budapest", "Budapest-BUD"), trips(town = false, { copy(minNights = 1) }).single().legs.subList(1, 3).map { "${it.from}-${it.to}" })
        // Without the time to go into the city, you stay at the airport.
        val late = bus(MONDAY.plusDays(1), "20:00", "23:50").let { it.copy(to = "Budapest Airport", arrive = it.arrive.plusMinutes(175)) }
        val soon = Planner(ground(true, late), FakeFlights(listOf(flight(MONDAY.plusDays(2), "06:00", "07:30"))), FakeFares()).search(query { copy(minNights = 1, maxNights = 1, maxRideHours = 9.0) }).trips.single()
        assertEquals(listOf(0.0), soon.legs.filter { it.to == "BUD" }.map { it.fare })
    }

    @Test
    fun `a night before a bus from the airport takes the way into the city and back`() = runTest {
        val airport = Airports["BUD"]!!
        val stop = City("bud2", "Budapest Airport", "HU", airport.lat + 0.005, airport.lon, 220, 16.0, 50)
        val ground = object : GroundSource by FakeGround(emptyList()) {
            override suspend fun reachable(city: City) = if (city == BUCHAREST) listOf(stop, BUDAPEST) else emptyList()
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int) = listOf(bus(FRIDAY, "09:00", "13:00").copy(from = "Budapest Airport", to = "Bucharest")).filter { from == stop && it.depart.toLocalDate() == day }
        }
        val first = flight(FRIDAY.minusDays(1), "12:00", "13:00").copy(from = "ZAG", to = "BUD")
        val trip = Planner(ground, FakeFlights(listOf(first)), FakeFares()).search(query { copy(minNights = 1, maxNights = 1) }).trips.single()
        assertEquals("Zagreb-ZAG, ZAG-BUD, BUD-Budapest, Budapest-BUD, Budapest Airport-Bucharest", trip.legs.joinToString { "${it.from}-${it.to}" })
        assertEquals(listOf(6.8, 6.8), trip.legs.subList(2, 4).map { it.fare })
        assertEquals(at(FRIDAY, "08:45"), trip.legs[3].arrive)
        assertEquals(Duration.between(trip.legs[2].arrive, trip.legs[3].depart), trip.stays.single().time)
    }

    @Test
    fun `the same flight from two sources is listed once at the lower price`() = runTest {
        val trips = search(
            listOf(bus(FRIDAY, "07:30", "12:20")), listOf(flight(FRIDAY, "18:00", "19:30", 37.0)),
            listOf(flight(FRIDAY, "18:00", "19:30", 34.0)),
        ).trips
        assertEquals(34.0, trips.single().legs.first { it.mode == Mode.FLIGHT }.fare)
    }

    @Test
    fun `a failing source is reported and the rest still works`() = runTest {
        val result = Planner(
            FakeGround(listOf(bus(FRIDAY, "07:30", "12:20"))), FakeFlights(emptyList(), SourceException("Kiwi is busy")),
            FakeFares(listOf(flight(FRIDAY, "18:00", "19:30"))),
        ).search(query())
        assertEquals(1, result.trips.size)
        assertEquals(listOf("Some flights are missing: Kiwi is busy.") to true, result.notes to result.incomplete)
        assertFalse(search(emptyList(), listOf(flight(FRIDAY, "18:00", "19:30"))).incomplete)
    }

    @Test
    fun `without FlixBus there are still flights from home`() = runTest {
        val direct = flight(FRIDAY, "10:00", "12:00").copy(from = "ZAG", to = "OTP")
        val result = Planner(FakeGround(emptyList(), SourceException("FlixBus is busy")), FakeFlights(listOf(direct)), FakeFares()).search(query())
        assertEquals("ZAG", result.trips.single().legs.single { it.mode == Mode.FLIGHT }.from)
        assertEquals(listOf("Buses are missing: FlixBus is busy."), result.notes)
        val offline = Planner(FakeGround(emptyList(), OfflineException()), FakeFlights(emptyList(), OfflineException()), FakeFares())
        assertTrue(runCatching { offline.search(query()) }.exceptionOrNull() is OfflineException)
    }

    @Test
    fun `no connection fails the search unless another source has trips`() = runTest {
        val rides = FakeGround(listOf(bus(FRIDAY, "07:30", "12:20")))
        val gone = FakeFlights(emptyList(), OfflineException())
        assertTrue(runCatching { Planner(rides, gone, FakeFares()).search(query()) }.exceptionOrNull() is OfflineException)
        assertEquals(1, Planner(rides, gone, FakeFares(listOf(flight(FRIDAY, "18:00", "19:30")))).search(query()).trips.size)
    }

    private fun train(day: LocalDate, start: String, end: String, sleeper: Boolean = false, later: Long = 0) = Leg(
        Mode.TRAIN, "Zagreb", "Budapest-Keleti", at(day, start), at(day.plusDays(later), end), 31.0, "HŽ", "EC 1",
        segments = listOf(Segment("HŽ", "EC 1", "", "", "Zagreb", "Budapest-Keleti", at(day, start), at(day.plusDays(later), end), sleeper)),
    )

    @Test
    fun `a train connects a flight that no bus fits`() = runTest {
        val trains = FakeTrains(listOf(BUDAPEST), listOf(train(FRIDAY, "07:00", "11:30")))
        val flights = listOf(flight(FRIDAY, "18:00", "19:30"), flight(FRIDAY, "20:00", "21:30"))
        val trips = Planner(FakeGround(emptyList()), FakeFlights(flights), FakeFares(), trains).search(query()).trips
        assertEquals(2, trips.size)
        assertTrue(trips.all { it.estimated && it.legs.first().mode == Mode.TRAIN && it.via == "Budapest" })
        assertEquals(listOf(FRIDAY), trains.asked) // once for both flights
        assertTrue(Planner(FakeGround(emptyList()), FakeFlights(flights), FakeFares(), trains).search(query { copy(trains = false) }).trips.isEmpty())
    }

    @Test
    fun `a place without a station takes the nearest one, with the way there`() = runTest {
        val near = Station(ZAGREB.copy(name = "Sesvete", lat = 45.83, lon = 16.11), 8.0)
        val ride = train(FRIDAY, "07:00", "11:30").copy(from = "Sesvete")
        val asked = mutableListOf<City>()
        val trains = object : TrainSource by FakeTrains(listOf(BUDAPEST), listOf(ride), stations = mapOf(ZAGREB to near)) {
            override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate) = if (arriving) emptyList() else listOf(BUDAPEST).also { asked += city }
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate) = listOf(ride).filter { it.depart.toLocalDate() == day }.also { asked += from }
        }
        suspend fun search(q: Query) = Planner(FakeGround(emptyList()), FakeFlights(listOf(flight(FRIDAY, "18:00", "19:30"))), FakeFares(), trains).search(q).trips
        val trip = search(query { copy(adults = 2) }).single()
        assertEquals(setOf(near.place), asked.toSet())
        assertEquals(listOf(Mode.TRANSFER, Mode.TRAIN, Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER), trip.legs.map { it.mode })
        val way = trip.legs.first()
        assertEquals("Zagreb to Sesvete 06:16 06:45", "${way.from} to ${way.to} ${way.depart.toLocalTime()} ${way.arrive.toLocalTime()}") // 15 minutes before the train
        assertEquals(2 * transferEstimate(8.0).pricePerPerson, way.fare)
        assertEquals("Budapest", trip.via)
        // The way there counts as travelling at night, too: here it starts at 4:16.
        val early = train(FRIDAY, "05:00", "09:30").copy(from = "Sesvete")
        val atNight = FakeTrains(listOf(BUDAPEST), listOf(early), stations = mapOf(ZAGREB to near))
        fun planner(trains: TrainSource) = Planner(FakeGround(emptyList()), FakeFlights(listOf(flight(FRIDAY, "18:00", "19:30"))), FakeFares(), trains)
        assertEquals(listOf(1, 0), listOf(false, true).map { planner(atNight).search(query { copy(avoidNight = it) }).trips.size })
        assertEquals(1, planner(FakeTrains(listOf(BUDAPEST), listOf(early))).search(query { copy(avoidNight = true) }).trips.size)
    }

    /** A village 17 km from Bucharest's airport, with a few rides between the two. */
    private val village = smallPlace("Snagov", "RO", 44.71, 26.17)

    private class Village(val rides: List<Leg>, val road: Boolean = true, last: LocalDate = LocalDate.MAX) : TrainSource by FakeTrains(emptyList(), emptyList(), last = last) {
        val asked = mutableListOf<String>()
        override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate) = emptyList<City>()
        override suspend fun hasRoad(from: City, to: City) = road
        override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate): List<Leg> {
            asked += "${from.name} ${to.name} $day"
            return rides.filter { it.depart.toLocalDate() == day && it.from == from.name }
        }
    }

    private fun local(from: String, to: String, day: LocalDate, start: String, end: String, fare: Double = 8.0): Leg {
        val segment = Segment("STV", "Bus 3", "", "", from, to, at(day, start), at(day, end), vehicle = Mode.BUS)
        return Leg(Mode.TRAIN, from, to, segment.depart, segment.arrive, fare, "STV", "Bus 3", segments = listOf(segment))
    }

    private suspend fun toVillage(trains: TrainSource, vararg flights: Leg, q: Query = query { copy(destination = village, avoidNight = true) }) =
        Planner(FakeGround(emptyList()), FakeFlights(flights.toList()), FakeFares(), trains).search(q)

    @Test
    fun `from the airport to a small place, only a real bus counts, or else a taxi`() = runTest {
        fun flight(day: LocalDate, start: String, end: String) = single("ZAG", "OTP", day, start, end, 40.0)
        val bus = local("Bucharest", "Snagov", FRIDAY, "13:30", "14:20")
        val trains = Village(listOf(bus, local("Bucharest", "Snagov", FRIDAY, "11:00", "11:50"), local("Bucharest", "Snagov", FRIDAY, "15:00", "15:50")))
        val noon = toVillage(trains, flight(FRIDAY, "10:00", "12:00"))
        val trip = noon.trips.single()
        assertEquals(listOf(Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER, Mode.TRAIN), trip.legs.map { it.mode })
        assertEquals(bus, trip.legs.last()) // the earlier one leaves no time if the flight is late
        assertEquals(0.0, trip.legs[2].fare) // the stop is at the airport
        assertEquals(listOf(Stay("Bucharest", 0, Duration.ofMinutes(50), "RO")), trip.stays)
        assertTrue(noon.notes.isEmpty())

        // Late in the evening, nothing runs any more.
        val late = toVillage(trains, flight(FRIDAY, "19:00", "21:00"))
        assertTrue(late.trips.single().legs.last().let { it.byTaxi && it.fare > 40 })
        assertTrue(late.notes.single().startsWith("Where no bus or train to Snagov is known, that part is by taxi."))
        // On an island, there's no taxi either.
        assertTrue(toVillage(Village(trains.rides, road = false), flight(FRIDAY, "19:00", "21:00")).trips.isEmpty())
        // It's dear, so it has to save a lot of time.
        val slow = local("Bucharest", "Snagov", FRIDAY, "13:30", "16:30")
        assertEquals(slow, toVillage(Village(listOf(slow)), flight(FRIDAY, "10:00", "12:00")).trips.single().legs.last())
        assertTrue(toVillage(Village(listOf(slow)), flight(FRIDAY, "10:00", "12:00"), q = query { copy(destination = village, valuePerHour = 40.0) }).trips.single().legs.last().byTaxi)
    }

    @Test
    fun `a trip can start with the only bus from a small place`() = runTest {
        val out = single("OTP", "ZAG", FRIDAY, "15:00", "15:50", 40.0)
        fun bus(start: String, end: String) = local("Snagov", "Bucharest", FRIDAY, start, end)
        val rides = listOf(bus("09:30", "10:20"), bus("10:30", "11:20"), bus("11:30", "12:20"))
        val q = query { copy(origin = village, destination = ZAGREB, adults = 2) }
        val trip = toVillage(Village(rides), out, q = q).trips.single()
        // 10 minutes to the terminal, 45 for a delay and 2 hours before the flight leave the second one.
        assertEquals(listOf("10:30", "11:20"), trip.legs.first().let { listOf(it.depart, it.arrive) }.map { "${it.toLocalTime()}" })
        assertEquals("Bucharest" to trip.legs[1], trip.via to trip.legs.single { it.to == "OTP" })
        assertTrue(trip.squeezes.isEmpty())
        // The bus of Friday says how it runs on the other Friday, too, and every weekday is asked about only once.
        val trains = Village(rides)
        val week = toVillage(trains, out, single("OTP", "ZAG", FRIDAY.plusWeeks(1), "15:00", "15:50", 40.0), q = q.copy(end = MONDAY.plusDays(13)))
        assertEquals(listOf(FRIDAY, FRIDAY.plusWeeks(1)), week.trips.filter { it.legs.first().mode == Mode.TRAIN }.map { it.legs.first().segments.single().depart.toLocalDate() }.sorted())
        assertEquals(listOf("Snagov Bucharest $FRIDAY"), trains.asked.filter { "$FRIDAY" in it || "${FRIDAY.plusWeeks(1)}" in it })
    }

    @Test
    fun `a place that nothing is known to go to says so`() = runTest {
        val hvar = smallPlace("Hvar", "HR", 43.173, 16.441)
        val result = toVillage(Village(emptyList(), road = false), q = query { copy(origin = BUCHAREST, destination = hvar) })
        assertEquals(listOf("No bus, train or ferry to Hvar is known. Try a bigger town nearby and look for the rest yourself."), result.notes)
        // Its buses count as trains, so it needs them.
        val without = toVillage(Village(emptyList()), q = query { copy(destination = village, trains = false) })
        assertTrue(without.notes.any { it.startsWith("Only local buses, trains and ferries go to Snagov") })
    }

    @Test
    fun `a country's trains are expected once its own timetable is over`() = runTest {
        val monday = MONDAY.plusWeeks(2)
        val friday = monday.plusDays(4)
        val trains = object : TrainSource by FakeTrains(listOf(BUDAPEST), listOf(train(friday.minusWeeks(1), "07:00", "11:30")), last = monday.plusDays(40)) {
            override suspend fun lastDay(city: City, last: LocalDate) = if (city == ZAGREB) monday.plusDays(1) else last
        }
        val q = query { copy(start = monday, end = monday.plusDays(6)) }
        val result = Planner(FakeGround(emptyList()), FakeFlights(listOf(flight(friday, "18:00", "19:30"))), FakeFares(), trains).search(q)
        assertEquals(friday.minusWeeks(1), result.trips.single().legs.first().timesFrom)
        assertEquals("Trains in and around Zagreb after 19 January 2027 are only expected. Their timetables aren't out yet, so they're shown as they run in the week before.", result.notes.single())
    }

    @Test
    fun `trains also go on to where no FlixBus goes`() = runTest {
        val interlaken = City("int", "Interlaken", "CH", 46.686, 7.863)
        var asked = emptyList<City>()
        val trains = object : TrainSource by FakeTrains(emptyList(), emptyList()) {
            override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate): List<City> {
                if (!arriving) return emptyList()
                asked = among
                return among.filter { it.name == "Basel" }.map { it.copy(rideMinutes = 120) }
            }
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate) =
                listOf(train(FRIDAY, "14:00", "16:00").copy(from = "Basel SBB", to = "Interlaken Ost")).filter { day == FRIDAY && from.name == "Basel" && to == interlaken }
        }
        fun planner(ground: GroundSource) = Planner(ground, FakeFlights(listOf(flight(FRIDAY, "09:00", "10:30").copy(from = "ZAG", to = "BSL"))), FakeFares(), trains)
        val trip = planner(FakeGround(emptyList())).search(query { copy(destination = interlaken) }).trips.single()
        assertEquals("Basel" to "Interlaken Ost", trip.via to trip.legs.last().to)
        assertTrue(asked.any { it.name == "Zurich" } && asked.distinctBy { it.id }.size == asked.size)
        // Where FlixBus goes, too, its own city is the one that counts.
        val basel = City("bsl", "Basel", "CH", 47.55, 7.59, 150, 20.0, 900)
        val ground = object : GroundSource by FakeGround(emptyList()) {
            override suspend fun reachable(city: City) = if (city == interlaken) listOf(basel) else emptyList()
        }
        assertEquals("Basel", planner(ground).search(query { copy(destination = interlaken) }).trips.single().via)
        assertEquals(listOf(basel), asked.filter { it.name == "Basel" })
    }

    @Test
    fun `the destination can have its station outside, too, also without a flight`() = runTest {
        val ride = train(MONDAY, "08:00", "12:00").copy(to = "Chitila")
        val trains = FakeTrains(listOf(BUCHAREST), listOf(ride), stations = mapOf(BUCHAREST to Station(BUCHAREST.copy(name = "Chitila"), 10.0)))
        val trip = Planner(FakeGround(emptyList()), FakeFlights(emptyList()), FakeFares(), trains).search(query()).trips.single()
        assertEquals(listOf("Zagreb", "Chitila"), trip.legs.map { it.from })
        assertEquals("Bucharest" to ride.arrive, trip.legs.last().to to trip.legs.last().depart)
        assertEquals(31.0 + transferEstimate(10.0).pricePerPerson, trip.price(false), 1e-9)
    }

    @Test
    fun `a faraway airport serves its city, and one in between comes first`() = runTest {
        val paris = City("par", "Paris", "FR", 48.857, 2.352, 240, 20.0, 5000)
        val beauvais = City("bva", "Beauvais", "FR", 49.43, 2.08, 330, 20.0, 50)
        val rouen = City("rou", "Rouen", "FR", 49.443, 1.099, 200, 20.0, 400) // as far from Beauvais as Paris is
        fun hub(vararg cities: City) = Planner.hubs(cities.toList(), emptyList()).find { it.airport.iata == "BVA" }
        assertEquals(listOf(paris), hub(paris)?.stops?.map { it.city })
        assertNull(hub(rouen))
        assertEquals(115 to 20.5, transferEstimate(hub(paris)!!.stops.single().km, "BVA").let { it.minutes.toInt() to it.pricePerPerson })
        // Those near the airport still say where you change and how it compares with others.
        val mixed = hub(paris, beauvais)!!
        assertEquals(listOf(beauvais, paris), mixed.stops.map { it.city })
        assertEquals(Triple("Beauvais", 330, false), Triple(mixed.name, mixed.rideMinutes, mixed.isFar))
        assertEquals(listOf("Beauvais", "Paris"), mixed.stops.map { mixed.cityOf(it).name })
        // By train, the quickest station near the airport doesn't rule out the faraway city either.
        val slower = beauvais.copy(id = "bv2", name = "Clermont", lat = 49.38, lon = 2.41, rideMinutes = 400)
        assertEquals(listOf(beauvais, paris), Planner.hubs(listOf(paris, slower, beauvais), emptyList(), byTrain = true).single { it.airport.iata == "BVA" }.stops.map { it.city })
        // And those only for a faraway city don't take the place of others.
        assertEquals("BVA", Planner.hubs(listOf(paris, rouen, BUDAPEST), emptyList()).last().airport.iata)
        // Many cheap flights from them don't keep another one from being looked at.
        fun candidate(from: String, start: String, price: Double, hub: City) =
            Candidate(single(from, "OTP", FRIDAY, start, "23:00", price), Planner.hubs(listOf(hub), emptyList()).single { it.airport.iata == from })
        val barcelona = City("bcn", "Barcelona", "ES", 41.387, 2.170, 240, 20.0, 5000)
        val munich = City("muc", "Munich", "DE", 48.137, 11.575, 240, 20.0, 5000)
        val cheap = listOf("BVA" to paris, "GRO" to barcelona, "FMM" to munich).flatMap { (from, hub) -> listOf("18:00", "19:00").map { candidate(from, it, 20.0, hub) } }
        val dear = candidate("BUD", "18:00", 300.0, BUDAPEST)
        val few = query { copy(details = 6) }
        assertEquals(cheap.toSet(), Planner.shortlist(cheap + dear, few).toSet())
        assertEquals(setOf(dear) + cheap, Planner.shortlists(cheap + dear, few).toSet())
        // Nor do those with a train at both ends keep out one with a train at one end, but the best still come first.
        val twoTrains = cheap.map { it.copy(rideLast = dear.rideFirst) }
        assertEquals(twoTrains.toSet(), Planner.shortlist(twoTrains + dear, few).toSet())
        assertEquals(twoTrains.toSet() + dear, Planner.railShortlist(listOf(dear) + twoTrains, few).toSet())
        assertEquals(dear, Planner.railShortlist(listOf(dear) + twoTrains, few).last())
        val ground = object : GroundSource by FakeGround(emptyList()) {
            override suspend fun reachable(city: City) = if (city == ZAGREB) listOf(paris) else emptyList()
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int) = listOf(bus(FRIDAY, "07:30", "11:30").copy(to = "Paris Bercy")).filter { day == FRIDAY && to == paris }
        }
        fun flight(start: String) = flight(FRIDAY, start, "20:00").copy(from = "BVA")
        val trips = Planner(ground, FakeFlights(listOf(flight("15:30"), flight("17:00"))), FakeFares()).search(query { copy(delayMinutes = 45) }).trips
        // 4 h 40 min from the bus: 45 for a delay, 115 to Beauvais and 120 there.
        assertEquals(listOf("17:00"), trips.map { it.legs.single { leg -> leg.mode == Mode.FLIGHT }.depart.toLocalTime().toString() })
        assertEquals("Paris", trips.single().via)
        // Kiwi's page is short, so no question is about both kinds of airports.
        val asked = mutableListOf<Set<Boolean>>()
        val flights = object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int) = emptyList<Leg>().also { if (from.none { it.iata == "ZAG" }) asked += from.map { it.iata in Airports.far }.toSet() }
        }
        val both = object : GroundSource by ground {
            override suspend fun reachable(city: City) = if (city == ZAGREB) listOf(paris, BUDAPEST) else emptyList()
        }
        Planner(both, flights, FakeFares()).search(query())
        assertEquals(listOf(setOf(false), setOf(true)), asked)
    }

    @Test
    fun `buses are shown while trains are looked up, and only so many are`() = runTest {
        val days = (0L..6L).map { MONDAY.plusDays(it) }
        val cities = listOf(BUDAPEST, BUDAPEST.copy(id = "2", lat = 48.2, lon = 16.4), BUDAPEST.copy(id = "3", lat = 45.44, lon = 12.33), BUDAPEST.copy(id = "4", lat = 48.14, lon = 11.58))
        val trains = FakeTrains(cities, days.map { train(it, "07:00", "11:30") }, homeOnly = false)
        val flights = FakeFlights(days.flatMap { day -> listOf("BUD", "VIE", "VCE", "MUC").map { flight(day, "18:00", "19:30").copy(from = it) } })
        val early = mutableListOf<Pair<Step, List<Mode>>>()
        val result = Planner(FakeGround(listOf(bus(FRIDAY, "07:30", "12:20"))), flights, FakeFares(), trains)
            .search(query(), onPartial = { found, next -> early += next to found.trips.map { it.legs.first().mode } })
        assertEquals(listOf(Step.LONGER to listOf(Mode.BUS), Step.TRAINS to listOf(Mode.BUS)), early)
        assertEquals(20, trains.asked.size)
        assertEquals(21, result.trips.size)
    }

    @Test
    fun `on days without a train timetable, trains are expected to run as in the week before`() = runTest {
        val days = (0L..6L).map { MONDAY.plusDays(it) }
        suspend fun search(last: LocalDate): Pair<FakeTrains, Result> {
            val trains = FakeTrains(listOf(BUDAPEST), (-21L..6L).map { train(MONDAY.plusDays(it), "07:00", "11:30") }, last = last)
            return trains to Planner(FakeGround(emptyList()), FakeFlights(days.map { flight(it, "18:00", "19:30") }), FakeFares(), trains).search(query())
        }
        fun Result.byDay() = trips.sortedBy { it.depart }.map { trip -> trip.depart.toLocalDate() to trip.legs.first().timesFrom }
        val (some, partly) = search(MONDAY.plusDays(1))
        val before = listOf(null, null, MONDAY.minusDays(5), MONDAY.minusDays(4), FRIDAY.minusDays(21), MONDAY.minusDays(2), MONDAY.minusDays(1)) // Friday was New Year's Day, and Christmas before that
        assertEquals(days.zip(before), partly.byDay())
        assertEquals(days.zip(before).map { (day, like) -> like ?: day }.sorted(), some.asked.sorted())
        assertEquals(listOf(false, false, true, true, true, true, true), partly.trips.sortedBy { it.depart }.map { it.expected })
        assertEquals(listOf("Trains after 5 January 2027 are only expected. Their timetables aren't out yet, so they're shown as they run in the week before."), partly.notes)
        assertEquals(7, search(MONDAY.minusDays(1)).second.trips.count { it.expected })
        val (_, all) = search(days.last())
        assertEquals(days.map { it to null } to emptyList(), all.byDay() to all.notes)
    }

    @Test
    fun `several weeks share the timetable of one`() = runTest {
        val weeks = (0L..40L).map { MONDAY.plusWeeks(it) }
        val trains = FakeTrains(listOf(BUDAPEST), listOf(train(MONDAY, "07:00", "11:30")), last = MONDAY)
        val trips = Planner(FakeGround(emptyList()), FakeFlights(weeks.map { flight(it, "18:00", "19:30") }), FakeFares(), trains)
            .search(query { copy(end = weeks.last().plusDays(1), details = 200) }).trips
        assertEquals(weeks.filter { it != easter(2027).plusDays(1) }, trips.map { it.depart.toLocalDate() }.sorted()) // more than there may be searches
    }

    @Test
    fun `an expected train leaves half an hour more for the flight`() = runTest {
        suspend fun search(last: LocalDate, minutes: Long): Result {
            val start = at(FRIDAY, "13:30").plusMinutes(minutes)
            val flight = flight(FRIDAY, "18:00", "19:30").copy(depart = start, arrive = start.plusMinutes(90))
            return Planner(FakeGround(emptyList()), FakeFlights(listOf(flight)), FakeFares(), FakeTrains(listOf(BUDAPEST), listOf(-21L, 0L).map { train(FRIDAY.plusDays(it), "07:00", "11:30") }, last = last)).search(query())
        }
        suspend fun first(last: LocalDate) = (0L..180L step 5).first { search(last, it).trips.isNotEmpty() }
        val (known, expected) = first(FRIDAY) to first(MONDAY)
        assertEquals(known + 30, expected)
        // With less time than that, it's not even one of the tight trips.
        assertEquals(1 to 0, search(FRIDAY, known - 10).tight.size to search(MONDAY, expected - 10).tight.size)
    }

    @Test
    fun `the new timetable in December can't be foreseen`() = runTest {
        val last = LocalDate.of(2027, 3, 20)
        val now = LocalDate.of(2026, 12, 31).atTime(12, 0).atZone(CET).toInstant()
        suspend fun notes(start: LocalDate, change: Query.() -> Query = { this }): List<String> {
            val flights = FakeFlights((0L..6L).map { flight(start.plusDays(it), "18:00", "19:30") })
            return Planner(FakeGround(emptyList()), flights, FakeFares(), FakeTrains(listOf(BUDAPEST), emptyList(), last = last))
                .search(query { copy(start = start, end = start.plusDays(6), now = now, avoidNight = true).change() }).notes
        }
        // Nothing that you could change in the search would help, so there's no advice.
        val missing = "are missing: Transitous doesn't have the new yearly timetable yet."
        assertEquals(listOf("Trains on these dates $missing Search again from about 30 September 2027."), notes(LocalDate.of(2027, 12, 20)))
        assertEquals("Trains after 11 December 2027 $missing", notes(LocalDate.of(2027, 12, 8)) { copy(now = Instant.MIN) }.last())
        assertEquals(listOf("Nothing fits without travelling at night. Try allowing it, a longer ride or a night on the way."), notes(LocalDate.of(2027, 4, 5)))
    }

    @Test
    fun `buses are looked up only for days that could connect`() = runTest {
        suspend fun asked(start: String, end: String, change: Query.() -> Query): Set<LocalDate> {
            val ground = FakeGround(emptyList())
            Planner(ground, FakeFlights(listOf(flight(FRIDAY, start, end))), FakeFares()).search(query(change))
            return ground.asked.toSet()
        }
        val day = FRIDAY.minusDays(1)
        assertEquals(setOf(FRIDAY, day), asked("18:00", "19:30") { this })
        // Only a bus from the evening before gets there in time.
        assertEquals(setOf(day), asked("08:00", "09:30") { this })
        assertEquals(setOf(day, day.minusDays(1)), asked("08:00", "09:30") { copy(maxNights = 1) })
        assertEquals(setOf(day, day.minusDays(1)), asked("18:00", "19:30") { copy(minNights = 1, maxNights = 1) })
        assertEquals(setOf(FRIDAY), asked("18:00", "19:30") { copy(start = FRIDAY) })
    }

    @Test
    fun `a timetable that never fits is looked up once for workdays and once for weekends`() = runTest {
        val days = (0L..6L).map { MONDAY.plusDays(it) }
        // The train arrives after the flight has left, except that on Wednesday there's a later flight.
        val trains = FakeTrains(listOf(BUDAPEST), days.map { train(it, "09:00", "13:30") })
        val flights = FakeFlights(days.map { flight(it, "12:00", "13:30") } + flight(MONDAY.plusDays(2), "20:00", "21:30"))
        val trip = Planner(FakeGround(emptyList()), flights, FakeFares(), trains).search(query()).trips.single()
        assertEquals(MONDAY.plusDays(2), trip.depart.toLocalDate())
        assertEquals(listOf(MONDAY, MONDAY.plusDays(2), MONDAY.plusDays(5)), trains.asked.sorted())
    }

    @Test
    fun `only a sleeper may run longer than the longest ride`() = runTest {
        val flights = FakeFlights(listOf(flight(FRIDAY, "14:00", "15:30")))
        suspend fun by(sleeper: Boolean) = Planner(FakeGround(emptyList()), flights, FakeFares(), FakeTrains(
            listOf(BUDAPEST.copy(overnight = sleeper)), (0L..6L).map { train(MONDAY.plusDays(it), "20:00", "08:00", sleeper, 1) },
        )).search(query()).trips
        assertEquals(0, by(sleeper = true).single().nights)
        assertTrue(by(sleeper = false).isEmpty())
    }

    @Test
    fun `night is from 1 to 5 in the morning`() {
        fun night(from: String, to: String, days: Long = 0) = bus(FRIDAY, from, to).let { it.copy(arrive = it.arrive.plusDays(days)) }.atNight
        assertTrue(night("23:00", "01:01", 1) && night("04:59", "09:00") && night("02:00", "03:00") && night("22:00", "07:00", 1))
        assertTrue(!night("23:00", "01:00", 1) && !night("05:00", "09:00") && !night("08:00", "20:00"))
    }

    @Test
    fun `avoiding the night drops night rides, early flights and late arrivals, but not a night in a city`() = runTest {
        val next = FRIDAY.plusDays(1)
        val nightBus = bus(FRIDAY, "23:50", "04:50").let { it.copy(arrive = it.arrive.plusDays(1)) }
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"), nightBus)
        val late = flight(FRIDAY, "22:30", "00:20").let { it.copy(arrive = it.arrive.plusDays(1)) } // in the city after 1:00
        val flights = listOf(
            flight(FRIDAY, "18:00", "19:30"), late, flight(next, "06:30", "08:00"), flight(next, "11:00", "12:30"),
        )
        suspend fun found(avoid: Boolean) = search(rides, flights, q = query { copy(maxNights = 1, avoidNight = avoid) }).trips
            .map { "${it.legs[0].depart.toLocalTime()} ${it.legs[2].depart.toLocalTime()} ${it.nights}" }.toSet()
        assertEquals(setOf("07:30 18:00 0", "07:30 11:00 1"), found(avoid = true))
        assertTrue(found(avoid = false).containsAll(listOf("07:30 22:30 0", "07:30 06:30 1", "23:50 11:00 0")))
    }

    @Test
    fun `night flights don't take the place of day flights`() = runTest {
        val cheap = (1..5).map { flight(FRIDAY, "0$it:30", "06:30", price = 10.0) }
        val q = query { copy(details = 1, avoidNight = true) }
        assertEquals(1, search(listOf(bus(FRIDAY, "07:30", "12:20")), cheap + flight(FRIDAY, "18:00", "19:30"), q = q).trips.size)
        assertTrue("night" in search(listOf(bus(FRIDAY, "07:30", "12:20")), cheap, q = q).notes.single())
    }

    @Test
    fun `flights that can't fit the dates don't take the place of others`() = runTest {
        val saturday = FRIDAY.plusDays(1)
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"), bus(saturday, "07:30", "12:20"))
        val good = flight(saturday, "18:00", "19:30")
        // No bus leaves after Friday 16:00 and still makes these.
        val early = (1..5).map { flight(FRIDAY, "1$it:30", "20:00", price = 10.0) }
        val weekend = query { copy(details = 1, weekendOnly = true) }
        assertEquals(saturday, search(rides, early + good, q = weekend).trips.single().depart.toLocalDate())
        // The first day is too short for a bus before a morning flight.
        val first = (1..5).map { flight(FRIDAY, "0$it:30", "10:00", price = 10.0) }
        assertEquals(1, search(rides, first + good, q = query { copy(details = 1, start = FRIDAY) }).trips.size)
    }

    @Test
    fun `one flight from two sources takes one place`() = runTest {
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"))
        val flights = listOf(flight(FRIDAY, "18:00", "19:30", 12.0), flight(FRIDAY, "20:00", "21:30", 13.0), flight(FRIDAY, "22:00", "23:30", 14.0))
        val cheaper = flights.map { it.copy(fare = it.fare - 2, number = "") }
        val trips = search(rides, flights, cheaper, q = query { copy(details = 3) }).trips // two places for each layover city
        assertEquals(listOf(10.0, 11.0), trips.map { t -> t.legs.single { it.mode == Mode.FLIGHT }.fare }.sorted())
    }

    private val lisbon = City("lis", "Lisbon", "PT", 38.722, -9.139, 150, 8.0, 900)
    private val coimbra = City("coi", "Coimbra", "PT", 40.211, -8.429)

    /** Buses from Zagreb to Budapest and from Lisbon to Coimbra, which has no airport. */
    private inner class BothEnds(val there: List<Leg>, val onward: List<Leg>) : GroundSource {
        override suspend fun findCities(text: String) = emptyList<City>()
        override suspend fun reachable(city: City) = if (city == ZAGREB) listOf(BUDAPEST) else listOf(lisbon)
        override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int) =
            (if (from == ZAGREB && to == BUDAPEST) there else if (from == lisbon && to == coimbra) onward else emptyList()).filter { it.depart.toLocalDate() == day }
        override suspend fun again(ride: Leg, adults: Int) = null
    }

    @Test
    fun `a ride at both ends reaches a city without an airport`() = runTest {
        val next = FRIDAY.plusDays(1)
        fun onward(day: LocalDate, start: String, end: String, price: Double) = bus(day, start, end, price).copy(from = "Lisbon", to = "Coimbra")
        val ground = BothEnds(
            listOf(bus(FRIDAY, "06:00", "10:50"), bus(FRIDAY, "07:30", "12:20"), bus(FRIDAY, "08:00", "12:50", 30.0), bus(FRIDAY.minusDays(1), "07:30", "12:20")),
            listOf(onward(FRIDAY, "22:50", "23:55", 8.0), onward(next, "09:00", "11:30", 6.0), onward(next, "10:00", "12:30", 6.0)),
        )
        val flights = FakeFlights(listOf(flight(FRIDAY, "17:00", "21:00").copy(to = "LIS")))
        suspend fun find(change: Query.() -> Query, steps: MutableList<Step> = mutableListOf()) =
            Planner(ground, flights, FakeFares()).search(query { copy(destination = coimbra).change() }, { steps += it }).trips

        val steps = mutableListOf<Step>()
        val trips = find({ this }, steps)
        assertTrue(Step.LONGER in steps)
        // 6:00 costs the same as 7:30 but takes longer.
        assertEquals(setOf("07:30" to 0, "08:00" to 0), trips.map { "${it.depart.toLocalTime()}" to it.nights }.toSet())
        assertEquals(listOf(Mode.BUS, Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER, Mode.BUS), trips.first().legs.map { it.mode })
        assertEquals("Budapest and Lisbon", trips.first().via)
        // One night in all, here or there, but not both.
        val one = find({ copy(minNights = 1, maxNights = 1) })
        assertEquals(setOf(listOf(1, 0), listOf(0, 1)), one.map { t -> t.stays.map { it.nights } }.toSet())
        for (trip in one.filter { it.stays[1].nights == 1 }) { // the wait in Budapest counts, the night in Lisbon doesn't
            assertEquals(Duration.between(trip.depart, trip.legs[3].arrive) + trip.legs[4].duration, trip.travelTime)
        }
        for (trip in one.filter { it.stays[0].nights == 1 }) { // and the other way round
            assertEquals(trip.legs[0].duration + Duration.between(trip.legs[1].depart, trip.arrive), trip.travelTime)
        }
        assertEquals(setOf(0, 1, 2), find({ copy(maxNights = 2) }).map { it.nights }.toSet())
    }

    @Test
    fun `where no bus goes, trains serve both ends, one search at a time`() = runTest {
        val days = (0L..6L).map { MONDAY.plusDays(it) }
        val trains = object : TrainSource {
            var running = 0
            var asked = 0
            override suspend fun lastDay(q: Query) = q.end
            override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate) = listOf(if (arriving) lisbon else BUDAPEST)
            override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate): List<Leg> {
                assertEquals(1, ++running)
                asked++
                delay(1000)
                running--
                return listOf(if (to == BUDAPEST) train(day, "07:30", "12:20") else train(day, "22:50", "23:55").copy(from = "Lisbon", to = "Coimbra"))
            }
        }
        val flights = FakeFlights(days.map { flight(it, "17:00", "21:00").copy(to = "LIS") })
        val trips = Planner(FakeGround(emptyList(), SourceException("FlixBus is busy")), flights, FakeFares(), trains).search(query { copy(destination = coimbra) }).trips
        assertTrue(trips.isNotEmpty() && trips.all { t -> t.legs.count { it.mode == Mode.TRAIN } == 2 })
        assertTrue(trains.asked <= 20)
    }

    @Test
    fun `flights with a change from another city are tried after the first trips are shown`() = runTest {
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"))
        val changing = flight(FRIDAY, "18:00", "22:30").copy(changes = 1)
        assertEquals("Budapest", search(rides, listOf(changing)).trips.single().via)
        // However many others there are, as those may all cost more.
        val dear = (17..21).map { flight(FRIDAY, "$it:00", "23:00", price = 200.0) }
        val early = mutableListOf<Pair<Step, Int>>()
        val all = Planner(FakeGround(rides + bus(FRIDAY, "06:30", "11:20")), FakeFlights(dear + changing), FakeFares())
            .search(query(), onPartial = { found, next -> early += next to found.trips.size }).trips
        assertEquals(listOf(Step.LONGER to 10), early)
        assertEquals(10 to 2, all.count { it.price(false) > 200 } to all.count { it.legs.any { leg -> leg.changes == 1 } })
        // With enough others, one that can only be dearer and slower than those isn't worth looking up buses for.
        val hub = Hub(Airports["BUD"]!!, listOf(Hub.Stop(BUDAPEST, 15.0)))
        fun worth(price: Double, end: String) = Planner.couldBeat(Candidate(flight(FRIDAY, "18:00", end, price), hub), listOf(trip(60.0, 10)), query())
        assertEquals(listOf(true, true, false), listOf(worth(30.0, "23:59"), worth(100.0, "20:00"), worth(100.0, "23:59")))
        assertFalse(worth(100.0, "21:30")) // under 10 hours only without the time at the airports
        assertTrue(Planner.couldBeat(Candidate(flight(FRIDAY, "18:00", "23:59", 100.0), hub), listOf(trip(60.0, 10)), query { copy(maxNights = 1) })) // none with a night yet
        // And never from an airport that wasn't asked for.
        val elsewhere = object : FlightSource {
            override suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean) = emptyList<Leg>()
            override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int) = listOf(changing.copy(from = "TSF"), changing.copy(to = "SOF"))
            override suspend fun cheapestOfOthers(from: List<Airport>, to: List<Airport>, q: Query) = emptyList<Leg>()
            override suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query) = emptyList<Leg>()
            override suspend fun together(leg: Leg, q: Query) = null
            override suspend fun again(leg: Leg, q: Query) = null
        }
        assertTrue(Planner(FakeGround(rides), elsewhere, FakeFares()).search(query()).trips.isEmpty())
    }

    @Test
    fun `flights are booked one by one if that's cheaper and there's time to change`() = runTest {
        val first = single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0)
        val second = single("BGY", "OTP", FRIDAY, "16:00", "18:10", 48.0)
        fun kiwi(vararg flights: Leg) = booked(flights.map { it.copy(number = "FR1", segments = it.segments.map { s -> s.copy(number = "FR1") }) })
            .copy(fare = 133.0, url = "kiwi", tickets = emptyList())
        suspend fun leg(offer: Leg, vararg fares: Leg) = search(emptyList(), listOf(offer), fares.toList()).trips.map { t -> t.legs.single { it.mode == Mode.FLIGHT } }.single()
        val cheaper = leg(kiwi(first, second), first, second)
        assertEquals(93.0 to Offer(133.0, "kiwi"), cheaper.fare to cheaper.together)
        assertEquals(listOf("ZAG-BGY FR1 45.0", "BGY-OTP FR1 48.0"), cheaper.tickets.map { "${it.from}-${it.to} ${it.number} ${it.fare}" })
        // Kiwi stays where one of the fares isn't known, both together cost more, or 15 minutes of slack and 2 hours at the airport don't fit.
        val soon = single("BGY", "OTP", FRIDAY, "14:34", "16:44", 48.0)
        for ((offer, fares) in listOf(kiwi(first, second) to listOf(first), kiwi(first, second) to listOf(first, second.copy(fare = 90.0)), kiwi(first, soon) to listOf(first, soon))) {
            val same = leg(offer, *fares.toTypedArray())
            assertEquals(Triple(133.0, "kiwi", emptyList<Leg>()), Triple(same.fare, same.url, same.tickets))
        }
    }

    @Test
    fun `flights that change airports are booked one by one if there's time for the way between them, too`() = runTest {
        val first = single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0)
        // 15 minutes of slack and 2 hours at the airport, 2 h 20 min for the way and 45 minutes in case that's late.
        assertEquals(320, query().changeMinutes("BGY", "MXP"))
        for (carrier in listOf("Ryanair", "Wizz Air")) {
            suspend fun find(start: String): Result {
                val second = single("MXP", "OTP", FRIDAY, start, "22:10", 48.0, carrier)
                val offer = booked(listOf(first, second)).copy(fare = 133.0, url = "kiwi", tickets = emptyList())
                val (fares, singles) = listOf(first, second).partition { it.segments.single().isRyanair }
                return search(emptyList(), listOf(offer) + singles, fares)
            }
            val split = find("17:40").trips.single()
            assertEquals(Triple(93.0, Offer(133.0, "kiwi"), listOf("BGY", "MXP")), split.flight.let { Triple(it.fare, it.together, listOf(it.tickets[0].to, it.tickets[1].from)) })
            assertEquals(20.0, split.airportRides)
            // With a minute less it's tight, and with less than an hour besides the way and its delay, only Kiwi's booking is left.
            val soon = find("17:39")
            assertEquals(listOf(133.0 to 0), soon.trips.map { it.flight.fare to it.flight.tickets.size })
            assertEquals(listOf(Squeeze("BGY", Duration.ofMinutes(319), Duration.ofMinutes(320), change = true, next = "MXP")), soon.tight.single().squeezes)
            assertEquals(1 to 1, find("16:25").let { it.trips.size to it.tight.size })
            assertEquals(1 to 0, find("16:24").let { it.trips.size to it.tight.size })
        }
    }

    @Test
    fun `Ryanair flights get Ryanair's own price, even if they aren't the cheapest of the day`() = runTest {
        fun kiwi(start: String, end: String, price: Double, carrier: String = "Ryanair") =
            single("BUD", "OTP", FRIDAY, start, end, price, carrier).let { it.copy(url = "kiwi", number = "FR2", segments = it.segments.map { s -> s.copy(number = "FR2") }) }
        val cheapest = single("BUD", "OTP", FRIDAY, "17:00", "18:30", 20.0)
        val later = single("BUD", "OTP", FRIDAY, "19:00", "20:30", 26.0)
        val fares = FakeFares(listOf(cheapest), listOf(later, single("BUD", "OTP", FRIDAY, "21:00", "22:30", 40.0)))
        val offers = listOf(kiwi("17:00", "18:30", 24.0), kiwi("19:00", "20:30", 31.0), kiwi("21:00", "22:30", 35.0), kiwi("18:00", "19:30", 33.0), kiwi("20:00", "21:30", 30.0, "Wizz Air"))
        val trips = Planner(FakeGround(listOf(bus(FRIDAY, "07:30", "12:20"))), FakeFlights(offers), fares).search(query { copy(details = 20) }).trips
        assertEquals(
            listOf("17:00 20.0 FR2 ", "18:00 33.0 FR2 kiwi", "19:00 26.0 FR2 ", "20:00 30.0 FR2 kiwi", "21:00 35.0 FR2 kiwi"), // unless Kiwi is cheaper, or has the only price
            trips.map { t -> t.legs.single { it.mode == Mode.FLIGHT } }.sortedBy { it.depart }.map { "${it.depart.toLocalTime()} ${it.fare} ${it.number} ${it.url}" },
        )
        // Only for its own flights, and not for those that are known already.
        assertEquals(setOf("BUD-OTP 18:00", "BUD-OTP 19:00", "BUD-OTP 21:00"), fares.asked.toSet())
    }

    @Test
    fun `a Ryanair flight that isn't the cheapest of the day can be booked by itself, too`() = runTest {
        val first = single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0)
        val second = single("BGY", "OTP", FRIDAY, "16:00", "18:10", 52.0)
        val offer = booked(listOf(first, second)).copy(fare = 133.0, url = "kiwi", tickets = emptyList())
        val fares = FakeFares(listOf(first, single("BGY", "OTP", FRIDAY, "10:45", "13:55", 51.0)), listOf(second))
        val leg = Planner(FakeGround(emptyList()), FakeFlights(listOf(offer)), fares).search(query()).trips.single().legs.single { it.mode == Mode.FLIGHT }
        assertEquals(Triple(97.0, Offer(133.0, "kiwi"), listOf(45.0, 52.0)), Triple(leg.fare, leg.together, leg.tickets.map { it.fare }))
    }

    @Test
    fun `flights that Kiwi doesn't list are joined, and Kiwi is asked for its price`() = runTest {
        val fares = listOf(
            single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0), single("BGY", "OTP", FRIDAY, "16:00", "18:10", 48.0),
            single("BGY", "OTP", FRIDAY, "13:00", "15:10", 5.0), single("ZAG", "MLA", FRIDAY, "09:00", "11:00", 1.0), // too soon, and no way on
        )
        suspend fun leg(kiwi: FakeFlights) = Planner(FakeGround(emptyList()), kiwi, FakeFares(fares)).search(query()).trips.single().legs.single { it.mode == Mode.FLIGHT }
        val dearer = FakeFlights(emptyList(), offer = Offer(133.0, "kiwi"))
        assertEquals(Offer(133.0, "kiwi") to 93.0, leg(dearer).let { it.together to it.fare })
        assertEquals(listOf("ZAG-OTP"), dearer.priced.map { "${it.from}-${it.to}" })
        assertEquals(null to 2, leg(FakeFlights(emptyList())).let { it.together to it.tickets.size })
        // If Kiwi is cheaper after all, that's the way to book.
        assertEquals(listOf(80.0, "kiwi", 0), leg(FakeFlights(emptyList(), offer = Offer(80.0, "kiwi"))).let { listOf(it.fare, it.url, it.tickets.size) })
    }

    @Test
    fun `an hour between two flights at the same airport is enough for a tight trip`() = runTest {
        val first = single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0)
        fun onward(start: String, end: String, price: Double) = single("BGY", "OTP", FRIDAY, start, end, price)
        val usual = onward("14:35", "16:45", 48.0)
        suspend fun find(vararg fares: Leg, offer: Offer? = null) =
            Planner(FakeGround(emptyList()), FakeFlights(emptyList(), offer = offer), FakeFares(fares.toList())).search(query())
        val both = find(first, usual, onward("13:20", "15:30", 20.0), onward("13:19", "15:29", 5.0))
        assertEquals(listOf(usual.depart), both.trips.map { it.flight.tickets[1].depart })
        assertEquals(listOf(Squeeze("BGY", Duration.ofMinutes(60), Duration.ofMinutes(135), change = true)), both.tight.single().squeezes)
        assertEquals(65.0, both.tight.single().flight.fare)
        // A little cheaper or quicker isn't worth it, but it may be the only way.
        assertTrue(find(first, usual, onward("14:20", "16:30", 45.0)).tight.isEmpty())
        assertEquals(listOf(0, 1), find(first, onward("13:20", "15:30", 90.0)).let { listOf(it.trips.size, it.tight.size) })
        // Booked together, a missed flight is Kiwi's problem. So if that costs no more, there's nothing tight about it.
        val together = find(first, onward("13:20", "15:30", 20.0), offer = Offer(60.0, "kiwi"))
        assertEquals(listOf(60.0) to 0, together.trips.map { it.flight.fare } to together.tight.size)
    }

    @Test
    fun `with an hour at the airport, an hour and a quarter is enough to change`() = runTest {
        val first = single("ZAG", "BGY", FRIDAY, "11:05", "12:20", 45.0)
        suspend fun find(start: String) =
            search(emptyList(), emptyList(), listOf(first, single("BGY", "OTP", FRIDAY, start, "15:45", 20.0)), query { copy(airportMinutes = 60) })
        assertEquals(1 to 0, find("13:35").let { it.trips.size to it.tight.size })
        assertEquals(0 to 1, find("13:34").let { it.trips.size to it.tight.size })
    }

    @Test
    fun `Kiwi's booking stays where its flights leave too little time to book them one by one`() = runTest {
        val flights = listOf(single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 30.0), single("FMM", "OTP", FRIDAY, "11:05", "12:55", 40.0))
        fun offer(carrier: String) = booked(flights.map { f -> f.copy(carrier = carrier, segments = f.segments.map { it.copy(carrier = carrier) }) }).copy(fare = 120.0, url = "kiwi", tickets = emptyList())
        for ((offer, singles, fares) in listOf(
            Triple(offer("Ryanair"), emptyList<Leg>(), flights),
            Triple(offer("Wizz Air"), flights, emptyList()), // looked up one by one on Kiwi
        )) {
            val result = search(emptyList(), listOf(offer) + singles, fares)
            assertEquals(listOf(120.0 to 0), result.trips.map { it.flight.fare to it.flight.tickets.size })
            assertEquals(listOf(Triple(70.0, 2, Duration.ofMinutes(130))), result.tight.map { Triple(it.flight.fare, it.flight.tickets.size, it.squeezes.single().time) })
        }
    }

    @Test
    fun `half an hour less at the airport is tight, too`() = runTest {
        // Arrives 12:20 and needs about 45 minutes to the airport, so 45 minutes of slack and 90 there end before 15:25.
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"))
        val result = search(rides, listOf(flight(FRIDAY, "15:25", "16:55", 20.0), flight(FRIDAY, "21:00", "22:30", 30.0), flight(FRIDAY, "14:30", "16:00", 1.0)))
        assertEquals(listOf(30.0), result.trips.map { it.flight.fare })
        val squeeze = result.tight.single().also { assertEquals(20.0, it.flight.fare) }.squeezes.single()
        assertEquals(listOf("BUD", Duration.ofMinutes(165), false), listOf(squeeze.airport, squeeze.usual, squeeze.change))
        assertTrue(squeeze.time in Duration.ofMinutes(135)..Duration.ofMinutes(164))
        // The time that's asked for decides what's tight, and an hour is the least.
        assertEquals(listOf(90L, 60L, 60L), listOf(120L, 75L, 60L).map { query { copy(airportMinutes = it) }.tight.airportMinutes })
        val quick = search(rides, listOf(flight(FRIDAY, "15:25", "16:55", 20.0)), q = query { copy(airportMinutes = 90) })
        assertEquals(1 to 0, quick.trips.size to quick.tight.size)
        // A flight just after 5 in the morning needs less time there, or a trip at night.
        val early = listOf(flight(FRIDAY, "07:10", "08:40").copy(from = "ZAG", to = "OTP"))
        val day = search(emptyList(), early, q = query { copy(avoidNight = true) })
        assertEquals(listOf(0, 1), listOf(day.trips.size, day.tight.size))
    }

    @Test
    fun `tight trips have to be clearly better than those with as many nights`() {
        val usual = listOf(trip(100.0, 10), trip(50.0, 10, nights = 1))
        fun worth(vararg tight: Trip) = worthIt(tight.toList(), usual, wizzClub = false).map { it.price(false) }
        assertEquals(listOf(94.0), worth(trip(94.0, 10), trip(94.0, 11)))
        assertTrue(worth(trip(96.0, 10)).isEmpty()) // hardly cheaper
        assertEquals(listOf(110.0), worth(trip(110.0, 9), trip(120.0, 9)))
        assertEquals(listOf(200.0), worth(trip(200.0, 30, nights = 2), trip(60.0, 12, nights = 1)))
        // The best few to show, each flight once for as many nights.
        fun flying(price: Double, day: LocalDate, end: String, nights: Int = 0) =
            trip(price, 1, at(day, "08:00"), nights).let { it.copy(legs = it.legs + Leg(Mode.FLIGHT, "ZAG", "BGY", at(day, "12:00"), at(day, end), 0.0)) }
        // Quicker alone isn't enough if it costs more than the time is worth.
        fun shown(price: Double, hours: Long, value: Double) = rankTight(listOf(trip(price, hours)), usual, value, wizzClub = false).size
        assertEquals(listOf(0, 1, 1, 0), listOf(shown(150.0, 9, 20.0), shown(150.0, 9, 60.0), shown(90.0, 20, 20.0), shown(97.0, 20, 20.0)))
        fun best(vararg tight: Trip) = rankTight(tight.toList(), emptyList(), 10.0, wizzClub = false).map { it.price(false) }
        assertEquals(listOf(60.0, 65.0, 80.0), best(flying(80.0, FRIDAY, "13:00"), flying(70.0, FRIDAY.plusDays(1), "15:00"), flying(65.0, FRIDAY, "13:00", nights = 1), flying(60.0, FRIDAY, "13:00", nights = 2)))
        val slower = Leg(Mode.TRANSFER, "BGY", "Bergamo", at(FRIDAY, "13:30"), at(FRIDAY, "17:00"), 0.0)
        assertEquals(listOf(80.0), best(flying(80.0, FRIDAY, "13:00"), flying(75.0, FRIDAY, "13:00").let { it.copy(legs = it.legs + slower) }))
    }

    @Test
    fun `every weekend keeps its own best way through a city`() = runTest {
        fun weekend(friday: LocalDate, price: Double) = listOf(
            single("ZAG", "BGY", friday, "18:40", "19:55", price), single("BGY", "OTP", friday.plusDays(1), "15:35", "17:45", 50.0),
        )
        val result = search(emptyList(), emptyList(), weekend(FRIDAY, 40.0) + weekend(FRIDAY.plusDays(7), 70.0), query { copy(end = FRIDAY.plusDays(9), maxNights = 1, weekendOnly = true) })
        assertEquals(mapOf(FRIDAY to 90.0, FRIDAY.plusDays(7) to 120.0), result.trips.associate { it.depart.toLocalDate() to it.flights.sumOf { f -> f.fare } })
    }

    @Test
    fun `a search has weekends or weeks, and each can be searched alone`() = runTest {
        val q = query { copy(start = FRIDAY.plusDays(1), end = FRIDAY.plusDays(8), maxNights = 2) }
        assertEquals(listOf(FRIDAY.plusDays(1)..FRIDAY.plusDays(2), FRIDAY.plusDays(3)..FRIDAY.plusDays(8)), q.periods)
        val weekends = q.copy(weekendOnly = true)
        assertEquals(listOf(FRIDAY.plusDays(1)..FRIDAY.plusDays(2), FRIDAY.plusDays(7)..FRIDAY.plusDays(8)), weekends.periods)
        assertEquals(weekends.periods.last(), weekends.only(weekends.periods.last()).let { it.start..it.end })
        // Trips leave within the week, but may arrive after it.
        val week = q.only(q.periods.first())
        assertEquals(FRIDAY.plusDays(5), week.end)
        val flights = (1L..3L).map { flight(FRIDAY.plusDays(it), "10:00", "12:00", 30.0 + it).copy(from = "ZAG", to = "OTP") }
        assertEquals(listOf(31.0, 32.0), search(emptyList(), flights, q = week).trips.map { it.flight.fare }.sorted())
    }

    @Test
    fun `two results become one with the cheaper offers`() {
        val old = Instant.parse("2026-12-28T08:00:00Z")
        val later = trip(80.0, 9, at(FRIDAY.plusDays(7), "08:00"))
        val one = Result(listOf(trip(50.0, 10), later), listOf("a"), old..old.plusSeconds(5), listOf(trip(20.0, 8)))
        val sum = one + Result(listOf(trip(45.0, 10), trip(40.0, 12)), listOf("b", "a"), old.plusSeconds(9)..old.plusSeconds(9), listOf(trip(25.0, 8)))
        assertEquals(listOf(45.0, 80.0, 40.0) to listOf(20.0), sum.trips.map { it.price(false) } to sum.tight.map { it.price(false) })
        assertEquals(listOf("a", "b") to old..old.plusSeconds(9), sum.notes to sum.checked)
        assertEquals(old..old.plusSeconds(5), (one + Result(emptyList(), emptyList())).checked)
        val next = FRIDAY.plusDays(7)..FRIDAY.plusDays(9)
        assertEquals(listOf(later) to 0, one.only(next).let { it.trips to it.tight.size })
        assertEquals(listOf(50.0) to 1, one.without(next).let { r -> r.trips.map { it.price(false) } to r.tight.size })
        // Without any trips, there are no prices either.
        assertEquals(listOf(one.checked, null), listOf(one.without(next), one.only(next).without(next)).map { it.checked })
    }

    @Test
    fun `other airlines' flights are priced one by one only if that could make a best trip`() = runTest {
        val first = single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 40.0)
        val second = single("FMM", "BBU", FRIDAY, "13:25", "16:35", 65.4, "Wizz Air Malta") // 60 without Kiwi's fee
        val offer = booked(listOf(first, second)).copy(fare = 140.0, url = "kiwi", tickets = emptyList())
        suspend fun leg(offer: Leg, vararg others: Leg) =
            search(emptyList(), listOf(offer, second) + others, listOf(first)).trips.map { t -> t.legs.single { it.mode == Mode.FLIGHT } }.single { it.changes == 1 }
        val split = leg(offer)
        assertEquals(Triple(100, 90, Offer(140.0, "kiwi")), Triple(split.ownFare.roundToInt(), split.price(1, wizzClub = true).roundToInt(), split.together))
        // Another trip is quicker and cheaper than these two could ever be.
        val better = single("ZAG", "BBU", FRIDAY, "10:00", "12:00", 90.0, "Croatia Airlines")
        assertEquals(140.0 to 0, leg(offer, better).let { it.fare to it.tickets.size })
        // Some airlines sell both flights on one ticket.
        val ticket = offer.copy(segments = offer.segments.map { it.copy(carrier = "Lufthansa") })
        assertEquals(140.0 to 0, leg(ticket).let { it.fare to it.tickets.size })
    }

    @Test
    fun `a night in the city between two flights`() = runTest {
        val fares = listOf(single("ZAG", "BGY", FRIDAY, "18:40", "19:55", 40.0), single("BGY", "OTP", FRIDAY.plusDays(1), "15:35", "17:45", 50.0))
        assertTrue(search(emptyList(), emptyList(), fares).trips.isEmpty())
        val trip = search(emptyList(), emptyList(), fares, query { copy(maxNights = 1) }).trips.single()
        assertEquals(listOf(Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER, Mode.TRANSFER, Mode.FLIGHT, Mode.TRANSFER), trip.legs.map { it.mode })
        assertEquals("Bergamo" to 1, trip.stays.single().let { it.city to it.nights })
        assertEquals(listOf("IT", "CH"), listOf(trip.stays.single().country, Airports["BSL"]?.cityCountry))
        assertEquals(listOf("BGY" to "Bergamo", "Bergamo" to "BGY"), trip.legs.subList(2, 4).map { it.from to it.to })
        assertEquals(moving(trip), trip.travelTime)
        assertTrue(trip.elapsed > Duration.ofHours(24))
        // Not when the night is kept free of travel and the second flight leaves at 6.
        val early = listOf(fares[0], single("BGY", "OTP", FRIDAY.plusDays(1), "06:00", "08:10", 50.0))
        assertEquals(listOf(1, 0), listOf(false, true).map { search(emptyList(), emptyList(), early, query { copy(maxNights = 1, avoidNight = it) }).trips.size })
    }

    @Test
    fun `one of the flights around a night can be another airline's`() = runTest {
        suspend fun best(kiwi: Leg, vararg ryanair: Leg, nights: Int = 1): Trip? =
            search(emptyList(), listOf(kiwi), ryanair.toList(), query { copy(maxNights = nights) }).trips.minByOrNull { it.price(false) }
        val saturday = FRIDAY.plusDays(1)
        val onward = single("FMM", "BBU", saturday, "14:10", "17:25", 54.0, "Wizz Air Malta")
        val trip = best(onward, single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 30.0))
        assertEquals(listOf("ZAG" to "FMM", "FMM" to "BBU") to 1, trip?.flights?.map { it.from to it.to } to trip?.nights)
        assertEquals(84.0, trip?.flights?.sumOf { it.fare })
        // Or the first one, where only the second is Ryanair's.
        val first = single("ZAG", "BLQ", FRIDAY, "12:00", "13:10", 60.0, "Croatia Airlines")
        val back = single("OTP", "BLQ", FRIDAY, "18:00", "19:10", 20.0) // Ryanair flies this way, so it flies the other one, too
        assertEquals(listOf("Croatia Airlines", "Ryanair"), best(first, back, single("BLQ", "OTP", saturday, "15:00", "18:00", 25.0))?.flights?.map { it.carrier })
        // Never from an airport that's too far from home, even if Kiwi offers it.
        assertEquals(null, best(first.copy(from = "SPU"), back, single("BLQ", "OTP", saturday, "15:00", "18:00", 25.0)))
        // The town takes a bus, even if FlixBus's stop is next to the airport.
        val ground = object : GroundSource by FakeGround(emptyList()) {
            override suspend fun findCities(text: String) = Airports["FMM"]!!.let { listOf(City("fmm", "Memmingen", "DE", it.lat + 0.01, it.lon)) }
        }
        val rides = Planner(ground, FakeFlights(listOf(onward)), FakeFares(listOf(single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 30.0)))).search(query { copy(maxNights = 1) })
            .trips.single().legs.subList(2, 4)
        assertEquals(listOf(2.0 to 20L, 2.0 to 20L), rides.map { it.fare to it.duration.toMinutes() })
        // Without a night, there's nothing to look for.
        assertEquals(null, best(onward, single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 30.0), nights = 0))
    }

    @Test
    fun `flights from home don't take the place of those that a bus could connect`() = runTest {
        val fromHome = (6..20).map { flight(FRIDAY, "%02d:00".format(it), "23:00", 1.0).copy(from = "ZAG", to = "OTP") }
        val trips = search(listOf(bus(FRIDAY, "07:30", "12:20")), fromHome + flight(FRIDAY, "18:00", "19:30", 90.0), q = query { copy(details = 3) }).trips
        assertEquals(1, trips.count { it.via == "Budapest" })
    }

    /** A direct flight from home that takes two hours. */
    private fun fromHome(day: LocalDate, hour: Int, price: Double, hours: Int = 2) =
        single("ZAG", "OTP", day, "%02d:00".format(hour), "%02d:00".format(hour + hours), price, "Croatia Airlines")

    @Test
    fun `if the cheapest flights of a week fill a page, each day gets a page of its own`() = runTest {
        val monday = (6..20).map { fromHome(MONDAY, it, 40.0) }
        val asked = mutableListOf<LocalDate>()
        fun kiwi(week: List<Leg>, fails: LocalDate? = null) = object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query) = week
            override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int): List<Leg> {
                if (changes == 0 || from.none { it.iata == "ZAG" } || to.none { it.iata == "OTP" }) return emptyList()
                assertEquals(q.start, q.end)
                asked += q.start
                if (q.start == fails) throw SourceException("Kiwi refused the search")
                return listOf(fromHome(q.start, 12, 200.0))
            }
        }
        suspend fun result(kiwi: FlightSource, q: Query = query()) = Planner(FakeGround(emptyList()), kiwi, FakeFares()).search(q).also { r -> assertTrue(r.trips.any { it.flight.fare == 40.0 }) }
        fun Result.days() = trips.map { it.depart.toLocalDate() }.distinct().sorted()
        val week = (0L..6L).map { MONDAY.plusDays(it) }
        assertEquals(week, result(kiwi(monday)).days())
        assertEquals(week, asked.toList())
        // Only for days a trip may leave on.
        asked.clear()
        assertEquals(week, result(kiwi(monday), query { copy(end = MONDAY.plusDays(20)).let { it.only(it.periods.first()) } }).days())
        assertEquals(week, asked.toList())
        // One day that fails leaves the others.
        val rest = result(kiwi(monday, fails = FRIDAY))
        assertEquals(week - FRIDAY, rest.days())
        assertTrue(rest.incomplete && rest.notes.single().startsWith("Some flights are missing"))
        // A page that isn't full has them all, and a longer search looks at each week closely later.
        asked.clear()
        result(kiwi(monday.drop(1)))
        result(kiwi(monday), query { copy(end = MONDAY.plusDays(7)) })
        result(kiwi(monday), query { copy(end = start) })
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `each day keeps its best flights from home`() = runTest {
        val monday = (6..20).map { fromHome(MONDAY, it, 40.0) }
        val friday = listOf(fromHome(FRIDAY, 8, 200.0, hours = 5), fromHome(FRIDAY, 9, 210.0, hours = 6), fromHome(FRIDAY, 10, 300.0))
        val trips = search(emptyList(), monday + friday, q = query { copy(details = 3) }).trips
        assertEquals(listOf(200.0, 300.0), trips.filter { it.depart.toLocalDate() == FRIDAY }.map { it.flight.fare }.sorted()) // the other one is dearer and slower
        assertTrue(trips.count { it.depart.toLocalDate() == MONDAY } in 1..2)
    }

    @Test
    fun `each day's best booking is priced one by one, too`() = runTest {
        val hops = (0L..6L).flatMap { i ->
            val day = MONDAY.plusDays(i)
            // The days get dearer and dearer, so only the first few could be among the best of the week.
            listOf(single("ZAG", "FMM", day, "07:40", "08:55", 40.0 + 40 * i), single("FMM", "BBU", day, "13:25", "16:35", 65.4, "Wizz Air Malta"))
        }
        val offers = hops.chunked(2).map { both -> booked(both).copy(fare = both.sumOf { it.fare } + 30, url = "kiwi", tickets = emptyList()) }
        suspend fun split(q: Query) = search(emptyList(), offers + hops.filter { !it.segments.single().isRyanair }, hops.filter { it.segments.single().isRyanair }, q).trips
            .filter { it.flight.tickets.isNotEmpty() }.map { it.depart.toLocalDate() }.distinct().size
        assertEquals(7, split(query()))
        assertTrue(split(query { copy(end = MONDAY.plusDays(7)) }) < 7) // each week of a longer search has its turn later
    }

    @Test
    fun `a booking that may be cheaper one by one isn't beaten before its price is known`() = runTest {
        fun offer(price: Double, vararg flights: Leg) = booked(flights.toList()).copy(fare = price, url = "kiwi", tickets = emptyList())
        fun pair(carrier: String, start: String, price: Double) =
            offer(price, single("ZAG", "FMM", FRIDAY, "07:40", "08:55", 0.0), single("FMM", "BBU", FRIDAY, start, "16:35", 0.0, carrier))
        fun kept(vararg all: Leg) = Planner.bestOfEachDay(all.map { Candidate(it) }, query()).map { it.flight.fare }
        val quicker = single("ZAG", "BBU", FRIDAY, "10:00", "12:00", 110.0)
        assertEquals(listOf(110.0, 130.0), kept(quicker, pair("Wizz Air", "13:25", 130.0)))
        // Kiwi's fee is about 25 at most, Lufthansa sells both flights on one ticket, and here there's no time to change.
        assertEquals(listOf(110.0), kept(quicker, pair("Wizz Air", "13:25", 136.0), pair("Lufthansa", "13:25", 130.0), pair("Wizz Air", "09:55", 130.0)))
    }

    @Test
    fun `each day keeps its best night in a city`() = runTest {
        fun night(day: LocalDate, price: Double, via: String = "BGY") =
            listOf(single("ZAG", via, day, "18:40", "19:55", price), single(via, "OTP", day.plusDays(1), "15:35", "17:45", 50.0))
        val fares = night(MONDAY, 40.0) + night(FRIDAY, 70.0) + night(FRIDAY, 90.0, via = "CRL")
        val trips = search(emptyList(), emptyList(), fares, query { copy(maxNights = 1) }).trips
        assertEquals(mapOf(MONDAY to listOf(90.0), FRIDAY to listOf(120.0, 140.0)), trips.groupBy({ it.depart.toLocalDate() }, { it.flights.sumOf { f -> f.fare } }).mapValues { it.value.sorted() })
    }

    @Test
    fun `at night it takes a taxi to an airport without a night bus`() = runTest {
        suspend fun transfers(start: String, end: String, adults: Int = 1, days: Long = 0) = search(emptyList(), listOf(
            flight(FRIDAY, start, end).copy(from = "ZAG", to = "OTP").let { it.copy(arrive = it.arrive.plusDays(days)) },
        ), q = query { copy(adults = adults) }).trips.single()
        val early = transfers("05:30", "07:00")
        assertEquals(listOf(true, false), early.legs.filter { it.mode == Mode.TRANSFER }.map { it.byTaxi })
        assertTrue(early.legs.first().fare in 20.0..35.0 && early.estimated)
        assertEquals(2 * early.legs.first().fare, transfers("05:30", "07:00", adults = 5).legs.first().fare) // two cars
        // Bucharest has buses all night.
        assertTrue(transfers("22:30", "00:30", days = 1).let { trip -> trip.legs.none { it.byTaxi } && !trip.estimated })
        assertTrue(Airports.nightBuses.all { it in Airports.all })
    }

    @Test
    fun `getting to and from an airport takes as long as its train`() = runTest {
        val berlin = City("ber", "Berlin", "DE", 52.518, 13.406)
        val there = search(emptyList(), listOf(flight(FRIDAY, "12:00", "14:00").copy(from = "BER", to = "OTP")), q = query { copy(origin = berlin) }).trips.single().legs
        assertEquals(35, there.first().duration.toMinutes())
        assertEquals(there[1].depart.minusMinutes(query().airportMinutes.toLong()), there.first().arrive) // neither early nor late
        val back = search(emptyList(), listOf(flight(FRIDAY, "12:00", "14:00").copy(from = "ZAG", to = "BER")), q = query { copy(destination = berlin) }).trips.single().legs
        assertEquals(35, back.last().duration.toMinutes())
    }

    @Test
    fun `trips that have already left are gone`() = runTest {
        val rides = listOf(bus(FRIDAY, "07:30", "12:20"), bus(FRIDAY, "09:30", "14:20"))
        suspend fun at(now: Instant) = search(rides, listOf(flight(FRIDAY, "20:00", "21:30")), q = query { copy(now = now) }).trips.size
        assertEquals(listOf(2, 1, 0), listOf("07:00", "08:00", "10:00").map { at(at(FRIDAY, it).toInstant()) })
    }

    @Test
    fun `a train all the way needs no flight`() = runTest {
        val trains = FakeTrains(listOf(BUCHAREST), listOf(train(MONDAY, "08:00", "12:00")))
        val trip = Planner(FakeGround(emptyList()), FakeFlights(emptyList()), FakeFares(), trains).search(query()).trips.single()
        assertEquals(listOf(Mode.TRAIN), trip.legs.map { it.mode })
        assertEquals(31.0, trip.price(false))
    }

    @Test
    fun `weekend only means Friday afternoon to Sunday`() {
        val q = query { copy(end = MONDAY.plusDays(13), weekendOnly = true) }
        fun ok(day: LocalDate, time: String) = Planner.allowed(trip(10.0, 5, at(day, time)), q)
        assertTrue(ok(FRIDAY, "16:30") && ok(FRIDAY.plusDays(2), "09:00"))
        assertTrue(!ok(FRIDAY, "15:30") && !ok(FRIDAY.plusDays(2), "22:00") && !ok(MONDAY, "09:00"))
        assertEquals(setOf(5, 6, 7), q.days.map { it.dayOfWeek.value }.toSet())
    }

    @Test
    fun `the whole trip stays inside the dates`() {
        val q = query { copy(start = FRIDAY, end = FRIDAY) }
        assertTrue(Planner.allowed(trip(10.0, 5), q))
        assertTrue(!Planner.allowed(trip(10.0, 20), q))
    }

    @Test
    fun `no single layover city takes every slot`() {
        fun many(iata: String, fare: Double) = (0L..9L).map {
            val stop = Hub.Stop(City(iata, iata, "", 0.0, 0.0, 240, 15.0), 15.0)
            Candidate(flight(FRIDAY.plusDays(it), "10:00", "12:00", fare), rideFirst = Hub(Airports[iata]!!, listOf(stop)))
        }
        val chosen = Planner.shortlist(many("BUD", 20.0) + many("VIE", 60.0), query { copy(details = 9) })
        assertEquals(mapOf("BUD>null" to 3, "VIE>null" to 3), chosen.groupingBy { it.group }.eachCount())
    }
}

class RankingTest {
    @Test
    fun `nights are counted by the need for a bed`() {
        fun nights(d1: Long, t1: String, d2: Long, t2: String) =
            nightsBetween(at(FRIDAY.plusDays(d1), t1), at(FRIDAY.plusDays(d2), t2))
        assertEquals(0, nights(0, "12:20", 0, "18:00"))
        assertEquals(1, nights(0, "22:45", 1, "06:00"))
        assertEquals(1, nights(0, "00:30", 0, "09:00"))
        assertEquals(0, nights(0, "05:15", 0, "14:00"))
        assertEquals(2, nights(0, "12:00", 2, "12:00"))
    }

    @Test
    fun `only unbeaten trips are kept, separately per number of nights`() {
        val cheap = trip(20.0, 12)
        val fast = trip(50.0, 6)
        val beaten = trip(55.0, 8)
        val overnight = trip(15.0, 5, nights = 1)
        fun ranked(trips: List<Trip>, valuePerHour: Double = 10.0) = Options(trips, valuePerHour, wizzClub = false).ranked(all = false)
        assertEquals(mapOf(0 to listOf(fast, cheap), 1 to listOf(overnight)), ranked(listOf(beaten, fast, cheap, overnight)))
        assertEquals(listOf(cheap, fast), ranked(listOf(fast, cheap), 1.0)[0])
        // Both of them say €20, so the quicker one is enough. The search itself keeps the cheaper one, too.
        val quicker = trip(20.4, 10)
        assertEquals(listOf(quicker), ranked(listOf(cheap, quicker))[0])
        assertEquals(listOf(cheap, quicker), unbeaten(listOf(quicker, cheap), wizzClub = false))
        assertEquals(2, ranked(listOf(cheap, trip(20.6, 10))).getValue(0).size)
    }

    @Test
    fun `a night that's too short to sleep counts as travel time`() {
        fun by(time: Duration, vararg more: Stay) = Trip(listOf(bus(FRIDAY, "18:00", "23:00"), flight(FRIDAY.plusDays(1), "08:00", "10:00")), 1, listOf(Stay("Venice", 1, time)) + more)
        val (short, long) = by(Duration.ofMinutes(419)) to by(Duration.ofHours(7))
        assertEquals(listOf(short.elapsed, long.elapsed - Duration.ofHours(7)), listOf(short, long).map { it.travelTime })
        assertEquals(listOf(short.stays, emptyList()), listOf(short, long).map { it.shortNights })
        // It's still a night, and a few hours in a city by day are no visit either.
        assertEquals(1, short.nights)
        val both = by(Duration.ofHours(5), Stay("Rome", 1, Duration.ofHours(8)), Stay("Bari", 0, Duration.ofHours(9)))
        assertEquals(both.elapsed - Duration.ofHours(8), both.travelTime)
        assertEquals(listOf("Venice"), both.shortNights.map { it.city })
        // For the same price, the one with time to sleep is better.
        assertEquals(listOf(long), unbeaten(listOf(short, long), wizzClub = false))
    }

    @Test
    fun `all trips are listed once per flight, and the other buses are found from there`() {
        fun by(bus: Leg, flight: Leg, nights: Int = 0) = Trip(listOf(bus, flight), 1, listOf(Stay("Budapest", nights, Duration.ZERO)))
        val evening = flight(FRIDAY, "18:00", "19:30")
        val night = flight(FRIDAY, "22:00", "23:30", 20.0)
        val early = by(bus(FRIDAY, "06:00", "10:50", 10.0), evening)
        val late = by(bus(FRIDAY, "09:00", "13:50", 12.0), evening)
        // The same bus at another stop.
        val airport = by(bus(FRIDAY, "09:00", "13:20", 15.0).copy(to = "Budapest Airport"), evening)
        val dayBefore = by(bus(FRIDAY.minusDays(1), "09:00", "13:50", 9.0), evening, nights = 1)
        val other = by(bus(FRIDAY, "09:00", "13:50", 12.0), night)
        val straight = Trip(listOf(bus(FRIDAY, "07:00", "21:00", 60.0)), 1)
        val options = Options(listOf(early, late, airport, dayBefore, other, straight), 10.0, wizzClub = false)
        assertEquals(mapOf(0 to setOf(late, other, straight), 1 to setOf(dayBefore)), options.ranked(all = true).mapValues { it.value.toSet() })
        assertEquals(listOf(late, early, other), options.ranked(all = false).getValue(0).sortedByDescending { it.price(false) })
        assertEquals(listOf(late), options.besides(early))
        for (trip in listOf(late, airport)) assertEquals(listOf(early), options.besides(trip))
        for (alone in listOf(dayBefore, other, straight)) assertEquals(emptyList(), options.besides(alone))
        // Wherever you get on the last bus, it arrives at the same time.
        val home = listOf("20:00", "20:30").map { Trip(listOf(evening, bus(FRIDAY, it, "23:00").copy(from = "Stop $it")), 1) }
        assertEquals(listOf(home[1]), Options(home, 10.0, wizzClub = false).best)
    }
}

class RecheckTest {
    private val since = Instant.parse("2026-12-28T12:00:00Z")
    private val bus = bus(FRIDAY, "07:30", "12:20")
    private val transfer = Leg(Mode.TRANSFER, "Budapest", "BUD", at(FRIDAY, "12:20"), at(FRIDAY, "13:00"), 6.8)
    private val direct = flight(FRIDAY, "18:00", "19:30")
    private val there = single("ZAG", "BGY", FRIDAY, "11:00", "12:15", 40.0)
    private val onward = single("BGY", "OTP", FRIDAY, "14:00", "17:10", 50.0)
    private val tickets = booked(listOf(there, onward)).copy(together = Offer(120.0, "kiwi before"))

    private fun trip(vararg legs: Leg) = Trip(legs.toList(), 2, squeezes = listOf(
        Squeeze("BGY", Duration.ofMinutes(105), Duration.ofMinutes(165), change = true), Squeeze("ZAG", Duration.ofMinutes(90), Duration.ofMinutes(120), change = false),
    ))
    private suspend fun check(trip: Trip, rides: List<Leg> = emptyList(), offer: Offer? = null, fares: List<Leg> = emptyList(), cabinBag: Boolean = false) =
        Rechecker(FakeGround(rides), FakeFlights(emptyList(), offer = offer), FakeFares(others = fares)) { FRIDAY.minusDays(10) }.check(trip, cabinBag, since)

    @Test
    fun `a bus and a flight get the prices of now`() = runTest {
        val before = Trip(listOf(bus, transfer, direct), 2)
        val now = check(before, listOf(bus.copy(fare = 21.0)), Offer(35.0, "new"))
        assertEquals(before.copy(legs = listOf(bus.copy(fare = 21.0), transfer, direct.copy(fare = 35.0, url = "new"))), now.trip)
        assertEquals(null, now.missing)
    }

    @Test
    fun `each flight gets the seats that are left at its price`() = runTest {
        val few = object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun together(leg: Leg, q: Query) = when {
                leg.changes > 0 -> Offer(120.0, "kiwi")
                leg.from == "BGY" -> throw SourceException("busy")
                else -> Offer(if (q.adults > 3) 30.0 * q.adults else 20.0 * q.adults, "kiwi")
            }
        }
        val finder = Rechecker(FakeGround(emptyList()), few, FakeFares()) { FRIDAY.minusDays(10) }
        val counted = finder.withSeats(trip(bus.copy(seats = Seats(4)), transfer, tickets), false, since)
        assertEquals(trip(bus.copy(seats = Seats(4)), transfer, tickets.copy(tickets = listOf(there.copy(seats = Seats(3, 10.0)), onward))), counted)
        val alone = direct.copy(carrier = "Ryanair", fare = 40.0)
        assertEquals(trip(alone.copy(seats = Seats(3, 10.0))), finder.withSeats(trip(alone), false, since))
    }

    @Test
    fun `an expected train gets its times once they're in the timetable`() = runTest {
        val train = bus.copy(mode = Mode.TRAIN, timesFrom = FRIDAY.minusDays(21))
        val before = Trip(listOf(train, transfer, direct), 2)
        suspend fun check(now: Leg?): Recheck {
            val trains = object : TrainSource by FakeTrains(emptyList(), emptyList()) { override suspend fun again(ride: Leg, adults: Int) = if (ride == train) now else ride }
            return Rechecker(FakeGround(emptyList()), FakeFlights(emptyList(), offer = Offer(35.0, "new")), FakeFares(), trains).check(before, cabinBag = false, since)
        }
        val later = train.copy(depart = train.depart.plusMinutes(10), arrive = train.arrive.plusMinutes(10), timesFrom = null)
        assertEquals(true to later, check(train).trip.expected to check(later).trip.legs.first())
        assertEquals(transfer.depart.plusMinutes(10), check(later).trip.legs[1].depart)
        assertEquals(train, check(null).missing)
        assertEquals(before, Json.decodeFromString<Trip>(Json.encodeToString(Trip.serializer(), before)))
    }

    @Test
    fun `what isn't for sale any more is named and keeps its price`() = runTest {
        val before = Trip(listOf(bus, transfer, direct), 2)
        assertEquals(Recheck(before.copy(legs = listOf(bus, transfer, direct.copy(fare = 35.0, url = "new"))), null, bus), check(before, offer = Offer(35.0, "new")))
        assertEquals(direct, check(before, listOf(bus)).missing)
    }

    @Test
    fun `a Ryanair flight is asked for at Ryanair, and at Kiwi if it isn't there`() = runTest {
        val own = there.copy(fare = 44.0, url = "ryanair")
        fun fare(check: Recheck) = check.trip.legs.single().let { it.fare to it.url }
        assertEquals(44.0 to "ryanair", fare(check(Trip(listOf(there), 2), offer = Offer(60.0, "kiwi"), fares = listOf(own))))
        assertEquals(60.0 to "kiwi", fare(check(Trip(listOf(there), 2), offer = Offer(60.0, "kiwi"))))
    }

    @Test
    fun `separate tickets stay separate as long as that's cheaper`() = runTest {
        val dearer = onward.copy(fare = 65.0)
        val separate = check(trip(tickets), offer = Offer(130.0, "kiwi"), fares = listOf(there, dearer))
        assertEquals(tickets.copy(fare = 105.0, tickets = listOf(there, dearer), together = Offer(130.0, "kiwi")), separate.trip.legs.single())
        assertEquals(2, separate.trip.squeezes.size)
        // Kiwi has both, or it's cheaper. Then missing the second flight isn't your risk alone any more.
        for (fares in listOf(emptyList(), listOf(there, onward.copy(fare = 99.0)))) {
            // Kiwi's price is for both flights here, but the fake one also gives it for a single one.
            val flights = object : FlightSource by FakeFlights(emptyList()) {
                override suspend fun again(leg: Leg, q: Query) = leg.copy(fare = 130.0, url = "kiwi").takeIf { leg.segments.size == 2 }
            }
            val one = Rechecker(FakeGround(emptyList()), flights, FakeFares(others = fares)).check(trip(tickets), cabinBag = false, since)
            assertEquals(tickets.copy(fare = 130.0, url = "kiwi", tickets = emptyList(), together = null), one.trip.legs.single())
            assertEquals(listOf(false), one.trip.squeezes.map { it.change })
            assertEquals(null, one.missing)
        }
        assertEquals(tickets, check(trip(tickets), fares = listOf(there)).missing)
    }

    @Test
    fun `a moved bus or flight takes the way to the airport along`() = runTest {
        val later = direct.copy(depart = at(FRIDAY, "18:25"), arrive = at(FRIDAY, "19:50"), fare = 33.0)
        val end = Leg(Mode.TRANSFER, "BBU", "Bucharest", at(FRIDAY, "20:00"), at(FRIDAY, "20:30"), 2.0)
        val before = Trip(listOf(bus, transfer, direct, end), 2, listOf(Stay("Budapest", 0, Duration.ofHours(2))), listOf(Squeeze("BUD", Duration.ofMinutes(300), Duration.ofMinutes(310), change = false)))
        val flights = object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun again(leg: Leg, q: Query) = later
        }
        suspend fun check(ride: Leg) = Rechecker(FakeGround(listOf(ride)).let { all -> object : GroundSource by all { override suspend fun again(ride: Leg, adults: Int) = all.rides.single() } }, flights, FakeFares())
            .check(before, cabinBag = false, since).also { assertEquals(null, it.missing) }.trip
        fun times(trip: Trip) = trip.legs.joinToString(" ") { "${it.depart.toLocalTime()}-${it.arrive.toLocalTime()}" }
        val now = check(bus.copy(depart = at(FRIDAY, "07:40"), arrive = at(FRIDAY, "12:35")))
        assertEquals("07:40-12:35 12:35-13:15 18:25-19:50 20:20-20:50", times(now))
        assertEquals(33.0, now.legs[2].fare)
        // The bus is 15 minutes later there and the flight leaves 25 minutes later. That's enough time again.
        assertEquals(Duration.ofMinutes(130) to emptyList(), now.stays.single().time to now.squeezes)
        assertEquals(emptyList(), now.missed(before))
        assertEquals("16:20-17:00", times(check(bus.copy(arrive = at(FRIDAY, "16:20")))).split(" ")[1])
        val late = check(bus.copy(arrive = at(FRIDAY, "17:00")))
        assertEquals(listOf(Wait(late.legs[2], Duration.ofMinutes(45), change = false)), late.missed(before))
        assertEquals(emptyList(), late.missed(late)) // it was like that when it was saved
        // After a night in the city, you leave for the airport in time for the flight.
        val rested = Trip(listOf(bus(FRIDAY.minusDays(1), "07:30", "12:20"), transfer.copy(depart = at(FRIDAY, "15:20"), arrive = at(FRIDAY, "16:00")), direct), 2)
        assertEquals("07:30-12:20 15:45-16:25 18:25-19:50", times(rested.moved(listOf(rested.legs[0], rested.legs[1], later))))
    }

    @Test
    fun `flights booked one by one are each found at their new time`() = runTest {
        fun numbered(leg: Leg, number: String) = leg.copy(number = number, segments = leg.segments.map { it.copy(number = number) })
        val earlier = numbered(single("BGY", "OTP", FRIDAY, "12:55", "16:05", 50.0), "FR2")
        // Kiwi knows where it went, and Ryanair is asked for its price at that time.
        val flights = object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun again(leg: Leg, q: Query) = earlier.copy(fare = 70.0).takeIf { leg.from == "BGY" }
        }
        val fares = FakeFares(others = listOf(numbered(there, "FR1"), earlier.copy(fare = 48.0)))
        val now = Rechecker(FakeGround(emptyList()), flights, fares).check(trip(tickets), cabinBag = false, since)
        assertEquals(listOf("ZAG-BGY 11:00", "BGY-OTP 14:00", "BGY-OTP 12:55"), fares.asked)
        val leg = now.trip.legs.single()
        assertEquals(booked(listOf(numbered(there, "FR1"), earlier.copy(fare = 48.0))), leg)
        assertEquals(null to "FR1 + FR2", now.missing to leg.number)
        // 40 minutes are left to change, which was an hour and three quarters.
        assertEquals(Duration.ofMinutes(40), now.trip.squeezes.first().time)
        assertEquals(listOf(Wait(leg.tickets[1], Duration.ofMinutes(40), change = true)), now.trip.missed(trip(tickets)))
        // The trip as it was saved learns the number of the flight, so that it can be found the next time.
        val saved = trip(tickets).numbered(now.trip)
        assertEquals("FR1 + FR2" to listOf("FR1", "FR2"), saved.legs.single().let { it.number to it.tickets.map { t -> t.segments.single().number } })
        assertEquals(tickets.depart to 90.0, saved.legs.single().let { it.depart to it.fare })
    }

    @Test
    fun `the way to another airport counts when a moved flight leaves less time to change`() = runTest {
        // An hour and the 2 h 20 min for the way are enough, a minute less isn't.
        val later = single("MXP", "OTP", FRIDAY, "19:00", "22:10", 50.0)
        val flights = booked(listOf(there, later))
        val before = Trip(listOf(flights), 2, squeezes = listOf(Squeeze("BGY", Duration.ofMinutes(405), Duration.ofMinutes(410), change = true, next = "MXP")))
        fun moved(time: String) = single("MXP", "OTP", FRIDAY, time, "19:10", 50.0)
        suspend fun check(time: String): Trip {
            val source = object : FlightSource by FakeFlights(emptyList()) {
                override suspend fun again(leg: Leg, q: Query) = (if (leg.from == "MXP") moved(time) else there).takeIf { leg.segments.size == 1 }
            }
            return Rechecker(FakeGround(emptyList()), source, FakeFares(others = listOf(there, moved(time)))) { FRIDAY.minusDays(10) }.check(before, cabinBag = false, since).trip
        }
        val enough = check("15:35")
        assertEquals(listOf(Duration.ofMinutes(200)) to emptyList(), enough.squeezes.map { it.time } to enough.missed(before))
        val less = check("15:34")
        assertEquals(listOf(Wait(less.legs.single().tickets[1], Duration.ofMinutes(199), change = true, way = Duration.ofMinutes(140))), less.missed(before))
        // Trips saved before 1.39 have only one airport.
        val old = Json.encodeToString(Squeeze("BGY", Duration.ofMinutes(60), Duration.ofMinutes(135), change = true))
        assertTrue("next" !in old)
        assertEquals("BGY", Json.decodeFromString<Squeeze>(old).next)
    }

    @Test
    fun `older prices don't pass for new ones`() = runTest {
        fun checker(note: (PriceCheck) -> Unit) = Rechecker(FakeGround(listOf(bus)), object : FlightSource by FakeFlights(emptyList()) {
            override suspend fun again(leg: Leg, q: Query) = leg.copy(fare = 30.0).also { note(currentCoroutineContext()[PriceCheck]!!) }
        }, FakeFares())
        val trip = Trip(listOf(bus, transfer, direct), 2)
        val later = since.plusSeconds(60)
        assertEquals(since, checker { check -> listOf(later, since).forEach(check::add) }.check(trip, cabinBag = false, since).checked)
        assertFailsWith<SourceException> { checker { it.incomplete = true }.check(trip, cabinBag = false, since) }
        assertFailsWith<OfflineException> { checker { it.incomplete = true; it.unreachable += "mcp.kiwi.com" }.check(trip, cabinBag = false, since) }
        assertFailsWith<SourceException> { Rechecker(FakeGround(emptyList(), SourceException("busy")), FakeFlights(emptyList()), FakeFares()).check(trip, cabinBag = false, since) }
    }

    @Test
    fun `a saved trip stays the same`() {
        val night = Segment("ÖBB", "NJ 1", "", "", "Zagreb", "Zürich", at(FRIDAY, "20:00"), at(FRIDAY.plusDays(1), "09:00"), sleeper = true)
        val train = Leg(Mode.TRAIN, "Zagreb", "Zürich", night.depart, night.arrive.toOffsetDateTime().toZonedDateTime(), 80.0, segments = listOf(night), tariff = Tariff(FRIDAY, 3))
        val trip = trip(bus, transfer, train, tickets).copy(stays = listOf(Stay("Budapest", 1, Duration.ofHours(19), "HU")))
        val text = Json.encodeToString(trip)
        assertEquals(trip, Json.decodeFromString<Trip>(text))
        // Before 1.17, stays had no country.
        val old = text.replace(""","country":"HU"""", "")
        assertTrue(old != text)
        assertEquals("Budapest" to "", Json.decodeFromString<Trip>(old).stays.single().let { it.city to it.country })
        assertFailsWith<SerializationException> { Json.decodeFromString<Trip>(text.replace("PT19H", "19 hours")) }
    }
}

/** Changing planes in the UK takes a travel permit and more time. */
class UkTest {
    private val there = fly("ZAG", "STN", "08:00", "09:20")
    private fun onward(start: String, from: String = "STN") = fly(from, "OTP", start, "20:00", 30.0)
    private fun trip(vararg legs: Leg) = Trip(legs.toList(), 2)

    /** With the local time at each airport. */
    private fun fly(from: String, to: String, start: String, end: String, price: Double = 20.0, carrier: String = "Ryanair"): Leg {
        fun local(airport: String, time: String) = FRIDAY.atTime(LocalTime.parse(time)).atZone(Airports[airport]!!.zone)
        val segment = Segment(carrier, "", from, to, "", "", local(from, start), local(to, end))
        return Leg(Mode.FLIGHT, from, to, segment.depart, segment.arrive, price, carrier, segments = listOf(segment))
    }

    @Test
    fun `a trip through the UK includes a travel permit for each`() {
        val both = booked(listOf(there, onward("14:00")))
        assertEquals(listOf(98.0, there.arrive), trip(both).let { listOf(it.price(false), it.ukEntry) })
        // Also in one booking of an airline that doesn't look after connections, and with a night or a bus in between.
        for (trip in listOf(trip(both.copy(tickets = emptyList())), trip(there, onward("14:00")), trip(there, bus(FRIDAY, "12:00", "20:00", 30.0)))) assertEquals(98.0, trip.price(false))
        // Whoever starts or ends there needs one anyway, or none.
        for (leg in listOf(there, onward("14:00"))) assertEquals(leg.fare to null, trip(leg).let { it.price(false) to it.ukEntry })
        assertEquals(0.0, trip(booked(listOf(fly("ZAG", "BGY", "08:00", "09:20"), fly("BGY", "OTP", "14:00", "17:00")))).ukPermits)
    }

    @Test
    fun `at Heathrow, one booking needs none`() {
        fun via(airport: String, carrier: String) = booked(listOf(fly("ZAG", airport, "08:00", "09:20", 20.0, carrier), fly(airport, "OTP", "12:00", "17:00", 30.0, carrier))).copy(tickets = emptyList())
        assertEquals(listOf(0.0, 48.0, 48.0), listOf(via("LHR", "British Airways"), via("LGW", "British Airways"), via("MAN", "Ryanair")).map { trip(it).ukPermits })
    }

    @Test
    fun `half an hour more is needed for passport control`() {
        val q = query { copy(airportMinutes = 60) }
        fun fits(start: String, airport: String, q: Query) = booked(listOf(fly("ZAG", airport, "08:00", "09:20"), onward(start, airport))).leavesTime(q)
        assertEquals(listOf(true, false, true), listOf(fits("10:35", "BGY", q), fits("11:04", "STN", q), fits("11:05", "STN", q)))
        assertTrue(fits("10:20", "STN", q.tight))
        assertEquals(Duration.ofMinutes(105), Planner.squeezes(trip(Leg(Mode.TRANSFER, "Zagreb", "ZAG", at(FRIDAY, "06:00"), at(FRIDAY, "07:00"), 1.0), booked(listOf(there, onward("10:30")))), q).single().usual)
    }

    @Test
    fun `flights through the UK aren't looked at before cheaper ones`() = runTest {
        val through = booked(listOf(there, onward("14:00"))).copy(tickets = emptyList(), url = "kiwi")
        val other = booked(listOf(fly("ZAG", "BGY", "08:05", "09:20", 30.0), fly("BGY", "OTP", "14:00", "20:00", 40.0))).copy(tickets = emptyList(), url = "kiwi")
        assertEquals(listOf("BGY", "STN"), Planner.shortlist(listOf(through, other).map { Candidate(it) }, query { copy(adults = 2) }).map { it.flight.segments.first().to })
        assertEquals("STN", Planner.shortlist(listOf(through, other).map { Candidate(it) }, query { copy(origin = ZAGREB.copy(country = "GB"), adults = 2) }).first().flight.segments.first().to)
        // Nor is one worth a search if the permits make it dearer than all the others.
        fun worth(q: Query) = Planner.couldBeat(Candidate(through), listOf(trip(70.0, 1)), q)
        assertEquals(listOf(false, true), listOf(ZAGREB, ZAGREB.copy(country = "GB")).map { worth(query { copy(origin = it, adults = 2) }) })
    }
}

/** The fares are Kiwi's, which rounds them to a euro. */
class WizzClubTest {
    private fun price(fare: Double, adults: Int = 1, carrier: String = "Wizz Air", club: Boolean = true) =
        flight(FRIDAY, "10:10", "12:30", fare, carrier).price(adults, club)

    @Test
    fun `Wizz Air's own price is Kiwi's without its fee`() {
        fun assertClose(expected: Double, actual: Double) = assertEquals(expected, actual, 0.6)
        assertClose(19.99, price(22.0, club = false))
        assertClose(59.98, price(65.0, adults = 2, club = false))
        assertClose(5 * 39.99, price(218.0, adults = 5, club = false))
        assertEquals(59.0, price(59.0, carrier = "Ryanair", club = false))
    }

    @Test
    fun `ten euros off from 29,99 per person at Wizz Air`() {
        fun off(fare: Double, adults: Int = 1) = (price(fare, adults, club = false) - price(fare, adults)).roundToInt()
        assertEquals(listOf(0, 0, 10, 10), listOf(22.0, 32.0, 33.0, 59.0).map { off(it) }) // 32 is a fare of 28.99
        assertEquals(listOf(0, 0, 20, 20), listOf(44.0, 64.0, 65.0, 118.0).map { off(it, adults = 2) })
        // It covers the member and one companion.
        assertEquals(listOf(0, 20), listOf(97.0, 98.0).map { off(it, adults = 3) })
        assertEquals(listOf(0, 20), listOf(162.0, 163.0).map { off(it, adults = 5) })
    }

    @Test
    fun `only on Wizz Air's own non-stop flights`() {
        assertEquals(59.0, price(59.0, carrier = "Ryanair"))
        assertEquals(price(59.0), price(59.0, carrier = "Wizz Air Malta"))
        assertEquals(60.0, flight(FRIDAY, "10:00", "12:00", 60.0, "Wizz Air").copy(changes = 1).price(1, true))
    }

    @Test
    fun `each ticket counts by itself`() {
        val both = booked(listOf(single("ZAG", "FCO", FRIDAY, "08:00", "09:30", 40.0), single("FCO", "OTP", FRIDAY, "14:00", "16:00", 65.4, "Wizz Air Malta")))
        assertEquals(listOf(100, 90), listOf(both.price(1, false), both.price(1, true)).map { it.roundToInt() })
        // Kiwi's price for both has to be lower than that to be worth it.
        assertEquals(listOf(true, false), listOf(102.0, 99.0).map { both.with(Offer(it, "kiwi")).tickets.isNotEmpty() })
    }

    @Test
    fun `not with a cabin bag, because the fare without it isn't known`() =
        assertEquals(64.52, flight(FRIDAY, "10:10", "12:30", 64.52).copy(cabinBag = true).price(1, true))

    @Test
    fun `the discount can change which trip is best`() {
        val wizz = Trip(listOf(flight(FRIDAY, "10:00", "15:00", 60.0)), 1)
        val other = Trip(listOf(flight(FRIDAY, "10:00", "15:00", 55.0, "Ryanair")), 1)
        assertEquals(listOf(other), unbeaten(listOf(wizz, other), wizzClub = false))
        assertEquals(listOf(wizz), unbeaten(listOf(wizz, other), wizzClub = true))
    }
}

class SeatsTest {
    /** Kiwi, which sells a flight to so many people for that much in all. */
    private class Kiwi(vararg val totals: Double?) : FlightSource by FakeFlights(emptyList()) {
        val asked = mutableListOf<Int>()
        override suspend fun together(leg: Leg, q: Query): Offer? {
            asked += q.adults
            return totals.getOrNull(q.adults - 1)?.let { Offer(it, "kiwi") }
        }
    }

    private val ryanair = flight(FRIDAY, "10:00", "12:00", 40.0, "Ryanair").copy(url = "https://www.ryanair.com/x")
    private val wizz = flight(FRIDAY, "10:00", "12:00", 40.0, "Wizz Air").copy(url = "https://www.kiwi.com/x")
    /**
     * The seats that are left and how much more the next ones cost at the airline itself, so without Kiwi's fee. The flight costs [fare]
     * for all of you, or as much as Kiwi says. Ryanair names the price for one person.
     */
    private suspend fun left(kiwi: Kiwi, adults: Int, flight: Leg = ryanair, fare: Double? = null): String? {
        val price = fare ?: if (flight.carrier == "Ryanair") kiwi.totals.firstOrNull()?.let { it / KIWI_FEE * adults } else kiwi.totals.getOrNull(adults - 1)
        return SeatFinder(kiwi).find(flight.copy(fare = price ?: 40.0), adults, Query(ZAGREB, BUCHAREST, FRIDAY, FRIDAY, adults))?.let { "${it.left} ${it.more?.roundToInt()}" }
    }

    @Test
    fun `the price per person goes up when a group is too large for the seats that are left`() = runTest {
        assertEquals("2 6", left(Kiwi(23.0, 47.0, 89.0, 119.0, 149.0, 180.0), 2))
        assertEquals("4 6", left(Kiwi(41.0, 81.0, 122.0, 163.0, 240.0, 288.0), 1))
        // Prices without cents aren't quite the same per person.
        assertNull(left(Kiwi(23.0, 47.0, 70.0, 94.0, 117.0, 141.0), 2))
        assertNull(left(Kiwi(98.0, 197.0, 292.0, 388.0, 480.0, 572.0), 2))
        // Less than a euro more for each isn't worth telling, but what comes after it is.
        assertNull(left(Kiwi(40.0, 80.0, 122.0, 163.0, 204.0, 245.0), 2))
        assertEquals("4 9", left(Kiwi(40.0, 80.0, 122.0, 163.0, 250.0, 300.0), 2))
    }

    @Test
    fun `plenty of seats take a single question`() = runTest {
        val plenty = Kiwi(*Array(9) { 40.0 * (it + 1) })
        assertNull(left(plenty, 2))
        assertEquals(listOf(6), plenty.asked)
        plenty.asked.clear()
        assertNull(left(plenty, 2, wizz))
        assertEquals(listOf(6), plenty.asked)
        plenty.asked.clear()
        // Nobody can book for more than nine.
        assertNull(left(plenty, 9))
        assertEquals(listOf(9), plenty.asked)
        plenty.asked.clear()
        // Of few seats, every number of people is asked for once.
        val few = Kiwi(23.0, 47.0, 89.0, 119.0, 149.0, 180.0)
        left(few, 2)
        assertEquals((1..6).toList(), few.asked.sorted())
    }

    @Test
    fun `seats at another price than yours aren't counted`() = runTest {
        // Kiwi still sells the last two for €21.75, but Ryanair already asks €27.35, for which there are plenty.
        val behind = Kiwi(23.0, 47.0, 89.0, 119.0, 149.0, 180.0)
        assertNull(left(behind, 2, fare = 54.70))
        assertEquals("2 6", left(behind, 2, fare = 43.50))
        // The next price goes up, too, but that says nothing about yours.
        assertNull(left(Kiwi(23.0, 47.0, 89.0, 119.0, 149.0, 240.0), 2, fare = 54.70))
        // Kiwi doesn't have the lowest price any more.
        assertNull(left(Kiwi(39.0, 78.0, 147.0, 196.0, 245.0, 294.0), 2, fare = 43.50))
        assertNull(left(Kiwi(39.0, 94.0, 142.0, 190.0, 237.0, 284.0), 2, wizz, fare = 78.0))
    }

    @Test
    fun `Ryanair's own fare is for one person, so two may pay more`() = runTest {
        assertEquals("1 7", left(Kiwi(39.0, 94.0, 142.0, 190.0, 237.0, 284.0), 2))
        assertEquals("2 9", left(Kiwi(39.0, 78.0, 147.0, 196.0), 3))
        // Kiwi's own price is already the one for both.
        assertNull(left(Kiwi(39.0, 94.0, 142.0, 190.0, 237.0, 284.0), 2, wizz))
    }

    @Test
    fun `Wizz Air sells the last seats at a price to a part of the group`() = runTest {
        assertEquals("2 3", left(Kiwi(22.0, 44.0, 69.0, 94.0, 119.0, 144.0), 2, wizz))
        // One of you has the last cheap one already.
        assertNull(left(Kiwi(22.0, 47.0, 72.0, 97.0, 122.0, 147.0), 2, wizz))
    }

    @Test
    fun `no price for more people means that there are no more seats`() = runTest {
        assertEquals("3 null", left(Kiwi(40.0, 80.0, 120.0), 2))
        assertEquals("1 null", left(Kiwi(40.0), 2))
        // Kiwi doesn't sell it at all.
        assertNull(left(Kiwi(), 2))
    }

    @Test
    fun `the ride or flight with the fewest seats counts for a trip`() {
        val trip = Trip(listOf(bus(FRIDAY, "07:00", "09:00").copy(seats = Seats(3)), booked(listOf(ryanair, wizz.copy(seats = Seats(2, 6.0))))), 2)
        assertEquals(wizz.copy(seats = Seats(2, 6.0)), trip.scarcest)
        assertEquals(3, trip.priced.size)
        assertNull(Trip(listOf(ryanair), 2).scarcest)
    }
}

class GeoTest {
    @Test
    fun `every airport has a time zone`() {
        assertEquals(578, Airports.all.size)
        Airports.all.values.forEach { assertNotNull(it.zone) }
        assertEquals("Sandefjord Airport, Torp" to "Sandefjord", Airports["TRF"]?.let { it.name to it.city }) // a comma in quotes
    }

    @Test
    fun `getting to a known airport costs what people pay there, and elsewhere it's a guess`() {
        fun price(km: Double, airport: String?) = transferEstimate(km, airport).pricePerPerson
        assertEquals(listOf(6.8, 3.8, 3.8), listOf(price(13.3, "BUD"), price(13.3, null), price(13.3, "SKP")))
        assertEquals(transferEstimate(13.3).minutes, transferEstimate(13.3, "BUD").minutes)
        assertEquals(0.0, price(1.0, "BUD")) // the bus stops there
        // Milan's fare isn't what it costs to get to Bergamo itself.
        assertEquals(listOf(10.0, 2.4), listOf(price(44.5, "BGY"), price(5.0, "BGY")))
        assertEquals(36, Airports.fares.size)
        for ((iata, fare) in Airports.fares) assertTrue(iata in Airports.all && fare.km in 3.0..50.0 && fare.price in 0.5..20.0, iata)
    }

    @Test
    fun `getting from one airport to another between two flights is in the price`() = runTest {
        assertEquals(listOf(20.0, 20.0, 0.0), listOf(wayBetween("BGY", "MXP"), wayBetween("MXP", "BGY"), wayBetween("MXP", "MXP")).map { it.pricePerPerson })
        assertEquals(12.6, wayBetween("LHR", "STN").pricePerPerson, 0.3) // a guess
        assertEquals(8, Airports.rides.size)
        for ((pair, way) in Airports.rides) assertTrue(pair.size == 2 && Airports.all.keys.containsAll(pair) && way.pricePerPerson in 5.0..40.0 && way.minutes in 90..180, "$pair")
        fun kiwi(via: String, then: String, price: Double) = booked(listOf(single("ZAG", via, FRIDAY, "08:00", "09:20", 0.0, "Lufthansa"), single(then, "OTP", FRIDAY, "16:00", "18:10", 0.0, "Lufthansa"))).copy(fare = price, tickets = emptyList())
        val other = kiwi("BGY", "MXP", 100.0)
        val same = kiwi("BGY", "BGY", 130.0)
        fun price(leg: Leg, adults: Int) = Trip(listOf(leg), adults).price(false)
        assertEquals(listOf(120.0, 140.0, 130.0), listOf(price(other, 1), price(other, 2), price(same, 2)))
        // So for two, it's the dearer one, also when choosing which flights to look at.
        val best = Planner.bestOfEachDay(listOf(other, same).map { Candidate(it) }, query { copy(adults = 2) })
        assertEquals(listOf(130.0), best.map { it.flight.fare })
        // Two stations of a train aren't airports.
        assertEquals(0.0, other.copy(mode = Mode.TRAIN).airportRides)
    }

    @Test
    fun `getting to a known airport takes as long as its bus or train, and elsewhere it's a guess`() {
        fun minutes(km: Double, airport: String?) = transferEstimate(km, airport).minutes
        assertEquals(listOf(45L, 87L, 87L), listOf(minutes(40.1, "LGW"), minutes(40.1, null), minutes(40.1, "SKP")))
        assertEquals(10, minutes(1.0, "LGW")) // the bus stops there
        // Bratislava's airport is used from Vienna too, and Milan's time is no help in Bergamo.
        assertEquals(listOf(35L, 105L, 65L, 22L), listOf(minutes(4.2, "BTS"), minutes(62.6, "BTS"), minutes(44.5, "BGY"), minutes(4.0, "BGY")))
        assertEquals(15, Airports.times.size)
        for ((iata, times) in Airports.times) for (time in times) {
            assertTrue(iata in Airports.all && time.km in 3.0..65.0 && time.minutes in 15..120 && time.minutes % 5 == 0L, iata)
            assertTrue(abs(time.minutes - transferEstimate(time.km).minutes) >= 10, iata)
        }
    }

    @Test
    fun `every big airport that trains reach has a city`() {
        assertEquals(211, Airports.cities.size)
        for ((iata, city) in Airports.cities) {
            val airport = Airports[iata]!!
            assertTrue(airport.large && city.country == airport.cityCountry && city in MoreCities && distanceKm(city.lat, city.lon, airport.lat, airport.lon) <= 50, iata)
        }
        assertEquals(1, setOf("LHR", "LGW", "STN", "LTN").map { Airports.cities.getValue(it) }.distinct().size) // one city, so it's asked about once
        assertNull(Airports.cities["PMI"])
    }

    @Test
    fun `faraway airports are too far to be found around their city`() {
        assertEquals(7, Airports.far.size)
        for ((iata, city) in Airports.far) {
            assertTrue(iata in Airports.all && city.km in 65.0..110.0 && city.price in 5.0..30.0 && city.minutes in 90..150 && city.minutes % 5 == 0L, iata)
            assertEquals(Transfer(city.minutes, city.price), transferEstimate(city.km + 3, iata))
            assertTrue(iata !in Airports.fares && iata !in Airports.times, iata)
        }
        // Their price is only for that city.
        assertEquals(transferEstimate(4.0), transferEstimate(4.0, "BVA"))
    }

    @Test
    fun `every city FlixBus doesn't know has an airport of its own`() {
        val cities = ('a'..'z').flatMap { MoreCities.addTo(emptyList(), "$it") }.distinct()
        assertEquals(173, cities.size)
        assertEquals(173, cities.distinctBy { it.id }.size)
        for (city in cities) {
            assertTrue(city in MoreCities && city.country in Airports.zones, city.name)
            assertTrue(Airports.near(city.lat, city.lon, 45.0).any { it.first.country == city.country }, city.name)
        }
        assertFalse(ZAGREB in MoreCities)
    }
}
