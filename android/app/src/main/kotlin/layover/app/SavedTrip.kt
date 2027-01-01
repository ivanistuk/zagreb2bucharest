@file:UseSerializers(InstantText::class)

package layover.app

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import layover.Airports
import layover.City
import layover.InstantText
import layover.Leg
import layover.Mode
import layover.Recheck
import layover.Trip
import layover.distanceKm
import layover.missed
import layover.numbered
import layover.scarcest
import layover.week

/**
 * A trip to come back to. [first] is how it was when it was saved, and [trip] is the same at the prices and times of when it was last
 * [checked]. [missing] is a ride or flight that wasn't for sale any more then, or an expected train that didn't make it into the timetable. [route] is "Zagreb → Bucharest".
 * If it's [watched], a message says when its price changes. [known] is the trip at the price that you last saw, if it's been checked since.
 */
@Serializable
data class SavedTrip(
    val route: String,
    val first: Trip,
    /** Whether the search was for flights with a cabin bag. */
    val cabinBag: Boolean,
    val savedAt: Instant,
    val checked: Instant? = null,
    val trip: Trip = first,
    val missing: Leg? = null,
    val watched: Boolean = false,
    val known: Trip? = null,
    /** What it cost at the checks, of which only some are kept for each day. Empty until the first one, and for trips saved before 1.26. */
    val prices: List<Price> = emptyList(),
    /** The search that found it. For trips saved before 1.34, it's only known once you've looked for others around them. */
    val search: Form? = null,
) {
    val key: String get() = first.savedKey(cabinBag)

    /** Whether it has this [key], at the times when it was saved or, if something was moved, at those of today. */
    fun isAt(key: String): Boolean = key == this.key || key == trip.savedKey(cabinBag)

    /** Once it has left, the rest of it may be sold out, but that doesn't matter any more. */
    fun hasLeft(now: Instant): Boolean = trip.depart.toInstant() <= now

    /** Whether to ask for prices from before [since] again. */
    fun isDue(now: Instant, since: Instant): Boolean = !hasLeft(now) && (checked == null || checked < since)

    /** Whether it can go from the list. */
    fun isOver(now: Instant): Boolean = trip.arrive.toInstant() + KEEP < now

    fun with(again: Recheck, now: Instant, zone: ZoneId = ZoneId.systemDefault()) = copy(
        first = first.numbered(again.trip), trip = again.trip, checked = again.checked ?: now, missing = again.missing,
        prices = if (again.missing != null) prices else history().adding(again.trip.at(again.checked ?: now), zone),
    )

    /**
     * A search for what else there is around the day of this trip: the one that found it, or else a recent one on the same route.
     * If that isn't about this day, it's for its weekend or week alone. If there's none, it has the options that are set now,
     * and the [ends] are still missing.
     */
    fun searchAround(settings: Settings, today: LocalDate = LocalDate.now()): Form {
        val day = trip.depart.toLocalDate()
        fun Form.covers() = day in startDate..endDate && (!weekendOnly || day.dayOfWeek >= DayOfWeek.FRIDAY)
        val same = listOfNotNull(search) + settings.recent.filter { it.route == route }
        val form = (same.find { it.covers() } ?: same.firstOrNull() ?: settings.form.run {
            copy(from = null, to = null, minNights = minOf(minNights, trip.nights), maxNights = maxOf(maxNights, trip.nights))
        }).copy(adults = trip.adults, cabinBag = cabinBag)
        if (form.covers()) return form.fromToday(today)
        val weekend = form.weekendOnly && day.dayOfWeek >= DayOfWeek.FRIDAY
        val end = maxOf(day.week.plusDays(6), trip.arrive.toLocalDate())
        return form.copy(start = day.week.plusDays(if (weekend) 4 else 0).toString(), end = end.toString(), weekendOnly = weekend).fromToday(today)
    }

    /** The two cities of the [route], or null if [find] doesn't know them. Of several with the same name, it's the one nearest to the airport at that end. */
    suspend fun ends(find: suspend (String) -> List<City>): Pair<Place, Place>? {
        val flights = trip.legs.filter { it.mode == Mode.FLIGHT }
        suspend fun end(name: String, airport: String?): Place? {
            val near = airport?.let(Airports::get)
            return find(name).filter { it.name == name }.minByOrNull { if (near == null) 0.0 else distanceKm(it.lat, it.lon, near.lat, near.lon) }?.let(Place::of)
        }
        val from = end(route.substringBefore(" → "), flights.firstOrNull()?.from) ?: return null
        val to = end(route.substringAfter(" → "), flights.lastOrNull()?.to) ?: return null
        return from to to
    }

    /** How the price has moved since it was saved, the oldest first. */
    fun history(): List<Price> = prices.ifEmpty { listOfNotNull(first.at(savedAt), checked?.takeIf { it > savedAt && missing == null }?.let(trip::at)) }

    /** "The bus at 07:30 isn't for sale any more", or "The flight at 11:05 now leaves at 11:20" and "Was €111 when you saved it". Empty when nothing has changed. */
    fun news(club: Boolean): List<News> = missing?.let { listOf(News(it.missingText())) } ?: listOfNotNull(
        trip.movesSince(first).joinToString(". ").takeIf { it.isNotEmpty() }?.let { News(it) },
        first.priceText(club).takeIf { it != trip.priceText(club) }?.let { News("Was $it when you saved it", good = trip.price(club) < first.price(club)) },
    )

    /** What to tell about it when it was as [before] at the last check, the most important first: "€79 now, was €90". Empty if there's nothing new. */
    fun newsSince(before: SavedTrip, club: Boolean): List<String> {
        val seen = known ?: before.trip
        if (missing != null) return listOf(if (missing.mode == Mode.TRAIN) "Not in the timetable" else "Not for sale any more").filter { before.missing == null }
        val price = when {
            before.missing != null -> "${if (before.missing.mode == Mode.TRAIN) "In the timetable" else "For sale"} again, at ${trip.priceText(club)}"
            abs(euroCount(trip.price(club)) - euroCount(seen.price(club))) >= WORTH_TELLING -> "${trip.priceText(club)} now, was ${seen.priceText(club)}"
            else -> null
        }
        val few = trip.scarcest?.takeIf { leg -> seen.scarcest.let { it == null || leg.seats!!.left < it.seats!!.left } }
        return trip.movesSince(seen) + trip.confirmedSince(seen) + listOfNotNull(price, few?.seats?.text(), few?.afterSeats(trip.adults))
    }
}

/** What has changed on a trip, which can be [good] or not. */
data class News(val text: String, val good: Boolean = false)

/** What a message about seats goes on with: "The flight at 11:05 then costs about €6 more each", or which one it's about if that isn't known. */
private fun Leg.afterSeats(adults: Int): String {
    val more = seats!!.moreText(adults) ?: return "That's for ${name()}"
    val costs = "${name()}${if (seats!!.left < adults) "" else " then"} cost${if (several) "" else "s"} $more"
    return if (seats!!.left < adults) "So $costs" else "T${costs.drop(1)}"
}

/** What a trip cost at that [time], in [full] and with the Wizz [club]. */
@Serializable
data class Price(val time: Instant, val full: Double, val club: Double) {
    fun of(club: Boolean): Double = if (club) this.club else full
}

private fun Trip.at(time: Instant) = Price(time, price(false), price(true))

/**
 * With the price of [now]. Of each day, the last one stays and the lowest and highest before it, and of a price that stays the same only
 * when that began and ended. The first one is from when the trip was saved.
 */
private fun List<Price>.adding(now: Price, zone: ZoneId): List<Price> {
    fun Price.day() = time.atZone(zone).toLocalDate()
    fun Price.sameAs(other: Price) = full == other.full && club == other.club
    val all = this + now
    val today = all.filter { it.day() == now.day() }
    val ends = listOf(Price::full, Price::club).flatMap { price -> listOf(today.minOf(price), today.maxOf(price)).map { end -> today.last { price(it) == end } } }
    val kept = all.filterIndexed { i, price -> i == 0 || i == all.lastIndex || price !in today || price in ends }
    return kept.filterIndexed { i, price -> i == 0 || i == kept.lastIndex || !(price.sameAs(kept[i - 1]) && price.sameAs(kept[i + 1])) }
}

/** Whether there's anything to see in the line of these prices. */
fun List<Price>.move(club: Boolean): Boolean = distinctBy { euroCount(it.of(club)) }.size > 1

/** "Lowest €96 on 3 Jan, highest €120 on 12 Jan", without the days if it's all one day. The latest day counts if a price was there more than once. */
fun List<Price>.extremes(club: Boolean, zone: ZoneId = ZoneId.systemDefault()): String {
    fun Price.day() = time.atZone(zone).toLocalDate()
    val oneDay = first().day() == last().day()
    fun text(price: Double) = euros(price) + if (oneDay) "" else " on ${last { euroCount(it.of(club)) == euroCount(price) }.day().dayAndMonth()}"
    return "Lowest ${text(minOf { it.of(club) })}, highest ${text(maxOf { it.of(club) })}"
}

/** A smaller change in euros isn't worth a message. */
const val WORTH_TELLING = 5

/** How long a trip stays in the list after it's over. */
private val KEEP = Duration.ofDays(1)

/** Tells saved trips apart. The way to an airport doesn't matter, because it depends on how early you want to be there. */
fun Trip.savedKey(cabinBag: Boolean): String = "$adults $cabinBag " + legs.filter { it.mode != Mode.TRANSFER }.joinToString(" ") { "${it.mode} ${it.from} ${it.to} ${it.depart.toInstant()}" } +
    if (squeezes.any { it.change }) " tickets" else ""

/** When a bus, train or plane leaves and arrives. */
private class Times(val mode: Mode, val depart: ZonedDateTime, val arrive: ZonedDateTime)

private fun Trip.times(): List<Times> = legs.filter { it.mode != Mode.TRANSFER }.flatMap { leg ->
    if (leg.mode == Mode.FLIGHT && leg.segments.isNotEmpty()) leg.segments.map { Times(leg.mode, it.depart, it.arrive) } else listOf(Times(leg.look, leg.depart, leg.arrive))
}

internal fun Mode.word() = when (this) {
    Mode.BUS -> "bus"
    Mode.TRAIN -> "train"
    Mode.FERRY -> "ferry"
    Mode.TRANSFER -> "taxi"
    else -> "flight"
}

/**
 * What was moved since the trip was as [before], and what you'd miss because of that: "The flight at 11:05 now leaves at 11:20",
 * "That leaves only 40 min to catch the flight at 13:00, so you'd probably miss it".
 */
fun Trip.movesSince(before: Trip): List<String> {
    fun ZonedDateTime.since(other: ZonedDateTime) = if (toLocalDate() == other.toLocalDate()) time() else dayAndTime()
    val moves = before.times().zip(times()).mapNotNull { (was, now) ->
        val name = "The ${was.mode.word()} at ${was.depart.time()} now"
        when {
            was.depart.toInstant() != now.depart.toInstant() -> "$name leaves at ${now.depart.since(was.depart)}"
            Duration.between(was.arrive, now.arrive).abs() >= WORTH_KNOWING -> "$name ${if (was.mode == Mode.FLIGHT) "lands" else "arrives"} at ${now.arrive.since(was.arrive)}"
            else -> null
        }
    }
    return moves + missed(before).map { (next, time, _, way) ->
        val name = "the ${next.mode.word()} at ${next.depart.time()}" + if (way > Duration.ZERO) " from another airport" else ""
        if (time > Duration.ZERO) "That leaves only ${time.short()} to catch $name, so you'd probably miss it" else "You'd miss $name, as it leaves before you can be there"
    }
}

/** The trains that were only expected [before] and are in the timetable now, at about the same time: "The train at 11:52 is in the timetable now". */
private fun Trip.confirmedSince(before: Trip): List<String> = legs.zip(before.legs)
    .filter { (now, was) -> was.expected && !now.expected && now.depart.toInstant() == was.depart.toInstant() }.map { (now, _) -> "T${now.name().drop(1)} is in the timetable now" }

/** Timetables often change by a few minutes. That matters when something leaves, but not when it only arrives a bit later. */
private val WORTH_KNOWING = Duration.ofMinutes(10)

private val Leg.several: Boolean get() = segments.size > 1 && mode == Mode.FLIGHT

/** "the bus at 07:30" */
private fun Leg.name(): String = "the ${look.word()}${if (several) "s" else ""} at ${depart.time()}"

/** "The bus at 07:30 isn't for sale any more" */
fun Leg.missingText(): String = "T${name().drop(1)} ${if (several) "aren't" else "isn't"} ${if (mode == Mode.TRAIN) "in the timetable" else "for sale any more"}"

/** What a message is about: "Zagreb → Bucharest, Sat 23 Jan", and "the bus at 07:30" if that's missing. */
fun SavedTrip.about(): String = listOfNotNull(route, trip.depart.day(), missing?.name()).joinToString()

/** "€12 more than when you saved it on 28 Dec", or null when the price is the same. [now] is the same trip at a newer price. */
fun SavedTrip.difference(now: Trip, club: Boolean, zone: ZoneId = ZoneId.systemDefault()): News? {
    val more = euroCount(now.price(club)) - euroCount(first.price(club))
    if (more == 0) return null
    return News("${euros(abs(more).toDouble())} ${if (more > 0) "more" else "less"} than when you saved it on ${savedAt.atZone(zone).toLocalDate().dayAndMonth()}", good = more < 0)
}
