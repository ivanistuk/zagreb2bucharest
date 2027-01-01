package layover.app

import java.net.URLEncoder
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import layover.Airports
import layover.KIWI_FEE
import layover.Leg
import layover.Mode
import layover.NIGHT_TO
import layover.OfflineException
import layover.Seats
import layover.Segment
import layover.SourceException
import layover.Squeeze
import layover.Stay
import layover.Trip
import layover.WizzClub
import layover.fromKiwi
import layover.price
import layover.soldAlone

/** A space that keeps a number and its unit, or a day and its time, on one line. */
const val NBSP = '\u00A0'

private val TIME = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)
private val DAY = DateTimeFormatter.ofPattern("EEE${NBSP}d${NBSP}MMM", Locale.ENGLISH)
private val SHORT = DateTimeFormatter.ofPattern("d${NBSP}MMM", Locale.ENGLISH)
private val DATE = DateTimeFormatter.ofPattern("d MMMM yyyy", Locale.ENGLISH)

fun euros(amount: Double): String = "€${euroCount(amount)}"

fun euroCount(amount: Double): Int = amount.roundToInt()

/** "€44.88" */
fun cents(amount: Double): String = "€%.2f".format(Locale.ENGLISH, amount)

/** Most train prices are only a guess, so a trip with one says so. */
fun Trip.priceText(wizzClub: Boolean): String = (if (estimated) "about " else "") + euros(price(wizzClub))

/** "~€54", for where there's no room for [priceText]. */
fun Trip.shortPriceText(wizzClub: Boolean): String = (if (estimated) "~" else "") + euros(price(wizzClub))

/** "Prices checked at 14:52", or between two times if they're more than a few minutes apart. Says the day if it isn't today. */
fun ClosedRange<Instant>.text(now: ZonedDateTime = ZonedDateTime.now()): String {
    fun label(time: Instant) = time.atZone(now.zone).let { if (it.toLocalDate() == now.toLocalDate()) it.time() else it.dayAndTime() }
    return if (Duration.between(start, endInclusive) < Duration.ofMinutes(5)) "Prices checked at ${label(start)}"
    else "Prices checked between ${label(start)} and ${label(endInclusive)}"
}

/** The same trip has the same key in a later search. Booked one by one with little time to change, it's another one than in a single booking. */
fun Trip.key(): String = legs.joinToString(" ") { "${it.mode} ${it.from} ${it.to} ${it.depart.toInstant()}" } + if (squeezes.isEmpty()) "" else " tight"

/** What the price of the trip leaves open. */
fun Trip.priceNote(checked: ClosedRange<Instant>?): String = (checked?.let { "${it.text()}. They" } ?: "Prices") + " can change until you book. Transfers are estimates, and " +
    if (legs.any { it.mode == Mode.FLIGHT } && legs.all { it.mode != Mode.FLIGHT || it.cabinBag }) "bigger bags may cost extra. Check that the cabin bag is on your booking."
    else "bags may cost extra."

/** What to know about a trip with a train that isn't in a timetable yet, or null if there's none. */
fun Trip.expectedText(): String? = if (expected) "Expected train times, not confirmed yet" else null

/** Where the times of such a train come from: "That's how trains run on Fri 19 Mar". */
fun Leg.expectedText(): String? = timesFrom?.let {
    "Expected times, not confirmed yet. That's how trains run on ${it.short()}, as the timetable for this day isn't out. Before you book a flight, make sure that a later train or bus would do, too."
}

/** Where the price of a train comes from, and what it takes to get it. */
fun Leg.trainPriceText(): String {
    val known = tariff
        ?: return "The price is a guess${if (segments.any { it.sleeper }) ", with a couchette" else ""}${if (taxiPart() != null) ", with the taxi" else ""}. The real one can differ a lot, so check it before booking anything."
    val inTime = when (known.daysAhead) {
        0 -> ""
        1 -> " Buy it by the day before. There are only so many tickets at this price."
        else -> " Buy it at least ${known.daysAhead} days ahead. There are only so many tickets at this price."
    }
    return "This is the Croatian railway's fare, last checked on ${known.checked.format(DATE)}.$inTime It's sold at HŽPP's international ticket offices, not on the train."
}

/** "hzpp.hr" */
fun siteName(url: String): String = url.substringAfter("://").substringBefore("/").removePrefix("www.").removePrefix("int.")

fun ZonedDateTime.time(): String = format(TIME)
fun ZonedDateTime.day(): String = format(DAY)
fun ZonedDateTime.dayAndTime(): String = "${day()},$NBSP${time()}"
fun Trip.arrivalLabel(): String = if (arrive.toLocalDate() == depart.toLocalDate()) arrive.time() else arrive.dayAndTime()
/** "Sat 23 Jan", or "Fri 22 – Sat 23 Jan" for a trip into another day. */
fun Trip.days(): String = when {
    arrive.toLocalDate() == depart.toLocalDate() -> depart.day()
    arrive.month == depart.month -> "${depart.day().substringBeforeLast(NBSP)}$NBSP– ${arrive.day()}"
    else -> "${depart.day()}$NBSP– ${arrive.day()}"
}
/** "Fri 22 – Sat 23 Jan, 23:59 – 13:30" */
fun Trip.whenText(): String = "${days()}, ${depart.time()}$NBSP–$NBSP${arrive.time()}"
fun LocalDate.short(): String = format(DAY)
fun LocalDate.dayAndMonth(): String = format(SHORT)

/** "8–10 Jan", "30 Jan – 1 Feb" or "10 Jan" */
fun Period.text(): String = when {
    start == endInclusive -> start.format(SHORT)
    start.month == endInclusive.month -> "${start.dayOfMonth}–${endInclusive.format(SHORT)}"
    else -> "${start.format(SHORT)} – ${endInclusive.format(SHORT)}"
}

/** Which of the periods is being searched closely, and how many of the [looks] that takes. */
fun lookingText(period: Period, looks: List<Period>, isSearched: (Period) -> Boolean): String =
    "Searching ${period.text()} more closely" + (if (period in looks && looks.size > 1) ", ${looks.count(isSearched) + 1} of ${looks.size}" else "") + ". Better trips can still turn up."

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
            leg.segments.any { it.sleeper } -> "night train"
            leg.isRide -> leg.look.word()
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
    return if (places.isEmpty()) main.first().changesText() else "via$NBSP" + places.distinct().let { all ->
        if (all.size == 1) all[0] else all.dropLast(1).joinToString(", ") + " and " + all.last()
    }
}

/** "other buses", "trains" or "buses and ferries", for [others] with the same flight as this trip. */
private fun Trip.kinds(others: List<Trip>, one: Boolean = false): String {
    fun modes(trips: List<Trip>) = trips.flatMap { trip -> trip.legs.filter { it.isRide }.map { it.look } }.toSet()
    val kinds = modes(others)
    val names = listOf(Mode.BUS to "buses", Mode.TRAIN to "trains", Mode.FERRY to "ferries").filter { it.first in kinds }.joinToString(" and ") { (kind, all) -> if (one) kind.word() else all }
    return if (kinds.any { it in modes(listOf(this)) }) "other $names" else names
}

/** "Or 3 other buses", or null without [others]. */
fun Trip.othersText(others: List<Trip>): String? = when {
    others.isEmpty() -> null
    legs.count { it.isRide } > 1 -> "Or ${others.size} ${if (others.size == 1) "other choice" else "other choices"} of ${kinds(others).removePrefix("other ")}"
    else -> "Or ${others.size} ${kinds(others, one = others.size == 1)}"
}

/** "Saved", or "Saved with another bus" if it's one of the [others] with the same flight. Null if none of them [isSaved]. */
fun Trip.savedText(others: List<Trip>, isSaved: (Trip) -> Boolean): String? {
    if (isSaved(this)) return SAVED
    fun Trip.modes() = legs.filter { it.isRide }.map { it.look }.toSet()
    val modes = others.find(isSaved)?.modes() ?: return null
    return "$SAVED with " + modes.joinToString(" and ") { if (it in modes()) "another ${it.word()}" else "a ${it.word()}" }
}

const val SAVED = "Saved"

/** "Other buses for this flight" */
fun Trip.othersTitle(others: List<Trip>): String =
    kinds(others).replaceFirstChar { it.uppercase() } + if (legs.filter { it.mode == Mode.FLIGHT }.sumOf { it.changes + 1 } == 1) " for this flight" else " for these flights"

/** When each ride runs, and at which stop you change to or from the flight. */
fun Trip.rideTexts(): List<Pair<String, String>> = legs.mapIndexedNotNull { i, leg ->
    if (!leg.isRide) return@mapIndexedNotNull null
    val end = if (leg.arrive.toLocalDate() == leg.depart.toLocalDate()) leg.arrive.time() else leg.arrive.dayAndTime()
    "${leg.depart.dayAndTime()}$NBSP– $end" to leg.look.word().replaceFirstChar { it.uppercase() } + if (legs.take(i).none { it.mode == Mode.FLIGHT }) " to ${leg.to}" else " from ${leg.from}"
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

/** "Zagreb to ZAG airport, about 31 min, about €3". For a place without a station, it's the way from the nearest one. */
fun Leg.transferText(): String {
    val leaving = to in Airports.all
    val fromAirport = from in Airports.all
    val airport = "${if (leaving) to else from} airport"
    val time = "about ${duration.short()}"
    val price = "about ${euros(fare)}" + if (byTaxi) " by taxi, as buses may not run at this hour" else ""
    return when {
        fare == 0.0 -> "Walk between the stop and the terminal at $airport, $time"
        leaving -> "$from to $airport, $time, $price"
        !fromAirport -> "$from to $to, $time, $price" + if (byTaxi) "" else ". No train runs on this part, so look for a bus or taxi first"
        else -> "$airport to $to, $time, $price"
    }
}

/** "Includes about €18 for a taxi at night" or "Includes a taxi for the last part", or null when there's none. */
fun Trip.taxiText(): String? {
    val taxis = legs.filter { it.byTaxi }
    if (taxis.isNotEmpty()) return "Includes about ${euros(taxis.sumOf(Leg::fare))} for a taxi" + if (taxis.all { it.depart.hour < NIGHT_TO }) " at night" else ""
    return legs.firstNotNullOfOrNull { it.taxiPart() }?.let { "Includes a taxi for the $it part" }
}

/** The "first" or "last" part of a ride if that's by taxi. */
private fun Leg.taxiPart(): String? = if (segments.firstOrNull()?.vehicle == Mode.TRANSFER) "first" else if (segments.lastOrNull()?.vehicle == Mode.TRANSFER) "last" else null

/** What to do about the part of a ride that takes a taxi, or null if none does. */
fun Leg.taxiText(): String? = taxiPart()?.let { "ZaBu knows no bus for the $it part at this hour, so it's by taxi. Look for a bus first, or order the taxi ahead." }

/** "Includes about €48 for UK travel permits", or null when none are needed. */
fun Trip.permitText(): String? = if (ukEntry == null) null else "Includes about ${euros(ukPermits)} for ${if (adults == 1) "a UK travel permit" else "UK travel permits"}"

/** "Includes about €11 for the way to another airport", or null when every flight leaves from where you are. */
fun Trip.airportRideText(): String? = if (airportRides == 0.0) null else "Includes about ${euros(airportRides)} for the way to another airport"

/** What it takes to go through the UK on the way. */
fun Trip.ukText(): String = "Passport control: EU citizens need a passport, not just an identity card, and a travel permit (ETA). It costs £20 each and is valid for two years. " +
    "The price of the trip includes it, so you pay about ${euros(ukPermits)} less if you already have one."

/** Where to get the permit. */
val UK_PERMIT_LINK = BookingLink("GOV.UK", "https://www.gov.uk/eta", best = false)

/** "1 h 35 min to change at Catania airport" for each short change that the [Trip.squeezes] don't tell about already. */
fun Trip.changeTexts(): List<String> = legs.filter { it.mode == Mode.FLIGHT }.flatMap { it.segments.zipWithNext() }.mapNotNull { (a, b) ->
    val time = Duration.between(a.arrive, b.depart)
    if (time >= SHORT_CHANGE || squeezes.any { it.change && it.airport == a.to }) null
    else "${time.short()} to change " + if (a.to == b.from) "at ${airportName(a.to, a.toCity)} airport" else "from ${airportName(a.to, a.toCity)} to ${airportName(b.from, b.fromCity)} airport"
}

/** Less than this is worth knowing before you open a trip. */
private val SHORT_CHANGE = Duration.ofHours(2)

/** "Change here: 1 h 35 min" */
fun changeText(arrive: ZonedDateTime, depart: ZonedDateTime): String =
    if (depart > arrive) "Change here: ${Duration.between(arrive, depart).short()}" else "The next one leaves before you get here"

/** "1 night in Budapest and 2 nights in Lisbon" */
fun Trip.nightsText(): String = stays.filter { it.nights > 0 }.joinToString(" and ") { "${nights(it.nights)} in ${it.city}" }

/** "Only 5 h 15 min in Venice", or null when every night is long enough. */
fun Trip.shortNightsText(): String? =
    shortNights.takeIf { it.isNotEmpty() }?.joinToString(" and ", prefix = "Only ") { "${it.time.short()} in ${it.city}" }

/** What the times of trips with nights on the way leave out. */
fun List<Trip>.stayText(): String =
    if (all { it.shortNights.isEmpty() }) "The times are without the stay" else "The times are without a stay of ${Stay.VISIT_FROM.toHours()} hours or more"

/** Why a missed connection costs you, or null when there's only one ride or flight. */
fun Trip.ticketsText(): String? {
    if (main.size < 2) return null
    val rides = main.filter { it.isRide }.map { it.look.word() }
    val flights = if (main.filter { it.mode == Mode.FLIGHT }.sumOf { maxOf(1, it.tickets.size) } == 1) "the flight" else "the two flights"
    val all = when (rides.size) {
        0 -> flights.replaceFirstChar { it.uppercase() }
        1 -> "The ${rides[0]} and $flights"
        else -> "The first ${rides[0]}, $flights and the last ${rides[1]}"
    }
    return "$all are separate tickets. If you miss one because the one before is late, you pay for a new one yourself."
}

/** "Only 2 h 20 min to change at Memmingen airport, instead of 2 h 45 min" */
fun Squeeze.text(): String {
    fun name(iata: String) = airportName(iata, Airports[iata]?.city ?: iata)
    val where = if (next == airport) "at ${name(airport)}" else "from ${name(airport)} to ${name(next)}"
    return "Only ${time.short()} ${if (change) "to change " else ""}$where airport, instead of ${usual.short()}"
}

/** Where a trip leaves less time than usual and what that takes, or null when it doesn't. */
fun Trip.tightText(): String? {
    if (squeezes.isEmpty()) return null
    val advice = if (squeezes.any { it.change }) "There's little time left if the first flight is late. Take hand luggage only and have the boarding pass for the second one on your phone." else "Check in online before you leave."
    return (squeezes.map { it.text() } + advice).joinToString(". ")
}

/** The stay of one or more nights before leg [i], if there's one. It's spent in the city, so not right before or after a flight. */
internal fun Trip.nightsBefore(i: Int): Stay? {
    if (i == 0 || legs[i - 1].mode == Mode.FLIGHT || legs[i].mode == Mode.FLIGHT) return null
    // With a way into the city and one back from it, the night is between the two.
    fun isWay(leg: Int) = legs.getOrNull(leg)?.mode == Mode.TRANSFER
    if (!isWay(i - 1) && isWay(i) && isWay(i + 1) || isWay(i - 2) && isWay(i - 1) && !isWay(i)) return null
    return stays.getOrNull(legs.take(i).count { it.mode != Mode.TRANSFER } - 1)?.takeIf { it.nights > 0 }
}

/**
 * A part of the trip with its own picture: one ride or flight with the ways to it, from leg [first] to [last], or the night [before] a leg.
 * Each [flight] of a leg with a change has its own.
 */
internal data class Chapter(val before: Int? = null, val first: Int = 0, val last: Int = -1, val flight: Int = 0)

/** Leaving an airport or the last station still belongs to the flight or ride that got there, and getting to one already does to the next. */
internal fun Trip.chapters(): List<Chapter> {
    val all = mutableListOf<Chapter>()
    var travelled = true
    legs.forEachIndexed { i, leg ->
        if (nightsBefore(i) != null) all += Chapter(before = i)
        val leaving = leg.mode == Mode.TRANSFER && i > 0 && (legs[i - 1].mode == Mode.FLIGHT || legs[i - 1].isRide && (i == legs.lastIndex || legs[i + 1].mode == Mode.TRANSFER))
        val open = all.lastOrNull()?.takeIf { it.before == null && (leaving || !travelled) }
        if (open != null) all[all.lastIndex] = open.copy(last = i) else all += Chapter(first = i, last = i)
        if (leg.mode == Mode.FLIGHT) for (flight in 1 until leg.segments.size) all += Chapter(first = i, last = i, flight = flight)
        travelled = leg.mode != Mode.TRANSFER || leaving
    }
    return all
}

/** What the time before leg [i] is for, or null when there's hardly any. */
fun Trip.pauseBefore(i: Int): String? {
    val pause = Duration.between(legs[i - 1].arrive, legs[i].depart)
    val stay = nightsBefore(i)
    return when {
        pause.toMinutes() < 5 -> null
        stay != null -> "${pause.short()} in ${stay.city}"
        legs[i].mode == Mode.FLIGHT -> "${pause.short()} until the flight"
        legs[i].isRide -> "${pause.short()} until the ${(legs[i].segments.firstOrNull()?.vehicle ?: legs[i].mode).word()}"
        else -> "${pause.short()} to leave the airport"
    }
}

/** Things worth knowing before booking a flight with a change. */
fun Leg.warnings(): List<String> = if (mode != Mode.FLIGHT) emptyList() else segments.zipWithNext { a, b ->
    val single = a.soldAlone || b.soldAlone
    listOfNotNull(
        "You land at ${a.to} but leave from ${b.from}, a different airport. The way there costs about ${euros(airportRides)} each, which the price of the trip includes.".takeIf { a.to != b.from },
        when {
            tickets.isNotEmpty() -> "These are separate tickets: collect bags and check in again. If you miss the second flight, you pay for a new one yourself."
            single || a.carrier != b.carrier -> "The two flights ${if (single) "are" else "may be"} separate tickets: collect bags and check in again. " +
                "If you miss the second one, Kiwi only helps if the booking has its Connection Protection. Kiwi's page says whether it's included."
            else -> null
        },
    )
}.flatten()

/** What Kiwi's price for flights that are cheaper one by one is good for. */
fun Leg.togetherText(club: Boolean, adults: Int): String? =
    together?.let {
        "${(it.fare - price(adults, club)).let { more -> if (tickets.any(Leg::fromKiwi)) "About ${euros(more)}" else cents(more) }} more than the two tickets above. It can include Kiwi's Connection Protection, which helps if a late or " +
            "cancelled flight makes you miss the next one. Kiwi's page says whether it's included."
    }

/** "2 flight tickets, or €147 with one Kiwi booking", or null when the flights aren't booked one by one. */
fun Trip.bookingText(club: Boolean): String? {
    val flight = legs.firstOrNull { it.tickets.isNotEmpty() } ?: return null
    val together = flight.together?.let { price(club) - flight.price(adults, club) + it.fare }
    return "${flight.tickets.size} flight tickets" + if (together == null) "" else ", or ${if (estimated) "about " else ""}${euros(together)} with Kiwi"
}

/** "Includes €20 club discount", or null when there's none. */
fun Trip.discountText(club: Boolean): String? =
    (if (club) legs.sumOf { WizzClub.discount(it, adults) } else 0.0).takeIf { it > 0 }?.let { "Includes ${euros(it)} club discount" }

/** Where the price of a Wizz Air flight comes from. */
fun Leg.guessNote(): String? =
    if (fromKiwi) "Kiwi asks ${euros(fare)}, usually about ${((KIWI_FEE - 1) * 100).roundToInt()}% more. Wizz Air's site shows the exact price." else null

/** Why there's a link to Google Flights, or null when there's none. */
fun Leg.compareNote(): String? = if (onGoogle) "The airline itself is often cheaper than Kiwi. Google Flights shows its price." else null

/** "Only 2 seats left at this price" */
fun Seats.text(): String = "Only ${if (left == 1) "1 seat" else "$left seats"} left at this price"

/** "about €6 more each", or null if that isn't known. */
fun Seats.moreText(adults: Int): String? = more?.let { "about ${euros(it)} more" + if (adults > 1) " each" else "" }

/** What comes after the last seats: "Then about €6 more each", or "So it's about €8 more each" if there are fewer than you need. Null if there's nothing to say. */
fun Seats.thenText(adults: Int): String? {
    val price = moreText(adults)
    return when {
        left < adults -> if (price != null) "So it's $price" else "Not enough for $adults"
        price != null -> "Then $price"
        else -> null
    }
}

/** Wizz Air's own booking page. The club discount only counts there, not on Kiwi. */
fun Leg.wizzUrl(adults: Int): String =
    "https://www.wizzair.com/en-gb/booking/select-flight/$from/$to/${depart.toLocalDate()}/null/$adults/0/0/null"

/** "Ryanair FR2749", or "Ryanair + Wizz Air FR2749 + W43100" for two flights in one booking */
fun Leg.title(): String =
    if (mode == Mode.TRAIN) number.ifEmpty { "Train" } else listOf(carrier, number).filter { it.isNotEmpty() }.joinToString(" ")

/** The flight or train itself, if the leg has a change. */
fun Segment.title(mode: Mode): String = if (mode == Mode.FLIGHT) "$carrier $number".trim() else number

/** What the price of a train with a change is for, when it stands next to the first one: "The price is for the whole ride, 7 h 5 min with 1 change". */
fun Leg.wholeText(): String = "The price is for the whole ride, ${duration.short()} with ${changesText()}"

/** "cabin bag included for each", or null when the price is without one. */
fun Leg.bagText(adults: Int): String? = if (!cabinBag) null else if (adults == 1) "cabin bag included" else "cabin bag included for each"

fun Leg.priceText(club: Boolean, adults: Int): String = price(adults, club).let { if (mode == Mode.TRAIN && tariff == null || fromKiwi) "about ${euros(it)}" else cents(it) }

data class Stop(val time: ZonedDateTime, val place: String)

/** Where each bus, train or plane of a leg starts and ends. */
fun Leg.hops(): List<Pair<Stop, Stop>> = segments.map { s ->
    fun name(code: String, city: String) = if (mode == Mode.FLIGHT) "${airportName(code, city)} ($code)" else city
    Stop(s.depart, name(s.from, s.fromCity)) to Stop(s.arrive, name(s.to, s.toCity))
}.ifEmpty { listOf(Stop(depart, from) to Stop(arrive, to)) }

/**
 * A page to book on. [best] are the ones to book on for the price that the app shows, the others are alternatives.
 * [appUrl] opens the same in the site's own app, for one that doesn't take links to its website.
 */
data class BookingLink(val site: String, val url: String, val best: Boolean = true, val appUrl: String? = null)

/** Where to book a leg. One that's booked flight by flight has no page of its own, but each of its tickets does. */
fun Leg.links(adults: Int): List<BookingLink> = buildList {
    if (isWizz) add(BookingLink("Wizz Air", wizzUrl(adults)))
    if (url.isNotEmpty()) add(BookingLink(site(), url, best = !isWizz, appUrl = appUrl(adults)))
    if (onGoogle) add(BookingLink("Google Flights", googleUrl(adults), best = false))
}

/**
 * Whether Google Flights is worth a look: only Kiwi's price is known, and an airline could sell all of it on one ticket.
 * Ryanair and Wizz Air have links of their own.
 */
private val Leg.onGoogle: Boolean
    get() = mode == Mode.FLIGHT && url.isNotEmpty() && site() == "Kiwi" && !isWizz && (changes == 0 && !carrier.startsWith("Ryanair") || segments.none { it.soldAlone })

/** All flights of that day on Google Flights, which takes a search in words. */
private fun Leg.googleUrl(adults: Int): String {
    val words = "Flights from $from to $to on ${depart.toLocalDate()} one way for ${if (adults == 1) "1 adult" else "$adults adults"}"
    return "https://www.google.com/travel/flights?q=${URLEncoder.encode(words, "UTF-8")}&curr=EUR&hl=en"
}

/** Where to look for a bed for the nights before leg [i], or null if there are none. Booking.com's app takes links to its website. */
fun Trip.lodging(i: Int): BookingLink? {
    val stay = nightsBefore(i) ?: return null
    // The nights are counted from here, also from 2:45 at an airport: whoever arrives before 3:00 still needs a bed for the night that's under way.
    val arrive = legs.take(i).last { it.mode != Mode.TRANSFER }.arrive
    val checkIn = arrive.toLocalDate().minusDays(if (arrive.toLocalTime() < LocalTime.of(3, 0)) 1 else 0)
    // With the country, as there's more than one Birmingham.
    val place = URLEncoder.encode(listOf(stay.city, country(stay.country)).filter { it.isNotEmpty() }.joinToString(", "), "UTF-8")
    val query = "ss=$place&checkin=$checkIn&checkout=${checkIn.plusDays(stay.nights.toLong())}"
    return BookingLink("Booking.com", "https://www.booking.com/searchresults.html?$query&group_adults=$adults&no_rooms=1&group_children=0")
}

/** Ryanair's app only takes links of its own kind, which aren't documented: a search with the values separated by colons. */
private fun Leg.appUrl(adults: Int): String? =
    if (site() == "Ryanair") "ryanair-app://search/oneway?departure=$from:arrival=$to:departureDate=${depart.toLocalDate()}:paxNum=$adults-0-0-0" else null

/** Opens the site's own app if there's a link for it and it's installed, and the website otherwise. */
fun BookingLink.open(openUri: (String) -> Unit) {
    // Android's UriHandler throws this when no app takes the link.
    val opened = appUrl != null && try { openUri(appUrl); true } catch (_: IllegalArgumentException) { false }
    if (!opened) openUri(url)
}

private fun Leg.site(): String = when {
    mode == Mode.TRAIN -> siteName(url)
    mode != Mode.FLIGHT -> "FlixBus"
    "ryanair.com" in url -> "Ryanair"
    else -> "Kiwi"
}

/** The trip as a message for someone who travels along. [route] is "Zagreb → Bucharest". */
fun Trip.shareText(route: String, club: Boolean, checked: ClosedRange<Instant>?, zone: ZoneId = ZoneId.systemDefault()): String {
    var day = depart.toLocalDate()
    fun ZonedDateTime.label() = if (toLocalDate() == day) time() else dayAndTime().also { day = toLocalDate() }
    val parts = legs.flatMap { it.tickets.ifEmpty { listOf(it) } }.map { leg ->
        if (leg.mode == Mode.TRANSFER) return@map "${leg.depart.label()} ${leg.transferText()}"
        val stops = leg.hops().flatMap { listOf(it.first, it.second) }.map { "${it.time.label()} ${it.place}" }
        val links = leg.links(adults).filter { it.best }.map { "${it.site}: ${it.url}" }
        (listOf("${leg.title()}, ${leg.priceText(club, adults)}") + stops + links).joinToString("\n")
    }
    val head = listOfNotNull(
        "$route, ${depart.day()}", "${priceText(club)} for ${people()}, ${timeText()}",
        nightsText().takeIf { nights > 0 }?.let { "$it, lodging not included" }, shortNightsText(), expectedText(), permitText(), airportRideText(), discountText(club),
    ).plus(squeezes.map { it.text() }).joinToString("\n")
    val note = (checked?.let { "Prices checked on ${it.start.atZone(zone).day()}. They" } ?: "Prices") + " can change until you book."
    return (listOf(head) + parts + note).joinToString("\n\n").replace(NBSP, ' ')
}

/** "0 to 1 night" */
fun nightsLabel(low: Int, high: Int) = when {
    high == 0 -> "None"
    low == high -> nights(low)
    else -> "$low to ${nights(high)}"
}

fun hoursLabel(hours: Float) = Duration.ofMinutes((hours * 60).toLong()).short()

/** The dates of a recent search, and what else is different from the one that's [set] now: "Fri 8 Jan – Sun 31 Jan · 0 to 2 nights" */
fun Form.describe(set: Form): String = listOf(
    "${startDate.short()} – ${endDate.short()}",
    if (weekendOnly == set.weekendOnly) null else if (weekendOnly) "weekends" else "any day",
    if (minNights == set.minNights && maxNights == set.maxNights) null else if (maxNights == 0) "no night" else nightsLabel(minNights, maxNights),
    if (adults == set.adults) null else people(adults),
    if (maxRideHours == set.maxRideHours) null else "rides up to ${hoursLabel(maxRideHours)}",
    if (trains == set.trains) null else if (trains) "trains" else "no trains",
    if (avoidNight == set.avoidNight) null else if (avoidNight) "not at night" else "also at night",
    if (cabinBag == set.cabinBag) null else if (cabinBag) "cabin bag" else "no cabin bag",
).inOneLine()

/** "0 to 1 night on the way, 2 adults" */
fun Settings.optionsTitle(): String = (if (form.maxNights == 0) "No night" else nightsLabel(form.minNights, form.maxNights)) + " on the way, ${people(form.adults)}"

/** The other options: "Rides up to 7 h 30 min · 1 h at the airport · trains · Wizz club" */
fun Settings.optionsText(hasTrains: Boolean): String = listOf(
    "Rides up to ${hoursLabel(form.maxRideHours)}",
    "${Duration.ofMinutes(airportMinutes.toLong()).short()} at the airport",
    if (!hasTrains) null else if (form.trains) "trains" else "no trains",
    if (form.avoidNight) "not at night" else null,
    if (form.cabinBag) "cabin bag" else null,
    if (wizzClub && !form.cabinBag) "Wizz club" else null,
).inOneLine()

/** Lines break only between the parts. */
private fun List<String?>.inOneLine() = filterNotNull().joinToString("$NBSP· ") { it.replace(' ', NBSP) }

/** The same with breaks inside the parts, too, for when one is wider than the line. Only a number stays with what it counts: "7 h 30 min" */
fun String.breakable(): String =
    replace(Regex("(?<![0-9])$NBSP(?!·)"), " ").replace(Regex("(?<=[0-9]${NBSP}h) (?=[0-9])"), "$NBSP")

/** What a message about a search is about: "Zagreb → Bucharest, 2 adults" */
fun Form.about(): String = "$route, ${people(adults)}"

private fun people(adults: Int): String = if (adults == 1) "1 adult" else "$adults adults"

fun Trip.people(): String = people(adults)

/** Says that a trip has begun or is over, or null as long as you can book it. */
fun Trip.leftText(now: Instant): String? = when {
    arrive.toInstant() <= now -> "This trip is over"
    depart.toInstant() <= now -> "On the way now"
    else -> null
}

/** "11 h 56 min door to door", or "travelling" if a visit is left out */
fun Trip.timeText(): String = travelTime.short() + if (travelTime < elapsed) " travelling" else " door to door"
