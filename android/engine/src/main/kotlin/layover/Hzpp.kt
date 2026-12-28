package layover

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * One-way 2nd class fares for trains from Croatia, as the Croatian railway HŽPP publishes them
 * on a page for each city. They have to be updated by hand: compare each page with [ROUTES],
 * then change [CHECKED], and [LAST_DAY] once there's a new timetable.
 */
internal object Hzpp {
    private val CHECKED = LocalDate.of(2026, 12, 28)

    /** The timetable changes after this day, and the fares may too. */
    private val LAST_DAY = LocalDate.of(2027, 12, 11)

    private const val EARLY_DAYS = 3
    private const val CITY_KM = 10.0

    private val ZAGREB = Place(45.805, 15.979)
    private val RIJEKA = Place(45.330, 14.431)
    private val LJUBLJANA = Place(46.058, 14.511)
    private val TO_LJUBLJANA = listOf(9.0, 15.2, 20.2, 25.3, 30.3)

    private val ROUTES = listOf(
        Route("ljubljana", ZAGREB, LJUBLJANA, TO_LJUBLJANA),
        Route("ljubljana", RIJEKA, LJUBLJANA, TO_LJUBLJANA),
        Route("maribor", ZAGREB, Place(46.562, 15.657), listOf(12.0, 24.0, 35.2, 44.0, 52.8), mostChanges = 1),
        Route("hungary", ZAGREB, Place(47.500, 19.040), listOf(30.6)), // Budapest
        Route("graz", ZAGREB, Place(47.073, 15.416), listOf(22.8), late = listOf(24.2)),
        Route("villach", ZAGREB, Place(46.618, 13.848), listOf(21.2), late = listOf(22.2)),
        Route("salzburg", ZAGREB, Place(47.813, 13.046), listOf(41.7), late = listOf(47.5)),
        Route("vienna", ZAGREB, Place(48.185, 16.376), listOf(45.6), late = listOf(52.2)),
        Route("munich-2", ZAGREB, Place(48.140, 11.558), listOf(54.4), late = listOf(66.5)),
    )

    /** The route that joins two cities, in either direction. */
    fun route(a: City, b: City): Route? = ROUTES.find { it.joins(a, b) || it.joins(b, a) }

    /** A [ride] whose price came from here, at what it costs [today]. Any other stays as it is. */
    fun again(ride: Leg, adults: Int, today: LocalDate): Leg {
        val route = ROUTES.find { it.url == ride.url && ride.tariff != null } ?: return ride
        val day = ride.depart.toLocalDate()
        return ride.copy(fare = route.price(adults, day, today), tariff = route.tariff(day, today))
    }

    class Place(val lat: Double, val lon: Double) {
        fun isIn(city: City) = distanceKm(lat, lon, city.lat, city.lon) <= CITY_KM
    }

    /**
     * [early] holds the price for one person, for two together and so on. With a [late] price, that one is for
     * those who buy less than [EARLY_DAYS] ahead. The trips on the [page] have at most [mostChanges].
     */
    class Route(
        page: String, private val from: Place, private val to: Place,
        private val early: List<Double>, private val late: List<Double>? = null, private val mostChanges: Int = 0,
    ) {
        val url = "https://hzpp.hr/en/international/$page"

        fun joins(a: City, b: City) = from.isIn(a) && to.isIn(b)

        /** For the whole party. Also a fair guess for the way back and for trains that aren't on the page. */
        fun price(adults: Int, day: LocalDate, today: LocalDate): Double =
            total(if (late == null || daysAhead(day, today) >= EARLY_DAYS) early else late, adults)

        /** What it takes to get that price on this [ride] with [changes] on the way, or null if HŽPP may not sell it for that. */
        fun tariff(ride: Leg, origin: City, changes: Int, today: LocalDate): Tariff? {
            // Trains through the night have fares of their own.
            val listed = from.isIn(origin) && changes <= mostChanges && nightsBetween(ride.depart, ride.arrive) == 0
            return if (listed) tariff(ride.depart.toLocalDate(), today) else null
        }

        fun tariff(day: LocalDate, today: LocalDate): Tariff? {
            val ahead = daysAhead(day, today)
            val needed = if (late == null) 0 else if (ahead >= EARLY_DAYS) EARLY_DAYS else 1
            return Tariff(CHECKED, needed).takeIf { ahead >= needed && day <= LAST_DAY }
        }

        private fun daysAhead(day: LocalDate, today: LocalDate) = ChronoUnit.DAYS.between(today, day)

        /** A party too big for one group ticket buys several. */
        private fun total(prices: List<Double>, adults: Int): Double =
            if (adults <= prices.size) prices[adults - 1] else prices.last() + total(prices, adults - prices.size)
    }
}
