package layover

import java.time.ZoneId
import java.time.ZoneOffset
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
        val stream = checkNotNull(Airports::class.java.getResourceAsStream("/layover/airports.csv"))
        stream.bufferedReader().useLines { lines ->
            lines.drop(1).filter { it.isNotBlank() }.map { line ->
                val f = csvFields(line)
                Airport(f[0], f[1], f[2], f[3], f[4].toDouble(), f[5].toDouble(), f[6] == "large")
            }.associateBy { it.iata }
        }
    }

    operator fun get(iata: String): Airport? = all[iata]

    /** Airports within the radius with their distance, nearest first. */
    fun near(lat: Double, lon: Double, radiusKm: Double): List<Pair<Airport, Double>> =
        all.values.map { it to distanceKm(lat, lon, it.lat, it.lon) }
            .filter { it.second <= radiusKm }.sortedBy { it.second }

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
}

internal val City.zone: ZoneId get() = Airports.zones[country]?.let(ZoneId::of) ?: ZoneOffset.UTC

fun distanceKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val p1 = Math.toRadians(lat1)
    val p2 = Math.toRadians(lat2)
    val a = sin((p2 - p1) / 2).pow(2) + cos(p1) * cos(p2) * sin(Math.toRadians(lon2 - lon1) / 2).pow(2)
    return 12742 * asin(sqrt(a))
}

data class Transfer(val minutes: Long, val pricePerPerson: Double)

/** A rough guess for public transport between a bus stop or city centre and an airport [km] away. */
fun transferEstimate(km: Double): Transfer =
    if (km < 3) Transfer(10, 0.0) // the bus stops at the airport itself
    else Transfer((15 + 1.8 * km).roundToLong(), ((1.5 + 0.17 * km) * 10).roundToInt() / 10.0)
