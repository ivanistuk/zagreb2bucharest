package layover

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface GroundSource {
    suspend fun findCities(text: String): List<City>
    suspend fun reachable(city: City): List<City>
    suspend fun rides(from: City, to: City, day: LocalDate, adults: Int): List<Leg>

    /** A [ride] from an earlier search at its price now, and at its new times if it was moved. Null if it isn't for sale any more. */
    suspend fun again(ride: Leg, adults: Int): Leg?
}

interface FlightSource {
    /** The cheapest direct flights for each airport on the side that [varyOrigins] names. */
    suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean): List<Leg>

    /** Only the few cheapest flights from any of the airports to any other, in one search. */
    suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int = 0): List<Leg>

    /** The few cheapest direct flights of all airlines but Ryanair, in one search. */
    suspend fun cheapestOfOthers(from: List<Airport>, to: List<Airport>, q: Query): List<Leg>

    /** The cheapest and the quickest flights with at most one change. */
    suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query): List<Leg>

    /** What the flights of this [leg] cost in one booking, or null if it isn't for sale like that. */
    suspend fun together(leg: Leg, q: Query): Offer?

    /** The flights of a [leg] from an earlier search as they're sold in one booking now, at their new times if they were moved within the day. */
    suspend fun again(leg: Leg, q: Query): Leg?
}

interface FareFinder {
    /** The lowest fare per person on these dates to each airport that has flights from this one. */
    suspend fun lowest(from: Airport, q: Query): Map<String, Double>

    suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query): List<Leg>

    /** The flight that leaves at this very time, or null if it has no fare. */
    suspend fun flightAt(from: Airport, to: Airport, depart: ZonedDateTime, q: Query): Leg?
}

private val DAY_FIRST: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
private val DOTTED: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")
private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.textOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.list(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())

/** FlixBus buses. These endpoints power flixbus.com but are undocumented, so they can change. */
class FlixBus(private val http: Http) : GroundSource {

    override suspend fun findCities(text: String): List<City> {
        val found = http.get("$API/search/autocomplete/cities", mapOf(
            "q" to text, "lang" to "en", "country" to "en", "flixbus_cities_only" to "false"), 30.days) { body ->
            Json.parseToJsonElement(body).jsonArray.map { it.jsonObject }.map { c ->
                val (lat, lon) = position(c)
                City(c.text("id"), c.text("name"), c.text("country").uppercase(), lat, lon)
            }
        }
        return MoreCities.addTo(found, text)
    }

    override suspend fun reachable(city: City): List<City> =
        if (city in MoreCities) emptyList() // FlixBus doesn't know them
        else http.get("$API/cms/cities/${city.id}/reachable", mapOf(
            "language" to "en-gl", "country" to "EN", "limit" to "3000"), 7.days) { body ->
            Json.parseToJsonElement(body).jsonObject.list("result").map { it.jsonObject }.mapNotNull { c ->
                val minutes = (c["min_duration"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 } ?: return@mapNotNull null
                val (lat, lon) = position(c)
                City(
                    c.text("uuid"), c.textOrNull("name") ?: c.text("slug"), c.text("country"), lat, lon, minutes,
                    c["price"].obj()?.get("EUR").obj()?.number("min"),
                    (c["search_volume"] as? JsonPrimitive)?.longOrNull ?: 0,
                )
            }
        }

    override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int): List<Leg> = listed(from, to, day, adults).filter { it.second }.map { it.first }

    /** The buses of a day, with whether they are for sale. Sold-out ones stay in FlixBus' list. */
    private suspend fun listed(from: City, to: City, day: LocalDate, adults: Int): List<Pair<Leg, Boolean>> =
        http.get("$API/search/service/v4/search", mapOf(
            "from_city_id" to from.id, "to_city_id" to to.id, "departure_date" to day.format(DOTTED),
            "products" to """{"adult":$adults}""", "currency" to "EUR", "locale" to "en",
            "search_by" to "cities", "include_after_midnight_rides" to "1"), PRICES) { body ->
            val root = Json.parseToJsonElement(body).jsonObject
            val stations = root["stations"].obj()
            fun station(id: String, other: String) = stations?.get(id).obj()?.textOrNull("name") ?: other
            root.list("trips").flatMap { it.jsonObject["results"].obj()?.values.orEmpty() }.map { it.jsonObject }
                .map { r ->
                    val forSale = r.textOrNull("status") == "available"
                    val departure = r.getValue("departure").jsonObject
                    val arrival = r.getValue("arrival").jsonObject
                    val depart = local(departure.text("date"), from)
                    Leg(
                        Mode.BUS,
                        station(departure.text("station_id"), from.name), station(arrival.text("station_id"), to.name),
                        depart, local(arrival.text("date"), to),
                        if (forSale) r.getValue("price").jsonObject.let { it.number("total_with_platform_fee") ?: it.getValue("total").jsonPrimitive.double } else 0.0,
                        "FlixBus", changes = r.list("legs").size - 1,
                        url = "https://shop.global.flixbus.com/search?departureCity=${from.id}&arrivalCity=${to.id}" +
                            "&rideDate=${depart.format(DOTTED)}&adult=$adults&_locale=en",
                        id = r.textOrNull("uid").orEmpty(),
                        seats = r["remaining"].obj()?.let { few -> listOf("seats_left_at_price", "seats").mapNotNull { few.number(it)?.toInt() }.filter { it > 0 }.minOrNull() }?.let(::Seats),
                    ) to forSale
                }
        }

    override suspend fun again(ride: Leg, adults: Int): Leg? {
        val link = ride.url.toHttpUrlOrNull()
        fun city(key: String, stop: String) = link?.queryParameter(key)?.let { City(it, stop, "", 0.0, 0.0) }
        val from = city("departureCity", ride.from) ?: return null
        val to = city("arrivalCity", ride.to) ?: return null
        val buses = listed(from, to, ride.depart.toLocalDate(), adults)
        // Only its ID tells where a moved bus went. The next one to leave from the same stop may be another bus.
        val known = buses.map { it.first }.find { it.id.isNotEmpty() && it.id == ride.id }
        val now = known ?: ride
        fun Leg.off() = Duration.between(arrive, now.arrive).abs()
        val same = buses.filter { (bus) -> bus.from == now.from && bus.to == now.to && bus.depart.toInstant() == now.depart.toInstant() && bus.off() <= MOST_OFF }
        val nearest = same.minOfOrNull { it.first.off() }
        return same.filter { (bus, forSale) -> forSale && bus.off() == nearest }.map { it.first }.minByOrNull { it.fare }?.let {
            ride.copy(depart = it.depart.withZoneSameInstant(ride.depart.zone), arrive = it.arrive.withZoneSameInstant(ride.arrive.zone), fare = it.fare, url = it.url, id = (known ?: it).id, seats = it.seats)
        }
    }

    private fun position(c: JsonObject): Pair<Double, Double> {
        val at = c.getValue("location").jsonObject
        return at.getValue("lat").jsonPrimitive.double to at.getValue("lon").jsonPrimitive.double
    }

    /** Times come with an offset; use the city's zone when it agrees, so later dates add up. */
    private fun local(stamp: String, city: City) = OffsetDateTime.parse(stamp).let { t ->
        val zone = Airports.zones[city.country]?.let(ZoneId::of)
        if (zone != null && zone.rules.getOffset(t.toInstant()) == t.offset) t.atZoneSameInstant(zone) else t.toZonedDateTime()
    }

    private companion object {
        const val API = "https://global.api.flixbus.com"
        val MOST_OFF: Duration = Duration.ofMinutes(30) // if it arrives even later or earlier, it's rather another bus
    }
}

/**
 * Kiwi.com's public flight search server (https://www.kiwi.com/pages/mcp/).
 * Free and without a key. It's made for AI assistants and can change without
 * notice, so keep the load low. Kiwi's terms rule out commercial use.
 */
class Kiwi(private val http: Http) : FlightSource {

    /**
     * One search covers all airports. If its page is full, the airports on it
     * get a search of their own, and the rest are searched again without them.
     * It stops there, because after about a dozen quick searches Kiwi refuses every other one.
     */
    override suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean): List<Leg> {
        val side = if (varyOrigins) from else to
        if (side.size > MOST_AIRPORTS) {
            return side.chunked(MOST_AIRPORTS).flatMap { if (varyOrigins) direct(it, to, q, true) else direct(from, it, q, false) }
        }
        var pending = side
        val legs = mutableListOf<Leg>()
        val first = q.days.firstOrNull() ?: return emptyList()
        val last = q.days.last()
        suspend fun ask(some: List<Airport>): List<Leg> =
            search(if (varyOrigins) some else from, if (varyOrigins) to else some, first, last, q, 0, "price")
                .also { legs += it }

        while (pending.isNotEmpty() && from.isNotEmpty() && to.isNotEmpty()) {
            val page = ask(pending)
            if (page.size < PAGE) break
            val busy = page.map { if (varyOrigins) it.from else it.to }.toSet()
            // Asked for Venice, Kiwi also offers Treviso. If that's all it does, Venice counts as searched, or this would never end.
            val done = pending.filter { it.iata in busy }.ifEmpty { listOf(pending.minBy { a -> busy.minOf { a.kmTo(it) } }) }
            for (airport in done) ask(listOf(airport))
            pending = pending - done.toSet()
        }
        return legs.distinctBy { Triple(it.from, it.number, it.depart) }
    }

    override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query, changes: Int): List<Leg> {
        if (q.days.isEmpty() || from.isEmpty() || to.isEmpty()) return emptyList()
        return from.chunked(MOST_AIRPORTS).flatMap { some ->
            to.chunked(MOST_AIRPORTS).flatMap { search(some, it, q.days.first(), q.days.last(), q, changes, "price") }
        }
    }

    override suspend fun cheapestOfOthers(from: List<Airport>, to: List<Airport>, q: Query): List<Leg> {
        val first = q.days.firstOrNull() ?: return emptyList()
        if (from.isEmpty() || to.isEmpty()) return emptyList()
        return search(from.take(MOST_AIRPORTS), to.take(MOST_AIRPORTS), first, q.days.last(), q, 0, "price", without = RYANAIR)
    }

    override suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query): List<Leg> {
        val first = q.days.firstOrNull() ?: return emptyList()
        if (from.isEmpty() || to.isEmpty()) return emptyList()
        return listOf("price", "duration").flatMap { search(from, to, first, q.days.last(), q, 1, it) }
            .distinctBy { Triple(it.from, it.number, it.depart) }
    }

    override suspend fun together(leg: Leg, q: Query): Offer? = onDay(leg, q, leg.depart.hour).find { it.flights == leg.flights }?.let { Offer(it.fare, it.url) }

    override suspend fun again(leg: Leg, q: Query): Leg? = onDay(leg, q, leg.depart.hour).find { it.flights == leg.flights }
        ?: onDay(leg, q).filter { it.sameNumbers(leg) }.minByOrNull { Duration.between(leg.depart, it.depart).abs() }

    /** What Kiwi sells on the day of a [leg] on its route, or only what leaves in that [hour] or the next. */
    private suspend fun onDay(leg: Leg, q: Query, hour: Int? = null): List<Leg> {
        val day = leg.depart.toLocalDate()
        val ends = listOf(leg.from, leg.to).map { listOf(Airports[it] ?: return emptyList()) }
        // With a change of airport, Kiwi only finds it by both of them.
        val via = leg.segments.zipWithNext().flatMap { (a, b) -> listOf(a.to, b.from) }.distinct()
        return search(ends[0], ends[1], day, day, q, leg.changes, "price", via, hour)
    }

    /** Whether these flights have the same numbers as the [others], whatever their times. */
    private fun Leg.sameNumbers(others: Leg) = segments.none { it.number.isEmpty() } && segments.map { Triple(it.number, it.from, it.to) } == others.segments.map { Triple(it.number, it.from, it.to) }

    private suspend fun search(
        from: List<Airport>, to: List<Airport>, start: LocalDate, end: LocalDate, q: Query, changes: Int, sort: String, via: List<String> = emptyList(),
        hour: Int? = null, without: String? = null,
    ): List<Leg> {
        val body = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", "search-flight")
                putJsonObject("arguments") {
                    put("flyFrom", from.joinToString(",") { it.iata })
                    put("flyTo", to.joinToString(",") { it.iata })
                    put("departureDate", start.format(DAY_FIRST))
                    put("departureDateTo", end.format(DAY_FIRST))
                    put("adults", q.adults)
                    put("currency", "EUR")
                    put("max_sector_stopovers", changes)
                    put("sort", sort)
                    if (via.isNotEmpty()) put("stopover_airports", via.joinToString(","))
                    if (without != null) put("exclude_airlines", without)
                    if (q.cabinBag) putJsonArray("adults_hand_bags") { repeat(q.adults) { add(1) } } // sorts by the price with them, too
                    if (q.weekendOnly) put("fly_days", "5,6,0")
                    if (hour != null) { // or a day with many flights wouldn't list them all
                        put("dtime_from", hour)
                        if (hour < 23) put("dtime_to", hour + 1)
                    } else if (q.avoidNight) { // or night flights could fill the page
                        put("dtime_from", NIGHT_TO + q.airportMinutes / 60)
                        put("atime_from", NIGHT_TO)
                        put("allow_overnight_stopovers", false)
                    }
                }
            }
        }
        return http.post("https://mcp.kiwi.com", body.toString(), PRICES, ::parse)
    }

    private fun Airport.kmTo(iata: String): Double =
        Airports[iata]?.let { distanceKm(lat, lon, it.lat, it.lon) } ?: Double.MAX_VALUE

    private fun parse(text: String): List<Leg> {
        val event = text.lineSequence().filter { it.startsWith("data: ") }.lastOrNull()?.drop(6) ?: text
        val answer = Json.parseToJsonElement(event).jsonObject
        val result = answer["result"].obj()
        if (result == null || (result["isError"] as? JsonPrimitive)?.booleanOrNull == true) {
            throw SourceException("Kiwi refused the search")
        }
        val data = result["structuredContent"].obj()
            ?: Json.parseToJsonElement(result.list("content").first().jsonObject.text("text")).jsonObject
        // This comes and goes when searches follow each other quickly.
        if (data["error"].let { it != null && it !is JsonNull }) throw TemporaryException("Kiwi is busy")
        return data.getValue("itineraries").jsonArray.mapNotNull { leg(it.jsonObject) }
    }

    private fun leg(itinerary: JsonObject): Leg? {
        val trip = itinerary.getValue("outbound").jsonObject
        val segments = trip.list("segments").map { it.jsonObject }.map { s ->
            val a = Airports[s.text("from")] ?: return null
            val b = Airports[s.text("to")] ?: return null
            Segment(
                s.text("carrierName"), s.text("flightNumber"), a.iata, b.iata,
                s.textOrNull("fromCity") ?: a.city, s.textOrNull("toCity") ?: b.city,
                LocalDateTime.parse(s.text("departureTime")).atZone(a.zone),
                LocalDateTime.parse(s.text("arrivalTime")).atZone(b.zone),
            )
        }
        if (segments.isEmpty()) return null
        return Leg(
            Mode.FLIGHT, segments.first().from, segments.last().to, segments.first().depart, segments.last().arrive,
            itinerary.getValue("price").jsonPrimitive.double,
            segments.map { it.carrier }.distinct().joinToString(" + "), segments.joinToString(" + ") { it.number },
            segments.size - 1, segments,
            cabinBag = (itinerary["baggage"].obj()?.get("cabinBag") as? JsonPrimitive)?.intOrNull.let { it != null && it > 0 },
            url = itinerary.textOrNull("bookingUrl").orEmpty(),
        )
    }

    companion object {
        internal const val PAGE = 15 // the most results one search returns, cheapest first
        private const val MOST_AIRPORTS = 25 // Kiwi refuses longer lists
        private const val RYANAIR = "FR,RK,RR" // with its British and its Polish airline
    }
}

/** Ryanair's own fare finder: a few euros cheaper than Kiwi, but only without bags. Undocumented, so it can change. */
class Ryanair(private val http: Http) : FareFinder {

    override suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query): List<Leg> {
        val days = q.days.toSet()
        if (days.isEmpty() || to.iata !in lowest(from, q)) return emptyList()
        val months = generateSequence(YearMonth.from(q.start)) { it.plusMonths(1) }.takeWhile { it <= YearMonth.from(q.end) }
        return months.toList().flatMap { month ->
            http.get("$API/${from.iata}/${to.iata}/cheapestPerDay", mapOf(
                "outboundMonthOfDate" to month.atDay(1).toString(), "currency" to "EUR"), PRICES) { body ->
                Json.parseToJsonElement(body).jsonObject.getValue("outbound").jsonObject.list("fares").map { it.jsonObject }
                    .mapNotNull { leg(it, from, to, q.adults) }
            }
        }.filter { it.depart.toLocalDate() in days }
    }

    override suspend fun lowest(from: Airport, q: Query): Map<String, Double> =
        if (q.cabinBag) emptyMap() else http.get(API, mapOf(
            "departureAirportIataCode" to from.iata, "currency" to "EUR", "limit" to "300",
            "outboundDepartureDateFrom" to q.start.toString(), "outboundDepartureDateTo" to q.end.toString()), 24.hours) { body ->
            Json.parseToJsonElement(body).jsonObject.list("fares").map { it.jsonObject.getValue("outbound").jsonObject }.associate {
                it.getValue("arrivalAirport").jsonObject.text("iataCode") to (it["price"].obj()?.number("value") ?: 0.0)
            }
        }

    override suspend fun flightAt(from: Airport, to: Airport, depart: ZonedDateTime, q: Query): Leg? {
        if (q.cabinBag) return null
        val day = depart.toLocalDate().toString()
        val time = depart.format(TIME)
        return http.get(API, mapOf(
            "departureAirportIataCode" to from.iata, "arrivalAirportIataCode" to to.iata, "currency" to "EUR",
            "outboundDepartureDateFrom" to day, "outboundDepartureDateTo" to day,
            "outboundDepartureTimeFrom" to time, "outboundDepartureTimeTo" to time), PRICES) { body ->
            Json.parseToJsonElement(body).jsonObject.list("fares").mapNotNull { leg(it.jsonObject.getValue("outbound").jsonObject, from, to, q.adults) }
                .find { it.depart.toInstant() == depart.toInstant() }
        }
    }

    private fun leg(fare: JsonObject, from: Airport, to: Airport, adults: Int): Leg? {
        fun flag(key: String) = (fare[key] as? JsonPrimitive)?.booleanOrNull == true
        val price = fare["price"].obj()?.number("value")
        if (price == null || flag("soldOut") || flag("unavailable")) return null
        val depart = LocalDateTime.parse(fare.text("departureDate")).atZone(from.zone)
        val arrive = LocalDateTime.parse(fare.text("arrivalDate")).atZone(to.zone)
        val number = fare.textOrNull("flightNumber").orEmpty() // only when asked for single flights
        return Leg(
            Mode.FLIGHT, from.iata, to.iata, depart, arrive, price * adults, "Ryanair", number,
            segments = listOf(Segment("Ryanair", number, from.iata, to.iata, from.city, to.city, depart, arrive)),
            url = "https://www.ryanair.com/gb/en/trip/flights/select?adults=$adults&teens=0&children=0&infants=0" +
                "&dateOut=${depart.toLocalDate()}&isReturn=false&originIata=${from.iata}&destinationIata=${to.iata}",
        )
    }

    private companion object {
        const val API = "https://www.ryanair.com/api/farfnd/v4/oneWayFares"
    }
}
