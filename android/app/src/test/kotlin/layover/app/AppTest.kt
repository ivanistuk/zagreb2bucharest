package layover.app

import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.sp
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import layover.City
import layover.Leg
import layover.Mode
import layover.Offer
import layover.OfflineException
import layover.Recheck
import layover.Result
import layover.Seats
import layover.Segment
import layover.SourceException
import layover.Squeeze
import layover.Stay
import layover.Step
import layover.TAXI
import layover.Tariff
import layover.Trip
import layover.week

private fun at(day: Int, hour: Int, minute: Int = 0): ZonedDateTime = ZonedDateTime.of(2027, 2, day, hour, minute, 0, 0, ZoneId.of("Europe/Zagreb"))
private fun hop(carrier: String, from: String, to: String, start: ZonedDateTime, end: ZonedDateTime) = Segment(carrier, "", from, to, from, to, start, end)
private fun flight(vararg hops: Segment) = Leg(
    Mode.FLIGHT, hops.first().from, hops.last().to, hops.first().depart, hops.last().arrive, 60.0,
    hops.map { it.carrier }.distinct().joinToString(" + "), changes = hops.size - 1, segments = hops.toList(),
)
private val VIA_BERGAMO = flight(hop("Ryanair", "ZAG", "BGY", at(1, 18, 40), at(1, 19, 55)), hop("Wizz Air Malta", "BGY", "OTP", at(1, 21, 45), at(2, 0)))
/** At Wizz Air itself it's 60 euros. */
private val TO_BANEASA = flight(hop("Wizz Air", "BUD", "BBU", at(2, 18), at(2, 20))).copy(fare = 65.4)

/** With ordinary spaces, to compare. */
private fun String.plain() = replace(NBSP, ' ')

class SkyTest {
    private fun sun(month: Int, day: Int, hour: Int, minute: Int = 0) = sunAt(ZonedDateTime.of(2027, month, day, hour, minute, 0, 0, ZoneId.of("Europe/Zagreb")).toInstant(), 45.8, 16.0)

    @Test
    fun `the sun rises and sets in Zagreb when the calendar says so`() {
        // 07:33 and 16:35 on 16 January, 05:07 and 20:50 on 21 June, when its middle is 0.8 degrees below the horizon.
        for ((sun, rising) in listOf(sun(1, 16, 7, 33) to true, sun(1, 16, 16, 35) to false, sun(6, 21, 5, 7) to true, sun(6, 21, 20, 50) to false)) {
            assertEquals(-0.8, sun.height, 0.7)
            assertEquals(rising, sun.rising)
        }
        assertEquals(23.3, sun(1, 16, 12, 5).height, 0.5)
    }

    @Test
    fun `every hour has its mood`() {
        assertEquals(listOf(Mood.NIGHT, Mood.MORNING, Mood.DAY, Mood.EVENING, Mood.NIGHT), listOf(6, 8, 12, 17, 19).map { sun(1, 16, it).mood() })
        assertEquals(listOf(Mood.MORNING, Mood.DAY, Mood.EVENING), listOf(6, 17, 21).map { sun(6, 21, it).mood() })
    }

    @Test
    fun `the sky changes little by little`() {
        fun Sun.parts() = sky().let { listOf(it.red, it.green, it.blue) }
        for (minute in 0 until 24 * 60 step 5) {
            val (now, next) = sun(1, 16, minute / 60, minute % 60).parts() to sun(1, 16, (minute + 5) / 60 % 24, (minute + 5) % 60).parts()
            assertTrue(now.zip(next).all { (a, b) -> abs(a - b) < .15f }, "at ${minute / 60}:${minute % 60}")
        }
    }

    @Test
    fun `the sun is where the trip is`() {
        // It sets about 40 minutes earlier in Bucharest than in Zagreb.
        val trip = Trip(listOf(flight(hop("Ryanair", "ZAG", "OTP", at(1, 15), at(1, 17)))), 1)
        assertTrue(trip.sunAt(at(1, 17)).height < sunAt(at(1, 17).toInstant(), 45.8, 16.0).height - 5)
        assertEquals(sunAt(at(1, 14).toInstant(), 45.7, 16.1).height, trip.sunAt(at(1, 14)).height, 0.2)
    }

    @Test
    fun `a trip has a scene for every ride, night and flight`() {
        fun move(from: String, to: String, start: ZonedDateTime, end: ZonedDateTime) = Leg(Mode.TRANSFER, from, to, start, end, 5.0)
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 17), at(1, 21), 30.0, "FlixBus")
        val trip = Trip(listOf(bus, move("Budapest", "BUD", at(2, 16), at(2, 17)), TO_BANEASA, move("BBU", "Bucharest", at(2, 21), at(2, 22))), 1, listOf(Stay("Budapest", 1, Duration.ofHours(19))))
        assertEquals(listOf(Chapter(first = 0, last = 0), Chapter(before = 1), Chapter(first = 1, last = 3)), trip.chapters())
        // Without a night, the way to the airport still belongs to the flight.
        val soon = Trip(listOf(move("Zagreb", "ZAG", at(1, 8), at(1, 9)), flight(hop("Ryanair", "ZAG", "BUD", at(1, 10), at(1, 11))), move("BUD", "Budapest", at(1, 12), at(1, 13)), bus.copy(depart = at(1, 14))), 1)
        assertEquals(listOf(Chapter(first = 0, last = 2), Chapter(first = 3, last = 3)), soon.chapters())
        assertEquals(trip.legs.indices.toList(), trip.chapters().filter { it.before == null }.flatMap { (it.first..it.last) })
        // From a stop at the airport, you go into the city for the night and back.
        val there = Trip(listOf(bus, move("BUD", "Budapest", at(1, 21), at(1, 22))) + trip.legs.drop(1), 1, trip.stays)
        assertEquals(listOf(Chapter(first = 0, last = 1), Chapter(before = 2), Chapter(first = 2, last = 4)), there.chapters())
        assertEquals(listOf(null, "18 h in Budapest", "1 h until the flight"), (1..3).map { there.pauseBefore(it)?.plain() })
        assertEquals(listOf(true, false), there.parts().filter { it.mode == null }.map { it.night })
        val after = Trip(listOf(flight(hop("Ryanair", "ZAG", "BUD", at(1, 10), at(1, 11))), move("BUD", "Budapest", at(1, 12), at(1, 13)), move("Budapest", "BUD", at(2, 9), at(2, 10)), bus.copy(depart = at(2, 10, 15), arrive = at(2, 14))), 1, trip.stays)
        assertEquals(listOf(Chapter(first = 0, last = 1), Chapter(before = 2), Chapter(first = 2, last = 3)), after.chapters())
        assertEquals(listOf("20 h in Budapest", "15 min until the bus"), (2..3).map { after.pauseBefore(it)?.plain() })
    }

    @Test
    fun `every flight of a leg with a change has its own scene`() {
        fun move(from: String, to: String, start: ZonedDateTime, end: ZonedDateTime) = Leg(Mode.TRANSFER, from, to, start, end, 5.0)
        val trip = Trip(listOf(move("Zagreb", "ZAG", at(1, 17), at(1, 18)), VIA_BERGAMO, move("OTP", "Bucharest", at(2, 1), at(2, 2))), 1)
        // The way to the airport comes with the first one, and the way from it with the last one.
        assertEquals(listOf(Chapter(first = 0, last = 1), Chapter(first = 1, last = 2, flight = 1)), trip.chapters())
        assertEquals(listOf("Ryanair", "Wizz Air Malta"), VIA_BERGAMO.segments.map { it.title(Mode.FLIGHT) })
        // A bus or train goes on in the same one.
        val train = Leg(Mode.TRAIN, "Zagreb", "Budapest", at(1, 8), at(1, 15), 30.0, segments = listOf(hop("HŽ", "Zagreb", "Gyékényes", at(1, 8), at(1, 10)), hop("MÁV", "Gyékényes", "Budapest", at(1, 11), at(1, 15))))
        assertEquals(listOf(Chapter(first = 0, last = 0)), Trip(listOf(train), 1).chapters())
    }

    @Test
    fun `a ride has the sky of the morning or evening it leaves in, or else the one half-way`() {
        val trip = Trip(listOf(flight(hop("Ryanair", "ZAG", "OTP", at(1, 10), at(1, 12)))), 1)
        fun mood(from: ZonedDateTime, to: ZonedDateTime) = trip.mood(from, to)
        assertEquals(Mood.MORNING, mood(at(1, 8), at(1, 13)))
        assertEquals(Mood.EVENING, mood(at(1, 17), at(1, 21)))
        assertEquals(Mood.DAY, mood(at(1, 11), at(1, 13)))
        assertEquals(Mood.EVENING, mood(at(1, 14), at(1, 18, 30)), "leaves by day and arrives at night")
        assertEquals(Mood.NIGHT, mood(at(1, 22), at(2, 6)))
        assertEquals(Mood.MORNING, mood(at(1, 5), at(1, 9)), "leaves at night and arrives by day")
    }

    @Test
    fun `a trip into another day names both days`() {
        fun days(start: ZonedDateTime, end: ZonedDateTime) = Trip(listOf(flight(hop("Ryanair", "ZAG", "OTP", start, end))), 1).days().plain()
        assertEquals("Mon 1 Feb", days(at(1, 8), at(1, 11)))
        assertEquals("Mon 1 – Tue 2 Feb", days(at(1, 22), at(2, 1)))
        assertEquals("Sun 28 Feb – Mon 1 Mar", days(at(28, 22), at(28, 22).plusHours(3)))
    }
}

class FormatTest {
    @Test
    fun `numbers stay on one line with their units, and times with their days`() {
        assertEquals(listOf("45_min", "6_h", "7_h_30_min"), listOf(45L, 360L, 450L).map { Duration.ofMinutes(it).short().replace(NBSP, '_') })
        assertEquals("Tue_2_Feb,_04:45", at(2, 4, 45).dayAndTime().replace(NBSP, '_'))
    }

    @Test
    fun `a change names the airport and warns about separate tickets`() {
        assertEquals("via${NBSP}Milan Bergamo", Trip(listOf(VIA_BERGAMO), 1).route())
        assertTrue("are separate tickets" in VIA_BERGAMO.warnings().single() && "Kiwi only helps if" in VIA_BERGAMO.warnings().single())
        assertEquals("direct", Trip(listOf(TO_BANEASA), 1).route())
    }

    @Test
    fun `every change says whether it's one ticket`() {
        fun warning(a: String, b: String) = flight(hop(a, "ZAG", "MUC", at(1, 8), at(1, 9)), hop(b, "MUC", "OTP", at(1, 15), at(1, 18))).warnings().singleOrNull()
        assertTrue("are separate" in warning("Ryanair", "Ryanair")!!)
        assertTrue("may be separate" in warning("Air Dolomiti", "Lufthansa")!!)
        assertNull(warning("Lufthansa", "Lufthansa"))
    }

    @Test
    fun `flights booked one by one show both prices`() {
        fun ticket(from: String, to: String, start: ZonedDateTime, end: ZonedDateTime, fare: Double, carrier: String = "Ryanair") = flight(hop(carrier, from, to, start, end)).copy(fare = fare)
        val tickets = listOf(ticket("ZAG", "BGY", at(1, 11), at(1, 12), 44.88), ticket("BGY", "OTP", at(1, 16), at(1, 19), 47.98))
        val both = flight(*tickets.map { it.segments.single() }.toTypedArray()).copy(fare = 92.86, tickets = tickets, together = Offer(133.0, "kiwi"))
        val move = Leg(Mode.TRANSFER, "Zagreb", "ZAG", at(1, 8), at(1, 9), 14.4)
        val trip = Trip(listOf(move, both), 2)
        assertEquals("€107" to "2 flight tickets, or €147 with Kiwi", trip.priceText(true) to trip.bookingText(true))
        assertEquals(listOf("€44.88", "€47.98"), both.tickets.map { it.priceText(true, 2) })
        assertTrue(both.togetherText(true, 2)!!.startsWith("€40.14 more than the two tickets above."))
        // Kiwi includes its protection in some bookings, so it isn't always extra.
        assertTrue("Kiwi's page says whether it's included" in both.togetherText(true, 2)!!)
        assertTrue("you pay for a new one yourself" in both.warnings().single())
        assertEquals("2 flight tickets", Trip(listOf(move, both.copy(together = null)), 2).bookingText(true))
        // Only Wizz Air's own price has the club discount, not Kiwi's.
        val wizz = both.copy(tickets = listOf(tickets[0], ticket("BGY", "OTP", at(1, 16), at(1, 19), 85.0, "Wizz Air")), fare = 129.88)
        assertEquals("€117" to "2 flight tickets, or €147 with Kiwi", Trip(listOf(move, wizz), 2).let { it.priceText(true) to it.bookingText(true) })
        assertTrue(wizz.togetherText(true, 2)!!.startsWith("About €30 more"))
        val direct = Trip(listOf(move, VIA_BERGAMO), 2)
        assertEquals(listOf(null, null), listOf(direct.bookingText(true), VIA_BERGAMO.togetherText(true, 2)))
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 4), at(1, 7), 17.0)
        assertTrue(Trip(listOf(bus, both), 2).ticketsText()!!.startsWith("The bus and the two flights are"))
    }

    @Test
    fun `a night between two flights is named after the city`() {
        val trip = Trip(listOf(
            Leg(Mode.TRANSFER, "Zagreb", "ZAG", at(1, 16), at(1, 16, 30), 6.0), flight(hop("Ryanair", "ZAG", "BGY", at(1, 18, 40), at(1, 19, 55))),
            Leg(Mode.TRANSFER, "BGY", "Bergamo", at(1, 20, 25), at(1, 20, 50), 5.0), Leg(Mode.TRANSFER, "Bergamo", "BGY", at(2, 13), at(2, 13, 25), 5.0),
            flight(hop("Ryanair", "BGY", "OTP", at(2, 15, 25), at(2, 18, 40))), Leg(Mode.TRANSFER, "OTP", "Bucharest", at(2, 19, 10), at(2, 20), 8.0),
        ), 2, listOf(Stay("Bergamo", 1, Duration.ofHours(19))))
        assertEquals("Ryanair, then Ryanair, via Bergamo", "${trip.summary()}, ${trip.route()}".plain())
        assertEquals(listOf("2 h 10 min until the flight", "30 min to leave the airport", "16 h 10 min in Bergamo", "2 h until the flight", "30 min to leave the airport"),
            (1..5).map { trip.pauseBefore(it)?.plain() })
        assertEquals("1 night in Bergamo", trip.nightsText())
        assertTrue(trip.ticketsText()!!.startsWith("The two flights are separate tickets."))
    }

    @Test
    fun `a night on the way has a link to places to stay`() {
        fun nights(iata: String, city: String, country: String, arrive: ZonedDateTime, leave: ZonedDateTime, nights: Int, adults: Int = 2) = Trip(listOf(
            flight(hop("Ryanair", "ZAG", iata, arrive.minusHours(3), arrive.minusHours(1))),
            Leg(Mode.TRANSFER, iata, city, arrive.minusMinutes(30), arrive, 5.0), Leg(Mode.TRANSFER, city, iata, leave, leave.plusMinutes(30), 5.0),
            flight(hop("Wizz Air", iata, "OTP", leave.plusHours(2), leave.plusHours(4))),
        ), adults, listOf(Stay(city, nights, Duration.between(arrive, leave), country)))
        fun Trip.search() = lodging(2)?.url?.substringAfter("?ss=")?.substringBefore("&group_children")

        val trip = nights("FCO", "Rome", "IT", at(1, 21), at(2, 7), 1)
        assertEquals("https://www.booking.com/searchresults.html?ss=Rome%2C+Italy&checkin=2027-02-01&checkout=2027-02-02&group_adults=2&no_rooms=1&group_children=0", trip.lodging(2)?.url)
        assertEquals("Booking.com", trip.lodging(2)?.site)
        assertEquals(listOf(null, null, null), listOf(0, 1, 3).map(trip::lodging))
        // Whoever arrives after midnight still needs the bed from the day before.
        for (late in listOf(at(2, 1), at(2, 3, 20))) {
            assertEquals("Birmingham%2C+United+Kingdom&checkin=2027-02-01&checkout=2027-02-03&group_adults=1&no_rooms=1", nights("BHX", "Birmingham", "GB", late, at(3, 7), 2, 1).search())
        }
        // Trips that were saved earlier don't say which country it's in.
        assertEquals("Milan", nights("MXP", "Milan", "", at(1, 21), at(2, 7), 1).search()?.substringBefore("&"))
        assertNull(nights("FCO", "Rome", "IT", at(1, 10), at(1, 15), 0).search())

        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 7), at(1, 12), 17.0)
        val move = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15, 15), at(2, 16), 5.0)
        val byBus = Trip(listOf(bus, move, TO_BANEASA), 2, listOf(Stay("Budapest", 1, Duration.ofHours(27), "HU")))
        assertTrue("?ss=Budapest%2C+Hungary&checkin=2027-02-01&checkout=2027-02-02&" in byBus.lodging(1)!!.url)
        val onward = Trip(listOf(flight(hop("Ryanair", "ZAG", "BUD", at(1, 18), at(1, 19))), Leg(Mode.TRANSFER, "BUD", "Budapest", at(1, 19, 30), at(1, 20), 5.0), bus.copy(from = "Budapest", to = "Bucharest", depart = at(3, 7), arrive = at(3, 20))),
            2, listOf(Stay("Budapest", 2, Duration.ofHours(35), "HU")))
        assertTrue("?ss=Budapest%2C+Hungary&checkin=2027-02-01&checkout=2027-02-03&" in onward.lodging(2)!!.url)
    }

    @Test
    fun `the route line joins all the time between rides and marks the night`() {
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 7), at(1, 12), 17.0)
        val move = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15, 15), at(2, 16), 5.0)
        val fly = flight(hop("Ryanair", "BUD", "BGY", at(2, 18), at(2, 19)), hop("Ryanair", "BGY", "OTP", at(2, 21), at(2, 23)))
        val leave = Leg(Mode.TRANSFER, "OTP", "Bucharest", at(2, 23, 30), at(3, 0), 1.0)
        fun parts(nights: Int) = Trip(listOf(bus, move, fly, leave), 1, listOf(Stay("Budapest", nights, Duration.ofHours(27)))).parts().map { Triple(it.mode, it.time.toHours(), it.night) }
        val line = listOf(Triple(Mode.BUS, 5L, false), Triple(null, 30L, true), Triple(Mode.FLIGHT, 1L, false), Triple(null, 2L, false), Triple(Mode.FLIGHT, 2L, false), Triple(null, 1L, false))
        assertEquals(line, parts(nights = 1))
        assertEquals(line.map { it.copy(third = false) }, parts(nights = 0))
        // A bus all the way has nothing in between.
        assertEquals(listOf(Mode.BUS), Trip(listOf(bus), 1).parts().map { it.mode })
    }

    @Test
    fun `a change of airport is a warning too`() {
        val leg = flight(hop("Wizz Air", "ZAG", "BGY", at(1, 8), at(1, 9)), hop("Wizz Air", "MXP", "OTP", at(1, 15), at(1, 18)))
        assertEquals("You land at BGY but leave from MXP, a different airport. The way there costs about €20 each, which the price of the trip includes.", leg.warnings().first())
        val trip = Trip(listOf(leg.copy(fare = 100.0)), 2)
        assertEquals("€140" to "Includes about €40 for the way to another airport", trip.let { it.priceText(false) to it.airportRideText() })
        assertTrue("\nIncludes about €40 for the way to another airport\n" in trip.shareText("Zagreb → Bucharest", false, null))
        assertNull(Trip(listOf(VIA_BERGAMO), 2).airportRideText())
    }

    @Test
    fun `transfers say which end is the airport`() {
        fun transfer(from: String, to: String, fare: Double) = Leg(Mode.TRANSFER, from, to, at(1, 8), at(1, 8, 31), fare).transferText().plain()
        assertEquals("Zagreb to ZAG airport, about 31 min, about €3", transfer("Zagreb", "ZAG", 3.0))
        assertEquals("OTP airport to Bucharest, about 31 min, about €4", transfer("OTP", "Bucharest", 4.0))
        assertEquals("Walk between the stop and the terminal at BUD airport, about 31 min", transfer("Budapest Airport", "BUD", 0.0))
    }

    @Test
    fun `a place without a station is reached from the nearest one`() {
        val flight = flight(hop("Ryanair", "OTP", "BVA", at(1, 6), at(1, 8)))
        val toParis = Leg(Mode.TRANSFER, "BVA", "Paris", at(1, 8, 30), at(1, 10, 25), 41.0)
        val train = Leg(Mode.TRAIN, "Paris Montparnasse", "Pontorson", at(1, 13), at(1, 17), 60.0)
        val toMont = Leg(Mode.TRANSFER, "Pontorson", "Le Mont Saint-Michel", at(1, 17), at(1, 17, 29), 5.6)
        assertEquals("Pontorson to Le Mont Saint-Michel, about 29 min, about €6. No train runs on this part, so look for a bus or taxi first", toMont.transferText().plain())
        val there = Trip(listOf(flight, toParis, train, toMont), 2, listOf(Stay("Paris", 0, Duration.ofMinutes(155))))
        // The way from the station has no picture of its own, and there's no wait for it.
        assertEquals(listOf(Chapter(first = 0, last = 1), Chapter(first = 2, last = 3)), there.chapters())
        assertNull(there.pauseBefore(3))
        assertEquals("via Paris", there.route().plain())
        assertEquals(listOf("Train from Paris Montparnasse"), there.rideTexts().map { it.second })
        val back = Trip(
            listOf(
                toMont.copy(from = "Le Mont Saint-Michel", to = "Pontorson"), train.copy(from = "Pontorson", to = "Paris Montparnasse", depart = at(1, 17, 44), arrive = at(1, 21)),
                toParis.copy(from = "Paris", to = "BVA", depart = at(2, 4), arrive = at(2, 5)), flight.copy(from = "BVA", to = "OTP", depart = at(2, 6), arrive = at(2, 10)),
            ), 2, listOf(Stay("Paris", 1, Duration.ofHours(7))),
        )
        assertEquals(listOf(Chapter(first = 0, last = 1), Chapter(before = 2), Chapter(first = 2, last = 3)), back.chapters())
        assertEquals("15 min until the train", back.pauseBefore(1)?.plain())
        assertEquals(listOf("Train to Paris Montparnasse"), back.rideTexts().map { it.second })
    }

    @Test
    fun `pauses say what the time is for`() {
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 7), at(1, 12), 17.0)
        val move = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15, 15), at(2, 16), 5.0)
        val home = Leg(Mode.TRANSFER, "BBU", "Bucharest", at(2, 20, 30), at(2, 21), 3.0)
        val stay = Trip(listOf(bus, move, TO_BANEASA, home), 1, listOf(Stay("Budapest", 1, Duration.ofHours(27))))
        assertEquals(listOf("27 h 15 min in Budapest", "2 h until the flight", "30 min to leave the airport"), (1..3).map { stay.pauseBefore(it)?.plain() })
        val soon = move.copy(depart = bus.arrive, arrive = bus.arrive.plusMinutes(45))
        assertNull(Trip(listOf(bus, soon, TO_BANEASA), 1, listOf(Stay("Budapest", 0, Duration.ofHours(6)))).pauseBefore(1))
    }

    @Test
    fun `a bus all the way is only direct without a change`() {
        val bus = Leg(Mode.BUS, "Zagreb", "Osijek", at(1, 7), at(1, 12), 17.0)
        assertEquals(listOf("direct", "1 change", "2 changes"), (0..2).map { Trip(listOf(bus.copy(changes = it)), 1).route() })
    }

    @Test
    fun `a trip with rides at both ends names both cities`() {
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 7), at(1, 12), 17.0)
        val move = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15, 15), at(2, 16), 5.0)
        val fly = flight(hop("Ryanair", "BUD", "BGY", at(2, 18), at(2, 19)), hop("Ryanair", "BGY", "LIS", at(2, 21), at(3, 0)))
        val leave = Leg(Mode.TRANSFER, "LIS", "Lisbon", at(3, 0, 30), at(3, 1), 20.0, TAXI)
        val onward = Leg(Mode.BUS, "Lisbon", "Coimbra", at(3, 9), at(3, 11, 30), 8.0)
        val trip = Trip(listOf(bus, move, fly, leave, onward), 1, listOf(Stay("Budapest", 1, Duration.ofHours(30)), Stay("Lisbon", 1, Duration.ofHours(9))))
        assertEquals("Bus, then Ryanair, then bus, via Budapest, Milan Bergamo and Lisbon", "${trip.summary()}, ${trip.route()}".plain())
        assertEquals("1 night in Budapest and 1 night in Lisbon", trip.nightsText())
        assertEquals(listOf("27 h 15 min in Budapest", "2 h until the flight", "30 min to leave the airport", "8 h in Lisbon"), (1..4).map { trip.pauseBefore(it)?.plain() })
        assertTrue(trip.ticketsText()!!.startsWith("The first bus, the flight and the last bus are separate tickets."))
        assertTrue(Trip(listOf(bus, fly), 1).ticketsText()!!.startsWith("The bus and the flight are"))
        assertEquals(listOf(null, null), listOf(Trip(listOf(bus), 1), Trip(listOf(move, fly), 1)).map { it.ticketsText() })
        // The taxi is a guess too big to hide.
        assertEquals("Includes about €20 for a taxi at night", trip.taxiText())
        assertEquals("about €110", trip.priceText(false))
        assertEquals("LIS airport to Lisbon, about 30 min, about €20 by taxi, as buses may not run at this hour", leave.transferText().plain())
        assertNull(Trip(listOf(bus, move, fly), 1).taxiText())
    }

    @Test
    fun `a trip by train says that its price is a guess`() {
        fun train(sleeper: Boolean) = Leg(Mode.TRAIN, "Zagreb", "Wien Hbf", at(1, 7), at(1, 14), 29.0, "HŽ + ÖBB", "EC 78 + RJ 1", 1, listOf(
            Segment("HŽ", "EC 78", "", "", "Zagreb", "Graz Hbf", at(1, 7), at(1, 11), sleeper),
            Segment("ÖBB", "RJ 1", "", "", "Graz Hbf", "Wien Hbf", at(1, 12), at(1, 14)),
        ))
        val trip = Trip(listOf(train(false), TO_BANEASA), 1, listOf(Stay("Vienna", 0, Duration.ofHours(4))))
        assertEquals("about €89" to "~€89", trip.priceText(false) to trip.shortPriceText(false))
        // The small "about" and the price stay on the same line.
        val label = trip.priceLabel(false, SpanStyle(fontSize = 14.sp))
        assertEquals("about${NBSP}€89" to listOf("about$NBSP"), label.text to label.spanStyles.map { label.text.substring(it.start, it.end) })
        assertEquals("Train, then Wizz Air, via Vienna", "${trip.summary()}, ${trip.route()}".plain())
        assertEquals("Night train, 1 change", Trip(listOf(train(true)), 1).let { "${it.summary()}, ${it.route()}" })
        assertEquals(emptyList(), train(false).warnings())
        assertEquals(List(3) { "€60" }, Trip(listOf(TO_BANEASA), 1).let { listOf(it.priceText(false), it.shortPriceText(false), it.priceLabel(false, SpanStyle()).text) })
        assertEquals(listOf("hzpp.hr", "bahn.de"), listOf("https://www.hzpp.hr/en", "https://int.bahn.de/en").map(::siteName))
    }

    @Test
    fun `a train that isn't in a timetable yet is marked as expected`() {
        val known = Leg(Mode.TRAIN, "Zagreb", "Wien Hbf", at(1, 7), at(1, 14), 45.6, "HŽ", "EC 78")
        val expected = known.copy(timesFrom = LocalDate.of(2027, 1, 25))
        assertEquals(null to null, known.expectedText() to Trip(listOf(known), 1).expectedText())
        assertTrue("That's how trains run on Mon 25 Jan" in expected.expectedText()!!.plain())
        val text = "Expected train times, not confirmed yet"
        assertEquals(text, Trip(listOf(expected, TO_BANEASA), 1).expectedText())
        assertEquals(listOf(true, false), listOf(expected, known).map { text in Trip(listOf(it), 1).shareText("Zagreb → Vienna", false, null) })
    }

    @Test
    fun `a train with a published fare has a price without a guess`() {
        fun train(tariff: Tariff?) = Leg(Mode.TRAIN, "Zagreb", "Wien Hbf", at(1, 7), at(1, 14), 45.6, "HŽ", "EC 78", tariff = tariff)
        fun text(daysAhead: Int) = train(Tariff(LocalDate.of(2026, 12, 28), daysAhead)).trainPriceText()
        assertEquals("€46", Trip(listOf(train(Tariff(LocalDate.of(2026, 12, 28), 3))), 1).priceText(false))
        assertEquals("about €46", Trip(listOf(train(null)), 1).priceText(false))
        assertTrue("guess" in train(null).trainPriceText())
        // The trip may have no flight.
        assertFalse("flight" in train(null).trainPriceText())
        assertTrue("last checked on 28 December 2026. Buy it at least 3 days ahead." in text(3))
        assertTrue("Buy it by the day before." in text(1))
        assertFalse("Buy it" in text(0))
    }

    @Test
    fun `a trip says which bags its price leaves out`() {
        val bus = Leg(Mode.BUS, "Zagreb", "Budapest", at(1, 7), at(1, 12), 17.0)
        fun note(vararg legs: Leg) = Trip(legs.toList(), 1).priceNote(null)
        assertTrue("bigger bags may cost extra" in note(bus, TO_BANEASA.copy(cabinBag = true)))
        assertTrue("and bags may cost extra" in note(bus, TO_BANEASA))
        assertTrue("and bags may cost extra" in note(bus))
    }

    @Test
    fun `prices say how old they are`() {
        val now = at(2, 14, 30)
        fun text(from: ZonedDateTime, to: ZonedDateTime = from) = (from.toInstant()..to.toInstant()).text(now).plain()
        assertEquals("Prices checked at 14:26", text(at(2, 14, 26), at(2, 14, 30)))
        assertEquals("Prices checked between 09:05 and 14:30", text(at(2, 9, 5), at(2, 14, 30)))
        assertEquals("Prices checked at Mon 1 Feb, 23:10", text(at(1, 23, 10)))
    }

    @Test
    fun `a tight trip says where and what it takes`() {
        val change = Squeeze("FMM", Duration.ofMinutes(140), Duration.ofMinutes(165), change = true)
        val early = Squeeze("BGY", Duration.ofMinutes(90), Duration.ofMinutes(120), change = false)
        assertEquals("Only 2 h 20 min to change at Memmingen airport, instead of 2 h 45 min", change.text().plain())
        assertEquals("Only 5 h to change from Milan Bergamo to Milan Malpensa airport, instead of 5 h 20 min", Squeeze("BGY", Duration.ofHours(5), Duration.ofMinutes(320), change = true, next = "MXP").text().plain())
        val trip = Trip(listOf(VIA_BERGAMO), 1)
        assertNull(trip.tightText())
        assertEquals("Only 1 h 30 min at Milan Bergamo airport, instead of 2 h. Check in online before you leave.", trip.copy(squeezes = listOf(early)).tightText()?.plain())
        assertTrue("hand luggage only" in trip.copy(squeezes = listOf(early, change)).tightText()!!)
        assertTrue("\nOnly 1 h 30 min at" in trip.copy(squeezes = listOf(early)).shareText("Zagreb → Bucharest", false, null))
        // Kiwi's booking of the same flights is another trip.
        assertNotEquals(trip.key(), trip.copy(squeezes = listOf(change)).key())
    }

    @Test
    fun `a change of less than two hours stands on the card`() {
        fun texts(leg: Leg, vararg squeezes: Squeeze) = Trip(listOf(leg), 1, squeezes = squeezes.toList()).changeTexts().map { it.plain() }
        assertEquals(listOf("1 h 50 min to change at Milan Bergamo airport"), texts(VIA_BERGAMO))
        // Unless it's said already, and why it's too little.
        assertEquals(emptyList(), texts(VIA_BERGAMO, Squeeze("BGY", Duration.ofMinutes(110), Duration.ofMinutes(135), change = true)))
        fun later(airport: String, hour: Int) = flight(VIA_BERGAMO.segments[0], hop("Ryanair", airport, "OTP", at(1, hour, 55), at(2, 1)))
        assertEquals(listOf(emptyList(), emptyList(), listOf("1 h to change from Milan Bergamo to Milan Malpensa airport")), listOf(texts(TO_BANEASA), texts(later("BGY", 21)), texts(later("MXP", 20))))
        assertEquals(listOf("Change here: 1 h 50 min", "The next one leaves before you get here"), listOf(at(1, 21, 45), at(1, 19, 50)).map { changeText(at(1, 19, 55), it).plain() })
    }

    @Test
    fun `a trip through the UK says what the travel permits cost`() {
        val london = ZoneId.of("Europe/London")
        val hops = VIA_BERGAMO.segments.let { (a, b) -> listOf(a.copy(to = "STN", arrive = a.arrive.withZoneSameInstant(london)), b.copy(from = "STN", depart = b.depart.withZoneSameInstant(london))) }
        fun trip(adults: Int) = Trip(listOf(flight(*hops.toTypedArray())), adults)
        assertEquals("€108" to "Includes about €48 for UK travel permits", trip(2).let { it.priceText(false) to it.permitText() })
        assertEquals("€84" to "Includes about €24 for a UK travel permit", trip(1).let { it.priceText(false) to it.permitText() })
        assertTrue("£20 each" in trip(2).ukText() && "you pay about €48 less" in trip(2).ukText())
        assertTrue("\nIncludes about €48 for UK travel permits\n" in trip(2).shareText("Zagreb → Bucharest", false, null))
        assertNull(Trip(listOf(VIA_BERGAMO), 2).permitText())
    }

    @Test
    fun `the price of a train with a change is for the whole ride`() {
        val train = Leg(Mode.TRAIN, "Zagreb", "Wien Hbf", at(2, 7), at(2, 14, 5), 58.0, changes = 1)
        assertEquals("The price is for the whole ride, 7 h 5 min with 1 change", train.wholeText().plain())
    }

    @Test
    fun `a weekend is as short as possible`() {
        fun text(from: LocalDate, days: Long) = (from..from.plusDays(days)).text().plain()
        assertEquals(listOf("8–10 Jan", "10 Jan", "30 Jan – 1 Feb"), listOf(text(LocalDate.of(2027, 1, 8), 2), text(LocalDate.of(2027, 1, 10), 0), text(LocalDate.of(2027, 1, 30), 2)))
    }

    @Test
    fun `a closer search adds to its weekend and to the whole list`() {
        fun trip(day: Int, fare: Double) = Trip(listOf(Leg(Mode.BUS, "Zagreb", "Budapest", at(day, 8), at(day, 13), fare)), 1)
        val first = LocalDate.of(2027, 2, 5)..LocalDate.of(2027, 2, 7)
        val second = LocalDate.of(2027, 2, 12)..LocalDate.of(2027, 2, 14)
        val main = Search.Done(Result(listOf(trip(5, 20.0), trip(12, 30.0)), listOf("main")))
        val look = Search.Done(Result(listOf(trip(5, 18.0), trip(6, 10.0)), listOf("closer")), Step.BUSES)
        fun show(period: Period?) = main.with(mapOf(first to look), period).let { found -> Triple(found.result.trips.map { it.price(false) }, found.result.notes, found.finished) }
        assertEquals(Triple(listOf(18.0, 30.0, 10.0), listOf("main"), true), show(null))
        assertEquals(Triple(listOf(18.0, 10.0), listOf("closer"), false), show(first))
        assertEquals(Triple(listOf(30.0), listOf("main"), true), show(second))
        // What went wrong there matters for the whole list, but not why a weekend has no trips.
        fun notes(vararg looks: Search.Done) = main.with(listOf(first, second).zip(looks).toMap(), null).result.notes
        val none = Search.Done(Result(emptyList(), listOf("nothing fits")))
        assertEquals(listOf("main", "closer"), notes(look.copy(next = null), none))
        assertEquals(listOf("main", "nothing fits"), notes(none.copy(failed = true)))
    }

    @Test
    fun `every weekend gets a closer search, or the cheapest ones if there are many`() {
        fun weekend(week: Long) = LocalDate.of(2027, 2, 5).plusWeeks(week).let { it..it.plusDays(2) }
        fun trip(week: Long, fare: Double) = at(5, 8).plusWeeks(week).let { Trip(listOf(Leg(Mode.BUS, "Zagreb", "Budapest", it, it.plusHours(5), fare)), 1) }
        fun looks(weeks: Int, day: LocalDate? = null) =
            Result(listOf(trip(1, 50.0), trip(9, 10.0), trip(3, 30.0), trip(3, 90.0)), emptyList()).worthALook((0L until weeks).map(::weekend), false, day)
        assertEquals((0L..2L).map(::weekend), looks(3))
        assertEquals(listOf(1L, 0L, 2L).map(::weekend), looks(3, weekend(1).endInclusive)) // the one with the open trip first
        assertEquals(emptyList(), looks(1)) // the same search again
        // Those without any trips come last.
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L, 6L, 9L).map(::weekend), looks(12))
    }

    @Test
    fun `a closer search says which weekend it's at`() {
        val weekends = listOf(5, 12, 19).map { LocalDate.of(2027, 2, it).let { friday -> friday..friday.plusDays(2) } }
        fun text(at: Int, looks: List<Period> = weekends) = lookingText(weekends[at], looks) { it == weekends[0] }.plain()
        assertEquals("Searching 12–14 Feb more closely, 2 of 3. Better trips can still turn up.", text(1))
        assertEquals("Searching 12–14 Feb more closely. Better trips can still turn up.", text(1, listOf(weekends[2])))
    }

    @Test
    fun `trips make room for those of a weekend with newer prices`() {
        fun trip(day: Int) = Trip(listOf(Leg(Mode.BUS, "Zagreb", "Budapest", at(day, 8), at(day, 13), 20.0)), 1)
        val first = LocalDate.of(2027, 2, 5)..LocalDate.of(2027, 2, 7)
        val second = LocalDate.of(2027, 2, 12)..LocalDate.of(2027, 2, 14)
        val time = Instant.parse("2026-12-28T12:00:00Z")
        val main = Result(listOf(trip(5), trip(12)), emptyList(), time..time.plusSeconds(3600))
        // Only if they were checked again after the oldest price of the search.
        val since = mapOf(first to time.plusSeconds(1), second to time)
        assertEquals(setOf(first), main.outdated(since))
        assertEquals(listOf(trip(12)), main.without(main.outdated(since)).trips)
        assertEquals(emptySet(), main.copy(checked = null).outdated(since))
    }

    @Test
    fun `a trip is the same one after its price changes`() {
        val trip = Trip(listOf(TO_BANEASA), 1)
        assertEquals(trip.key(), Trip(listOf(TO_BANEASA.copy(fare = 90.0, url = "other")), 1).key())
        assertNotEquals(trip.key(), Trip(listOf(TO_BANEASA.copy(depart = at(2, 17))), 1).key())
    }

    @Test
    fun `every flight has a link to its best price first`() {
        fun links(leg: Leg) = leg.links(2).map { it.site to it.best }
        assertEquals(listOf("Wizz Air" to true, "Kiwi" to false), links(TO_BANEASA.copy(url = "https://www.kiwi.com/x")))
        assertEquals(listOf("Ryanair" to true), links(flight(hop("Ryanair", "ZAG", "BGY", at(1, 8), at(1, 9))).copy(url = "https://www.ryanair.com/x")))
        assertEquals(listOf("Kiwi" to true), links(VIA_BERGAMO.copy(url = "https://www.kiwi.com/x")))
        assertEquals(emptyList(), links(VIA_BERGAMO))
    }

    @Test
    fun `flights that only Kiwi has a price for can be compared on Google Flights`() {
        fun leg(vararg hops: Segment) = flight(*hops).copy(url = "https://kiwi.com/u/x")
        val first = hop("Air Serbia", "ZAG", "BEG", at(1, 9), at(1, 10))
        val connection = leg(first, hop("Tarom", "BEG", "OTP", at(1, 13), at(1, 15)))
        assertEquals(listOf("Kiwi" to true, "Google Flights" to false), connection.links(2).map { it.site to it.best })
        assertEquals(
            "https://www.google.com/travel/flights?q=Flights+from+ZAG+to+OTP+on+2027-02-01+one+way+for+2+adults&curr=EUR&hl=en",
            connection.links(2).last().url,
        )
        assertTrue("+for+1+adult&" in connection.links(1).last().url)
        assertTrue("google" !in Trip(listOf(connection), 2).shareText("Zagreb → Bucharest", false, null))
        fun compared(leg: Leg) = (leg.compareNote() != null).also { assertEquals(it, leg.links(2).any { link -> link.site == "Google Flights" }) }
        assertTrue(compared(connection))
        assertTrue(compared(leg(hop("easyJet", "ZAG", "LGW", at(1, 9), at(1, 11)))))
        // No airline sells these together, and Ryanair and Wizz Air show their own prices.
        assertFalse(compared(leg(first, hop("Ryanair", "BEG", "OTP", at(1, 13), at(1, 15)))))
        assertFalse(compared(leg(hop("Ryanair", "ZAG", "BGY", at(1, 8), at(1, 9)))))
        assertFalse(compared(TO_BANEASA.copy(url = "https://kiwi.com/u/x")))
        assertFalse(compared(connection.copy(url = "")))
    }

    @Test
    fun `a Ryanair flight opens in Ryanair's app, or on its website without the app`() {
        val flight = flight(hop("Ryanair", "ZAG", "BGY", at(1, 8), at(1, 9))).copy(url = "https://www.ryanair.com/x")
        val app = "ryanair-app://search/oneway?departure=ZAG:arrival=BGY:departureDate=2027-02-01:paxNum=2-0-0-0"
        fun opened(leg: Leg, installed: Boolean): List<String> = buildList {
            leg.links(2).first().open { if (it == app && !installed) throw IllegalArgumentException("No app") else add(it) }
        }
        assertEquals(listOf(app), opened(flight, installed = true))
        assertEquals(listOf("https://www.ryanair.com/x"), opened(flight, installed = false))
        assertEquals(listOf("https://www.kiwi.com/x"), opened(flight.copy(url = "https://www.kiwi.com/x"), installed = true))
        assertTrue("ryanair-app" !in Trip(listOf(flight), 2).shareText("Zagreb → Bergamo", false, null))
    }

    @Test
    fun `a shared trip has the times, prices and links`() {
        val trip = Trip(listOf(
            Leg(Mode.BUS, "Zagreb", "Budapest Népliget", at(1, 17, 5), at(1, 21), 34.37, "FlixBus", url = "https://shop.global.flixbus.com/x"),
            Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15, 21), at(2, 16), 8.0), TO_BANEASA.copy(fare = 87.2, url = "https://www.kiwi.com/x"),
            Leg(Mode.TRANSFER, "BBU", "Bucharest", at(2, 20, 30), at(2, 21), 6.0),
        ), 2, listOf(Stay("Budapest", 1, Duration.ofMinutes(1101))))
        val checked = at(1, 9).toInstant()..at(1, 14).toInstant()
        assertEquals("""
            Zagreb → Bucharest, Mon 1 Feb
            €108 for 2 adults, 9 h 34 min travelling
            1 night in Budapest, lodging not included
            Includes €20 club discount

            FlixBus, €34.37
            17:05 Zagreb
            21:00 Budapest Népliget
            FlixBus: https://shop.global.flixbus.com/x

            Tue 2 Feb, 15:21 Budapest to BUD airport, about 39 min, about €8

            Wizz Air, about €60
            18:00 BUD (BUD)
            20:00 Bucharest Băneasa (BBU)
            Wizz Air: https://www.wizzair.com/en-gb/booking/select-flight/BUD/BBU/2027-02-02/null/2/0/0/null

            20:30 BBU airport to Bucharest, about 30 min, about €6

            Prices checked on Mon 1 Feb. They can change until you book.
        """.trimIndent(), trip.shareText("Zagreb → Bucharest", true, checked, ZoneId.of("Europe/Zagreb")))
        assertTrue(trip.shareText("Zagreb → Bucharest", false, null).endsWith("\n\nPrices can change until you book."))
        // With too little time to sleep, the night is part of the travelling.
        val short = trip.copy(stays = listOf(Stay("Budapest", 1, Duration.ofMinutes(315))))
        assertEquals(listOf("€108 for 2 adults, 27 h 55 min door to door", "1 night in Budapest, lodging not included", "Only 5 h 15 min in Budapest"),
            short.shareText("Zagreb → Bucharest", true, checked).lines().subList(1, 4))
    }

    @Test
    fun `flights booked one by one are shared one by one`() {
        val tickets = listOf(
            flight(hop("Ryanair", "ZAG", "BGY", at(1, 11), at(1, 12))).copy(fare = 43.5, number = "FR6000", url = "https://www.ryanair.com/a"),
            flight(hop("Ryanair", "BGY", "OTP", at(1, 16), at(1, 19))).copy(fare = 61.98, number = "FR2287", url = "https://www.ryanair.com/b"),
        )
        val both = flight(*tickets.map { it.segments.single() }.toTypedArray()).copy(fare = 105.48, number = "FR6000 + FR2287", tickets = tickets, together = Offer(146.0, "kiwi"))
        assertEquals("""
            Zagreb → Bucharest, Mon 1 Feb
            €105 for 2 adults, 8 h door to door

            Ryanair FR6000, €43.50
            11:00 ZAG (ZAG)
            12:00 Milan Bergamo (BGY)
            Ryanair: https://www.ryanair.com/a

            Ryanair FR2287, €61.98
            16:00 Milan Bergamo (BGY)
            19:00 Bucharest Otopeni (OTP)
            Ryanair: https://www.ryanair.com/b

            Prices can change until you book.
        """.trimIndent(), Trip(listOf(both), 2).shareText("Zagreb → Bucharest", false, null))
    }

    @Test
    fun `a Wizz Air flight has the airline's own price, which is a guess`() {
        fun trip(fare: Double) = Trip(listOf(TO_BANEASA.copy(fare = fare)), 2)
        assertEquals(listOf(null, "Includes €20 club discount"), listOf(55.0, 65.0).map { trip(it).discountText(true) })
        assertEquals(listOf("€50", "€40"), listOf(55.0, 65.0).map { trip(it).priceText(true) })
        assertEquals(null to "€60", trip(65.0).let { it.discountText(false) to it.priceText(false) })
        val flight = trip(65.0).legs[0]
        assertEquals(listOf("about €40", "about €60"), listOf(true, false).map { flight.priceText(it, 2) })
        assertEquals("Kiwi asks €65, usually about 9% more. Wizz Air's site shows the exact price.", flight.guessNote())
        val bag = flight.copy(cabinBag = true)
        assertEquals("€65.00" to null, bag.priceText(true, 2) to bag.guessNote())
        assertNull(VIA_BERGAMO.guessNote())
    }

    @Test
    fun `the Wizz Air link holds route, date and people`() {
        assertEquals("https://www.wizzair.com/en-gb/booking/select-flight/BUD/BBU/2027-02-02/null/2/0/0/null", TO_BANEASA.wizzUrl(2))
    }
}

class SavedTripTest {
    private val bus = Leg(Mode.BUS, "Zagreb", "Budapest Népliget", at(2, 7, 30), at(2, 12, 20), 40.0)
    private val transfer = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15), at(2, 15, 39), 14.0)
    private val trip = Trip(listOf(bus, transfer, TO_BANEASA), 2)
    private val time = Instant.parse("2026-12-28T12:00:00Z")
    private val saved = SavedTrip("Zagreb → Bucharest", trip, cabinBag = false, savedAt = time, checked = time)
    private fun priced(fare: Double) = trip.copy(legs = listOf(bus.copy(fare = fare), transfer, TO_BANEASA))

    @Test
    fun `a saved trip says how its price has changed`() {
        fun texts(fare: Double) = saved.copy(trip = priced(fare)).let { (it.news(false) + listOfNotNull(it.difference(it.trip, false, ZoneId.of("Europe/Zagreb")))).map { news -> news.text.plain() to news.good } }
        assertEquals(listOf("Was €114 when you saved it" to false, "€12 more than when you saved it on 28 Dec" to false), texts(52.0))
        // A lower price is good news.
        assertEquals(listOf("Was €114 when you saved it" to true, "€5 less than when you saved it on 28 Dec" to true), texts(35.0))
        assertEquals(emptyList(), texts(40.2))
        // With the club discount, both prices are lower.
        assertEquals("€12 more than when you saved it on 28 Dec", saved.copy(first = priced(28.0)).difference(trip, true, ZoneId.of("Europe/Zagreb"))?.text?.plain())
    }

    @Test
    fun `a saved trip says what isn't for sale any more`() {
        fun news(leg: Leg) = saved.with(Recheck(priced(52.0), null, leg), time.plusSeconds(60)).also { assertEquals(time.plusSeconds(60), it.checked) }.news(false).single().text
        assertEquals("The bus at 07:30 isn't for sale any more", news(bus))
        assertEquals("The flight at 18:00 isn't for sale any more", news(TO_BANEASA))
        assertEquals("The flights at 18:40 aren't for sale any more", news(VIA_BERGAMO))
        assertEquals(emptyList(), saved.copy(missing = bus).with(Recheck(trip, time), time).news(false))
    }

    @Test
    fun `a saved trip says what was moved and what you'd miss because of that`() {
        fun news(vararg legs: Leg) = saved.with(Recheck(trip.copy(legs = legs.toList()), time), time).news(false).map { it.text.plain() }.ifEmpty { null }?.joinToString(" | ")
        fun moved(ride: Leg, depart: ZonedDateTime = ride.depart, arrive: ZonedDateTime = ride.arrive) = ride.copy(depart = depart, arrive = arrive, segments = ride.segments.map { it.copy(depart = depart, arrive = arrive) })
        val later = moved(TO_BANEASA, at(2, 18, 25), at(2, 20, 25))
        assertEquals("The flight at 18:00 now leaves at 18:25", news(bus, transfer, later))
        assertEquals("The bus at 07:30 now leaves at 07:20. The flight at 18:00 now leaves at 18:25 | Was €114 when you saved it", news(moved(bus, at(2, 7, 20)).copy(fare = 52.0), transfer, later))
        assertEquals("The flight at 18:00 now leaves at Wed 3 Feb, 00:10", news(bus, transfer, moved(TO_BANEASA, at(3, 0, 10), at(3, 2, 10))))
        // It's still the same trip.
        val now = saved.with(Recheck(trip.copy(legs = listOf(bus, transfer, later)), time), time)
        assertEquals(listOf(true, true, false), listOf(trip, now.trip, trip.copy(adults = 1)).map { now.isAt(it.savedKey(false)) })
        // A few minutes only matter when something leaves.
        assertNull(news(moved(bus, arrive = at(2, 12, 29)), transfer, TO_BANEASA))
        assertEquals("The bus at 07:30 now arrives at 12:30", news(moved(bus, arrive = at(2, 12, 30)), transfer, TO_BANEASA))
        assertEquals("The flight at 18:00 now lands at 20:15", news(bus, transfer, moved(TO_BANEASA, arrive = at(2, 20, 15))))
        // The way to the airport ends at 15:39.
        assertEquals("The flight at 18:00 now leaves at 16:20. That leaves only 41 min to catch the flight at 16:20, so you'd probably miss it", news(bus, transfer, moved(TO_BANEASA, at(2, 16, 20), at(2, 18, 20))))
        assertEquals("The flight at 18:00 now leaves at 15:30. You'd miss the flight at 15:30, as it leaves before you can be there", news(bus, transfer, moved(TO_BANEASA, at(2, 15, 30), at(2, 17, 30))))
        // Of two flights, only the one that was moved.
        val two = Trip(listOf(VIA_BERGAMO), 1)
        val second = flight(VIA_BERGAMO.segments[0], VIA_BERGAMO.segments[1].copy(depart = at(1, 22, 10)))
        assertEquals(listOf("The flight at 21:45 now leaves at 22:10"), two.copy(legs = listOf(second)).movesSince(two))
        assertEquals(emptyList(), two.movesSince(two))
        // The way to another airport takes 2 h 20 min.
        val hops = listOf(hop("Ryanair", "ZAG", "BGY", at(2, 11), at(2, 12)), hop("Ryanair", "MXP", "OTP", at(2, 18), at(2, 21)))
        fun apart(vararg hops: Segment) = flight(*hops).let { both -> Trip(listOf(both.copy(tickets = hops.map { flight(it) })), 1) }
        val sooner = apart(hops[0], hops[1].copy(depart = at(2, 15)))
        assertEquals(listOf("The flight at 18:00 now leaves at 15:00", "That leaves only 3 h to catch the flight at 15:00 from another airport, so you'd probably miss it"), sooner.movesSince(apart(*hops.toTypedArray())).map { it.plain() })
    }

    @Test
    fun `a saved trip learns the numbers of its flights and the IDs of its buses`() {
        val named = TO_BANEASA.copy(number = "W43292", segments = TO_BANEASA.segments.map { it.copy(number = "W43292") })
        val after = saved.with(Recheck(trip.copy(legs = listOf(bus.copy(fare = 52.0, id = "a"), transfer, named)), time), time)
        assertEquals("W43292" to saved.key, after.first.legs.last().number to after.key)
        assertEquals(bus.copy(id = "a"), after.first.legs.first())
        // One that's missing for a while keeps it.
        assertEquals(after.first, after.with(Recheck(after.trip.copy(legs = listOf(bus, transfer, named)), time, bus), time).first)
    }

    @Test
    fun `a saved trip is known by its rides and flights, not by its price or the way to the airport`() {
        val later = Trip(listOf(bus.copy(fare = 90.0), transfer.copy(depart = at(2, 14)), TO_BANEASA), 2)
        assertEquals(saved.key, later.savedKey(false))
        val change = Squeeze("BGY", Duration.ofMinutes(90), Duration.ofMinutes(165), change = true)
        val others = listOf(later.savedKey(true), later.copy(adults = 1).savedKey(false), later.copy(legs = later.legs.drop(1)).savedKey(false), later.copy(squeezes = listOf(change)).savedKey(false))
        assertEquals(5, (others + saved.key).toSet().size)
        // Its flights may be sold together by now, but it's still the one that was saved.
        assertEquals(others.last(), saved.copy(first = later.copy(squeezes = listOf(change))).with(Recheck(later, time), time).key)
    }

    @Test
    fun `a saved trip remembers how its price has moved`() {
        val zone = ZoneId.of("Europe/Zagreb")
        fun later(days: Long, hours: Long = 0) = time.plus(Duration.ofDays(days)).plus(Duration.ofHours(hours))
        fun SavedTrip.at(fare: Double, days: Long, hours: Long = 0) = with(Recheck(priced(fare), later(days, hours)), later(days, hours), zone)
        fun SavedTrip.line() = history().map { euroCount(it.full) }
        assertEquals(listOf(114), saved.line())
        val day = saved.at(40.0, 1)
        assertEquals(listOf(114, 114), day.line())
        assertFalse(day.history().move(false))
        // Of the same price for days, only the first and the last day stay.
        val week = day.at(52.0, 2).at(50.0, 2, 3).at(50.0, 3).at(50.0, 5).at(35.0, 6).at(60.0, 7)
        assertEquals(listOf(114, 114, 126, 124, 124, 109, 134), week.line())
        assertEquals(listOf(later(2, 3), later(5)), week.history().subList(3, 5).map { it.time })
        assertTrue(week.history().move(false))
        assertEquals("Lowest €109 on 3 Jan, highest €134 on 4 Jan", week.history().extremes(false, zone).plain())
        assertEquals("Lowest €114, highest €126", saved.at(52.0, 0, 1).history().extremes(false, zone).plain())
        // Of each day, the last price stays, and the lowest and highest before it.
        val busy = saved.at(32.0, 0, 1).at(49.0, 0, 2)
        assertEquals(listOf(114, 106, 123), busy.line())
        assertEquals("Lowest €106, highest €123", busy.history().extremes(false, zone).plain())
        assertEquals(listOf(114, 106, 123, 116), busy.at(44.0, 0, 3).at(42.0, 0, 4).line())
        assertEquals(listOf(114, 130, 104), saved.at(45.0, 0, 1).at(56.0, 0, 2).at(50.0, 0, 3).at(30.0, 0, 4).line())
        assertEquals(listOf(114, 106, 123, 116, 114, 104), busy.at(42.0, 0, 4).at(40.0, 1).at(35.0, 1, 1).at(30.0, 1, 2).line())
        // All of it at one price needs no more than its beginning and its end.
        assertEquals(listOf(later(0), later(1, 5)), saved.at(40.0, 0, 2).at(40.0, 0, 5).at(40.0, 1).at(40.0, 1, 5).history().map { it.time })
        // Nobody knows what it would cost while it isn't for sale.
        assertEquals(week.line(), week.with(Recheck(priced(60.0), later(8), bus), later(8), zone).line())
        // One from before the prices were kept starts with what it knows.
        assertEquals(listOf(114, 126), saved.copy(trip = priced(52.0), checked = later(1)).line())
        assertEquals(listOf(114, 126, 114), saved.copy(trip = priced(52.0), checked = later(1)).at(40.0, 2).line())
        assertEquals(week, Json.decodeFromString<SavedTrip>(Json.encodeToString(week)))
    }

    @Test
    fun `a saved trip leads to the others in its weekend or week`() {
        fun form(start: Int, end: Int, to: String = "Bucharest", weekendOnly: Boolean = false) = // in days of February
            Form(Place("z", "Zagreb", "HR", 45.8, 16.0), Place(to, to, "", 0.0, 0.0), "${LocalDate.of(2027, 1, 31).plusDays(start.toLong())}", "${LocalDate.of(2027, 1, 31).plusDays(end.toLong())}", weekendOnly)
        fun SavedTrip.around(recent: List<Form>, today: Int = -10, set: Form = form(12, 28)) = searchAround(Settings(form = set, recent = recent), LocalDate.of(2027, 1, 31).plusDays(today.toLong()))
        fun Form.dates() = "$start $end $weekendOnly"
        val found = form(1, 28)
        assertEquals(found.copy(adults = 2), saved.copy(search = found).around(listOf(form(1, 7))))
        assertEquals(found.copy(adults = 2, cabinBag = true), saved.copy(search = found, cabinBag = true).around(emptyList()))
        // Without it, a recent one on the same route that's about this day.
        val others = listOf(form(1, 28, to = "Lisbon"), form(10, 28), form(1, 28, weekendOnly = true))
        assertEquals(found.copy(adults = 2), saved.around(others + found))
        // Or else the week alone, as this is a Tuesday.
        for (recent in listOf(others, others.drop(2))) assertEquals("2027-02-01 2027-02-07 false", saved.around(recent).dates())
        assertEquals("2027-02-02 2027-02-07 false", saved.around(others, today = 2).dates()) // the days before are over
        val saturday = saved.copy(trip = trip.copy(legs = trip.legs.map { it.copy(depart = it.depart.plusDays(4), arrive = it.arrive.plusDays(4)) }))
        assertEquals("2027-02-01 2027-02-28 true", saturday.around(others).dates())
        assertEquals("2027-02-05 2027-02-07 true", saturday.around(listOf(form(12, 28, weekendOnly = true))).dates())
        // Without any on this route, it's one with the options set now, but the cities aren't known yet.
        val unknown = saved.around(others.take(1), set = form(1, 28, to = "Lisbon").copy(minNights = 1, maxNights = 1, trains = false))
        assertEquals(found.copy(from = null, to = null, adults = 2, maxNights = 1, trains = false), unknown)
        assertEquals("2027-02-01 2027-02-07 false", saved.around(emptyList()).dates())
    }

    @Test
    fun `the cities of a saved trip are the ones its flights are near`() = runBlocking {
        val cities = listOf(City("ca", "London, ON", "CA", 42.98, -81.25), City("us", "London", "US", 37.13, -84.08), City("gb", "London", "GB", 51.51, -0.13), City("hr", "Zagreb", "HR", 45.8, 15.98), City("zag", "Zagreb Airport", "HR", 45.74, 16.07))
        suspend fun ends(route: String, vararg legs: Leg) = saved.copy(route = route, trip = Trip(legs.toList(), 2)).ends { text -> cities.filter { text in it.name } }?.let { (from, to) -> from.id to to.id }
        assertEquals("gb" to "hr", ends("London → Zagreb", TO_BANEASA.copy(from = "STN", to = "ZAG")))
        assertEquals("hr" to "gb", ends("Zagreb → London", bus, TO_BANEASA.copy(from = "BUD", to = "LGW")))
        assertEquals("us" to "hr", ends("London → Zagreb", bus)) // no flight to go by, so the first one
        assertNull(ends("Zagreb → Bucharest", TO_BANEASA))
    }

    @Test
    fun `a saved trip goes a day after it's over`() {
        assertEquals(listOf(false, true), listOf(at(2, 7, 29), at(2, 7, 30)).map { saved.hasLeft(it.toInstant()) })
        assertEquals(listOf(false, true), listOf(at(3, 19, 59), at(3, 20, 1)).map { saved.isOver(it.toInstant()) })
        assertEquals(listOf(null, "On the way now", "On the way now", "This trip is over"), listOf(at(2, 7, 29), at(2, 7, 30), at(2, 19, 59), at(2, 20)).map { trip.leftText(it.toInstant()) })
    }

    @Test
    fun `a night that's too short is named with its hours`() {
        fun trip(vararg stays: Stay) = Trip(listOf(Leg(Mode.BUS, "Zagreb", "Venice", at(1, 18), at(3, 9), 17.0)), 1, stays.toList())
        val (venice, rome, bari) = listOf(Stay("Venice", 1, Duration.ofMinutes(315)), Stay("Rome", 1, Duration.ofHours(4)), Stay("Bari", 1, Duration.ofHours(12)))
        assertEquals(listOf(null, "Only 5 h 15 min in Venice", "Only 5 h 15 min in Venice and 4 h in Rome"),
            listOf(trip(bari, Stay("Pula", 0, Duration.ofHours(3))), trip(venice, bari), trip(venice, rome)).map { it.shortNightsText()?.plain() })
        assertEquals(listOf("27 h travelling", "39 h door to door"), listOf(trip(venice, bari), trip(venice)).map { it.timeText().plain() })
        assertEquals("The times are without the stay", listOf(trip(bari)).stayText())
        assertEquals("The times are without a stay of 7 hours or more", listOf(trip(bari), trip(venice)).stayText())
    }

    @Test
    fun `the parts of a text stay whole as long as they fit`() {
        val text = Form(null, null, "2027-01-08", "2027-01-31", maxRideHours = 7.5f, avoidNight = true).describe(set = Form())
        fun pieces(text: String) = text.split(' ').map { it.plain() }
        assertEquals(listOf("Fri 8 Jan – Sun 31 Jan ·", "rides up to 7 h 30 min ·", "not at night"), pieces(text))
        assertEquals(listOf("Fri", "8 Jan", "–", "Sun", "31 Jan ·", "rides", "up", "to", "7 h 30 min ·", "not", "at", "night"), pieces(text.breakable()))
        assertEquals(text.plain(), text.breakable().plain())
    }

    @Test
    fun `the options say what they are set to`() {
        val zagreb = Place("a", "Zagreb", "HR", 45.8, 16.0)
        val form = Form(zagreb, null, "2027-01-08", "2027-01-31", minNights = 0, maxNights = 1, maxRideHours = 7.5f, adults = 2)
        val settings = Settings(wizzClub = true, airportMinutes = 60, form = form)
        assertEquals("0 to 1 night on the way, 2 adults", settings.optionsTitle())
        assertEquals("Rides up to 7 h 30 min · 1 h at the airport · trains · Wizz club", settings.optionsText(true).plain())
        // The club doesn't count with a cabin bag.
        val other = settings.copy(airportMinutes = 105, form = Form(adults = 1, avoidNight = true, cabinBag = true, trains = false))
        assertEquals("No night on the way, 1 adult", other.optionsTitle())
        assertEquals("Rides up to 5 h · 1 h 45 min at the airport · no trains · not at night · cabin bag", other.optionsText(true).plain())
        assertEquals("Rides up to 5 h · 1 h 45 min at the airport · not at night · cabin bag", other.optionsText(false).plain())
    }

    @Test
    fun `a recent search says what is different from the options now`() {
        val set = Form(null, null, "2027-01-08", "2027-01-31", weekendOnly = true, minNights = 0, maxNights = 1, maxRideHours = 7.5f, adults = 2, avoidNight = true)
        fun text(change: Form.() -> Form) = set.change().describe(set).plain()
        assertEquals("Fri 8 Jan – Sun 31 Jan", text { this })
        assertEquals("Fri 15 Jan – Sun 31 Jan · cabin bag", text { copy(start = "2027-01-15", cabinBag = true) })
        assertEquals("Fri 8 Jan – Sun 31 Jan · any day · 0 to 2 nights · 1 adult", text { copy(weekendOnly = false, maxNights = 2, adults = 1) })
        assertEquals("Fri 8 Jan – Sun 31 Jan · no night · rides up to 5 h · no trains · also at night", text { copy(maxNights = 0, maxRideHours = 5f, trains = false, avoidNight = false) })
        val other = set.copy(cabinBag = true, trains = false, avoidNight = false)
        assertEquals("Fri 8 Jan – Sun 31 Jan · trains · not at night · no cabin bag", set.describe(other).plain())
        assertEquals("Fri 8 Jan – Sun 31 Jan · weekends", set.describe(set.copy(weekendOnly = false)).plain())
    }

    @Test
    fun `few seats at a price are named with what comes after them`() {
        assertEquals(listOf("Only 1 seat left at this price", "Only 2 seats left at this price"), listOf(Seats(1), Seats(2)).map { it.text() })
        assertEquals("Then about €6 more each", Seats(2, 6.3).thenText(2))
        assertEquals("Then about €6 more", Seats(2, 6.3).thenText(1))
        assertNull(Seats(3).thenText(2))
        // Fewer than you need.
        assertEquals("So it's about €8 more each", Seats(1, 8.0).thenText(2))
        assertEquals("Not enough for 2", Seats(1).thenText(2))
    }

    @Test
    fun `the places of recent searches can be chosen again`() {
        fun place(name: String) = Place(name, name, "HR", 0.0, 0.0)
        fun form(from: String, to: String) = Form(place(from), place(to))
        val settings = Settings(form = form("Zagreb", "Bucharest"), recent = listOf(form("Zagreb", "Bucharest"), form("Zagreb", "Lisbon"), form("Split", "Zagreb"), form("Zagreb", "Porto")))
        assertEquals(listOf("Lisbon", "Porto", "Split"), settings.known(from = false).map { it.name })
        assertEquals(listOf("Split", "Lisbon", "Porto"), settings.known(from = true).map { it.name })
        assertEquals(emptyList(), Settings().known(from = true))
    }

    @Test
    fun `saved trips survive saving`() {
        val all = listOf(saved, saved.copy(trip = priced(52.0), checked = null, missing = bus, cabinBag = true))
        assertEquals(all, Json.decodeFromString<List<SavedTrip>>(Json.encodeToString(all)))
        // One from before there were messages has none.
        val old = Json.encodeToString(saved)
        assertFalse("watched" in old || "known" in old)
        assertEquals(saved, Json.decodeFromString<SavedTrip>(old))
        assertFalse(saved.watched)
    }

    @Test
    fun `other buses for the same flight are counted and named`() {
        val train = bus.copy(mode = Mode.TRAIN)
        fun by(ride: Leg) = Trip(listOf(ride, TO_BANEASA), 1)
        fun texts(shown: Leg, vararg others: Leg) = others.map(::by).let { by(shown).othersText(it) to by(shown).othersTitle(it) }
        assertEquals("Or 1 other bus" to "Other buses for this flight", texts(bus, bus))
        assertEquals("Or 2 trains" to "Trains for this flight", texts(bus, train, train))
        assertEquals("Or 2 other buses and trains" to "Other buses and trains for this flight", texts(train, bus, train))
        assertNull(by(bus).othersText(emptyList()))
        val both = Trip(listOf(bus, VIA_BERGAMO, bus), 1)
        assertEquals("Or 3 other choices of buses" to "Other buses for these flights", both.othersText(List(3) { both }) to both.othersTitle(listOf(both)))
        fun saved(shown: Leg, vararg others: Leg, saved: Leg) = others.map(::by).let { by(shown).savedText(it) { trip -> trip == by(saved) } }
        val earlier = bus.copy(depart = at(2, 6, 30))
        assertEquals(listOf("Saved", "Saved with another bus", "Saved with a train", null),
            listOf(saved(bus, earlier, saved = bus), saved(bus, train, earlier, saved = earlier), saved(bus, train, saved = train), saved(bus, train, saved = earlier)))
        val overnight = train.copy(from = "Budapest Kelenföld", arrive = at(3, 1))
        assertEquals(listOf("Tue 2 Feb, 07:30 – 12:20" to "Bus to Budapest Népliget", "Tue 2 Feb, 07:30 – Wed 3 Feb, 01:00" to "Train from Budapest Kelenföld"),
            Trip(listOf(bus, TO_BANEASA, overnight), 1).rideTexts().map { it.first.plain() to it.second })
    }
}

/** Messages about saved trips. The price of the whole trip is the bus fare and €74. */
class RoundsTest {
    private val closed = Instant.parse("2027-01-10T20:00:00Z")
    private fun after(hours: Long, minutes: Long = 0) = closed.plus(Duration.ofHours(hours)).plus(Duration.ofMinutes(minutes))

    /** Closes the app, starts the check at these times and opens the app again. */
    private fun Rounds.night(vararg runs: Instant, until: Instant, on: Instant = Instant.EPOCH, watching: Boolean = true, exempt: Boolean = false) =
        runs.fold(closed(closed)) { all, run -> all.ran(run) }.opened(until, on, watching, exempt)

    @Test
    fun `checks that only start when the app is opened are held back`() {
        assertEquals(Rounds(held = true), Rounds().night(until = after(12)))
        assertEquals(Rounds(held = true), Rounds().night(after(13), until = after(13)))
        // Once, before the phone began to do that.
        assertEquals(Rounds(held = true), Rounds().night(after(0, 5), after(13), until = after(13)))
        assertEquals(Rounds(held = true, exempt = true), Rounds(held = true).night(until = after(14), exempt = true))
    }

    @Test
    fun `checks while the app is closed are a good sign`() {
        assertEquals(Rounds(), Rounds(held = true).night(after(4), after(9), until = after(13)))
        assertEquals(Rounds(), Rounds(held = true).night(after(4), after(9), after(13), until = after(13)))
        // Of many runs, the last ones count.
        assertEquals(Rounds(), Rounds().night(*(1L..20L).map { after(4 * it) }.toTypedArray(), until = after(81)))
    }

    @Test
    fun `nothing is known after a short time, without anything to check or while the phone is off`() {
        for (before in listOf(Rounds(), Rounds(held = true))) {
            assertEquals(before, before.night(until = after(11, 59)))
            assertEquals(before, before.night(after(0, 5), until = after(6)))
            assertEquals(before, before.night(until = after(48), watching = false))
            assertEquals(before, before.night(until = after(48), on = after(40)))
        }
        // Never closed so far, as after an update of the app.
        assertEquals(Rounds(), Rounds().ran(closed).opened(after(20), Instant.EPOCH, watching = true, exempt = false))
    }

    @Test
    fun `it survives saving`() {
        val rounds = Rounds(closed, listOf(after(4)), held = true, exempt = true)
        assertEquals(rounds, Json.decodeFromString<Rounds>(Json.encodeToString(rounds)))
    }
}

class WatchTest {
    private val now = Instant.parse("2027-01-10T12:00:00Z")
    private val transfer = Leg(Mode.TRANSFER, "Budapest", "BUD", at(2, 15), at(2, 15, 39), 14.0)
    private val news = mutableListOf<String>()
    private val asked = mutableListOf<String>()
    private var answer: suspend (SavedTrip) -> Recheck = { error("not expected") }
    private var kept = emptyList<SavedTrip>()

    private fun bus(minute: Int, fare: Double = 40.0) = Leg(Mode.BUS, "Zagreb", "Budapest Népliget", at(2, 7, minute), at(2, 12, 20), fare)
    private fun trip(minute: Int, fare: Double = 40.0) = Trip(listOf(bus(minute, fare), transfer, TO_BANEASA), 2)
    private fun saved(minute: Int, watched: Boolean = true, hoursAgo: Long? = 24) =
        SavedTrip("Zagreb → Bucharest", trip(minute), cabinBag = false, savedAt = now, checked = hoursAgo?.let { now - Duration.ofHours(it) }, watched = watched)
    private fun trips(vararg some: SavedTrip) = SavedTrips(some.toList(), { kept = it }) { trip, _ -> asked += trip.trip.depart.time(); answer(trip) }

    /** Each check comes a day after the one before. */
    private fun SavedTrips.watch(vararg fares: Double) = fares.map { fare ->
        news.clear()
        answer = { Recheck(trip(30, fare), null) }
        runBlocking { watch(false, now + Duration.ofDays((++days).toLong())) { _, text -> news += text } }
        news.toList()
    }
    private var days = 0

    @Test
    fun `a message says when the price has changed since you last saw it`() {
        val trips = trips(saved(30))
        // A little each day adds up. After a message, that price is the one you know.
        assertEquals(listOf(emptyList(), emptyList(), listOf("€119 now, was €114"), emptyList(), listOf("€111 now, was €119")), trips.watch(42.0, 44.4, 45.0, 45.0, 37.0))
        assertEquals(37.0, kept.single().trip.legs.first().fare)
        // Seeing it in the app counts, too.
        assertEquals(listOf(emptyList()), trips.watch(41.0))
        trips.show(now)
        assertEquals(listOf(emptyList(), listOf("€120 now, was €115")), trips.watch(45.0, 46.0))
    }

    @Test
    fun `a message says once when something isn't for sale any more`() {
        val trips = trips(saved(30))
        fun check(fare: Double, missing: Leg?): List<String> {
            news.clear()
            answer = { Recheck(trip(30, fare), null, missing) }
            runBlocking { trips.watch(false, now + Duration.ofDays((++days).toLong())) { trip, texts -> news += texts.map { "$it: ${trip.about().plain()}" } } }
            return news.toList()
        }
        assertEquals(listOf("Not for sale any more: Zagreb → Bucharest, Tue 2 Feb, the bus at 07:30"), check(40.0, bus(30)))
        assertEquals(emptyList(), check(40.0, bus(30)))
        assertEquals(listOf("For sale again, at €114: Zagreb → Bucharest, Tue 2 Feb"), check(40.0, null))
        assertEquals(emptyList(), check(40.0, null))
    }

    @Test
    fun `a message says once when an expected train is in the timetable`() {
        fun trip(minute: Int, expected: Boolean) = Trip(listOf(bus(minute).copy(mode = Mode.TRAIN, timesFrom = LocalDate.of(2027, 1, 12).takeIf { expected }), transfer, TO_BANEASA), 2)
        val trips = trips(SavedTrip("Zagreb → Bucharest", trip(30, true), cabinBag = false, savedAt = now, checked = now - Duration.ofHours(24), watched = true))
        fun check(trip: Trip, missing: Leg? = null): List<String> {
            news.clear()
            answer = { Recheck(trip, null, missing) }
            runBlocking { trips.watch(false, now + Duration.ofDays((++days).toLong())) { _, texts -> news += texts } }
            return news.toList()
        }
        assertEquals(emptyList(), check(trip(30, true)))
        assertEquals(listOf("The train at 07:30 is in the timetable now"), check(trip(30, false)))
        assertEquals(emptyList(), check(trip(30, false)))
        assertEquals(listOf("The train at 07:30 now leaves at 07:40"), check(trip(40, false)))
        assertEquals(listOf("Not in the timetable"), check(trip(30, true), trip(30, true).legs.first()))
        assertEquals("The train at 07:30 isn't in the timetable", kept.single().news(false).single().text)
        assertEquals("In the timetable again, at about €114", check(trip(40, false)).last())
    }

    @Test
    fun `a message says once when something is moved`() {
        val trips = trips(saved(30))
        fun check(minute: Int, fare: Double = 40.0): List<String> {
            news.clear()
            answer = { Recheck(trip(minute, fare), null) }
            runBlocking { trips.watch(false, now + Duration.ofDays((++days).toLong())) { _, texts -> news += texts } }
            return news.toList()
        }
        assertEquals(emptyList(), check(30))
        assertEquals(listOf("The bus at 07:30 now leaves at 07:40"), check(40))
        assertEquals(emptyList(), check(40))
        assertEquals(listOf("The bus at 07:40 now leaves at 07:35", "€124 now, was €114"), check(35, 50.0))
        assertEquals(listOf("The bus at 07:30 now leaves at 07:35", "Was €114 when you saved it"), kept.single().news(false).map { it.text })
    }

    @Test
    fun `a message says when there are fewer seats left at the price`() {
        val trips = trips(saved(30))
        fun check(seats: Seats?, fare: Double = 40.0): List<String> {
            news.clear()
            val again = trip(30, fare).let { it.copy(legs = it.legs.dropLast(1) + TO_BANEASA.copy(seats = seats)) }
            answer = { Recheck(again, null) }
            runBlocking { trips.watch(false, now + Duration.ofDays((++days).toLong())) { _, texts -> news += texts } }
            return news.toList()
        }
        assertEquals(emptyList(), check(null))
        assertEquals(listOf("Only 4 seats left at this price", "The flight at 18:00 then costs about €6 more each"), check(Seats(4, 6.0)))
        assertEquals(emptyList(), check(Seats(4, 6.0)))
        assertEquals(listOf("€124 now, was €114", "Only 2 seats left at this price", "That's for the flight at 18:00"), check(Seats(2), 50.0))
        assertEquals(emptyList(), check(Seats(3), 50.0) + check(null, 50.0))
        assertEquals(listOf("Only 1 seat left at this price", "So the flight at 18:00 costs about €8 more each"), check(Seats(1, 8.0), 50.0))
    }

    @Test
    fun `only watched trips are checked, once a day and until they leave`() = runBlocking {
        answer = { Recheck(it.trip, null) }
        val trips = trips(saved(10, watched = false), saved(20, hoursAgo = 17), saved(30, hoursAgo = 19), saved(40, hoursAgo = null))
        trips.watch(false, now) { _, text -> news += text }
        assertEquals(listOf("07:30", "07:40"), asked)
        assertEquals(listOf(24L, 17L, 0L, 0L), trips.all.map { Duration.between(it.checked, now).toHours() })
        asked.clear()
        trips.watch(false, at(2, 7, 35).toInstant()) { _, text -> news += text }
        assertEquals(listOf("07:40"), asked)
        assertEquals(emptyList(), news)
    }

    @Test
    fun `a trip that couldn't be checked keeps its price and its turn`() = runBlocking {
        val trips = trips(saved(10), saved(20), saved(30))
        answer = { if (it.trip.depart.minute == 10) throw SourceException("busy") else Recheck(trip(it.trip.depart.minute, 60.0), null) }
        trips.watch(false, now) { trip, texts -> news += texts.map { "${trip.trip.depart.time()} $it" } }
        assertEquals(listOf("07:20 €134 now, was €114", "07:30 €134 now, was €114"), news)
        assertEquals(saved(10), trips.all.first())
        // Without internet, there's no point in asking for the others.
        asked.clear()
        answer = { throw OfflineException() }
        assertTrue(trips.check(now) { true } is OfflineException)
        assertEquals(listOf("07:10"), asked)
    }

    @Test
    fun `a trip that's removed during the check stays removed, without a message`() = runBlocking {
        val trips = trips(saved(20), saved(30))
        answer = { trips.remove(it.key); Recheck(trip(20, 90.0), null) }
        trips.watch(false, now) { _, text -> news += text }
        assertEquals(emptyList(), news + kept)
    }

    @Test
    fun `the club discount counts in a message, too`() = runBlocking {
        val trips = trips(saved(30))
        answer = { Recheck(trip(30, 50.0), null) }
        trips.watch(true, now) { _, text -> news += text }
        assertEquals(listOf("€104 now, was €94"), news)
    }
}

/** Messages about searches. This one has the weekends of 5 and 12 February, where a trip costs what [prices] say. */
class SearchWatchTest {
    private val zagreb = Place("z", "Zagreb", "HR", 45.8, 16.0)
    private val form = Form(from = zagreb, to = Place("b", "Bucharest", "RO", 44.4, 26.1), start = "2027-02-05", end = "2027-02-14", weekendOnly = true, adults = 2)
    private val settings = Settings(form = form)
    private val first = form.toQuery(settings)!!.periods.first()
    private val second = form.toQuery(settings)!!.periods.last()
    private val start = Instant.parse("2027-01-10T12:00:00Z")
    private var today = LocalDate.of(2027, 1, 10)
    private var prices = mapOf<Period, Double?>()
    private var incomplete = false
    private val asked = mutableListOf<Period>()
    private val news = mutableListOf<String>()
    private var kept = emptyList<SeenSearch>()
    private var onAsk: () -> Unit = {}

    private fun trip(period: Period, fare: Double) = at(period.start.dayOfMonth + 1, 8).let { Trip(listOf(Leg(Mode.BUS, "Zagreb", "Bucharest", it, it.plusHours(9), fare)), 2) }
    private fun result(vararg some: Period) = Result(some.mapNotNull { p -> prices[p]?.let { trip(p, it) } }, emptyList(), incomplete = incomplete)
    private fun searches(vararg saved: SeenSearch) = SeenSearches(saved.toList(), { kept = it }, { today }) { q ->
        asked += q.start..q.end
        onAsk()
        result(*listOf(first, second).filter { it.start in q.start..q.end }.toTypedArray())
    }

    /** What the messages say on that day. */
    private fun SeenSearches.on(day: Long, one: Double?, other: Double?, settings: Settings = this@SearchWatchTest.settings): List<String> {
        prices = mapOf(first to one, second to other)
        news.clear()
        runBlocking { check(settings, start + Duration.ofDays(day)) { _, all -> news += all.map { it.text.plain() } } }
        return news.toList()
    }
    private fun SeenSearches.see(one: Double?, other: Double?, now: Instant = start) {
        prices = mapOf(first to one, second to other)
        saw(settings, first, result(first), last = false, now)
        saw(settings, second, result(second), last = true, now)
    }

    @Test
    fun `a message says when a weekend is cheaper than when you last looked`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        searches.watch(settings, true)
        assertEquals(emptyList(), searches.on(1, 123.0, 110.0))
        // Compared with what you saw, not with the day before.
        assertEquals(emptyList(), searches.on(2, 127.0, 92.0))
        assertEquals(listOf("12–14 Feb: €91, was €96", "5–7 Feb: €119, was €127"), searches.on(3, 119.0, 91.0))
        // After a message, that's the price you know.
        assertEquals(emptyList(), searches.on(4, 119.0, 88.0))
        assertEquals(listOf("12–14 Feb: €85, was €91", "5–7 Feb: €119, was €127"), searches.on(5, 119.0, 85.0))
        // Looking at a higher one counts as well.
        searches.see(140.0, 85.0, start + Duration.ofDays(6))
        assertEquals(listOf("5–7 Feb: €130, was €140"), searches.on(7, 130.0, 85.0))
    }

    @Test
    fun `a newer message repeats what still holds, until you look`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        searches.watch(settings, true)
        assertEquals(listOf("5–7 Feb: €119, was €127"), searches.on(1, 119.0, 96.0))
        assertEquals(listOf("12–14 Feb: €90, was €96"), searches.on(2, 125.0, 90.0))
        assertEquals(listOf("12–14 Feb: €90, was €96", "5–7 Feb: €110, was €119"), searches.on(3, 110.0, 90.0))
        searches.see(110.0, 90.0, start + Duration.ofDays(3))
        assertEquals(listOf("5–7 Feb: €100, was €110"), searches.on(4, 100.0, 90.0))
    }

    @Test
    fun `a weekend without any trip can get one`() {
        val searches = searches()
        searches.see(null, 96.0)
        searches.watch(settings, true)
        assertEquals(listOf("5–7 Feb: €150, there was no trip before"), searches.on(1, 150.0, null))
        assertEquals(listOf(150.0, 96.0), kept.single().lows.values.map { it.price })
    }

    @Test
    fun `only watched searches are done again, once a day and until they're over`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        assertEquals(emptyList(), searches.on(2, 50.0, 50.0))
        searches.watch(settings, true)
        // Looking at it yourself saves the phone the search.
        searches.see(127.0, 96.0, start + Duration.ofDays(2).minusHours(17))
        searches.on(2, 50.0, 50.0)
        assertEquals(emptyList(), asked)
        searches.on(3, 127.0, 96.0)
        assertEquals(listOf(first.start..second.endInclusive, first, second), asked)
        today = LocalDate.of(2027, 2, 15)
        searches.on(36, 50.0, 50.0)
        assertEquals(3, asked.size)
        searches.tidy(listOf(form))
        assertEquals(emptyList(), kept)
    }

    @Test
    fun `a search stays the same one when its first days are over`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        searches.watch(settings, true)
        today = LocalDate.of(2027, 2, 8)
        assertEquals(listOf("12–14 Feb: €80, was €96"), searches.on(29, 50.0, 80.0))
        assertEquals(true, searches[form.copy(start = "2027-02-08")]?.watched)
        assertNull(searches[form.copy(start = "2027-02-09")])
    }

    @Test
    fun `without an answer from every site, only a lower price counts`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        incomplete = true
        searches.see(130.0, 90.0)
        assertEquals(listOf(127.0, 90.0), kept.single().lows.values.map { it.price })
        searches.see(null, 90.0)
        assertEquals(127.0, kept.single().lows.values.first().price)
        searches.watch(settings, true)
        assertEquals(listOf("5–7 Feb: €100, was €127"), searches.on(1, 100.0, null))
    }

    @Test
    fun `prices with and without the club discount aren't compared`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        searches.watch(settings, true)
        val club = settings.copy(wizzClub = true)
        assertEquals(emptyList(), searches.on(1, 60.0, 60.0, club))
        assertEquals(listOf("5–7 Feb: €50, was €60"), searches.on(2, 50.0, 60.0, club))
        assertEquals(true to true, kept.single().let { it.watched to it.club })
    }

    @Test
    fun `a search that's turned off or fails in between stops there`() {
        val searches = searches()
        searches.see(127.0, 96.0)
        searches.watch(settings, true)
        onAsk = { if (asked.size == 2) searches.watch(settings, false) }
        assertEquals(emptyList(), searches.on(1, 50.0, 50.0))
        searches.watch(settings, true)
        asked.clear()
        onAsk = { if (asked.size == 3) throw SourceException("busy") }
        assertEquals(listOf("5–7 Feb: €50, was €127"), searches.on(1, 50.0, 50.0))
        // It has its turn again the next time, not only a day later.
        onAsk = {}
        assertEquals(listOf("5–7 Feb: €50, was €127", "12–14 Feb: €50, was €96"), searches.on(1, 50.0, 50.0))
        assertEquals(emptyList(), searches.on(1, 20.0, 20.0))
    }

    @Test
    fun `the price from before is shown for a day`() {
        val searches = searches()
        fun was(shown: Double, hours: Long) = searches[form]!!.lows.getValue(first.start.week).was(shown, start + Duration.ofHours(hours))
        searches.see(96.0, 96.0)
        assertNull(was(96.0, 0))
        searches.see(90.0, 96.0)
        assertEquals(listOf("was €96", "was €96", null), listOf(0L, 23L, 24L).map { was(90.2, it) })
        // The same search a little later doesn't make it go away.
        searches.see(90.3, 96.0, start.plusSeconds(3600))
        assertEquals("was €96", was(90.3, 2))
        // While the search goes on, another price may be on screen.
        assertNull(was(96.0, 2))
    }

    @Test
    fun `searches that are neither recent nor watched are forgotten, and the others survive saving`() {
        val searches = searches()
        searches.see(127.0, null)
        assertEquals(kept, Json.decodeFromString<List<SeenSearch>>(Json.encodeToString(kept)))
        searches.tidy(listOf(form))
        assertEquals(1, kept.size)
        searches.watch(settings, true)
        searches.tidy(emptyList())
        assertEquals("Zagreb → Bucharest, 2 adults", kept.single().form.about())
        searches.watch(settings, false)
        searches.tidy(emptyList())
        assertEquals(emptyList(), kept)
    }
}

class FormTest {
    private val today = LocalDate.of(2027, 3, 10)
    private val zagreb = Place("z", "Zagreb", "HR", 45.8, 16.0)

    @Test
    fun `an old search starts today, and moves on with its length once it is over`() {
        val old = Form(start = "2027-02-01", end = "2027-02-15").fromToday(today)
        assertEquals("2027-03-10" to "2027-03-24", old.start to old.end)
        val running = Form(start = "2027-03-01", end = "2027-03-31").fromToday(today)
        assertEquals("2027-03-10" to "2027-03-31", running.start to running.end)
        val ahead = Form(start = "2027-04-01", end = "2027-04-05")
        assertEquals(ahead, ahead.fromToday(today))
    }

    @Test
    fun `a search keeps its dates, also if they are the usual ones`() {
        val form = Form(from = zagreb, to = zagreb)
        assertTrue(listOf(form.start, form.end).all { "\"$it\"" in Json.encodeToString(form) })
    }

    @Test
    fun `no search without both cities`() {
        assertNull(Form(from = zagreb).toQuery(Settings()))
        assertEquals("Zagreb", Form(from = zagreb, to = zagreb).toQuery(Settings())?.origin?.name)
        assertEquals(listOf(Instant.MIN, Instant.EPOCH), Form(from = zagreb, to = zagreb).let { listOf(it.toQuery(Settings()), it.toQuery(Settings(), Instant.EPOCH)) }.map { it?.pricesSince })
        assertEquals(listOf(false, true), listOf(false, true).map { Form(from = zagreb, to = zagreb, avoidNight = it).toQuery(Settings())?.avoidNight })
        assertEquals(listOf(false, true), listOf(false, true).map { Form(from = zagreb, to = zagreb, cabinBag = it).toQuery(Settings())?.cabinBag })
        assertEquals(75L to 7.0, Form(from = zagreb, to = zagreb).toQuery(Settings(airportMinutes = 75, hourValue = 7f))?.let { it.airportMinutes to it.valuePerHour })
    }

    @Test
    fun `recent searches are unique, newest first, six at most`() {
        val searches = (1..8).map { Form(adults = it, start = "2027-04-01", end = "2027-04-05") }
        val settings = searches.fold(Settings()) { s, f -> s.remember(f) }.remember(searches[4])
        assertEquals(listOf(5, 8, 7, 6, 4, 3), settings.recent.map { it.adults })
        // It's still the same one when some of its days are over.
        val now = LocalDate.now()
        val old = Form(start = "${now.minusDays(3)}", end = "${now.plusDays(9)}")
        assertEquals(listOf(old.copy(start = "$now")), Settings(recent = listOf(old)).remember(old.fromToday()).recent)
    }

    @Test
    fun `settings survive saving, and settings from an older version still load`() {
        val settings = Settings(wizzClub = true, hourValue = 15f, form = Form(from = zagreb, weekendOnly = true))
        assertEquals(settings, Json.decodeFromString<Settings>(Json.encodeToString(settings)))
        assertTrue(Json.decodeFromString<Settings>("""{"wizzClub":true}""").wizzClub)
    }

    @Test
    fun `a ride to a small place is called what it is`() {
        fun part(number: String, from: String, to: String, start: Int, end: Int, vehicle: Mode?) = Segment("", number, "", "", from, to, at(1, start), at(1, end), vehicle = vehicle)
        fun ride(vararg parts: Segment) = Leg(Mode.TRAIN, parts.first().fromCity, parts.last().toCity, parts.first().depart, parts.last().arrive, 30.0, changes = parts.size - 1, segments = parts.toList())
        val fly = Leg(Mode.FLIGHT, "ZAG", "SZG", at(1, 8), at(1, 9), 50.0, "Ryanair")
        fun trip(ride: Leg) = Trip(listOf(fly, Leg(Mode.TRANSFER, "SZG", "Salzburg", at(1, 9, 30), at(1, 9, 40), 0.0), ride), 2, listOf(Stay("Salzburg", 0, Duration.ofMinutes(80), "AT")))
        val train = part("REX 3406", "Salzburg Hbf", "Obertraun", 11, 13, null)
        val bus = part("Bus 542", "Obertraun", "Hallstatt", 13, 14, Mode.BUS)
        val ferry = part("Ferry", "Hallstatt Bahnhof", "Hallstatt", 14, 15, Mode.FERRY)
        val taxi = part("Taxi", "Obertraun", "Hallstatt", 13, 14, Mode.TRANSFER)
        assertEquals(listOf("train", "bus", "bus", "ferry", "train", "bus"), listOf(listOf(train, bus), listOf(bus), listOf(bus, ferry), listOf(ferry), listOf(train, taxi), listOf(bus, taxi)).map { ride(*it.toTypedArray()).look.word() })
        val byBus = trip(ride(bus))
        assertEquals("Ryanair, then bus, via Salzburg", "${byBus.summary()}, ${byBus.route()}".plain())
        assertEquals("3 h 20 min until the bus", byBus.pauseBefore(2)!!.plain())
        val byFerry = trip(ride(part("M1", "Athens", "Piraeus", 11, 12, null), part("Ferry", "Piraeus", "Hydra", 12, 15, Mode.FERRY)))
        assertEquals("Ryanair, then ferry", byFerry.summary()) // that's most of it
        assertEquals("1 h 20 min until the train", byFerry.pauseBefore(2)!!.plain())
        assertEquals(listOf("Bus from Obertraun"), byBus.rideTexts().map { it.second })
        assertTrue(byBus.ticketsText()!!.startsWith("The bus and the flight are"))
        assertEquals("Or 1 ferry", byBus.othersText(listOf(trip(ride(ferry)))))
        assertEquals("Or 2 other buses and ferries", byBus.othersText(listOf(trip(ride(ferry)), byBus)))
        // A taxi is a part of the ride, but drawn like any other way.
        val late = trip(ride(train, taxi))
        assertEquals("Includes a taxi for the last part", late.taxiText())
        assertTrue(late.legs.last().taxiText()!!.startsWith("ZaBu knows no bus for the last part"))
        assertTrue("with the taxi" in late.legs.last().trainPriceText())
        assertEquals(listOf(Mode.FLIGHT, null, Mode.TRAIN, null), late.parts().map { it.mode })
        assertEquals(listOf(null, null), listOf(byBus.taxiText(), byBus.legs.last().taxiText()))
        fun byTaxi(hour: Int) = Trip(listOf(fly, Leg(Mode.TRANSFER, "SZG", "Hallstatt", at(1, hour), at(1, hour + 1), 95.0, TAXI)), 2).taxiText()
        assertEquals(listOf("Includes about €95 for a taxi at night", "Includes about €95 for a taxi"), listOf(byTaxi(2), byTaxi(15)))
    }
}
