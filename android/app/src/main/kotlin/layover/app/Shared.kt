package layover.app

import android.content.Context
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import layover.DiskCache
import layover.FlixBus
import layover.Http
import layover.Kiwi
import layover.Planner
import layover.Rechecker
import layover.Ryanair
import layover.Transitous

/** What the screens and [PriceWatch] both use. Only for the main thread. */
class Shared private constructor(app: Context) {
    val store = Store(app)
    val cache = DiskCache(File(app.cacheDir, "answers"))
    private val http = Http(cache)
    val flixbus = FlixBus(http)
    private val kiwi = Kiwi(http)
    private val ryanair = Ryanair(http)

    /** Transitous wants a contact with every request, so there are no trains without one. */
    private val trains = BuildConfig.CONTACT.takeIf { it.isNotBlank() }?.let { Transitous(http, "Zagreb2Bucharest/${BuildConfig.VERSION_NAME} (+$it)") }
    val hasTrains = trains != null
    val planner = Planner(flixbus, kiwi, ryanair, trains)
    private val rechecker = Rechecker(flixbus, kiwi, ryanair)

    val trips = SavedTrips(
        store.loadTrips(),
        save = { trips ->
            store.saveTrips(trips)
            PriceWatch.schedule(app, trips)
        },
        ask = { trip, since -> withContext(Dispatchers.Default) { rechecker.check(trip.first, trip.cabinBag, since) } },
    )

    init {
        // Android forgets it when someone force-stops the app.
        PriceWatch.schedule(app, trips.all)
    }

    companion object {
        private var shared: Shared? = null

        fun of(context: Context): Shared = shared ?: Shared(context.applicationContext).also { shared = it }
    }
}
