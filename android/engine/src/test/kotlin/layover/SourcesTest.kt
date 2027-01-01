package layover

import java.io.File
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer

private val START = LocalDate.of(2027, 2, 1)
private val ZAG = City("zag", "Zagreb", "HR", 45.8, 16.0)
private val BUH = City("buh", "Bucharest", "RO", 44.4, 26.1)

/** An Http whose answers come from [answer], given the request body and how many came before. */
private fun http(cache: DiskCache = DiskCache(null), answer: (body: String, count: Int) -> Pair<Int, String>): Http {
    var count = 0
    val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
        val body = Buffer().also { chain.request().body?.writeTo(it) }.readUtf8()
        val (code, text) = answer(body, synchronized(chain.request().url.host) { ++count })
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(text.toResponseBody("application/json".toMediaType())).build()
    }).build()
    return Http(cache, client, pause = Duration.ZERO)
}

private fun itinerary(day: LocalDate, from: String = "BUD", to: String = "BBU") = """
    {"price":21.0,"bookingUrl":"https://kiwi.com/u/x","baggage":{"cabinBag":0},"outbound":{"segments":[
    {"from":"$from","to":"$to","fromCity":"Budapest","toCity":"Bucharest","carrierName":"Wizz Air","flightNumber":"W63292",
    "departureTime":"${day}T10:10:00","arrivalTime":"${day}T12:30:00"}]}}"""

private fun page(itineraries: List<String>, error: String = "null") = "event: message\ndata: " +
    """{"result":{"structuredContent":{"error":$error,"itineraries":[${itineraries.joinToString(",").replace("\n", " ")}]}}}""" + "\n\n"

private fun arguments(body: String): JsonObject =
    Json.parseToJsonElement(body).jsonObject.getValue("params").jsonObject.getValue("arguments").jsonObject

private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content
private fun day(text: String) = text.split("/").let { (d, m, y) -> LocalDate.of(y.toInt(), m.toInt(), d.toInt()) }
private fun airports(vararg iata: String) = iata.map { Airports[it]!! }

class KiwiTest {
    @Test
    fun `flights have local times`() = runBlocking {
        val q = Query(ZAG, BUH, START, START.plusDays(6), weekendOnly = true)
        var days = ""
        val leg = Kiwi(http { body, _ -> days = arguments(body).str("fly_days"); 200 to page(listOf(itinerary(START))) })
            .direct(airports("BUD"), airports("BBU"), q, true).single()
        assertEquals("Wizz Air W63292", "${leg.carrier} ${leg.number}")
        assertEquals(80, leg.duration.toMinutes()) // Bucharest is an hour ahead
        assertEquals("5,6,0", days)
    }

    @Test
    fun `busy airports are searched separately and the rest together`() = runBlocking {
        val asked = mutableListOf<String>()
        val kiwi = Kiwi(http { body, _ ->
            val a = arguments(body)
            val from = a.str("flyFrom").split(",").also { asked += a.str("flyFrom") }
            val dates = generateSequence(day(a.str("departureDate"))) { it.plusDays(1) }.takeWhile { it <= day(a.str("departureDateTo")) }
            val busy = dates.toList().flatMap { d -> from.filter { it in setOf("BUD", "VIE") }.map { itinerary(d, it) } }
            200 to page((busy.ifEmpty { if ("SPU" in from) listOf(itinerary(START, "SPU")) else emptyList() }).take(15))
        })
        val legs = kiwi.direct(airports("LJU", "BUD", "SPU", "VIE"), airports("BBU"), Query(ZAG, BUH, START, START.plusDays(19)), true)
        assertEquals(listOf("LJU,BUD,SPU,VIE", "BUD", "VIE", "LJU,SPU"), asked)
        assertEquals(15, legs.count { it.from == "BUD" }) // a full page of its own
        assertEquals(1, legs.count { it.from == "SPU" }) // not hidden by the busy ones
    }

    @Test
    fun `an airport nobody asked for doesn't stop the search`() = runBlocking {
        val asked = mutableListOf<String>()
        val kiwi = Kiwi(http { body, _ ->
            val from = arguments(body).str("flyFrom").also { asked += it }.split(",")
            // Asked for Venice, Kiwi answers with Treviso.
            200 to page(if ("VCE" in from) List(15) { itinerary(START, "TSF") } else from.map { itinerary(START, it) })
        })
        val found = kiwi.direct(airports("VIE", "VCE", "BUD"), airports("BBU"), Query(ZAG, BUH, START, START), true)
        assertEquals(listOf("VIE,VCE,BUD", "VCE", "VIE,BUD"), asked)
        assertEquals(setOf("TSF", "VIE", "BUD"), found.map { it.from }.toSet())
    }

    @Test
    fun `asks for the price of the same flights in one booking`() = runBlocking {
        fun hop(from: String, to: String, start: String, end: String) =
            """{"from":"$from","to":"$to","carrierName":"Ryanair","flightNumber":"FR${start.take(2)}","departureTime":"${START}T$start:00","arrivalTime":"${START}T$end:00"}"""
        fun offer(price: Double, second: String) = """{"price":$price,"bookingUrl":"https://kiwi.com/u/$price","outbound":{"segments":[${hop("ZAG", "BGY", "11:05", "12:20")},$second]}}"""
        val answer = listOf(offer(115.0, hop("BGY", "OTP", "21:45", "23:55")), offer(133.0, hop("BGY", "OTP", "16:00", "19:10")))
        var asked = ""
        val kiwi = Kiwi(http { body, _ -> asked = arguments(body).let { a -> listOf("flyFrom", "flyTo", "stopover_airports", "departureDate", "departureDateTo", "dtime_from", "dtime_to").joinToString(" ") { if (it in a) a.str(it) else "-" } }; 200 to page(answer) })
        val q = Query(ZAG, BUH, START, START.plusDays(6))
        val legs = kiwi.withOneChange(airports("ZAG"), airports("OTP"), q.copy(end = START.plusDays(5))).associateBy { it.fare }
        assertEquals(Offer(133.0, "https://kiwi.com/u/133.0"), kiwi.together(legs.getValue(133.0), q))
        assertEquals("ZAG OTP BGY 01/02/2027 01/02/2027 11 12", asked)
        assertNull(kiwi.together(legs.getValue(133.0).let { it.copy(segments = it.segments.dropLast(1)) }, q))
        kiwi.together(legs.getValue(133.0).let { it.copy(depart = it.depart.withHour(23)) }, q)
        assertTrue(asked.endsWith("23 -")) // Kiwi doesn't take 24
        // With a change of airport, it finds nothing by the first of them alone.
        kiwi.together(legs.getValue(133.0).let { it.copy(segments = listOf(it.segments[0], it.segments[1].copy(from = "MXP"))) }, q)
        assertTrue(asked.startsWith("ZAG OTP BGY,MXP "))
    }

    @Test
    fun `a moved flight is found by its number`() = runBlocking {
        fun flight(number: String, start: String, price: Double) = """{"price":$price,"bookingUrl":"$number $start","outbound":{"segments":[
            {"from":"BGY","to":"OTP","carrierName":"Ryanair","flightNumber":"$number","departureTime":"${START}T$start:00","arrivalTime":"${START}T23:00:00"}]}}"""
        val asked = mutableListOf<String>()
        suspend fun again(number: String, vararg day: Pair<Int, String>): String? {
            val kiwi = Kiwi(http { body, _ ->
                val from = arguments(body).let { if ("dtime_from" in it) it.str("dtime_from").toInt() else null }.also { asked += "$it" }
                200 to page(day.filter { (hour) -> from == null || hour in from..from + 1 }.map { it.second })
            })
            val q = Query(ZAG, BUH, START, START)
            val before = Kiwi(http { _, _ -> 200 to page(listOf(flight(number, "16:00", 40.0))) }).cheapest(airports("BGY"), airports("OTP"), q).single()
            return kiwi.again(before, q)?.url
        }
        assertEquals("FR2 16:00", again("FR2", 16 to flight("FR2", "16:00", 50.0), 21 to flight("FR4", "21:00", 20.0)))
        assertEquals(listOf("16"), asked)
        assertEquals("FR2 18:30", again("FR2", 17 to flight("FR4", "17:00", 20.0), 18 to flight("FR2", "18:30", 50.0)))
        assertEquals(listOf("16", "16", "null"), asked)
        assertNull(again("FR2", 16 to flight("FR4", "16:30", 20.0)))
        assertNull(again("", 18 to flight("", "18:30", 20.0))) // no number to know it by
    }

    @Test
    fun `flights at night are left out on request`() = runBlocking {
        val asked = mutableListOf<JsonObject>()
        val kiwi = Kiwi(http { body, _ -> asked += arguments(body); 200 to page(emptyList()) })
        for (avoid in listOf(true, false)) kiwi.cheapest(airports("BUD"), airports("BBU"), Query(ZAG, BUH, START, START, avoidNight = avoid))
        assertEquals("7 5 false", listOf("dtime_from", "atime_from", "allow_overnight_stopovers").joinToString(" ") { asked[0].str(it) })
        assertTrue("dtime_from" !in asked[1])
    }

    @Test
    fun `other airlines' flights come in one search without Ryanair's`() = runBlocking {
        val asked = mutableListOf<JsonObject>()
        val kiwi = Kiwi(http { body, _ -> asked += arguments(body); 200 to page(List(15) { itinerary(START, "FMM") }) })
        val q = Query(ZAG, BUH, START, START.plusDays(6))
        assertEquals("FMM", kiwi.cheapestOfOthers(airports("BGY", "FMM"), airports("OTP", "BBU"), q).first().from)
        assertEquals("BGY,FMM OTP,BBU FR,RK,RR 0", asked.single().let { a -> listOf("flyFrom", "flyTo", "exclude_airlines", "max_sector_stopovers").joinToString(" ") { a.str(it) } })
        kiwi.cheapest(airports("BGY"), airports("OTP"), q)
        assertTrue("exclude_airlines" !in asked.last())
        // Without any city on the way, there's nothing to ask for.
        assertEquals(0 to 2, kiwi.cheapestOfOthers(emptyList(), airports("OTP"), q).size to asked.size)
    }

    @Test
    fun `each adult gets a cabin bag on request`() = runBlocking {
        val asked = mutableListOf<JsonObject>()
        val kiwi = Kiwi(http { body, _ -> asked += arguments(body); 200 to page(listOf(itinerary(START).replace("\"cabinBag\":0", "\"cabinBag\":2"))) })
        val legs = listOf(true, false).map { kiwi.cheapest(airports("BUD"), airports("BBU"), Query(ZAG, BUH, START, START, adults = 2, cabinBag = it)).single() }
        assertEquals("[1,1]", asked[0]["adults_hand_bags"].toString())
        assertTrue("adults_hand_bags" !in asked[1])
        assertTrue(legs.all { it.cabinBag })
    }

    @Test
    fun `long airport lists are split`() = runBlocking {
        val asked = mutableListOf<Int>()
        val kiwi = Kiwi(http { body, _ ->
            val from = arguments(body).str("flyFrom").split(",").also { asked += it.size }
            200 to page(if ("BUD" in from) listOf(itinerary(START)) else emptyList())
        })
        val many = Airports.all.values.filter { it.iata != "BUD" }.take(29) + airports("BUD")
        val q = Query(ZAG, BUH, START, START)
        assertEquals(1, kiwi.direct(many, airports("BBU"), q, true).size)
        assertEquals(1, kiwi.cheapest(many, airports("BBU"), q.copy(adults = 2)).size)
        assertEquals(listOf(25, 5, 25, 5), asked)
    }

    @Test
    fun `a temporary error is tried again`() = runBlocking {
        var tries = 0
        val kiwi = Kiwi(http { _, n -> tries = n; 200 to if (n < 3) page(emptyList(), "\"Something went wrong.\"") else page(listOf(itinerary(START))) })
        assertEquals(1, kiwi.direct(airports("BUD"), airports("BBU"), Query(ZAG, BUH, START, START), true).size)
        assertEquals(3, tries)
    }

    @Test
    fun `an answer in a new format is reported, not a crash`() {
        val e = assertFailsWith<SourceException> {
            runBlocking { Kiwi(http { _, _ -> 200 to "<html>" }).direct(airports("BUD"), airports("BBU"), Query(ZAG, BUH, START, START), true) }
        }
        assertTrue("mcp.kiwi.com" in e.message!!)
    }
}

class OtherSourcesTest {
    @Test
    fun `FlixBus rides include the booking fee`() = runBlocking {
        val ride = """{"status":"%s","departure":{"date":"2027-02-05T17:05:00+01:00","station_id":"s1"},
            "arrival":{"date":"2027-02-05T21:00:00+01:00","station_id":"s2"},
            "price":{"total":15.49,"total_with_platform_fee":16.88},"legs":[{"means_of_transport":"bus"}]}"""
        val body = """{"stations":{"s1":{"name":"Zagreb"},"s2":{"name":"Budapest Kelenföld"}},
            "trips":[{"results":{"a":${ride.format("available")},"b":${ride.format("full")}}}]}"""
        val leg = FlixBus(http { _, _ -> 200 to body }).rides(ZAG, BUH, LocalDate.of(2027, 2, 5), 1).single()
        assertEquals(16.88, leg.fare)
        assertEquals("Budapest Kelenföld", leg.to)
        assertEquals(235, leg.duration.toMinutes())
        assertTrue("rideDate=05.02.2027" in leg.url)
    }

    private fun ride(start: String, price: Double, status: String = "available", to: String = "s2", end: String = "21:00", id: String? = null, remaining: String = "") =
        """{"status":"$status",$remaining${if (id != null) "\"uid\":\"$id\"," else ""}"departure":{"date":"2027-02-05T$start:00+01:00","station_id":"s1"},
            "arrival":{"date":"2027-02-05T$end:00+01:00","station_id":"$to"},"legs":[{}]${if (status == "available") ""","price":{"total":$price}""" else ""}}"""

    private suspend fun saved(id: String?) = FlixBus(http { _, _ -> 200 to day(ride("17:05", 15.0, id = id)) }).rides(ZAG, BUH, LocalDate.of(2027, 2, 5), 2).single()

    @Test
    fun `a bus from an earlier search is found again by its stops and times`() = runBlocking {
        suspend fun again(vararg rides: String): Leg? = FlixBus(http { _, _ -> 200 to day(*rides) }).again(saved(null), 2)
        assertEquals(saved(null).copy(fare = 19.0), again(ride("12:00", 9.0), ride("17:05", 8.0, to = "s3"), ride("17:05", 19.0)))
        assertNull(again(ride("17:05", 19.0, "full"), ride("17:10", 19.0)))
        // Its ID is learned, to know it by when it's moved.
        assertEquals(saved(null).copy(fare = 19.0, id = "a"), again(ride("17:05", 19.0, id = "a")))
        // It may take a bit longer by now, but another one that leaves soon after isn't it.
        assertEquals("21:15 9.0", again(ride("17:05", 9.0, end = "21:15"), ride("17:05", 7.0, end = "21:20"), ride("17:10", 8.0))?.let { "${it.arrive.toLocalTime()} ${it.fare}" })
        assertNull(again(ride("17:05", 9.0, end = "21:31"), ride("17:10", 8.0, id = "a")))
        assertNull(FlixBus(http { _, _ -> error("not asked") }).again(Leg(Mode.BUS, "a", "b", START.atStartOfDay(ZAG.zone), START.atTime(5, 0).atZone(ZAG.zone), 9.0), 2))
    }

    @Test
    fun `FlixBus says when only a few seats are left at a price or on the bus`() = runBlocking {
        fun ride(atPrice: Int?, all: Int?) = ride("17:05", 15.0, remaining = """"remaining":{"seats_left_at_price":$atPrice,"seats":$all,"capacity":"high"},""")
        suspend fun seats(ride: String) = FlixBus(http { _, _ -> 200 to day(ride) }).run { rides(ZAG, BUH, LocalDate.of(2027, 2, 5), 2).single().seats to again(saved(null), 2)?.seats }
        assertEquals(listOf(Seats(2), Seats(3), Seats(2), null).map { it to it }, listOf(ride(2, null), ride(null, 3), ride(2, 5), ride(null, null)).map { seats(it) })
        assertNull(saved(null).seats)
    }

    @Test
    fun `a moved bus is known by its ID, not by leaving at almost the same time`() = runBlocking {
        suspend fun again(vararg rides: String) = FlixBus(http { _, _ -> 200 to day(*rides) }).again(saved("a"), 2)?.let { "${it.depart.toLocalTime()}-${it.arrive.toLocalTime()} ${it.fare} ${it.id}" }
        assertEquals("19:00-22:55 9.0 a", again(ride("17:05", 5.0, id = "b"), ride("17:10", 7.0, id = "c"), ride("19:00", 9.0, end = "22:55", id = "a")))
        assertNull(again(ride("17:05", 5.0, id = "b"), ride("17:10", 9.0, "full", id = "a")))
        assertNull(again(ride("17:00", 5.0, id = "b"), ride("17:10", 7.0, id = "c")))
        // Two that run together are the same to you, so the cheaper one counts, but it's still known by its own ID.
        assertEquals("17:05-21:00 5.0 a", again(ride("17:05", 9.0, id = "a"), ride("17:05", 5.0, id = "b")))
        // One that runs in its place takes over.
        assertEquals("17:05-21:00 5.0 b", again(ride("17:05", 5.0, id = "b")))
    }

    private fun day(vararg rides: String) = """{"stations":{"s1":{"name":"Zagreb"},"s2":{"name":"Budapest Kelenföld"},"s3":{"name":"Budapest Népliget"}},
        "trips":[{"results":{${rides.withIndex().joinToString(",") { (i, ride) -> "\"$i\":$ride" }}}}]}"""

    @Test
    fun `airports are named after the city they serve, not the town they stand in`() {
        assertEquals(listOf("Zagreb", "Verona", "Trieste", "Graz"), listOf("ZAG", "VRN", "TRS", "GRZ").map { Airports[it]!!.city })
        assertEquals(emptyList(), Airports.all.values.filter { a -> a.city.any { it in "(,/" } }.map { it.city })
    }

    @Test
    fun `Ryanair skips days without a fare`() = runBlocking {
        val fares = """{"outbound":{"fares":[
            {"day":"2027-02-01","departureDate":null,"arrivalDate":null,"price":null,"unavailable":true},
            {"day":"2027-02-04","departureDate":"2027-02-04T10:50:00","arrivalDate":"2027-02-04T13:30:00","price":{"value":33.99}}]}}"""
        val routes = """{"fares":[{"outbound":{"arrivalAirport":{"iataCode":"OTP"},"price":{"value":33.99}}}]}"""
        val ryanair = Ryanair(http { _, n -> 200 to if (n == 1) routes else fares })
        val leg = ryanair.cheapestPerDay(Airports["VIE"]!!, Airports["OTP"]!!, Query(ZAG, BUH, START, START.plusDays(9), adults = 2)).single()
        assertEquals(67.98, leg.fare, 1e-9)
        assertEquals(mapOf("OTP" to 33.99), ryanair.lowest(Airports["VIE"]!!, Query(ZAG, BUH, START, START.plusDays(9), adults = 2)))
    }

    @Test
    fun `Ryanair has a price for any flight, by the time it leaves`() = runBlocking {
        var asked: HttpUrl? = null
        fun fare(time: String, price: Double) = """{"outbound":{"departureDate":"2027-02-04T$time:00","arrivalDate":"2027-02-04T19:10:00","price":{"value":$price},"flightNumber":"FR2287"}}"""
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            asked = chain.request().url
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("")
                .body("""{"fares":[${fare("16:00", 25.99)}]}""".toResponseBody("application/json".toMediaType())).build()
        }).build()
        val ryanair = Ryanair(Http(DiskCache(null), client))
        suspend fun at(hour: Int) = ryanair.flightAt(Airports["BGY"]!!, Airports["OTP"]!!, LocalDate.of(2027, 2, 4).atTime(hour, 0).atZone(Airports["BGY"]!!.zone), Query(ZAG, BUH, START, START.plusDays(9), adults = 2))
        assertEquals(51.98, at(16)!!.fare, 1e-9)
        assertEquals(listOf("FR2287", "FR2287"), at(16)!!.let { listOf(it.number, it.segments.single().number) })
        assertEquals(listOf("BGY", "OTP", "2027-02-04", "2027-02-04", "16:00", "16:00"), listOf("departureAirportIataCode", "arrivalAirportIataCode",
            "outboundDepartureDateFrom", "outboundDepartureDateTo", "outboundDepartureTimeFrom", "outboundDepartureTimeTo").map { asked!!.queryParameter(it) })
        assertNull(at(9)) // not the flight that was asked for
    }

    @Test
    fun `Ryanair's own fares never include a cabin bag, so they are left out`() = runBlocking {
        val ryanair = Ryanair(http { _, _ -> error("Nothing to ask") })
        assertNull(ryanair.flightAt(Airports["VIE"]!!, Airports["OTP"]!!, START.atTime(9, 0).atZone(ZAG.zone), Query(ZAG, BUH, START, START, cabinBag = true)))
        assertEquals(emptyList(), ryanair.cheapestPerDay(Airports["VIE"]!!, Airports["OTP"]!!, Query(ZAG, BUH, START, START, cabinBag = true)))
    }

    private fun flixbus(vararg cities: Triple<String, Double, Double>) = FlixBus(http { _, _ ->
        200 to cities.joinToString(",", "[", "]") { (name, lat, lon) -> """{"id":"flix-$name","name":"$name","country":"xx","location":{"lat":$lat,"lon":$lon}}""" }
    })

    @Test
    fun `cities that FlixBus doesn't know are found by name, island and other spellings`() = runBlocking {
        suspend fun find(text: String) = flixbus().findCities(text).map { it.name }
        assertEquals(listOf("Valletta, Malta"), find("malta"))
        assertEquals(listOf("Playa de las Américas, Tenerife", "Santa Cruz de Tenerife"), find("Tenerife"))
        assertEquals(find("Crete"), find("Kreta"))
        assertEquals(listOf(listOf("Bodø"), listOf("Palma de Mallorca"), listOf("Ísafjörður")), listOf("Bodo", "MAJORCA", " isafjordur").map { find(it) })
        assertEquals(emptyList(), find("--"))
    }

    @Test
    fun `a whole word goes before FlixBus's cities, the start of one after them`() = runBlocking {
        val flixbus = flixbus(Triple("Palmas", -10.2, -48.3))
        assertEquals(listOf("Palma de Mallorca", "Santa Cruz de La Palma", "Palmas", "Las Palmas de Gran Canaria"), flixbus.findCities("Palma").map { it.name })
        assertEquals("Palmas", flixbus.findCities("Pal").first().name)
        // One with just that name goes before all of them.
        assertEquals(listOf("Porto", "Porto-Vecchio, Corsica", "Vila Baleira, Porto Santo", "Porto Alegre", "Portoferraio, Elba"), flixbus(Triple("Porto", 41.1, -8.6), Triple("Porto Alegre", -30.0, -51.2)).findCities("porto").map { it.name })
        assertEquals("Palmas", flixbus.findCities("la").first().name)
        // The buses of a city that FlixBus knows after all aren't lost.
        assertEquals(listOf("flix-Malta"), flixbus(Triple("Malta", 35.9, 14.5)).findCities("Malta").map { it.id })
    }

    @Test
    fun `FlixBus isn't asked where a city it doesn't know leads`() = runBlocking {
        val malta = flixbus().findCities("Malta").single()
        assertEquals(emptyList(), FlixBus(http { _, _ -> error("Nothing to ask") }).reachable(malta))
    }
}

class HttpTest {
    @Test
    fun `answers are remembered on disk until they expire`() = runBlocking {
        val folder = createTempDirectory().toFile()
        var now = 0L
        var asked = 0
        suspend fun ask() = http(DiskCache(folder) { now }) { _, _ -> asked++; 200 to "answer" }.get("https://example.com/", emptyMap(), 1.hours) { it }
        repeat(2) { assertEquals("answer", ask()) }
        assertEquals(1, asked)
        now = 2.hours.inWholeMilliseconds
        ask()
        assertEquals(2, asked)
        now = 9.hours.inWholeMilliseconds
        DiskCache(folder) { now }.prune()
        assertEquals(emptyList<File>(), folder.listFiles()!!.toList())
        folder.deleteRecursively()
        Unit
    }

    private suspend fun Http.ask() = get("https://example.com/", emptyMap(), 1.hours) { it }

    /** Prices at 0:00, 1:00 and so on, asked for with [check]. */
    private class Prices(private val answer: (count: Int) -> Pair<Int, String>) {
        var hour = 0
        var asked = 0
        private val cache = DiskCache(null) { hour.hours.inWholeMilliseconds }
        suspend fun ask(check: PriceCheck, path: String = "", keep: Duration = PRICES, site: String = "example.com") = withContext(check) {
            http(cache) { _, _ -> answer(++asked) }.get("https://$site/$path", emptyMap(), keep) { it }
        }
    }
    private fun hour(hour: Int) = Instant.EPOCH.plusSeconds(hour * 3600L)

    @Test
    fun `a search knows when its prices were checked`() = runBlocking {
        val prices = Prices { 200 to "$it" }
        assertEquals(hour(0)..hour(0), PriceCheck(Instant.MIN).also { prices.ask(it) }.times)
        prices.hour = 4
        val later = PriceCheck(Instant.MIN)
        assertEquals(listOf("1", "2"), listOf(prices.ask(later), prices.ask(later, "other")))
        assertEquals(hour(0)..hour(4), later.times)
        // A list of cities is no price.
        assertNull(PriceCheck(Instant.MIN).also { prices.ask(it, "cities", 30.days) }.times)
    }

    @Test
    fun `old prices are only asked for again when that's wanted`() = runBlocking {
        val prices = Prices { 200 to "$it" }
        prices.ask(PriceCheck(Instant.MIN))
        prices.ask(PriceCheck(Instant.MIN), "cities", 30.days)
        prices.hour = 1
        val again = PriceCheck(hour(1))
        assertEquals(listOf("3", "3"), List(2) { prices.ask(again) })
        assertEquals("2", prices.ask(again, "cities", 30.days))
        assertEquals(hour(1)..hour(1) to false, again.times to again.incomplete)
    }

    @Test
    fun `an older price is better than none`() = runBlocking {
        val prices = Prices { if (it <= 3 || it == 7) 200 to "$it" else if (it == 4) 400 to "no" else throw UnknownHostException() }
        listOf("a", "b").forEach { prices.ask(PriceCheck(Instant.MIN), it) }
        prices.ask(PriceCheck(Instant.MIN), site = "example.org")
        prices.hour = 1
        val again = PriceCheck(hour(1))
        assertEquals("1", prices.ask(again, "a"))
        assertEquals(hour(0)..hour(0) to true, again.times to again.incomplete)
        // A site that can't be found is only tried once more, but others are still asked.
        repeat(5) { assertEquals("2", prices.ask(again, "b")) }
        assertEquals(6, prices.asked)
        assertEquals("7", prices.ask(again, site = "example.org"))
        assertFailsWith<OfflineException> { prices.ask(again, "c") }
        Unit
    }

    @Test
    fun `the same question asked several times at once is sent once`() = runBlocking {
        var asked = 0
        val http = http { _, n -> asked = n; Thread.sleep(50); 200 to "answer" }
        assertEquals(List(5) { "answer" }, List(5) { async(Dispatchers.Default) { http.ask() } }.awaitAll())
        assertEquals(1, asked)
    }

    @Test
    fun `a refusal reaches everyone who waits for the answer`() = runBlocking {
        var asked = 0
        val http = http { _, n -> asked = n; Thread.sleep(50); 403 to "" }
        supervisorScope {
            val all = List(5) { async(Dispatchers.Default) { http.ask() } }
            all.forEach { assertFailsWith<SourceException> { it.await() } }
        }
        assertEquals(1, asked)
    }

    @Test
    fun `stopping a search doesn't stop a new one that waits for the same answer`() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val http = http { _, n -> if (n == 1) { began.complete(Unit); Thread.sleep(60_000) }; 200 to "answer $n" }
        val old = async(Dispatchers.Default) { http.ask() }
        began.await()
        val new = async(Dispatchers.Unconfined) { http.ask() } // runs until it waits
        old.cancelAndJoin()
        assertEquals("answer 2", new.await())
    }

    @Test
    fun `gives up on a refusal at once but retries when busy`() {
        for ((code, tries) in listOf(403 to 1, 503 to 4)) {
            var asked = 0
            assertFailsWith<SourceException> {
                runBlocking { http { _, n -> asked = n; code to "" }.get("https://example.com/", emptyMap(), 1.hours) { it } }
            }
            assertEquals(tries, asked)
        }
    }

    @Test
    fun `without a connection it gives up soon`() {
        for ((error, kind) in listOf(UnknownHostException() to OfflineException::class, ConnectException() to TemporaryException::class)) {
            var asked = 0
            val e = assertFailsWith<SourceException> {
                runBlocking { http { _, n -> asked = n; throw error }.get("https://example.com/", emptyMap(), 1.hours) { it } }
            }
            assertEquals(2 to kind, asked to e::class)
        }
    }
}

class TransitousTest {
    private val graz = City("graz", "Graz", "AT", 47.067, 15.442)
    private val munich = City("muc", "Munich", "DE", 48.140, 11.558)
    private var asked = mutableListOf<HttpUrl>()

    private fun transitous(today: LocalDate = LocalDate.of(2026, 12, 24), stops: (HttpUrl) -> String = ::stops, answer: (HttpUrl) -> String): Transitous {
        val client = OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            synchronized(asked) { asked += chain.request().url }
            assertEquals("layover/1 (+https://example.com)", chain.request().header("User-Agent"))
            val body = if (chain.request().url.encodedPath.endsWith("/stops")) stops(chain.request().url) else answer(chain.request().url)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (body.startsWith("""{"error"""")) 400 else 200).message("")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }).build()
        return Transitous(Http(DiskCache(null), client, pause = Duration.ZERO), "layover/1 (+https://example.com)") { today }
    }

    /** A busy suburban stop in the middle, and the main station 1 km north of it. */
    private fun stops(url: HttpUrl): String {
        val (south, east) = url.queryParameter("min")!!.split(",").map { it.toDouble() }
        val (north, west) = url.queryParameter("max")!!.split(",").map { it.toDouble() }
        val lat = (south + north) / 2
        return """[{"name":"Centre","lat":$lat,"lon":${(east + west) / 2},"importance":0.9,"modes":["REGIONAL_RAIL","SUBWAY"]},
            {"name":"Main","lat":${lat + 0.009},"lon":${(east + west) / 2},"importance":0.1,"modes":["LONG_DISTANCE"]}]"""
    }

    private fun part(mode: String, name: String, from: String, start: String, to: String, end: String, at: City = ZAG, off: City = at) = """
        {"mode":"$mode","agencyName":"HŽ","agencyUrl":"https://www.hzpp.hr/","displayName":"$name","cancelled":false,
        "scheduledStartTime":"2027-02-${start}:00Z","scheduledEndTime":"2027-02-${end}:00Z",
        "from":{"name":"$from","tz":"Europe/Belgrade","lat":${off.lat},"lon":${off.lon}},"to":{"name":"$to","tz":"Europe/Vienna","lat":${at.lat},"lon":${at.lon}}}"""
    private fun plan(vararg itineraries: List<String>) = """{"itineraries":[${itineraries.joinToString(",") { """{"legs":[${it.joinToString(",")}]}""" }}]}"""

    @Test
    fun `a ride runs from the first train to the last`() = runBlocking {
        val direct = listOf(
            part("WALK", "", "START", "01T05:50", "Zagreb", "01T06:00"), part("LONG_DISTANCE", "EC 78", "Zagreb", "01T06:09", "Graz Hbf", "01T10:33"),
            part("SUBWAY", "U1", "Graz Hbf", "01T10:40", "Graz", "01T10:45"),
        )
        val slower = listOf(
            part("REGIONAL_RAIL", "R 1", "Zagreb", "01T06:00", "Maribor", "01T08:00"), part("WALK", "", "Maribor", "01T08:00", "Maribor", "01T08:05"),
            part("REGIONAL_RAIL", "R 2", "Maribor", "01T08:30", "Graz Hbf", "01T10:40"),
        )
        val leg = transitous { plan(direct, slower, direct) }.rides(ZAG, graz, START, 2).single()
        assertEquals("Zagreb to Graz Hbf, EC 78", "${leg.from} to ${leg.to}, ${leg.number}")
        assertEquals("07:09 to 11:33", "${leg.depart.toLocalTime()} to ${leg.arrive.toLocalTime()}")
        val plan = asked.single { it.encodedPath.endsWith("/plan") }
        assertEquals(ZAG.lat + 0.009, plan.queryParameter("fromPlace")!!.substringBefore(",").toDouble(), 1e-6) // the main station
    }

    @Test
    fun `a town's own station comes before one in the next village`() = runBlocking {
        val fuessen = City("fue", "Füssen", "DE", 47.570, 10.700)
        fun stop(name: String, lat: Double, lon: Double, importance: Double, mode: String = "REGIONAL_RAIL") = """{"name":"$name","lat":$lat,"lon":$lon,"importance":$importance,"modes":["$mode"]}"""
        val village = stop("Musau", 47.540, 10.670, 0.0007)
        suspend fun from(vararg stops: String): Double {
            asked.clear()
            transitous(stops = { stops.joinToString(",", "[", "]") }) { plan() }.rides(fuessen, graz, START, 1)
            return asked.single { it.encodedPath.endsWith("/plan") }.queryParameter("fromPlace")!!.substringBefore(",").toDouble()
        }
        assertEquals(47.569, from(village, stop("Füssen", 47.569, 10.697, 0.0006)))
        // One with long-distance trains still comes first, and in a big city, the busiest of those.
        assertEquals(47.540, from(stop("Main", 47.540, 10.670, 0.0001, "LONG_DISTANCE"), stop("Füssen", 47.569, 10.697, 0.0006)))
        assertEquals(47.540, from(stop("Main", 47.540, 10.670, 0.02, "LONG_DISTANCE"), stop("Centre", 47.569, 10.697, 0.01, "LONG_DISTANCE")))
    }

    @Test
    fun `a place without a station has the nearest one that a road leads to`() = runBlocking {
        val mont = City("mont", "Le Mont Saint-Michel", "FR", 48.614, -1.510)
        fun stop(name: String, lat: Double, importance: Double) = """{"name":"$name","lat":$lat,"lon":-1.507,"importance":$importance,"modes":["REGIONAL_RAIL"]}"""
        suspend fun near(road: String, vararg stops: String): Station? {
            asked.clear()
            return transitous(stops = { url ->
                val south = url.queryParameter("min")!!.substringBefore(",").toDouble()
                stops.filter { it.substringAfter("\"lat\":").substringBefore(",").toDouble() > south }.joinToString(",", "[", "]")
            }) { """{"itineraries":[],"direct":[$road]}""" }.stationNear(mont)
        }
        val road = """{"legs":[{"mode":"BIKE","distance":7840.0}]}"""
        val far = arrayOf(stop("Avranches", 48.50, 0.9), stop("Pontorson", 48.5527, 0.1))
        val station = near(road, *far)!!
        assertEquals(listOf("Pontorson", "mont", "48.5527", "7.84"), listOf(station.place.name, station.place.id, "${station.place.lat}", "${station.km}"))
        assertEquals(1, asked.count { it.encodedPath.endsWith("/plan") })
        // Across water, there's none. And a ferry isn't a road.
        assertNull(near("", *far))
        assertNull(near("""{"legs":[{"mode":"BIKE","distance":900.0},{"mode":"FERRY","distance":9000.0}]}""", *far))
        // With a station of its own, there's nothing to look for.
        assertNull(near(road, stop("Mont", 48.60, 0.1), *far))
        assertEquals(1, asked.size)
        assertNull(near(road))
    }

    private suspend fun ride(from: City, to: City, adults: Int = 1, daysAhead: Long = 30, changes: Int = 0, start: String = "01T06:09", end: String = "01T10:33"): Leg {
        val parts = List(changes) { part("REGIONAL_RAIL", "R $it", "A", start, "B", start) } + part("LONG_DISTANCE", "EC 78", "A", start, "B", end, to)
        return transitous(START.minusDays(daysAhead)) { plan(parts) }.rides(from, to, START, adults).single()
    }

    @Test
    fun `trains from Croatia cost what HŽPP publishes`() = runBlocking {
        val ljubljana = City("lj", "Ljubljana", "SI", 46.0569, 14.5058)
        val maribor = City("mb", "Maribor", "SI", 46.5547, 15.6459)
        val early = ride(ZAG, graz, adults = 2, daysAhead = 3)
        assertEquals(45.6 to 3, early.fare to early.tariff?.daysAhead)
        assertEquals("https://hzpp.hr/en/international/graz", early.url)
        for (days in 1L..2L) assertEquals(24.2 to 1, ride(ZAG, graz, daysAhead = days).let { it.fare to it.tariff?.daysAhead })
        assertEquals(listOf(9.0, 15.2, 30.3, 30.3 + 25.3), listOf(1, 2, 5, 9).map { ride(ZAG, ljubljana, adults = it).fare }) // group tickets
        assertEquals(0, ride(ZAG, ljubljana, daysAhead = 0).tariff?.daysAhead)
        assertNotNull(ride(ZAG, maribor, changes = 1).tariff)
        assertNotNull(ride(ZAG, graz, start = "01T03:53", end = "01T08:22").tariff) // leaves at 4:53
        assertFalse(Trip(listOf(early), 2).estimated)
    }

    @Test
    fun `HŽPP's fare is counted anew as the day gets closer, and guesses stay`() = runBlocking {
        val early = ride(ZAG, graz, adults = 2, daysAhead = 5)
        fun again(daysAhead: Long) = Hzpp.again(early, 2, START.minusDays(daysAhead)).let { it.fare to it.tariff?.daysAhead }
        assertEquals(listOf(45.6 to 3, 48.4 to 1, 48.4 to null), listOf(3L, 1L, 0L).map(::again))
        val guess = ride(graz, ZAG, adults = 2)
        assertEquals(guess, Hzpp.again(guess, 2, START))
    }

    @Test
    fun `a hop within Budapest isn't a change on the way`() = runBlocking {
        val budapest = City("bud", "Budapest", "HU", 47.474, 19.099)
        val kelenfold = City("", "", "", 47.464, 19.020)
        val zidaniMost = City("", "", "", 46.085, 15.169)
        for ((change, tariff) in listOf(kelenfold to 0, zidaniMost to null)) {
            val leg = transitous { plan(listOf(
                part("LONG_DISTANCE", "IC 201", "Zagreb", "01T14:57", "Change", "01T21:16", change), part("LONG_DISTANCE", "EC 343", "Change", "01T21:18", "Budapest-Keleti", "01T21:35", budapest),
            )) }.rides(ZAG, budapest, START, 1).single()
            assertEquals(Triple(30.6, 1, tariff), Triple(leg.fare, leg.changes, leg.tariff?.daysAhead))
        }
    }

    @Test
    fun `HŽPP's fare is only a guess for other trains, days and directions`() = runBlocking {
        val others = listOf(
            ride(graz, ZAG), ride(ZAG, graz, changes = 1), ride(ZAG, munich, start = "01T18:22", end = "02T04:50"),
            transitous(LocalDate.of(2027, 12, 1)) { plan(listOf(part("LONG_DISTANCE", "EC 78", "A", "01T06:09", "B", "01T10:33").replace("2027-02", "2028-02"))) }
                .rides(ZAG, graz, LocalDate.of(2028, 2, 1), 1).single(),
        )
        assertEquals(listOf(22.8, 22.8, 54.4, 22.8), others.map { it.fare })
        val today = ride(ZAG, graz, daysAhead = 0)
        assertEquals(24.2, today.fare)
        for (leg in others + today) {
            assertNull(leg.tariff)
            assertEquals("https://www.hzpp.hr/", leg.url)
            assertTrue(Trip(listOf(leg), 1).let { it.estimated && it.byTrain })
        }
        val linz = City("far", "Linz", "AT", 48.306, 14.286)
        assertEquals(2 * trainEstimate(distanceKm(ZAG.lat, ZAG.lon, linz.lat, linz.lon), false), ride(ZAG, linz, adults = 2).fare)
    }

    @Test
    fun `a fast train to, from or in Germany costs more shortly before and at the weekend`() = runBlocking {
        val frankfurt = City("fra", "Frankfurt", "DE", 50.107, 8.664)
        val duesseldorf = City("dus", "Düsseldorf", "DE", 51.220, 6.794) // EUR 21 by its distance
        fun part(mode: String) = part(mode, "ICE 722", "A", "01T06:09", "B", "01T08:00", duesseldorf).replace("https://www.hzpp.hr/", "")
        suspend fun ride(daysAhead: Long, mode: String = "HIGHSPEED_RAIL", adults: Int = 1) =
            transitous(START.minusDays(daysAhead)) { plan(listOf(part(mode))) }.rides(frankfurt, duesseldorf, START, adults).single()
        assertEquals(DayOfWeek.MONDAY, START.dayOfWeek)
        assertEquals(listOf(27.0, 27.0, 22.0, 17.0, 10.0, 10.0), listOf(0L, 4L, 14L, 24L, 87L, 200L).map { ride(it).fare })
        assertEquals(2 * 27.0, ride(4, adults = 2).fare)
        assertEquals(listOf(21.0, 21.0), listOf(4L, 87L).map { ride(it, "REGIONAL_RAIL").fare }) // the same every day
        val eindhoven = City("ein", "Eindhoven", "NL", 51.443, 5.479) // EUR 29
        suspend fun abroad(from: City, to: City) = transitous(START.minusDays(4)) { plan(listOf(part("LONG_DISTANCE"))) }.rides(from, to, START, 1).single().fare
        assertEquals(listOf(37.0, 37.0), listOf(abroad(frankfurt, eindhoven), abroad(eindhoven, frankfurt)))
        assertEquals(54.4, abroad(munich, ZAG)) // the Croatian railway's fare is known
        val week = (0L..6L).map { germanEstimate(394.0, START.plusDays(it), ahead = 24) } // as far as those cities are from each other on average
        assertEquals(listOf(32.0, 26.0, 26.0, 36.0, 45.0, 34.0, 45.0), week)
        assertEquals(7.0, germanEstimate(20.0, START.plusDays(1), ahead = 87))
        // Its timetable names no site to book on, others do.
        assertEquals("https://int.bahn.de/en" to true, ride(4).let { it.url to Trip(listOf(it), 1).estimated })
        assertEquals("https://www.hzpp.hr/", ride(munich, graz).url)
    }

    @Test
    fun `a Swiss train has the Swiss price, but not a through train from abroad`() = runBlocking {
        val basel = City("bsl", "Basel", "CH", 47.558, 7.573)
        val interlaken = City("int", "Interlaken", "CH", 46.690, 7.869)
        val strasbourg = City("sxb", "Strasbourg", "FR", 48.584, 7.746)
        fun part(mode: String, a: City, start: String, b: City, end: String) = """
            {"mode":"$mode","agencyName":"SBB","displayName":"X","scheduledStartTime":"2027-02-01T$start:00Z","scheduledEndTime":"2027-02-01T$end:00Z",
            "from":{"name":"${a.name}","tz":"${a.zone}","lat":${a.lat},"lon":${a.lon}},"to":{"name":"${b.name}","tz":"${b.zone}","lat":${b.lat},"lon":${b.lon}}}"""
        suspend fun fare(from: City, to: City, vararg parts: String, adults: Int = 1) = transitous { plan(parts.toList()) }.rides(from, to, START, adults).single().fare
        val home = part("LONG_DISTANCE", basel, "10:00", interlaken, "12:00")
        assertEquals(listOf(65.0, 130.0), listOf(1, 2).map { fare(basel, interlaken, home, adults = it) }) // normally 64 francs
        // The regional train over the border needs a ticket of its own, in both directions.
        assertEquals(65.0 + 16, fare(strasbourg, interlaken, part("REGIONAL_RAIL", strasbourg, "08:00", basel, "09:20"), home))
        assertEquals(2 * (65.0 + 16), fare(interlaken, strasbourg, part("LONG_DISTANCE", interlaken, "08:00", basel, "10:00"), part("REGIONAL_RAIL", basel, "10:30", strasbourg, "12:00"), adults = 2))
        // A through train may have cheap tickets for all of it, and one that only goes to the border has nothing to add.
        val through = trainEstimate(distanceKm(strasbourg.lat, strasbourg.lon, interlaken.lat, interlaken.lon), false)
        assertEquals(24.0, through)
        assertEquals(through, fare(strasbourg, interlaken, part("HIGHSPEED_RAIL", strasbourg, "08:00", basel, "09:20"), home))
        assertEquals(16.0, fare(strasbourg, basel, part("REGIONAL_RAIL", strasbourg, "08:00", basel, "09:20")))
    }

    @Test
    fun `time on a sleeper doesn't count as awake and costs a couchette`() = runBlocking {
        val leg = transitous { plan(listOf(
            part("NIGHT_RAIL", "EN 40414", "Zagreb", "01T18:21", "Salzburg", "02T03:21"), part("REGIONAL_RAIL", "BRB", "Salzburg", "02T04:00", "Munich", "02T06:00"),
        )) }.rides(ZAG, munich, START, 1).single()
        assertEquals(11 * 60 + 39L - 9 * 60, leg.awake.toMinutes())
        assertEquals(trainEstimate(distanceKm(ZAG.lat, ZAG.lon, munich.lat, munich.lon), false) + 20, leg.fare)
    }

    @Test
    fun `finds cities by day, near ones even after a long wait, and by sleeper`() = runBlocking {
        val linz = City("far", "Linz", "AT", 48.306, 14.286)
        val minutes = mapOf("47.067" to 400, "48.306" to 500, "48.14" to 900)
        val source = transitous { url ->
            val night = "NIGHT_RAIL" in url.queryParameter("transitModes")!!
            """{"transit_durations":[${url.queryParameter("many")!!.split(",").joinToString(",") { place ->
                val m = minutes.getValue(place.substringBefore(";"))
                if (night == (m == 900)) """[{"duration":${m * 60}.0,"transfers":0}]""" else "[]"
            }}]}"""
        }
        val found = source.reachable(ZAG, listOf(graz, linz, munich), arriving = false, Query(ZAG, BUH, START, START.plusDays(6)), START.plusDays(60))
        assertEquals(listOf("Graz 300 false", "Munich 900 true"), found.map { "${it.name} ${it.rideMinutes} ${it.overnight}" })
        assertEquals(22.8, found.first().priceHint)
        assertEquals(3, asked.count { "one-to-many" in it.encodedPath })
        val byDay = source.reachable(ZAG, listOf(graz, linz, munich), arriving = false, Query(ZAG, BUH, START, START.plusDays(6), avoidNight = true), START.plusDays(60))
        assertEquals(listOf("Graz"), byDay.map { it.name })
        assertTrue(asked.mapNotNull { it.queryParameter("time") }.all { it.startsWith("2027-02-10") }) // a Wednesday
        asked.clear() // when timetables end before that day, the last Wednesday they cover has to do
        source.reachable(ZAG, listOf(graz, linz, munich), arriving = false, Query(ZAG, BUH, START, START.plusDays(6)), LocalDate.of(2027, 2, 5))
        assertTrue(asked.mapNotNull { it.queryParameter("time") }.let { times -> times.size == 3 && times.all { it.startsWith("2027-02-03") } })
    }

    @Test
    fun `without a timetable for the day, trains run at the times of another one`() = runBlocking {
        val day = LocalDate.of(2027, 4, 5) // in summer time
        val leg = transitous { plan(listOf(part("LONG_DISTANCE", "EC 78", "Zagreb", "01T06:09", "Graz Hbf", "01T10:33", graz))) }.rides(ZAG, graz, day, 2, like = START).single()
        assertEquals("2027-04-05T07:09+02:00 to 2027-04-05T11:33+02:00", "${leg.depart.toOffsetDateTime()} to ${leg.arrive.toOffsetDateTime()}")
        assertEquals(leg.depart to leg.arrive, leg.segments.single().let { it.depart to it.arrive })
        assertEquals("2027-01-31T23:00:00Z", asked.last().queryParameter("time"))
        assertEquals(Triple(START, 45.6, 3), Triple(leg.timesFrom, leg.fare, leg.tariff?.daysAhead))
    }

    @Test
    fun `an expected train is looked for again`() = runBlocking {
        val day = LocalDate.of(2027, 4, 5)
        fun train(start: String, end: String) = part("LONG_DISTANCE", "EC 79", "Zagreb", "05T$start", "Graz Hbf", "05T$end", graz).replace("2027-02", "2027-04")
        val expected = transitous { plan(listOf(part("LONG_DISTANCE", "EC 78", "Zagreb", "01T06:09", "Graz Hbf", "01T10:33", graz))) }.rides(ZAG, graz, day, 2, like = START).single()
        suspend fun again(answer: String): Leg? {
            asked.clear()
            return transitous { answer }.again(expected, 2)
        }
        fun plans(vararg trains: String) = plan(*trains.map { listOf(it) }.toTypedArray())
        val same = again(plans(train("04:40", "09:04"), train("05:09", "09:33")))!!
        assertEquals(expected.copy(number = "EC 79", segments = same.segments, timesFrom = null), same)
        assertEquals("2027-04-04T22:00:00Z", asked.last().queryParameter("time"))
        assertEquals("07:19 to 11:43", again(plans(train("05:19", "09:43"), train("06:09", "10:33")))!!.let { "${it.depart.toLocalTime()} to ${it.arrive.toLocalTime()}" })
        assertNull(again(plans(train("06:20", "10:44"))))
        // As long as the day has no timetable, or an empty one, it stays as it is.
        assertEquals(expected, again("""{"error":"query time 2027-04-04 22:00 is outside of loaded timetable window [2026-11-30 00:00, 2027-03-21 00:00["}"""))
        assertEquals(expected, again(plan()))
        assertFailsWith<RefusedException> { again("""{"error":"who are you?"}""") }
        val known = expected.copy(timesFrom = null)
        assertEquals(known, transitous { error("not asked for") }.again(known, 2))
    }

    @Test
    fun `the refusal of a late date says how far timetables reach`() = runBlocking {
        fun query(start: LocalDate) = Query(ZAG, BUH, start, start.plusDays(6))
        val end = LocalDate.of(2027, 3, 18)
        val source = transitous { url ->
            val time = url.queryParameter("time")!!
            if (time < "$end") plan() else """{"error":"query time $time is outside of loaded timetable window [2026-11-27 00:00, $end 00:00["}"""
        }
        for (start in listOf("2027-03-12", "2027-03-18", "2027-06-01")) assertEquals(end.minusDays(1), source.lastDay(query(LocalDate.parse(start))))
        assertTrue(source.lastDay(query(LocalDate.of(2027, 3, 11))) >= LocalDate.of(2027, 3, 17))
        // If the words change one day, the search goes on as if nothing were missing.
        val late = query(LocalDate.of(2027, 6, 1))
        assertTrue(transitous { """{"error":"too late"}""" }.lastDay(late) >= late.end)
    }

    /** What leaves a station on each day, by the vehicles that were asked for. */
    private fun departures(count: (LocalDate, String) -> Int) = companies { day, modes -> mapOf("Renfe" to count(day, modes)) }

    /** The same for several companies. */
    private fun companies(count: (LocalDate, String) -> Map<String, Int>): (HttpUrl) -> String = { url ->
        check(url.encodedPath.endsWith("/stoptimes")) { url }
        val day = Instant.parse(url.queryParameter("time")!!).atZone(ZoneId.of("Europe/Madrid")).toLocalDate()
        """{"stopTimes":[${count(day, url.queryParameter("mode")!!).flatMap { (name, trains) -> List(trains) { """{"agencyName":"$name"}""" } }.joinToString(",")}]}"""
    }

    @Test
    fun `a city's trains may end before the others'`() = runBlocking {
        val last = LocalDate.of(2027, 3, 20)
        val madrid = City("mad", "Madrid", "ES", 40.41, -3.69)
        suspend fun end(city: City = madrid, count: (LocalDate, String) -> Int): LocalDate {
            asked.clear()
            return transitous(answer = departures(count)).lastDay(city, last)
        }
        val renfe = LocalDate.of(2027, 1, 26)
        assertEquals(renfe, end { day, _ -> if (day <= renfe) 60 else 12 })
        assertTrue(asked.size <= 15)
        assertEquals(last, end { day, _ -> if (day <= renfe) 30 else 25 })
        assertEquals(2, asked.count { it.encodedPath.endsWith("/stoptimes") }) // it's enough to look at the start and the end
        // A station with a few fast trains only counts the regional ones, too. Elsewhere those may be suburban, so they don't.
        assertEquals(last, end { day, modes -> if ("REGIONAL_RAIL" in modes) 20 else if (day <= renfe) 3 else 0 })
        assertEquals(last, end { day, modes -> if ("REGIONAL_RAIL" in modes && day <= renfe) 900 else 40 })
        // Without any trains, there's nothing to compare.
        assertEquals(last, end { _, _ -> 0 })
        assertEquals(LocalDate.of(2026, 12, 31), transitous(answer = departures { _, _ -> error("not asked for") }).lastDay(madrid, LocalDate.of(2026, 12, 31)))
        // To a small place, it's buses that count.
        assertEquals(renfe, end(smallPlace("Ronda", "ES", 36.74, -5.17)) { day, modes -> if ("BUS" in modes && day <= renfe) 4 else 0 })
        assertEquals("36.74,-5.17", asked.last().queryParameter("center"))
    }

    @Test
    fun `a city's trains end with its biggest company's`() = runBlocking {
        val last = LocalDate.of(2027, 3, 20)
        val renfe = LocalDate.of(2027, 1, 26)
        suspend fun end(today: LocalDate = LocalDate.of(2027, 1, 1), count: (LocalDate) -> Map<String, Int>): LocalDate {
            asked.clear()
            return transitous(today, answer = companies { day, _ -> count(day) }).lastDay(City("mad", "Madrid", "ES", 40.41, -3.69), last)
        }
        // As at Madrid's Atocha station, where the others run more trains by then.
        assertEquals(renfe, end { day -> if (day <= renfe) mapOf("Renfe" to 88, "iryo" to 18, "Ouigo" to 10) else mapOf("iryo" to 33, "Ouigo" to 11) })
        // They leave from several stations.
        assertEquals(setOf("40.41,-3.69 5000"), asked.filter { it.encodedPath.endsWith("/stoptimes") }.map { "${it.queryParameter("center")} ${it.queryParameter("radius")}" }.toSet())
        // The 6th of January is a holiday, so the day before says more.
        assertTrue(asked.mapNotNull { it.queryParameter("time") }.let { times -> times.any { it.startsWith("2027-01-05") } && times.none { it.startsWith("2027-01-06") } })
        // It's not the end if a small company stops, all run a bit less or one gets another name.
        assertEquals(last, end { day -> if (day <= renfe) mapOf("ÖBB" to 80, "Westbahn" to 30) else mapOf("ÖBB" to 80) })
        assertEquals(last, end { day -> if (day <= renfe) mapOf("ÖBB" to 80, "Westbahn" to 30) else mapOf("ÖBB" to 35, "Westbahn" to 12) })
        assertEquals(last, end { day -> if (day <= renfe) mapOf("HŽ Putnicki" to 19, "ÖBB" to 2) else mapOf("HŽ Putnički" to 18, "ÖBB" to 2) })
    }

    private fun place(name: String, kind: String, country: String, lat: Double, lon: Double, region: String = "") =
        """{"name":"$name","category":"$kind","country":"$country","lat":$lat,"lon":$lon,"areas":[{"name":"$region","adminLevel":4.0},{"name":"x","adminLevel":8.0}]}"""

    @Test
    fun `small places are villages, towns and islands in Europe`() = runBlocking {
        suspend fun names(vararg places: String) = transitous { places.joinToString(",", "[", "]") }.places("Neustadt").map { "${it.name} ${it.country}" }
        assertEquals(listOf("Ronda ES"), names(place("Ronda", "place_capital_8", "ES", 36.742, -5.167), place("Ronda", "town", "PH", 10.0, 123.4), place("Ronda", "pub_16", "ES", 38.3, -0.8)))
        // The town on an island comes instead of the middle of it, which no bus goes to.
        assertEquals(listOf("Capri IT"), names(place("Capri", "island", "IT", 40.542, 14.196), place("Capri", "village", "IT", 40.549, 14.244)))
        assertEquals(listOf("Santorini GR"), names(place("Santorini", "island", "GR", 36.358, 25.354)))
        assertEquals(
            listOf("Neustadt (Bavaria) DE", "Neustadt (Saxony) DE", "Neustadt AT"),
            names(place("Neustadt", "town", "DE", 50.3, 10.2, "Bavaria"), place("Neustadt", "town", "DE", 51.0, 14.2, "Saxony"), place("Neustadt", "village", "AT", 47.8, 16.2, "Lower Austria")),
        )
        val place = transitous { "[${place("Hallstatt", "village", "AT", 47.562, 13.649)}]" }.places("Hallstatt").single()
        assertTrue(place.isSmall && place in MoreCities && !graz.isSmall) // so FlixBus isn't asked about it
        assertEquals(emptyList(), transitous { error("not asked for") }.places("Ha"))
    }

    @Test
    fun `small places are only looked for when no city has that name`() = runBlocking {
        val hallstatt = place("Hallstatt", "village", "AT", 47.562, 13.649)
        suspend fun find(text: String, cities: List<City>, answer: String): List<String> {
            asked.clear()
            val ground = object : GroundSource by FlixBus(Http(DiskCache(null))) { override suspend fun findCities(text: String) = cities }
            return findCities(text, ground, transitous { answer }).map { it.name }
        }
        assertEquals(listOf("Hallstatt"), find("hallstatt", emptyList(), "[$hallstatt]"))
        assertEquals(listOf("Hallstatt", "Graz"), find("Hallstatt", listOf(graz), "[$hallstatt]"))
        assertEquals(listOf("Graz", "Hallstatt"), find("Halls", listOf(graz), "[$hallstatt]"))
        assertEquals(listOf("Graz"), find("Gräz", listOf(graz), "[$hallstatt]"))
        assertEquals(0, asked.size)
        // FlixBus knows it by its local name.
        assertEquals(listOf("Graz"), find("Gratz", listOf(graz), "[${place("Gratz", "city", "AT", 47.07, 15.44)}]"))
        // If nobody answers, what's known stays, and without anything it's said.
        val refused = """{"error":"busy"}"""
        assertEquals(listOf("Graz"), find("Hallstatt", listOf(graz), refused))
        assertFailsWith<SourceException> { find("Hallstatt", emptyList(), refused) }
    }

    /** One of the parts by road, with how far that is. */
    private fun road(mode: String, start: String, end: String, km: Double) =
        part(mode, "", "x", start, "y", end).replace(""""cancelled":false""", """"duration":${ChronoUnit.SECONDS.between(LocalDateTime.parse("2027-02-$start:00"), LocalDateTime.parse("2027-02-$end:00"))},"distance":${km * 1000}""")

    @Test
    fun `a ride to a small place takes buses, ferries and a taxi, too`() = runBlocking {
        val hallstatt = smallPlace("Hallstatt", "AT", 47.562, 13.649)
        val byBus = listOf(
            part("LONG_DISTANCE", "IC 1", "Graz", "01T06:00", "Steg", "01T09:00"), part("WALK", "", "Steg", "01T09:00", "Steg", "01T09:04"),
            part("BUS", "542", "Steg", "01T09:10", "Gosaumühle", "01T09:20"), part("FERRY", "18529", "Gosaumühle", "01T09:30", "Hallstatt", "01T09:40"), part("WALK", "", "Hallstatt", "01T09:40", "END", "01T09:45"),
        )
        val late = part("LONG_DISTANCE", "IC 2", "Graz", "01T15:00", "Obertraun", "01T18:00")
        val drive = """{"direct":[{"legs":[${road("CAR", "01T10:00", "01T10:07", 4.6)},${road("WALK", "01T10:07", "01T10:09", 0.1)}]}]}"""
        fun source(walking: String, vararg driving: List<String>) = transitous { url ->
            if (url.queryParameter("directModes") != null) drive else if (url.queryParameter("postTransitModes") == null) walking else plan(*driving)
        }
        val rides = source(plan(byBus), listOf(late, road("CAR", "01T18:00", "01T18:10", 5.2), road("WALK", "01T18:10", "01T18:12", 0.1))).rides(graz, hallstatt, START, 2)
        assertEquals(listOf("IC 1 + Bus 542 + Ferry", "IC 2 + Taxi"), rides.map { it.number })
        assertEquals(listOf("10:40", "19:17"), rides.map { "${it.arrive.toLocalTime()}" }) // without the walk, but with 5 minutes to get the taxi and its 12
        assertEquals(listOf(null, Mode.BUS, Mode.FERRY), rides[0].segments.map { it.vehicle })
        assertEquals("Obertraun to Hallstatt", rides[1].segments.last().let { "${it.fromCity} to ${it.toCity}" })
        assertEquals(taxiEstimate(4.0) - 2 * ferryEstimate(0.0), rides[1].fare - rides[0].fare) // one taxi for both of you
        val (walking, driving) = asked.filter { it.queryParameter("timetableView") != null }
        assertEquals("47.562,13.649", walking.queryParameter("toPlace")) // the very spot
        assertTrue("BUS" in walking.queryParameter("transitModes")!! && "BUS" !in driving.queryParameter("transitModes")!!) // a taxi waits at stations
        assertEquals("840", driving.queryParameter("maxPostTransitTime")) // 9 minutes to the nearest station, and 5 more
        assertTrue(asked.first { it.queryParameter("directModes") != null }.queryParameter("maxDirectTime")!!.toInt() <= 3600) // two hours take the server too long
        // Without any trains around, a bus stop has to do. A short drive is a walk.
        asked.clear()
        val onlyBus = part("BUS", "Graz - Wien - all stops", "Graz", "01T15:00", "Gosau", "01T18:00")
        val onFoot = transitous { url ->
            if (url.queryParameter("directModes") != null) drive else if ("BUS" in url.queryParameter("transitModes")!! && url.queryParameter("postTransitModes") != null) plan(listOf(onlyBus, road("CAR", "01T18:00", "01T18:03", 1.2))) else plan()
        }.rides(graz, hallstatt, START, 2).single()
        assertEquals(Triple("Bus", Mode.BUS, 0), Triple(onFoot.number, onFoot.look, onFoot.changes))
        // The same from there: the taxi comes first.
        val back = transitous { url -> if (url.queryParameter("directModes") != null) drive else if (url.queryParameter("preTransitModes") == null) plan() else plan(listOf(road("CAR", "01T05:48", "01T06:00", 5.2), part("LONG_DISTANCE", "IC 3", "Obertraun", "01T15:00", "Graz", "01T18:00"))) }.rides(hallstatt, graz, START, 5).single()
        assertEquals("Hallstatt 15:43, Obertraun 16:00", "${back.from} ${back.depart.toLocalTime()}, ${back.segments[1].fromCity} ${back.segments[1].depart.toLocalTime()}")
    }

    @Test
    fun `a ferry costs more than a train that goes as far`() = runBlocking {
        val athens = City("ath", "Athens", "GR", 37.984, 23.728)
        val piraeus = City("pir", "Piraeus", "GR", 37.943, 23.642)
        val hydra = smallPlace("Hydra", "GR", 37.351, 23.467)
        val metro = part("SUBURBAN", "M1", "Athens", "01T06:00", "Piraeus", "01T06:30", piraeus, off = athens)
        val ferry = part("FERRY", "Flying Cat", "Piraeus", "01T07:00", "Hydra", "01T08:30", hydra, off = piraeus)
        suspend fun fare(from: City, vararg parts: String) = transitous { plan(parts.toList()) }.rides(from, hydra, START, 2).single().fare
        assertEquals(listOf(17.0, 20.0, 34.0, 47.0, 52.0), listOf(27.0, 33.0, 66.0, 155.0, 185.0).map(::ferryEstimate)) // about EUR 10, 17 to 25, 40, 41 to 51, and 53
        assertEquals(2 * 34.0, fare(piraeus, ferry))
        assertEquals(2 * 34.0 + 2 * 7, fare(athens, metro, ferry)) // and a guess for the way to the port
    }

    @Test
    fun `there's time to board a ferry`() = runBlocking {
        val hydra = smallPlace("Hydra", "GR", 37.351, 23.467)
        fun metro(end: String) = part("SUBURBAN", "M1", "Athens", "01T06:00", "Piraeus", "01T$end")
        fun ferry(end: String) = part("FERRY", "Flying Cat", "Piraeus", "01T07:00", "Hydra", "01T$end")
        suspend fun times(end: String) = transitous { url -> plan(listOf(metro(if (url.queryParameter("minTransferTime") == "20") "06:37" else "06:58"), ferry(end))) }
            .rides(ZAG, hydra, START, 2).single().let { ride -> ride.look to ride.segments.map { "${it.arrive.toLocalTime()}" } }
        assertEquals(Mode.FERRY to listOf("07:37", "09:30"), times("08:30"))
        assertEquals(Mode.TRAIN to listOf("07:58", "08:04"), times("07:04")) // a short one waits
    }

    @Test
    fun `an expected train isn't missing while only other companies' trains are out`() = runBlocking {
        val day = LocalDate.of(2027, 2, 10)
        val a = City("a", "Málaga", "ES", 36.711, -4.433)
        val expected = Leg(
            Mode.TRAIN, "Málaga", "Madrid", day.atTime(9, 0).atZone(ZoneId.of("Europe/Madrid")), day.atTime(12, 0).atZone(ZoneId.of("Europe/Madrid")), 40.0,
            id = "36.711,-4.433,ES;40.406,-3.69,ES", timesFrom = LocalDate.of(2027, 1, 20),
        )
        suspend fun again(after: Int) = transitous { url ->
            if (url.encodedPath.endsWith("/stoptimes")) departures { day, _ -> if (day < LocalDate.of(2027, 1, 27)) 30 else after }(url)
            else plan(listOf(part("HIGHSPEED_RAIL", "Ouigo", "Málaga", "10T14:00", "Madrid", "10T17:00", a)))
        }.again(expected, 2)
        assertEquals(expected, again(after = 5))
        assertNull(again(after = 30))
    }
}
