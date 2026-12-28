@file:UseSerializers(InstantText::class)

package layover.app

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import kotlinx.serialization.Serializable
import kotlinx.serialization.UseSerializers
import layover.InstantText
import layover.Leg
import layover.Mode
import layover.Recheck
import layover.Trip

/**
 * A trip to come back to. [first] is how it was when it was saved, and [trip] is the same at the prices of when it was last
 * [checked]. [missing] is a ride or flight that wasn't for sale any more then. [route] is "Zagreb → Bucharest".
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
) {
    val key: String get() = first.savedKey(cabinBag)

    /** Once it has left, the rest of it may be sold out, but that doesn't matter any more. */
    fun hasLeft(now: Instant): Boolean = trip.depart.toInstant() <= now

    /** Whether it can go from the list. */
    fun isOver(now: Instant): Boolean = trip.arrive.toInstant() + KEEP < now

    fun with(again: Recheck, now: Instant) = copy(trip = again.trip, checked = again.checked ?: now, missing = again.missing)

    /** "Was €111 when you saved it", "The bus at 07:30 isn't for sale any more", or null when nothing has changed. */
    fun news(club: Boolean): String? = missing?.missingText() ?: first.priceText(club).takeIf { it != trip.priceText(club) }?.let { "Was $it when you saved it" }
}

/** How long a trip stays in the list after it's over. */
private val KEEP = Duration.ofDays(1)

/** Tells saved trips apart. The way to an airport doesn't matter, because it depends on how early you want to be there. */
fun Trip.savedKey(cabinBag: Boolean): String = "$adults $cabinBag " + legs.filter { it.mode != Mode.TRANSFER }.joinToString(" ") { "${it.mode} ${it.from} ${it.to} ${it.depart.toInstant()}" } +
    if (squeezes.any { it.change }) " tickets" else ""

/** "The bus at 07:30 isn't for sale any more" */
fun Leg.missingText(): String {
    val several = segments.size > 1 && mode == Mode.FLIGHT
    val name = when (mode) {
        Mode.BUS -> "bus"
        Mode.TRAIN -> "train"
        else -> if (several) "flights" else "flight"
    }
    return "The $name at ${depart.time()} ${if (several) "aren't" else "isn't"} for sale any more"
}

/** "€12 more than when you saved it on 28 Dec", or null when the price is the same. [now] is the same trip at a newer price. */
fun SavedTrip.difference(now: Trip, club: Boolean, zone: ZoneId = ZoneId.systemDefault()): String? {
    val more = euroCount(now.price(club)) - euroCount(first.price(club))
    if (more == 0) return null
    return "${euros(abs(more).toDouble())} ${if (more > 0) "more" else "less"} than when you saved it on ${savedAt.atZone(zone).toLocalDate().dayAndMonth()}"
}
