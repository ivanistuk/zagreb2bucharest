package layover.app

import java.time.Duration
import java.time.LocalDate
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import layover.Airports
import layover.Leg
import layover.Mode
import layover.OfflineException
import layover.SourceException
import layover.Trip
import layover.WizzClub
import layover.price
import layover.soldAlone

/** A space that keeps a number and its unit, or a day and its time, on one line. */
const val NBSP = '\u00A0'

private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DAY = DateTimeFormatter.ofPattern("EEE${NBSP}d${NBSP}MMM", Locale.ENGLISH)
private val DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)

fun euros(amount: Double): String = "€${amount.roundToInt()}"

/** Most train prices are only a guess, so a trip with one says so. */
fun Trip.priceText(wizzClub: Boolean): String = (if (estimated) "about " else "") + euros(price(wizzClub))

/** What the price of the trip leaves open. */
fun Trip.priceNote(): String = "Prices can change until you book. Transfers are estimates, and " +
    if (legs.any { it.mode == Mode.FLIGHT } && legs.all { it.mode != Mode.FLIGHT || it.cabinBag }) "bigger bags may cost extra. Check that the cabin bag is on your booking."
    else "bags may cost extra."

/** Where the price of a train comes from, and what it takes to get it. */
fun Leg.trainPriceText(): String {
    val known = tariff
        ?: return "The price is a guess${if (segments.any { it.sleeper }) ", with a couchette" else ""}. The real one can differ a lot, so check it before booking anything."
    val inTime = when (known.daysAhead) {
        0 -> ""
        1 -> " Buy it by the day before. There are only so many tickets at this price."
        else -> " Buy it at least ${known.daysAhead} days ahead. There are only so many tickets at this price."
    }
    return "This is the Croatian railway's fare, last checked on ${known.checked.format(DATE)}.$inTime It's sold at HŽPP's international ticket offices, not on the train."
}

/** "hzpp.hr" */
fun siteName(url: String): String = url.substringAfter("://").substringBefore("/").removePrefix("www.")

fun ZonedDateTime.time(): String = format(TIME)
fun ZonedDateTime.day(): String = format(DAY)
fun ZonedDateTime.dayAndTime(): String = "${day()},$NBSP${time()}"
fun LocalDate.short(): String = format(DAY)

fun Duration.short(): String = when {
    toHours() == 0L -> "${toMinutes()}${NBSP}min"
    toMinutes() % 60 == 0L -> "${toHours()}${NBSP}h"
    else -> "${toHours()}${NBSP}h$NBSP${toMinutes() % 60}${NBSP}min"
}

fun nights(count: Int): String = if (count == 1) "1 night" else "$count nights"

fun country(code: String): String = Locale.Builder().setRegion(code).build().getDisplayCountry(Locale.ENGLISH)

fun SourceException.advice(): String =
    if (this is OfflineException) "There's no internet connection. Connect and try again." else "$message. Try again in a minute."

/** "Bus, then Wizz Air" */
fun Trip.summary(): String = legs.filter { it.mode != Mode.TRANSFER }
    .joinToString(", then ") { leg ->
        when {
            leg.mode == Mode.BUS -> "bus"
            leg.segments.any { it.sleeper } -> "night train"
            leg.mode == Mode.TRAIN -> "train"
            else -> leg.carrier
        }
    }.replaceFirstChar { it.uppercase() }

fun Leg.changesText(): String = when (changes) {
    0 -> "direct"
    1 -> "1 change"
    else -> "$changes changes"
}

/** The rides and flights, without getting to and from airports. There's a stay between any two of them. */
private val Trip.main: List<Leg> get() = legs.filter { it.mode != Mode.TRANSFER }

/** Where the trip pauses: a city on the way, or where the flight changes. A bus or train all the way only counts its changes. */
fun Trip.route(): String {
    val places = main.flatMapIndexed { i, leg ->
        val changes = if (leg.mode == Mode.FLIGHT) leg.segments.zipWithNext { a, _ -> airportName(a.to, a.toCity) } else emptyList()
        changes + listOfNotNull(stays.getOrNull(i)?.city)
    }
    return if (places.isEmpty()) main.first().changesText() else "via " + places.distinct().let { all ->
        if (all.size == 1) all[0] else all.dropLast(1).joinToString(", ") + " and " + all.last()
    }
}

/** Airlines name a city, but for these the airport matters: Bergamo is 50 km from Milan. */
private val AIRPORT_NAMES = mapOf(
    "BGY" to "Milan Bergamo", "MXP" to "Milan Malpensa", "LIN" to "Milan Linate", "CIA" to "Rome Ciampino", "FCO" to "Rome Fiumicino",
    "TSF" to "Venice Treviso", "OTP" to "Bucharest Otopeni", "BBU" to "Bucharest Băneasa", "WAW" to "Warsaw Chopin", "WMI" to "Warsaw Modlin",
    "LTN" to "London Luton", "STN" to "London Stansted", "LGW" to "London Gatwick", "LHR" to "London Heathrow", "SEN" to "London Southend",
    "BVA" to "Paris Beauvais", "CDG" to "Paris Charles de Gaulle", "ORY" to "Paris Orly", "CRL" to "Brussels Charleroi",
    "HHN" to "Frankfurt Hahn", "NYO" to "Stockholm Skavsta", "ARN" to "Stockholm Arlanda", "TRF" to "Oslo Torp", "SAW" to "Istanbul Sabiha Gökçen",
)

fun airportName(iata: String, city: String): String = AIRPORT_NAMES[iata] ?: city

/** "Zagreb to ZAG airport, about 31 min, about €3" */
fun Leg.transferText(): String {
    val leaving = to in Airports.all
    val airport = "${if (leaving) to else from} airport"
    val time = "about ${duration.short()}"
    val price = "about ${euros(fare)}" + if (byTaxi) " by taxi, as buses may not run at this hour" else ""
    return when {
        fare == 0.0 -> "Walk between the stop and the terminal at $airport, $time"
        leaving -> "$from to $airport, $time, $price"
        else -> "$airport to $to, $time, $price"
    }
}

/** "Includes about €18 for a taxi at night", or null when there's none. */
fun Trip.taxiText(): String? = legs.filter { it.byTaxi }.takeIf { it.isNotEmpty() }?.let { "Includes about ${euros(it.sumOf(Leg::fare))} for a taxi at night" }

/** "1 night in Budapest and 2 nights in Lisbon" */
fun Trip.nightsText(): String = stays.filter { it.nights > 0 }.joinToString(" and ") { "${nights(it.nights)} in ${it.city}" }

/** Why a missed connection costs you, or null when there's only one ride or flight. */
fun Trip.ticketsText(): String? {
    if (main.size < 2) return null
    val rides = main.filter { it.isRide }.map { if (it.mode == Mode.TRAIN) "train" else "bus" }
    val flights = if (main.filter { it.mode == Mode.FLIGHT }.sumOf { maxOf(1, it.tickets.size) } == 1) "the flight" else "the two flights"
    val all = when (rides.size) {
        0 -> flights.replaceFirstChar { it.uppercase() }
        1 -> "The ${rides[0]} and $flights"
        else -> "The first ${rides[0]}, $flights and the last ${rides[1]}"
    }
    return "$all are separate tickets. If you miss one because the one before is late, you pay for a new one yourself."
}

/** What the time before leg [i] is for, or null when there's hardly any. */
fun Trip.pauseBefore(i: Int): String? {
    val pause = Duration.between(legs[i - 1].arrive, legs[i].depart)
    // A night on the way is spent in the city, so not right before or after a flight.
    val inCity = legs[i - 1].mode != Mode.FLIGHT && legs[i].mode != Mode.FLIGHT
    val stay = if (inCity) stays.getOrNull(legs.take(i).count { it.mode != Mode.TRANSFER } - 1) else null
    return when {
        pause.toMinutes() < 5 -> null
        stay != null && stay.nights > 0 -> "${pause.short()} in ${stay.city}"
        legs[i].mode == Mode.FLIGHT -> "${pause.short()} until the flight"
        legs[i].mode == Mode.BUS -> "${pause.short()} until the bus"
        legs[i].mode == Mode.TRAIN -> "${pause.short()} until the train"
        else -> "${pause.short()} to leave the airport"
    }
}

/** Things worth knowing before booking a flight with a change. */
fun Leg.warnings(): List<String> = if (mode != Mode.FLIGHT) emptyList() else segments.zipWithNext { a, b ->
    val single = a.soldAlone || b.soldAlone
    listOfNotNull(
        "You land at ${a.to} but leave from ${b.from}, a different airport.".takeIf { a.to != b.from },
        when {
            tickets.isNotEmpty() -> "These are separate tickets: collect bags and check in again. If you miss the second flight, you pay for a new one yourself."
            single || a.carrier != b.carrier -> "The two flights ${if (single) "are" else "may be"} separate tickets: collect bags and check in again. " +
                "If you miss the second one, Kiwi only pays if you bought its protection."
            else -> null
        },
    )
}.flatten()

/** "ZAG–BGY" */
fun Leg.airports(): String = "$from–$to"

/** "ZAG–BGY €44.88, BGY–OTP €47.98", or null when there's only one ticket. */
fun Leg.ticketPrices(club: Boolean, adults: Int): String? =
    tickets.takeIf { it.isNotEmpty() }?.joinToString(", ") { "${it.airports()}$NBSP€%.2f".format(Locale.ENGLISH, it.price(adults, club)) }

/** Kiwi's price for flights that are cheaper one by one. */
fun Leg.togetherText(): String? =
    together?.let { "In one booking on Kiwi, they cost €%.2f. Kiwi only pays for a missed flight if you also buy its protection.".format(Locale.ENGLISH, it.fare) }

/** "2 flight tickets, or €147 with one Kiwi booking", or null when the flights aren't booked one by one. */
fun Trip.bookingText(club: Boolean): String? {
    val flight = legs.firstOrNull { it.tickets.isNotEmpty() } ?: return null
    val together = flight.together?.let { price(club) - flight.price(adults, club) + it.fare }
    return "${flight.tickets.size} flight tickets" + if (together == null) "" else ", or ${if (estimated) "about " else ""}${euros(together)} with one Kiwi booking"
}

/** "Includes €20 club discount", or null when there's none. */
fun Trip.discountText(club: Boolean): String? {
    val saved = if (club) legs.sumOf { WizzClub.discount(it, adults) } else 0.0
    return if (saved > 0) "Includes ${euros(saved)} club discount" + if (legs.any { WizzClub.unsure(it, adults) }) ", which may not apply" else "" else null
}

/** Why the club discount may not apply, or null when that's not in doubt. */
fun Leg.discountNote(club: Boolean, adults: Int): String? =
    if (club && WizzClub.unsure(this, adults)) "The club discount needs a Wizz Air fare of at least €29.99 per person. Kiwi's price is only just above that, " +
        "and Wizz Air's own may be lower. Check it on Wizz Air's site before you count on the discount." else null

/** Wizz Air's own booking page. The club discount only counts there, not on Kiwi. */
fun Leg.wizzUrl(adults: Int): String =
    "https://www.wizzair.com/en-gb/booking/select-flight/$from/$to/${depart.toLocalDate()}/null/$adults/0/0/null"
