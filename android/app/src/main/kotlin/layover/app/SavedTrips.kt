package layover.app

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import layover.OfflineException
import layover.Recheck
import layover.SourceException

/**
 * The saved trips, for the screens and for [PriceWatch], which can run at the same time. Only for the main thread.
 * [ask] finds out what a trip costs, where prices from before that moment have to be asked for again.
 */
class SavedTrips(saved: List<SavedTrip>, private val save: (List<SavedTrip>) -> Unit, private val ask: suspend (SavedTrip, Instant) -> Recheck) {
    /** In the order they leave. */
    var all by mutableStateOf(saved)
        private set
    private val turn = Mutex()

    operator fun get(key: String): SavedTrip? = all.find { it.key == key }

    fun add(trip: SavedTrip) = put(all + trip)

    fun remove(key: String) = put(all.filter { it.key != key })

    fun change(key: String, update: SavedTrip.() -> SavedTrip) = put(all.map { if (it.key == key) it.update() else it })

    private fun put(trips: List<SavedTrip>) {
        all = trips.sortedBy { it.trip.depart }
        save(all)
    }

    /** The prices are on screen now, so there's nothing left to tell about them. Trips that are over go from the list. */
    fun show(now: Instant) {
        val shown = all.filter { !it.isOver(now) }.map { it.copy(known = null) }
        if (shown != all) put(shown)
    }

    /** Asks for the prices of the trips that are [due], to show them. Returns the last problem, if there was one. */
    suspend fun check(since: Instant, due: (SavedTrip) -> Boolean): SourceException? =
        each(since, due) { before, again -> before.with(again, Instant.now()).copy(known = null) }

    /**
     * Asks for the prices of the watched trips that weren't checked for [DAILY]. Then it can [tell] what's new about them
     * since you last saw them. A trip that couldn't be checked has its turn the next time.
     */
    suspend fun watch(club: Boolean, now: Instant, tell: (SavedTrip, List<String>) -> Unit) {
        each(now - RECENT, { it.watched && it.isDue(now, now - DAILY) }) { before, again ->
            val after = before.with(again, now).copy(known = before.known ?: before.trip)
            val news = after.newsSince(before, club)
            if (news.isEmpty()) after else after.copy(known = null).also { tell(it, news) }
        }
    }

    private suspend fun each(since: Instant, due: (SavedTrip) -> Boolean, update: (SavedTrip, Recheck) -> SavedTrip): SourceException? = turn.withLock {
        var problem: SourceException? = null
        for (trip in all.filter(due)) {
            try {
                val again = ask(trip, since)
                val before = get(trip.key) ?: continue // it was removed in the meantime
                val after = update(before, again)
                change(trip.key) { after }
            } catch (e: SourceException) {
                problem = e
                if (e is OfflineException) break
            }
        }
        problem
    }

    companion object {
        /** Prices this new needn't be checked again just because the app was opened. */
        val RECENT: Duration = Duration.ofHours(1)

        /** A bit less than a day, because Android decides when exactly the check runs. */
        val DAILY: Duration = Duration.ofHours(18)
    }
}
