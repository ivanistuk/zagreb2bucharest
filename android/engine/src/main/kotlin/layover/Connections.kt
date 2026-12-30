package layover

import java.time.ZonedDateTime

/*
 * Flights with a change, booked one by one. Kiwi sells the same flights as one booking, but with a fee of
 * about EUR 20 per person (seen in December 2026). That price can include cover for a missed flight.
 */

/** One leg out of direct flights that follow each other. */
internal fun booked(tickets: List<Leg>): Leg = Leg(
    Mode.FLIGHT, tickets.first().from, tickets.last().to, tickets.first().depart, tickets.last().arrive, tickets.sumOf { it.fare },
    tickets.map { it.carrier }.distinct().joinToString(" + "), tickets.map { it.number }.filter { it.isNotEmpty() }.joinToString(" + "),
    tickets.size - 1, tickets.flatMap { it.segments }, cabinBag = tickets.all { it.cabinBag }, tickets = tickets,
)

private fun canChange(from: String, to: String, arrive: ZonedDateTime, depart: ZonedDateTime, q: Query) = arrive.plusMinutes(q.changeMinutes(from, to)) <= depart

/** Whether there's enough time between flights that are booked one by one. */
internal fun Leg.leavesTime(q: Query): Boolean = tickets.zipWithNext().all { (a, b) -> canChange(a.to, b.from, a.arrive, b.depart, q) }

/** Every pair of a flight from [first] and one from [then] that leaves the same airport later on, with [nights] in between. */
internal fun pairs(first: List<Leg>, then: List<Leg>, nights: IntRange, q: Query): List<Pair<Leg, Leg>> {
    val onward = then.groupBy { it.from }
    return first.flatMap { a ->
        onward[a.to].orEmpty().filter { b -> canChange(a.to, b.from, a.arrive, b.depart, q) && nightsBetween(a.arrive, b.depart) in nights }.map { a to it }
    }
}

private fun Segment.key() = Triple(from, to, depart.toInstant())

/** These airlines only sell single flights, so Kiwi books each one by itself. */
private val SINGLE_FLIGHTS = listOf("Ryanair", "Wizz Air", "easyJet")

/** Whether the airline sells no tickets with a change. */
val Segment.soldAlone: Boolean get() = SINGLE_FLIGHTS.any(carrier::startsWith)

val Segment.isRyanair: Boolean get() = carrier.startsWith("Ryanair")

/** Whether the flights of a leg from Kiwi could be booked one by one: there's time to change, and no airline sells them together. */
internal fun splits(offer: Leg, q: Query): Boolean = offer.segments.size > 1 && offer.tickets.isEmpty() && offer.segments.all { it.soldAlone } &&
    offer.segments.zipWithNext().all { (a, b) -> canChange(a.to, b.from, a.arrive, b.depart, q) }

/** The same flights as [offer], booked one by one if [singles] has them all, there's time to change and that's cheaper. */
internal fun separately(offer: Leg, singles: List<Leg>, q: Query): Leg {
    if (offer.segments.size < 2 || offer.segments.zipWithNext().any { (a, b) -> !canChange(a.to, b.from, a.arrive, b.depart, q) }) return offer
    val known = singles.filter { it.segments.size == 1 }.groupBy { it.segments.single().key() }
    // Kiwi knows the flight numbers, Ryanair's fare finder doesn't.
    val tickets = offer.segments.map { s -> known[s.key()]?.minBy { it.fare }?.copy(number = s.number, segments = listOf(s)) ?: return offer }
    return booked(tickets).with(Offer(offer.fare, offer.url))
}

/** Knows Kiwi's price as well. If that's no higher, it's the better way to book. */
internal fun Leg.with(offer: Offer): Leg =
    if (offer.fare > ownFare) copy(together = offer) else copy(fare = offer.fare, url = offer.url, tickets = emptyList())

/** The flights of a leg, to tell whether two are the same. */
internal val Leg.flights: List<Any> get() = segments.map { it.key() }.ifEmpty { listOf(Triple(from, to, depart.toInstant())) }
