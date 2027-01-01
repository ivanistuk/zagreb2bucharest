package layover

import java.text.Normalizer
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

data class Airport(
    val iata: String,
    val name: String,
    val city: String,
    val country: String,
    val lat: Double,
    val lon: Double,
    val large: Boolean,
) {
    /** The one the city is in. Basel's airport is across the border in France. */
    val cityCountry: String get() = if (iata == "BSL") "CH" else country

    /** Whether a bus or train to the city runs all night. */
    val nightBus: Boolean get() = iata in Airports.nightBuses

    val zone: ZoneId
        get() = when {
            country == "ES" && lon < -12 -> ZoneId.of("Atlantic/Canary")
            country == "PT" && lon < -20 -> ZoneId.of("Atlantic/Azores")
            else -> ZoneId.of(Airports.zones.getValue(country))
        }
}

object Airports {
    /** From OurAirports (public domain). */
    val all: Map<String, Airport> by lazy {
        table("airports.csv") { f -> Airport(f[0], f[1], f[2], f[3], f[4].toDouble(), f[5].toDouble(), f[6] == "large") }.associateBy { it.iata }
    }

    operator fun get(iata: String): Airport? = all[iata]

    /** Airports within the radius with their distance, nearest first. */
    fun near(lat: Double, lon: Double, radiusKm: Double): List<Pair<Airport, Double>> =
        all.values.map { it to distanceKm(lat, lon, it.lat, it.lon) }
            .filter { it.second <= radiusKm }.sortedBy { it.second }

    /**
     * Airports with a bus or train at least every 70 minutes between midnight and 4:30, both ways. Checked in
     * December 2026 with Transitous, and for Athens, Bucharest, Madrid and Vienna on other sites.
     */
    internal val nightBuses = setOf(
        "AMS", "ARN", "ATH", "BBU", "BCN", "BER", "BUD", "CDG", "CIA", "CPH", "HEL", "LGW", "LHR", "LIS", "LTN", "MAD", "ORY", "OTP", "SKG", "VIE",
    )

    /**
     * What the usual direct bus or train to the city costs per person in EUR, for the most useful airports. Checked in
     * December 2026 and converted at that day's rates, so it needs updating by hand about once a year.
     */
    internal val fares: Map<String, CityFare> by lazy { table("airport_fares.csv") { f -> f[0] to CityFare(f[1].toDouble(), f[2].toDouble()) }.toMap() }

    /** The cheapest usual way between two airports of a city, either way: its price per person in EUR and how long it takes. Checked like the [fares] and the [times]. */
    internal val rides: Map<Set<String>, Transfer> by lazy { table("airport_rides.csv") { f -> setOf(f[0], f[1]) to Transfer(f[3].toLong(), f[2].toDouble()) }.toMap() }

    /**
     * How long a usual cheap bus or train takes to a city, with half the time between two of them as the wait, rounded up
     * to 5 minutes. About 50 airports were checked in December 2026. These are the ones where the guess was at least 10 minutes off.
     */
    internal val times: Map<String, List<CityTime>> by lazy {
        table("airport_times.csv") { f -> f[0] to CityTime(f[1].toDouble(), f[2].toLong()) }.groupBy({ it.first }, { it.second })
    }

    /** The cities of the big airports, by the code of the airport, to look for trains where FlixBus doesn't go. Without those that no train reaches. Places from GeoNames (CC BY 4.0). */
    internal val cities: Map<String, City> by lazy {
        table("airport_cities.csv") { f -> f[0] to MoreCities.city(f[1], f[2], f[3].toDouble(), f[4].toDouble()) }.toMap()
    }

    /** Airports with a direct bus to a big city that's too far away to look for them around it, such as Beauvais for Paris. Checked like the [fares] and the [times]. */
    internal val far: Map<String, FarCity> by lazy {
        table("far_airports.csv") { f ->
            val airport = all.getValue(f[0])
            airport.iata to FarCity(f[1], f[2].toDouble(), f[3].toDouble(), distanceKm(airport.lat, airport.lon, f[2].toDouble(), f[3].toDouble()), f[4].toDouble(), f[5].toLong())
        }.toMap()
    }

    internal val zones: Map<String, String> = """
        AL Europe/Tirane|AM Asia/Yerevan|AT Europe/Vienna|AZ Asia/Baku|BA Europe/Sarajevo|BE Europe/Brussels
        BG Europe/Sofia|CH Europe/Zurich|CY Asia/Nicosia|CZ Europe/Prague|DE Europe/Berlin|DK Europe/Copenhagen
        EE Europe/Tallinn|EG Africa/Cairo|ES Europe/Madrid|FI Europe/Helsinki|FO Atlantic/Faroe|FR Europe/Paris
        GB Europe/London|GE Asia/Tbilisi|GG Europe/Guernsey|GI Europe/Gibraltar|GR Europe/Athens|HR Europe/Zagreb
        HU Europe/Budapest|IE Europe/Dublin|IL Asia/Jerusalem|IM Europe/Isle_of_Man|IS Atlantic/Reykjavik
        IT Europe/Rome|JE Europe/Jersey|LT Europe/Vilnius|LU Europe/Luxembourg|LV Europe/Riga|MA Africa/Casablanca
        MD Europe/Chisinau|ME Europe/Podgorica|MK Europe/Skopje|MT Europe/Malta|NL Europe/Amsterdam|NO Europe/Oslo
        PL Europe/Warsaw|PT Europe/Lisbon|RO Europe/Bucharest|RS Europe/Belgrade|SE Europe/Stockholm
        SI Europe/Ljubljana|SK Europe/Bratislava|TN Africa/Tunis|TR Europe/Istanbul|UA Europe/Kiev|XK Europe/Belgrade
    """.split('|', '\n').map { it.trim() }.filter { it.isNotEmpty() }
        .associate { it.substringBefore(' ') to it.substringAfter(' ') }
}

/** Cities near an airport that FlixBus's search doesn't find, such as those on Malta and Crete. Places from GeoNames (CC BY 4.0). */
object MoreCities {
    private const val ID = "own:"
    private const val SAME_CITY_KM = 15.0
    private const val WORD = 3 // shorter ones, like "la", are in many names

    private val all: List<Pair<City, List<String>>> by lazy {
        table("cities.csv") { f ->
            city(f[0], f[1], f[2].toDouble(), f[3].toDouble()) to (listOf(f[0]) + f[4].split('/')).map { " ${plain(it)} " }
        }
    }

    /** One that isn't from FlixBus, so its search can't be asked about it. */
    internal fun city(name: String, country: String, lat: Double, lon: Double) = City("$ID$country:$name", name, country, lat, lon)

    operator fun contains(city: City): Boolean = city.id.startsWith(ID)

    /** What FlixBus [found] for a text, plus the cities that match it here: first those with the whole word, last those that only begin with it. One with just that name comes before all of them. */
    fun addTo(found: List<City>, text: String): List<City> {
        val typed = plain(text).ifEmpty { return found }
        val matches = all.filter { (city, names) ->
            names.any { " $typed" in it } && found.none { distanceKm(city.lat, city.lon, it.lat, it.lon) < SAME_CITY_KM }
        }
        val (whole, begun) = matches.partition { (_, names) -> typed.length >= WORD && names.any { " $typed " in it } }
        return (whole.map { it.first } + found + begun.map { it.first }).sortedBy { plain(it.name) != typed }
    }

    /** Whether one of the [cities] has just the name that was typed. */
    internal fun has(cities: List<City>, text: String): Boolean = cities.any { plain(it.name) == plain(text) }

    /** Lower case without accents or punctuation, so that "Bodo" finds Bodø. */
    private fun plain(text: String): String = Normalizer.normalize(text.lowercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace("\\p{M}+".toRegex(), "").replace('ø', 'o').replace("æ", "ae").replace('ð', 'd').replace('ı', 'i')
        .replace("[^\\p{L}\\p{N}]+".toRegex(), " ").trim()
}

private const val SMALL = "own:place:"
private const val AIRPORT = "own:airport:"

/** A village or small town that only [Transitous] knows. It's reached by whatever runs there, so buses, ferries and a taxi for the last part count as well. */
internal fun smallPlace(name: String, country: String, lat: Double, lon: Double) = City("$SMALL$country:$lat,$lon:$name", name, country, lat, lon)

val City.isSmall: Boolean get() = id.startsWith(SMALL)

/** The stop at the airport itself, named like its city. Only small places look for it. */
internal fun Airport.asStop(): City = City(AIRPORT + iata, city, cityCountry, lat, lon)

internal val City.isAirport: Boolean get() = id.startsWith(AIRPORT)

/** The rows of a table in the app, without its header. */
private fun <T> table(file: String, row: (List<String>) -> T): List<T> =
    checkNotNull(Airports::class.java.getResourceAsStream("/layover/$file")).bufferedReader().useLines { lines ->
        lines.drop(1).filter { it.isNotBlank() }.map { row(csvFields(it)) }.toList()
    }

private fun csvFields(line: String): List<String> {
    val fields = mutableListOf(StringBuilder())
    var quoted = false
    for (c in line) when {
        c == '"' -> quoted = !quoted
        c == ',' && !quoted -> fields += StringBuilder()
        else -> fields.last().append(c)
    }
    return fields.map { it.toString() }
}

internal val City.zone: ZoneId get() = Airports.zones[country]?.let(ZoneId::of) ?: ZoneOffset.UTC

fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val a = sin((p2 - p1) / 2).pow(2) + cos(p1) * cos(p2) * sin(Math.toRadians(lon2 - lon1) / 2).pow(2)
    return 12742 * asin(sqrt(a))
}

/** Something known about the way between an airport and the centre of a city, [km] away. */
internal sealed interface CityWay {
    val km: Double

    /** Whether a place at that distance is in the same city. Milan's fare is no help in Bergamo, next to the airport. */
    fun covers(distance: Double) = abs(distance - km) <= maxOf(3.0, km / 4)
}

/** A [price] per person. */
internal data class CityFare(override val km: Double, val price: Double) : CityWay

/** How many [minutes] it takes, with the wait. */
internal data class CityTime(override val km: Double, val minutes: Long) : CityWay

/** The city of a faraway airport, with the [price] per person of the direct bus there and how many [minutes] it takes, with the wait. */
internal data class FarCity(val name: String, val lat: Double, val lon: Double, override val km: Double, val price: Double, val minutes: Long) : CityWay {
    override fun covers(distance: Double) = abs(distance - km) <= SAME_CITY_KM

    operator fun contains(city: City) = distanceKm(lat, lon, city.lat, city.lon) <= SAME_CITY_KM

    private companion object {
        const val SAME_CITY_KM = 10.0
    }
}

data class Transfer(val minutes: Long, val pricePerPerson: Double)

/**
 * Public transport between a bus stop or city centre and an [airport] [km] away. The time and the price are real ones where
 * they're known, and otherwise a rough guess.
 */
fun transferEstimate(km: Double, airport: String? = null): Transfer =
    if (km < 3) Transfer(10, 0.0) // the bus stops at the airport itself
    else Airports.far[airport]?.takeIf { it.covers(km) }?.let { Transfer(it.minutes, it.price) } ?: Transfer(
        Airports.times[airport]?.find { it.covers(km) }?.minutes ?: (15 + 1.8 * km).roundToLong(),
        Airports.fares[airport]?.takeIf { it.covers(km) }?.price ?: (((1.5 + 0.17 * km) * 10).roundToInt() / 10.0),
    )

/** Getting from one airport to another by bus or train. Where the time and the price aren't known, they're a rough guess. */
internal fun wayBetween(from: String, to: String): Transfer {
    val a = Airports[from]
    val b = Airports[to]
    if (from == to || a == null || b == null) return Transfer(0, 0.0)
    return Airports.rides[setOf(from, to)] ?: transferEstimate(distanceKm(a.lat, a.lon, b.lat, b.lon))
}

/**
 * Roughly what a taxi to or from an airport [km] away costs, for up to [TAXI_SEATS] people. Fitted to the fares
 * for Vienna, Valletta, Zagreb, Rome and Milan in 2026. It's too much for cheaper cities, such as Budapest.
 */
fun taxiEstimate(km: Double): Double = (3 + 2.4 * km).roundToInt().toDouble()

const val TAXI_SEATS = 4
