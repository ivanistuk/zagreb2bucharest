package layover

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

interface TrainSource {
    /** The last day with a timetable, if that's before the end of [q], or else some day from there on. */
    suspend fun lastDay(q: Query): LocalDate

    /** The same for the trains of one [city], up to the [last] day of all. Some railways publish theirs only for a few weeks. */
    suspend fun lastDay(city: City, last: LocalDate): LocalDate = last

    /** Those of [among] with a train from [city], or to it when [arriving], that suits the longest ride in [q]. */
    suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate): List<City>

    /** The trains of a [day]. If there's no timetable for it yet, they're those of another day that it's [like]. */
    suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate = day): List<Leg>

    /** An expected [ride] as it is in the timetable, or as before if there's none yet. Null if no train leaves around that time. */
    suspend fun again(ride: Leg, adults: Int): Leg? = ride

    /** The nearest station of a [city] that has none of its own, or null if it has one or if none is near. */
    suspend fun stationNear(city: City): Station? = null

    /** Villages and small towns with this name, or one like it. */
    suspend fun places(text: String): List<City> = emptyList()

    /** Whether a taxi could get from one place to the other, which aren't far apart. */
    suspend fun hasRoad(from: City, to: City): Boolean = true
}

/**
 * The cities that [ground] knows by this name. If none of them is called just that, then also small places, which only [trains] knows.
 * A neighbour that buses go to doesn't hide them.
 */
suspend fun findCities(text: String, ground: GroundSource, trains: TrainSource?): List<City> {
    val cities = ground.findCities(text)
    if (trains == null || MoreCities.has(cities, text)) return cities
    val places = try {
        trains.places(text).filter { place -> cities.none { distanceKm(it.lat, it.lon, place.lat, place.lon) < SAME_PLACE_KM } }
    } catch (e: SourceException) {
        if (cities.isEmpty()) throw e
        emptyList()
    }
    val (named, others) = places.partition { MoreCities.has(listOf(it), text) }
    return named + cities + others
}

private const val SAME_PLACE_KM = 5.0

/** A station outside of a city, [km] away by road. The [place] is the city as if it were there, with the name of the station. */
data class Station(val place: City, val km: Double)

/** Couchettes start around EUR 20 above a seat on the same route. */
private const val COUCHETTE = 20

/** Roughly what a ticket bought early costs per person, fitted to the fares from Zagreb on seat61.com. */
fun trainEstimate(km: Double, sleeper: Boolean): Double = (6 + 0.085 * km).roundToInt() + if (sleeper) COUCHETTE.toDouble() else 0.0

/**
 * The same for a fast train in Germany, where that depends on the [day] and on how many days [ahead] it is. From what
 * the cheapest tickets between its five biggest cities cost from June 2024 to April 2026, for which [trainEstimate] says EUR 40 on average:
 * https://www.vzbv.de/sites/default/files/2026-08/26-07-28_DB-Preismonitoring_Chartbericht_V2.pdf
 * There are no such numbers for trains across the border, but Deutsche Bahn's cheap tickets for them are just as limited.
 */
internal fun germanEstimate(km: Double, day: LocalDate, ahead: Long): Double {
    val (before, after) = GERMAN_FARES.zipWithNext().find { (_, b) -> ahead <= b.first } ?: GERMAN_FARES.takeLast(2).let { it[0] to it[1] }
    val part = ((ahead - before.first).toDouble() / (after.first - before.first)).coerceIn(0.0, 1.0)
    val usual = before.second + (after.second - before.second) * part
    return (trainEstimate(km, sleeper = false) * usual / 40 * GERMAN_DAYS.getValue(day.dayOfWeek) / GERMAN_DAYS.values.average()).roundToInt().toDouble().coerceAtLeast(GERMAN_LEAST)
}

/** What a ticket costs by how many days ahead you buy it: in the week before, three weeks before and twelve weeks before. */
private val GERMAN_FARES = listOf(4 to 56.0, 24 to 36.0, 87 to 20.0)

/** What it costs by the day of the ride. */
private val GERMAN_DAYS = DayOfWeek.entries.zip(listOf(34.0, 28.0, 28.0, 38.0, 48.0, 36.0, 48.0)).toMap()

/** Deutsche Bahn sells no cheaper ones, apart from discounts. */
private const val GERMAN_LEAST = 7.0

/**
 * The same within Switzerland, where most tickets have one price that depends on the distance only. Fitted to seven that travel
 * sites name for 2026, at EUR 1.09 a franc: Zurich to Lucerne 28 francs and to Interlaken 76, Basel to Interlaken 64 and to Geneva 75, Bern to
 * Geneva 51, Zermatt to Geneva 96 and to Interlaken 86. The last two are higher than this says, as trains go a long way around the mountains.
 * For some trains, there are a few tickets at up to half off: https://www.seat61.com/Swiss-trains.htm
 */
internal fun swissEstimate(km: Double): Double = (20 + 0.45 * km).roundToInt().toDouble()

/**
 * The same for a ferry, which costs far more than a train. Fitted to the cheapest fares for 2026 that ferryhopper.com, capri.com and grandpl.com
 * name: Piraeus to Aegina EUR 10, to Hydra 40, to Paros 41 to 51 and to Naxos 53, Naples to Ischia 17 and to Capri 25.
 */
internal fun ferryEstimate(km: Double): Double = (3 + 0.5 * minOf(km, 60.0) + 0.15 * maxOf(km - 60, 0.0)).roundToInt().toDouble()

/**
 * Trains from Transitous, a volunteer-run service with timetables from all over
 * Europe. It's free for open-source, non-commercial apps that say in [agent] how
 * to reach their author (https://transitous.org/api/), up to 720 searches a day.
 * After a few quick ones it takes about 3 seconds for each. It has hardly any
 * prices, so those come from [Hzpp] or are estimates.
 */
class Transitous(
    private val http: Http,
    private val agent: String,
    private val today: () -> LocalDate = LocalDate::now,
) : TrainSource {

    /**
     * Timetables reach about 11 weeks ahead. Most searches for later days find nothing without
     * saying why, but this one is refused, and the refusal names the days that are covered.
     */
    override suspend fun lastDay(q: Query): LocalDate {
        val day = maxOf(q.end, typicalDay(q.start))
        return try {
            ask("v6/plan", mapOf(
                "fromPlace" to ANYWHERE, "toPlace" to ANYWHERE, "time" to day.atTime(12, 0).toInstant(ZoneOffset.UTC).toString(),
                "searchWindow" to "60", "numItineraries" to "1", "maxDirectTime" to "0", "transitModes" to "HIGHSPEED_RAIL"), 30) { day }
        } catch (e: RefusedException) {
            val (date, time) = WINDOW_END.find(e.answer)?.destructured ?: return day
            LocalDateTime.parse("${date}T$time").minusMinutes(1).toLocalDate()
        }
    }

    /**
     * Counts each company's trains on a Wednesday soon and on the last one. In Spain, Renfe's timetable ends weeks before those of its two
     * smaller rivals, so a count of all trains together would say less.
     */
    override suspend fun lastDay(city: City, last: LocalDate): LocalDate {
        var full = today().with(TemporalAdjusters.next(DayOfWeek.WEDNESDAY))
        var empty = last.with(TemporalAdjusters.previousOrSame(DayOfWeek.WEDNESDAY))
        if (empty <= full) return last
        val fast = LONG_DISTANCE.joinToString(",")
        val here = station(city)
        suspend fun trains(day: LocalDate, modes: String): Map<String, Int> {
            // Companies may leave from different stations, or only name the middle of the city, as one does in Madrid.
            val (spot, radius) = if (modes == fast) Point(city.lat, city.lon) to (STATION_KM * 1000).toInt() else here to if (city.isSmall) 1000 else 600
            return ask("v6/stoptimes", mapOf(
                "center" to "${spot.lat},${spot.lon}", "radius" to "$radius", "mode" to modes, "direction" to "LATER", "n" to "1",
                "time" to day.orBeforeHoliday().atTime(5, 0).atZone(city.zone).toInstant().toString(), "window" to "${Duration.ofHours(16).seconds}"), 1) { answer ->
                answer.jsonObject.list("stopTimes").groupingBy { it.jsonObject.textOrNull("agencyName").orEmpty() }.eachCount()
            }
        }

        // Around a big station, the timetables of its suburban trains are often shorter. They don't say much about the others.
        val modes = if (city.isSmall) LOCAL else if (trains(full, fast).values.sum() >= ENOUGH) fast else "$fast,REGIONAL_RAIL"
        val usual = trains(full, modes).ifEmpty { return last }
        suspend fun runs(day: LocalDate): Boolean {
            val now = trains(day, modes)
            val gone = usual.filter { (company, count) -> (now[company] ?: 0) * FEW < count }.values.sum()
            val renamed = now.filterKeys { it !in usual }.values.sum() // one company can have two names
            return (gone - renamed) * 2 < usual.values.sum()
        }
        if (runs(empty)) return last
        while (ChronoUnit.WEEKS.between(full, empty) > 1) {
            val middle = full.plusWeeks(ChronoUnit.WEEKS.between(full, empty) / 2)
            if (runs(middle)) full = middle else empty = middle
        }
        while (full.plusDays(1) < empty && runs(full.plusDays(1))) full = full.plusDays(1)
        return full
    }

    override suspend fun places(text: String): List<City> {
        if (text.length < SHORTEST_NAME) return emptyList()
        val found = ask("v1/geocode", mapOf("text" to text, "language" to "en", "type" to "PLACE"), 30) { answer ->
            answer.jsonArray.map { it.jsonObject }.mapNotNull { place ->
                val kind = place.textOrNull("category").orEmpty()
                val country = place.textOrNull("country").takeIf { it in Airports.zones } ?: return@mapNotNull null
                if (kind !in SETTLEMENTS && !kind.startsWith("place_") && kind != ISLAND) return@mapNotNull null
                val region = place.list("areas").map { it.jsonObject }.find { it.number("adminLevel") == REGION_LEVEL }?.textOrNull("name").orEmpty()
                Triple(smallPlace(place.text("name"), country, place.number("lat")!!, place.number("lon")!!), region, kind == ISLAND)
            }
        }
        // An island often has a town of the same name, which is where you get to.
        val places = found.sortedBy { it.third }.fold(emptyList<Triple<City, String, Boolean>>()) { all, place ->
            if (all.any { (it, _) -> distanceKm(it.lat, it.lon, place.first.lat, place.first.lon) < if (place.third) ISLAND_KM else SAME_PLACE_KM }) all else all + place
        }
        return places.map { (place, region) ->
            if (region.isNotEmpty() && places.count { it.first.name == place.name && it.first.country == place.country } > 1) place.copy(name = "${place.name} ($region)") else place
        }
    }

    override suspend fun hasRoad(from: City, to: City): Boolean = drive(from.lat, from.lon, to) != null

    override suspend fun reachable(city: City, among: List<City>, arriving: Boolean, q: Query, lastDay: LocalDate): List<City> = coroutineScope {
        val day = minOf(typicalDay(q.start), lastDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.WEDNESDAY)))
        // The last kilometres to a small place may be by taxi.
        val modes = if (city.isSmall) LOCAL else SEATED
        val road = if (city.isSmall) driveToStation(city) else 0
        val limit = (q.maxRideHours * 60).toInt()
        val here = station(city) // looked up once, before the searches that all need it
        val near = among.map { it to distanceKm(city.lat, city.lon, it.lat, it.lon) }.sortedBy { it.second }
        fun within(km: Double) = near.filter { it.second <= km }.map { it.first }.take(MOST_CITIES)

        val seated = (if (arriving) ARRIVALS else DEPARTURES).map { hour ->
            async { minutes(here, city.zone, within(q.maxRideHours * if (city.isSmall) LOCAL_KM_PER_HOUR else KM_PER_HOUR), day, hour, arriving, limit + HOURS_APART * 60, modes, road) }
        }
        val sleeper = async { if (q.avoidNight) emptyMap() else minutes(here, city.zone, within(SLEEPER_KM), day, if (arriving) 11 else 18, arriving, SLEEPER_LIMIT, SLEEPER, road) }

        val found = mutableMapOf<City, Int>()
        for ((c, time) in seated.awaitAll().flatMap { it.entries }) found[c] = minOf(time, found[c] ?: time)
        // These times include the wait for the first train, so a city that isn't far may suit after all.
        val byDay = found.filter { (c, time) ->
            time <= limit || distanceKm(city.lat, city.lon, c.lat, c.lon) <= q.maxRideHours * SLOW_KM_PER_HOUR
        }.mapValues { minOf(it.value, limit) }
        val byNight = sleeper.await() - byDay.keys

        fun City.reached(time: Int, overnight: Boolean) =
            copy(rideMinutes = time, overnight = overnight, priceHint = price(city, this, overnight, q.adults, q.start) / q.adults)
        byDay.map { (c, time) -> c.reached(time, false) } + byNight.map { (c, time) -> c.reached(time, true) }
    }

    /** The quickest trip to each city, counted from [hour] or, when [arriving], back from it. A taxi may take [road] seconds for the last part. */
    private suspend fun minutes(
        here: Point, zone: ZoneId, others: List<City>, day: LocalDate, hour: Int, arriving: Boolean, limit: Int, modes: String, road: Int,
    ): Map<City, Int> {
        if (others.isEmpty()) return emptyMap()
        val least = if (road > 0) "$road" else "900"
        return ask("experimental/one-to-many-intermodal", mapOf(
            "one" to "${here.lat};${here.lon}", "many" to others.joinToString(",") { "${it.lat};${it.lon}" },
            "time" to day.atTime(hour, 0).atZone(zone).toInstant().toString(), "arriveBy" to "$arriving",
            "maxTravelTime" to "$limit", "transitModes" to modes, "maxDirectTime" to "0", "maxTransfers" to mostTransfers(modes == LOCAL),
            // The others are given by their centre, so allow half an hour between that and the station.
            "maxPreTransitTime" to if (arriving) "1800" else least, "maxPostTransitTime" to if (arriving) least else "1800") +
            if (road > 0) mapOf((if (arriving) "postTransitModes" else "preTransitModes") to CAR) else emptyMap(), 30) { answer ->
            others.zip(answer.jsonObject.list("transit_durations")).mapNotNull { (other, options) ->
                options.jsonArray.mapNotNull { it.jsonObject.number("duration") }.minOrNull()?.let { other to (it / 60).toInt() }
            }.toMap()
        }
    }

    /**
     * The main station of a city, or its centre if none is known. Searching from the exact spot is far quicker.
     * In a town with regional trains only, all stations matter about as much, so one in the middle comes before one in the next village.
     */
    private suspend fun station(city: City): Point = if (city.isSmall || city.isAirport) Point(city.lat, city.lon) else
        stops(city, STATION_KM).maxWithOrNull(compareBy({ it.longDistance }, { if (it.longDistance) it.importance else it.importance / (1 + it.km) }))?.let { Point(it.lat, it.lon) } ?: Point(city.lat, city.lon)

    override suspend fun stationNear(city: City): Station? {
        if (city.isSmall || stops(city, STATION_KM).isNotEmpty()) return null
        val nearest = stops(city, FAR_STATION_KM).minByOrNull { it.km } ?: return null
        val km = roadKm(nearest, city) ?: return null
        return Station(city.copy(name = nearest.name, lat = nearest.lat, lon = nearest.lon), km)
    }

    /** How far it is by bike, which also gets to places without cars, like Mont-Saint-Michel. Null if there's no road, as between an island and a station on the coast. */
    private suspend fun roadKm(from: Stop, to: City): Double? =
        direct(from.lat, from.lon, to, "BIKE", LONGEST_BIKE).minOfOrNull { legs -> legs.sumOf { it.number("distance") ?: 0.0 } / 1000 }?.takeIf { it > 0 }

    /** How many seconds it takes by car, or null if there's no road. Looking further than needed takes the server up to twenty seconds. */
    private suspend fun drive(lat: Double, lon: Double, to: City): Int? {
        val longest = (900 + 150 * distanceKm(lat, lon, to.lat, to.lon)).roundToInt().coerceIn(1800, LONGEST_TAXI)
        return direct(lat, lon, to, CAR, longest).minOfOrNull { legs -> legs.sumOf { it.number("duration") ?: 0.0 } }?.toInt()
    }

    /** The legs of each way there by road only. */
    private suspend fun direct(lat: Double, lon: Double, to: City, mode: String, longest: Int): List<List<JsonObject>> = ask("v6/plan", mapOf(
        "fromPlace" to "$lat,$lon", "toPlace" to "${to.lat},${to.lon}", "directModes" to mode, "maxDirectTime" to "$longest",
        "searchWindow" to "60", "numItineraries" to "1", "transitModes" to "HIGHSPEED_RAIL"), 30) { answer ->
        answer.jsonObject.list("direct").map { way -> way.jsonObject.list("legs").map { it.jsonObject } }.filter { legs -> legs.all { it.text("mode") in ON_ROADS } }
    }

    /** How many seconds a taxi between a small place and a station may take: a bit more than to the nearest one. */
    private suspend fun driveToStation(city: City): Int {
        val nearest = stops(city, FAR_STATION_KM).minByOrNull { it.km } ?: return USUAL_DRIVE
        return drive(nearest.lat, nearest.lon, city)?.plus(300)?.coerceIn(SHORTEST_DRIVE, LONGEST_DRIVE) ?: USUAL_DRIVE
    }

    /** A station [km] from the centre. */
    private class Stop(val name: String, val lat: Double, val lon: Double, val km: Double, val longDistance: Boolean, val importance: Double)

    /** The stations around the centre of a city. */
    private suspend fun stops(city: City, km: Double): List<Stop> {
        val north = km / 111
        val east = north / cos(Math.toRadians(city.lat))
        return ask("v6/map/stops", mapOf(
            "min" to "${city.lat - north},${city.lon + east}", "max" to "${city.lat + north},${city.lon - east}",
            "modes" to (LONG_DISTANCE + "REGIONAL_RAIL").joinToString(","), "grouped" to "true"), 30) { answer ->
            answer.jsonArray.map { it.jsonObject }.map { stop ->
                val (lat, lon) = stop.number("lat")!! to stop.number("lon")!!
                Stop(
                    stop.textOrNull("name").orEmpty(), lat, lon, distanceKm(city.lat, city.lon, lat, lon),
                    stop.list("modes").any { it.jsonPrimitive.content in LONG_DISTANCE }, stop.number("importance") ?: 0.0,
                )
            }
        }
    }

    override suspend fun rides(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate): List<Leg> {
        val legs = all(from, to, day, adults, like)
        return legs.filter { a ->
            legs.none { b -> b !== a && b.depart >= a.depart && b.arrive <= a.arrive && b.changes <= a.changes && b.awake <= a.awake && b.byRoad <= a.byRoad }
        }
    }

    /** How long a taxi takes at its start or end. That's dear, so quicker isn't always better. */
    private val Leg.byRoad: Duration get() = segments.filter { it.vehicle == Mode.TRANSFER }.fold(Duration.ZERO) { all, s -> all + Duration.between(s.depart, s.arrive) }

    override suspend fun again(ride: Leg, adults: Int): Leg? {
        val (from, to) = ride.takeIf { it.expected }?.ends() ?: return ride
        val trains = try {
            all(from, to, ride.depart.toLocalDate(), adults)
        } catch (e: RefusedException) {
            if (WINDOW_END in e.answer) return ride
            throw e
        }
        // Without any, it's more likely that a part of the timetable is still missing.
        if (trains.isEmpty()) return ride
        fun Leg.moved() = listOf(Duration.between(ride.depart, depart), Duration.between(ride.arrive, arrive)).map { it.abs() }
        val now = trains.filter { it.moved().max() <= STILL_THE_SAME }.minByOrNull { it.moved().sumOf(Duration::toMinutes) }
            // The others may be from another company, whose timetable is out already.
            ?: return ride.takeIf { listOf(from, to).any { lastDay(it, ride.depart.toLocalDate()) < ride.depart.toLocalDate() } }
        return ride.copy(depart = now.depart, arrive = now.arrive, carrier = now.carrier, number = now.number, changes = now.changes, segments = now.segments, timesFrom = null)
    }

    private suspend fun all(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate = day): List<Leg> {
        if (!from.isSmall && !to.isSmall) return plan(from, to, day, adults, like, SEATED)
        val whole = plan(from, to, day, adults, like, LOCAL)
        // Buses to a small place may stop early, or nobody knows them. Then it's a taxi from a station nearby, as there's hardly one at a bus stop.
        val near = driveToStation(if (to.isSmall) to else from)
        suspend fun withTaxi(modes: String, drive: Int = near) = plan(from, to, day, adults, like, modes, drive)
        fun Leg.fromStation() = segments.filter { it.vehicle != Mode.TRANSFER }.let { (if (to.isSmall) it.last() else it.first()).vehicle == null }
        val rest = if (from.isAirport || to.isAirport || from.isSmall && to.isSmall) withTaxi(LOCAL).let { all -> all.filter { it.fromStation() }.ifEmpty { all.takeIf { whole.isEmpty() }.orEmpty() } }
        else withTaxi(SEATED).ifEmpty { if (whole.isEmpty()) withTaxi(LOCAL, USUAL_DRIVE) else emptyList() }
        return (whole + rest).distinctBy { it.depart to it.arrive }
    }

    private suspend fun plan(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate, modes: String, drive: Int = 0): List<Leg> {
        val rides = plan(from, to, day, adults, like, modes, drive, change = 0)
        if (rides.none { it.hurries }) return rides
        return (rides + plan(from, to, day, adults, like, modes, drive, change = TO_FERRY)).filter { !it.hurries }.distinctBy { it.depart to it.arrive }
    }

    /** Whether it leaves just minutes to board a ferry. Only the short ones wait for a train. */
    private val Leg.hurries: Boolean
        get() = segments.zipWithNext().any { (a, b) ->
            b.vehicle == Mode.FERRY && Duration.between(b.depart, b.arrive).toMinutes() >= LONG_FERRY && Duration.between(a.arrive, b.depart).toMinutes() < TO_FERRY
        }

    /** At least [change] minutes for each change, or as many as the timetable says. */
    private suspend fun plan(from: City, to: City, day: LocalDate, adults: Int, like: LocalDate, modes: String, drive: Int, change: Int): List<Leg> {
        val a = station(from)
        val b = station(to)
        fun lastPart(city: City, side: String) = if (drive > 0 && city.isSmall) mapOf("${side}TransitModes" to CAR, "max${side.replaceFirstChar(Char::uppercase)}TransitTime" to "$drive") else emptyMap()
        return ask("v6/plan", mapOf(
            "fromPlace" to "${a.lat},${a.lon}", "toPlace" to "${b.lat},${b.lon}", "maxTransfers" to mostTransfers(modes == LOCAL), "maxDirectTime" to "0",
            "time" to like.atTime(LocalTime.MIDNIGHT).atZone(from.zone).toInstant().toString(),
            "searchWindow" to "86400", "timetableView" to "true", "numItineraries" to "1", "detailedLegs" to "false",
            "transitModes" to "$modes,NIGHT_RAIL") + lastPart(from, "pre") + lastPart(to, "post") + if (change > 0) mapOf("minTransferTime" to "$change") else emptyMap(), 7) { answer ->
            val legs = answer.jsonObject.list("itineraries").mapNotNull { leg(it.jsonObject, from, to, adults, ChronoUnit.DAYS.between(like, day)) }
                .filter { it.depart.toLocalDate() == day }.distinctBy { it.depart to it.arrive }
            if (like == day) legs else legs.map { it.copy(timesFrom = like, id = "${from.asText()};${to.asText()}") }
        }
    }

    private fun mostTransfers(local: Boolean) = if (local) "5" else "4"

    private fun City.asText() = "$lat,$lon,$country" + if (isSmall) ",$PLACE" else if (isAirport) ",${id.takeLast(3)}" else ""

    /** Where an expected train was looked for. */
    private fun Leg.ends(): Pair<City, City>? {
        val (a, b) = id.split(";").map { it.split(",") }.takeIf { ends -> ends.size == 2 && ends.all { it.size >= 3 } } ?: return null
        fun city(name: String, end: List<String>): City {
            val place = smallPlace(name, end[2], end[0].toDouble(), end[1].toDouble())
            return if (end.last() == PLACE) place else Airports[end.last()]?.asStop() ?: place.copy(id = "")
        }
        return city(from, a) to city(to, b)
    }

    /** With all times moved [later] by some days. */
    private fun leg(itinerary: JsonObject, from: City, to: City, adults: Int, later: Long): Leg? {
        val parts = itinerary.list("legs").map { it.jsonObject }
        // Getting to and from the station by foot or metro isn't part of the ride. To a small place, all but walking is.
        val local = from.isSmall || to.isSmall
        fun counts(part: JsonObject) = part.text("mode") in TRAINS || local && part.text("mode") !in ON_ROADS
        val first = parts.indexOfFirst(::counts)
        val last = parts.indexOfLast(::counts)
        if (first < 0) return null
        val used = parts.subList(first, last + 1).filter { it.text("mode") !in ON_ROADS }
        if (used.any { it.textOrNull("cancelled") == "true" }) return null
        val rides = used.map { p ->
            val a = p.getValue("from").jsonObject
            val b = p.getValue("to").jsonObject
            Segment(
                p.textOrNull("agencyName").orEmpty(), name(p.text("mode"), p.textOrNull("displayName") ?: p.textOrNull("routeShortName").orEmpty()),
                "", "", a.text("name"), b.text("name"),
                time(p.text("scheduledStartTime"), a, from).plusDays(later), time(p.text("scheduledEndTime"), b, to).plusDays(later), p.text("mode") == "NIGHT_RAIL",
                when (p.text("mode")) { "BUS", "COACH" -> Mode.BUS; "FERRY" -> Mode.FERRY; else -> null },
            )
        }
        val before = taxi(parts.take(first)) { time -> rides.first().let { Segment("", TAXI, "", "", from.name, it.fromCity, it.depart - time - TO_TAXI, it.depart - TO_TAXI, vehicle = Mode.TRANSFER) } }
        val after = taxi(parts.drop(last + 1)) { time -> rides.last().let { Segment("", TAXI, "", "", it.toCity, to.name, it.arrive + TO_TAXI, it.arrive + TO_TAXI + time, vehicle = Mode.TRANSFER) } }
        val taxis = listOfNotNull(before, after)
        val segments = listOfNotNull(before?.first) + rides + listOfNotNull(after?.first)
        val sleeps = segments.any { it.sleeper && Duration.between(it.depart, it.arrive).toHours() >= 5 }
        val (ferries, others) = used.partition { it.text("mode") == "FERRY" }
        val sea = ferries.map { p -> p.getValue("from").jsonObject.let { a -> p.getValue("to").jsonObject.let { b -> distanceKm(a.number("lat")!!, a.number("lon")!!, b.number("lat")!!, b.number("lon")!!) } } }
        val leg = Leg(
            Mode.TRAIN, segments.first().fromCity, segments.last().toCity, segments.first().depart, segments.last().arrive,
            taxis.sumOf { it.second } * ((adults + TAXI_SEATS - 1) / TAXI_SEATS) + sea.sumOf(::ferryEstimate) * adults + if (others.isEmpty()) 0.0 else overSwissBorder(used, from, to)?.let { it * adults }
                ?: price(from, to, sleeps, adults, segments.first().depart.toLocalDate(), fast = used.any { it.text("mode") in LONG_DISTANCE }, sea.sum()),
            segments.map { it.carrier }.filter { it.isNotEmpty() }.distinct().joinToString(" + "),
            segments.map { it.number }.filter { it.isNotEmpty() }.joinToString(" + "),
            segments.size - 1, segments,
            // The German timetable names no sites, but Deutsche Bahn sells tickets for nearly all trains there.
            url = used.first().textOrNull("agencyUrl").orEmpty().takeIf { it.startsWith("https://") || it.startsWith("http://") } ?: if (GERMANY in listOf(from.country, to.country)) BAHN else "",
        )
        val route = Hzpp.route(from, to).takeIf { !sleeps && !local } ?: return leg
        // A last hop from one station of the city to another, as in Budapest, doesn't count as a change.
        val changes = used.indexOfFirst { p -> p.getValue("to").jsonObject.let { Hzpp.Place(it.number("lat")!!, it.number("lon")!!) }.isIn(to) }
        return route.tariff(leg, from, if (changes < 0) leg.changes else changes, today())?.let { leg.copy(tariff = it, url = route.url) } ?: leg
    }

    /** What [make] builds from the time that the [way] from or to a station takes, and what one taxi costs there. Null if it's a walk. */
    private fun taxi(way: List<JsonObject>, make: (Duration) -> Segment): Pair<Segment, Double>? {
        val km = way.filter { it.text("mode") == "CAR" }.sumOf { it.number("distance") ?: 0.0 } / 1000
        if (km < LONGEST_WALK_KM) return null
        return make(Duration.ofMinutes((way.sumOf { it.number("duration") ?: 0.0 } / 60).roundToLong())) to taxiEstimate(km / 1.3) // that's for distances as the crow flies
    }

    /** What a bus or a ferry is called, as its [line] may be just a number or a list of all stops. Trains have names of their own. */
    private fun name(mode: String, line: String): String {
        val word = WORDS[mode] ?: return line
        val known = line.length in 1..LONGEST_LINE && (mode != "FERRY" || line.any { it.isLetter() })
        return if (!known) word else if (line.contains(word, ignoreCase = true)) line else "$word $line"
    }

    /** For the whole party: what HŽPP asks on this route, if it's known, or else a guess. Without the part by [sea]. */
    private fun price(a: City, b: City, sleeper: Boolean, adults: Int, day: LocalDate, fast: Boolean = false, sea: Double = 0.0): Double {
        Hzpp.route(a, b).takeIf { !sleeper && !a.isSmall && !b.isSmall }?.let { return it.price(adults, day, today()) }
        val km = (distanceKm(a.lat, a.lon, b.lat, b.lon) - sea).coerceAtLeast(0.0)
        if (!sleeper && a.country == SWITZERLAND && b.country == SWITZERLAND) return adults * swissEstimate(km)
        // Regional trains cost the same every day.
        val german = fast && !sleeper && GERMANY in listOf(a.country, b.country)
        return adults * if (german) germanEstimate(km, day, ChronoUnit.DAYS.between(today(), day)) else trainEstimate(km, sleeper)
    }

    /**
     * What someone pays who crosses the border of Switzerland by regional train, as from Strasbourg to Basel: one ticket up to
     * there and a Swiss one for the rest. Null for other rides, as through trains have cheap tickets for the whole of them.
     */
    private fun overSwissBorder(used: List<JsonObject>, from: City, to: City): Double? {
        if ((from.country == SWITZERLAND) == (to.country == SWITZERLAND)) return null
        fun swissEnds(part: JsonObject) = listOf("from", "to").count { part.getValue(it).jsonObject.textOrNull("tz") == SWISS_ZONE }
        if (used.any { swissEnds(it) == 1 && it.text("mode") in LONG_DISTANCE }) return null
        val inside = used.filter { swissEnds(it) == 2 }.ifEmpty { return null }
        val border = (if (to.country == SWITZERLAND) inside.first().getValue("from") else inside.last().getValue("to")).jsonObject
        fun km(city: City) = distanceKm(city.lat, city.lon, border.number("lat")!!, border.number("lon")!!)
        val (swiss, other) = if (to.country == SWITZERLAND) to to from else from to to
        return swissEstimate(km(swiss)) + trainEstimate(km(other), sleeper = false)
    }

    private fun time(stamp: String, place: JsonObject, city: City) =
        Instant.parse(stamp).atZone(place.textOrNull("tz")?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: city.zone)

    private suspend fun <T> ask(path: String, params: Map<String, String>, keepDays: Int, parse: (JsonElement) -> T): T =
        http.get("https://api.transitous.org/api/$path", params, keepDays.days, agent) { parse(Json.parseToJsonElement(it)) }

    /** One weekday stands for the whole month, so its answers can be reused. */
    private fun typicalDay(start: LocalDate): LocalDate {
        val inMonth = start.withDayOfMonth(8).with(TemporalAdjusters.nextOrSame(DayOfWeek.WEDNESDAY))
        return if (inMonth > today()) inMonth else today().with(TemporalAdjusters.next(DayOfWeek.WEDNESDAY))
    }

    private data class Point(val lat: Double, val lon: Double)

    private companion object {
        val TRAINS = setOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "REGIONAL_RAIL", "SUBURBAN", "NIGHT_RAIL")
        const val SEATED = "HIGHSPEED_RAIL,LONG_DISTANCE,REGIONAL_RAIL,SUBURBAN,SUBWAY"
        const val SLEEPER = "NIGHT_RAIL,SUBURBAN,SUBWAY"
        const val LOCAL = "$SEATED,BUS,COACH,FERRY,TRAM,FUNICULAR,AERIAL_LIFT" // all that may run to a small place
        val WORDS = mapOf("BUS" to "Bus", "COACH" to "Bus", "FERRY" to "Ferry", "TRAM" to "Tram", "FUNICULAR" to "Funicular", "AERIAL_LIFT" to "Cable car")
        const val LONGEST_LINE = 12
        const val PLACE = "place"

        const val SHORTEST_NAME = 3
        val SETTLEMENTS = setOf("city", "town", "village")
        const val ISLAND = "island"
        const val ISLAND_KM = 15.0
        const val REGION_LEVEL = 4.0

        /** A company's timetable has ended when there's less than a third of its usual trains. A city's has when that's so for half of them. */
        const val FEW = 3
        const val ENOUGH = 10

        const val GERMANY = "DE"
        const val BAHN = "https://int.bahn.de/en"
        const val SWITZERLAND = "CH"
        const val SWISS_ZONE = "Europe/Zurich"

        const val ANYWHERE = "45.804,15.979"
        val WINDOW_END = Regex("""timetable window \[[^,\]]*, (\d{4}-\d\d-\d\d) (\d\d:\d\d)\[""") // the end isn't part of it

        val LONG_DISTANCE = setOf("HIGHSPEED_RAIL", "LONG_DISTANCE", "NIGHT_RAIL")
        const val STATION_KM = 5.0 // how far from the centre a main station may be
        const val FAR_STATION_KM = 20.0 // and the nearest one of a place without any
        const val LONGEST_BIKE = 5400 // seconds, which is a bit over 20 km
        const val LONGEST_TAXI = 7200

        /** By car and then on foot, where no cars may go. */
        const val CAR = "CAR_DROPOFF"
        const val USUAL_DRIVE = 1800 // in seconds
        const val SHORTEST_DRIVE = 600
        const val LONGEST_DRIVE = 3600
        const val LONGEST_WALK_KM = 1.5
        val TO_TAXI: Duration = Duration.ofMinutes(5)
        const val TO_FERRY = 20 // in minutes, as is the next one
        const val LONG_FERRY = 30
        val ON_ROADS = setOf("BIKE", "CAR", "WALK")

        /** A train that leaves and arrives within this time of an expected one takes its place. */
        val STILL_THE_SAME: Duration = Duration.ofHours(1)

        const val HOURS_APART = 6
        val DEPARTURES = listOf(6, 12)
        val ARRIVALS = listOf(14, 20)
        const val KM_PER_HOUR = 140.0 // as the crow flies, for the fastest trains
        const val LOCAL_KM_PER_HOUR = 90.0 // with a bus or a slow train for the last part
        const val SLOW_KM_PER_HOUR = 45.0
        const val SLEEPER_KM = 1000.0
        const val SLEEPER_LIMIT = 16 * 60
        const val MOST_CITIES = 128 // the server takes no more at once
    }
}
