package layover

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import kotlinx.serialization.json.putJsonObject

interface GroundSource {
    suspend fun findCities(text: String): List<City>
    suspend fun reachable(city: City): List<City>
    suspend fun rides(from: City, to: City, day: LocalDate, adults: Int): List<Leg>
}

interface FlightSource {
    /** The cheapest direct flights for each airport on the side that [varyOrigins] names. */
    suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean): List<Leg>

    /** Only the few cheapest direct flights from any of the airports to any other, in one search. */
    suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query): List<Leg>

    /** The cheapest and the quickest flights with at most one change. */
    suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query): List<Leg>
}

interface FareFinder {
    suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query): List<Leg>
}

private val DAY_FIRST: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy")
private val DOTTED: DateTimeFormatter = DateTimeFormatter.ofPattern("dd.MM.yyyy")

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject
internal fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content
internal fun JsonObject.textOrNull(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
internal fun JsonObject.list(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())

/** FlixBus buses. These endpoints power flixbus.com but are undocumented, so they can change. */
class FlixBus(private val http: Http) : GroundSource {

    override suspend fun findCities(text: String): List<City> =
        http.get("$API/search/autocomplete/cities", mapOf(
            "q" to text, "lang" to "en", "country" to "en", "flixbus_cities_only" to "false"), 30.days) { body ->
            Json.parseToJsonElement(body).jsonArray.map { it.jsonObject }.map { c ->
                val (lat, lon) = position(c)
                City(c.text("id"), c.text("name"), c.text("country").uppercase(), lat, lon)
            }
        }

    override suspend fun reachable(city: City): List<City> =
        http.get("$API/cms/cities/${city.id}/reachable", mapOf(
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

    override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int): List<Leg> =
        http.get("$API/search/service/v4/search", mapOf(
            "from_city_id" to from.id, "to_city_id" to to.id, "departure_date" to day.format(DOTTED),
            "products" to """{"adult":$adults}""", "currency" to "EUR", "locale" to "en",
            "search_by" to "cities", "include_after_midnight_rides" to "1"), 6.hours) { body ->
            val root = Json.parseToJsonElement(body).jsonObject
            val stations = root["stations"].obj()
            fun station(id: String, other: String) = stations?.get(id).obj()?.textOrNull("name") ?: other
            root.list("trips").flatMap { it.jsonObject["results"].obj()?.values.orEmpty() }.map { it.jsonObject }
                .filter { it.textOrNull("status") == "available" }
                .map { r ->
                    val price = r.getValue("price").jsonObject
                    val departure = r.getValue("departure").jsonObject
                    val arrival = r.getValue("arrival").jsonObject
                    val depart = local(departure.text("date"), from)
                    Leg(
                        Mode.BUS,
                        station(departure.text("station_id"), from.name), station(arrival.text("station_id"), to.name),
                        depart, local(arrival.text("date"), to),
                        price.number("total_with_platform_fee") ?: price.getValue("total").jsonPrimitive.double,
                        "FlixBus", changes = r.list("legs").size - 1,
                        url = "https://shop.global.flixbus.com/search?departureCity=${from.id}&arrivalCity=${to.id}" +
                            "&rideDate=${depart.format(DOTTED)}&adult=$adults&_locale=en",
                    )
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
     * get their own searches, and the rest are searched again without them.
     */
    override suspend fun direct(from: List<Airport>, to: List<Airport>, q: Query, varyOrigins: Boolean): List<Leg> {
        val side = if (varyOrigins) from else to
        if (side.size > MOST_AIRPORTS) {
            return side.chunked(MOST_AIRPORTS).flatMap { if (varyOrigins) direct(it, to, q, true) else direct(from, it, q, false) }
        }
        var pending = side
        val legs = mutableListOf<Leg>()
        suspend fun ask(some: List<Airport>, start: LocalDate, end: LocalDate): List<Leg> =
            search(if (varyOrigins) some else from, if (varyOrigins) to else some, start, end, q, 0, "price")
                .also { legs += it }

        val first = q.days.firstOrNull() ?: return emptyList()
        val last = q.days.last()
        // A longer range gets longer periods, not more searches.
        val period = maxOf(PERIOD, ceil((ChronoUnit.DAYS.between(first, last) + 1.0) / MOST_PERIODS).toLong())
        while (pending.isNotEmpty() && from.isNotEmpty() && to.isNotEmpty()) {
            val page = ask(pending, first, last)
            if (page.size < PAGE) break
            val busy = page.map { if (varyOrigins) it.from else it.to }.toSet()
            // Asked for Venice, Kiwi also offers Treviso. If that's all it does, Venice counts as searched, or this would never end.
            val done = pending.filter { it.iata in busy }.ifEmpty { listOf(pending.minBy { a -> busy.minOf { a.kmTo(it) } }) }
            for (airport in done) {
                var day = first
                while (day <= last) {
                    ask(listOf(airport), day, minOf(last, day.plusDays(period - 1)))
                    day = day.plusDays(period)
                }
            }
            pending = pending - done.toSet()
        }
        return legs.distinctBy { Triple(it.from, it.number, it.depart) }
    }

    override suspend fun cheapest(from: List<Airport>, to: List<Airport>, q: Query): List<Leg> {
        if (q.days.isEmpty() || from.isEmpty() || to.isEmpty()) return emptyList()
        return from.chunked(MOST_AIRPORTS).flatMap { some ->
            to.chunked(MOST_AIRPORTS).flatMap { search(some, it, q.days.first(), q.days.last(), q, 0, "price") }
        }
    }

    override suspend fun withOneChange(from: List<Airport>, to: List<Airport>, q: Query): List<Leg> {
        val first = q.days.firstOrNull() ?: return emptyList()
        if (from.isEmpty() || to.isEmpty()) return emptyList()
        return listOf("price", "duration").flatMap { search(from, to, first, q.days.last(), q, 1, it) }
            .distinctBy { Triple(it.from, it.number, it.depart) }
    }

    private suspend fun search(
        from: List<Airport>, to: List<Airport>, start: LocalDate, end: LocalDate, q: Query, changes: Int, sort: String,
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
                    if (q.weekendOnly) put("fly_days", "5,6,0")
                    if (q.avoidNight) { // or night flights could fill the page
                        put("dtime_from", NIGHT_TO + q.airportMinutes / 60)
                        put("atime_from", NIGHT_TO)
                        put("allow_overnight_stopovers", false)
                    }
                }
            }
        }
        return http.post("https://mcp.kiwi.com", body.toString(), 6.hours, ::parse)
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

    private companion object {
        const val PAGE = 15 // the most results one search returns, cheapest first
        const val MOST_AIRPORTS = 25 // Kiwi refuses longer lists
        const val PERIOD = 14L // days per search for an airport with many flights
        const val MOST_PERIODS = 4
    }
}

/** Ryanair's own fare finder: sometimes a little cheaper than Kiwi. Undocumented, so it can change. */
class Ryanair(private val http: Http) : FareFinder {

    override suspend fun cheapestPerDay(from: Airport, to: Airport, q: Query): List<Leg> {
        val days = q.days.toSet()
        if (days.isEmpty() || to.iata !in destinations(from, q)) return emptyList()
        val months = generateSequence(YearMonth.from(q.start)) { it.plusMonths(1) }.takeWhile { it <= YearMonth.from(q.end) }
        return months.toList().flatMap { month ->
            http.get("$API/${from.iata}/${to.iata}/cheapestPerDay", mapOf(
                "outboundMonthOfDate" to month.atDay(1).toString(), "currency" to "EUR"), 6.hours) { body ->
                Json.parseToJsonElement(body).jsonObject.getValue("outbound").jsonObject.list("fares").map { it.jsonObject }
                    .mapNotNull { leg(it, from, to, q.adults) }
            }
        }.filter { it.depart.toLocalDate() in days }
    }

    private suspend fun destinations(from: Airport, q: Query): Set<String> =
        http.get(API, mapOf(
            "departureAirportIataCode" to from.iata, "currency" to "EUR", "limit" to "300",
            "outboundDepartureDateFrom" to q.start.toString(), "outboundDepartureDateTo" to q.end.toString()), 24.hours) { body ->
            Json.parseToJsonElement(body).jsonObject.list("fares").map {
                it.jsonObject.getValue("outbound").jsonObject.getValue("arrivalAirport").jsonObject.text("iataCode")
            }.toSet()
        }

    private fun leg(fare: JsonObject, from: Airport, to: Airport, adults: Int): Leg? {
        fun flag(key: String) = (fare[key] as? JsonPrimitive)?.booleanOrNull == true
        val price = fare["price"].obj()?.number("value")
        if (price == null || flag("soldOut") || flag("unavailable")) return null
        val depart = LocalDateTime.parse(fare.text("departureDate")).atZone(from.zone)
        val arrive = LocalDateTime.parse(fare.text("arrivalDate")).atZone(to.zone)
        return Leg(
            Mode.FLIGHT, from.iata, to.iata, depart, arrive, price * adults, "Ryanair",
            segments = listOf(Segment("Ryanair", "", from.iata, to.iata, from.city, to.city, depart, arrive)),
            url = "https://www.ryanair.com/gb/en/trip/flights/select?adults=$adults&teens=0&children=0&infants=0" +
                "&dateOut=${depart.toLocalDate()}&isReturn=false&originIata=${from.iata}&destinationIata=${to.iata}",
        )
    }

    private companion object {
        const val API = "https://www.ryanair.com/api/farfnd/v4/oneWayFares"
    }
}
