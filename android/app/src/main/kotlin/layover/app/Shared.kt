package layover.app

import android.content.Context
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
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
    private val plan: (Boolean) -> Unit = { watch -> PriceWatch.schedule(app, watch) }
    private val isExempt = { app.isExempt }
    val cache = DiskCache(File(app.cacheDir, "answers"))
    private val http = Http(cache)
    val flixbus = FlixBus(http)
    private val kiwi = Kiwi(http)
    private val ryanair = Ryanair(http)

    /** Transitous wants a contact with every request, so there are no trains without one. */
    private val trains = BuildConfig.CONTACT.takeIf { it.isNotBlank() }?.let { Transitous(http, "ZaBu/${BuildConfig.VERSION_NAME} (+$it)") }
    val hasTrains = trains != null

    /** Also finds small places if it has trains. */
    suspend fun findCities(text: String) = layover.findCities(text, flixbus, trains)
    val planner = Planner(flixbus, kiwi, ryanair, trains)
    val rechecker = Rechecker(flixbus, kiwi, ryanair, trains)

    /** A debug build has another key, so Android wouldn't take a release for it. */
    val updates = Updates(app, http, repositoryAt(BuildConfig.CONTACT).takeUnless { BuildConfig.DEBUG })

    val trips: SavedTrips = SavedTrips(
        store.loadTrips(),
        save = { trips ->
            store.saveTrips(trips)
            schedule()
        },
        ask = { trip, since -> withContext(Dispatchers.Default) { rechecker.check(trip.first, trip.cabinBag, since) } },
    )

    val searches: SeenSearches = SeenSearches(
        store.loadSearches(),
        save = { searches ->
            store.saveSearches(searches)
            schedule()
        },
    ) { query -> withContext(Dispatchers.Default) { planner.search(query) } }

    /** Tells whether the phone holds the checks back while the app is closed. */
    var rounds by mutableStateOf(store.loadRounds())
        private set

    /** Whether the app is on screen. */
    var onScreen = false
        set(on) {
            field = on
            if (on) away?.cancel()
            val now = Instant.now()
            keep(if (on) rounds.opened(now, now - Duration.ofMillis(SystemClock.elapsedRealtime()), watching, isExempt()) else rounds.closed(now))
        }
    private var away: Job? = null

    init {
        // Android forgets it when someone force-stops the app.
        schedule()
    }

    private val watching: Boolean get() = trips.all.any { it.watched } || searches.all.any { it.watched }

    private fun schedule() = plan(watching)

    /** Android has started the check. */
    fun checkStarted() = keep(rounds.ran(Instant.now()))

    private fun keep(now: Rounds) {
        if (now == rounds) return
        rounds = now
        store.saveRounds(now)
    }

    /** Does this [search] only as long as the app isn't on screen, as two searches at once would be too much for Kiwi. */
    suspend fun whileAway(search: suspend () -> Unit) = coroutineScope {
        if (!onScreen) away = launch { search() }
    }

    companion object {
        private var shared: Shared? = null

        fun of(context: Context): Shared = shared ?: Shared(context.applicationContext).also { shared = it }
    }
}
