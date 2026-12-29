package layover

import java.time.ZonedDateTime

/*
 * EU citizens need a passport and a travel permit (ETA) to enter the UK, also just to change planes there. The permit
 * is valid for two years. Only at Heathrow and Manchester can you stay on this side of passport control, with both flights in
 * one booking. All as on gov.uk in December 2026.
 */

/** What the permit costs per person: GBP 20, converted at the rate of 28 December 2026. */
const val UK_PERMIT = 24.0

private val AIRSIDE = setOf("LHR", "MAN")

internal val ZonedDateTime.inUk: Boolean get() = zone.id == "Europe/London"

/** When this first goes through passport control in the UK, or null if it doesn't. */
internal val Leg.ukEntry: ZonedDateTime?
    get() = segments.zipWithNext().find { (a, b) -> a.arrive.inUk && !(tickets.isEmpty() && a.to == b.from && a.to in AIRSIDE && !a.soldAlone && !b.soldAlone) }?.first?.arrive
        ?: arrive.takeIf { it.inUk }
