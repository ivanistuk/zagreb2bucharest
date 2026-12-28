package layover.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.io.File
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import layover.DiskCache
import layover.FlixBus
import layover.Http
import layover.Kiwi
import layover.Planner
import layover.Query
import layover.Result
import layover.Ryanair
import layover.SourceException
import layover.Step
import layover.Transitous
import layover.Trip

sealed interface Search {
    data class Running(val step: Step) : Search
    /** [next] is what the search is still looking for. While [refreshing], the prices are being checked again. */
    data class Done(val result: Result, val next: Step? = null, val refreshing: Boolean = false) : Search
    data class Failed(val message: String) : Search
}

/** A trip on its own screen, and when its prices were [checked]. */
data class OpenTrip(val trip: Trip, val checked: ClosedRange<Instant>?)

class LayoverViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val store = Store(app)
    private val cache = DiskCache(File(app.cacheDir, "answers"))
    private val http = Http(cache)
    private val flixbus = FlixBus(http)
    /** Transitous wants a contact with every request, so there are no trains without one. */
    private val trains = BuildConfig.CONTACT.takeIf { it.isNotBlank() }?.let { Transitous(http, "Zagreb2Bucharest/${BuildConfig.VERSION_NAME} (+$it)") }
    private val planner = Planner(flixbus, Kiwi(http), Ryanair(http), trains)
    private var job: Job? = null

    var settings by mutableStateOf(store.load())
        private set

    /** The current search, or null on the search screen. */
    var search by mutableStateOf<Search?>(null)
        private set
    val hasTrains = trains != null
    var searchCount = saved[COUNT] ?: 0
        private set(count) {
            field = count
            saved[COUNT] = count
        }
    var openTrip by mutableStateOf<OpenTrip?>(null)
        private set

    init {
        viewModelScope.launch(Dispatchers.IO) { cache.prune() }
        // Android can end the app in the background. The answers are saved, so the same search is quick.
        if (saved[SEARCHING] ?: false) settings.form.fromToday().toQuery(settings.hourValue)?.let { run(it, reopen = saved[TRIP]) }
    }

    fun change(update: Settings.() -> Settings) {
        settings = settings.update()
        store.save(settings)
    }

    fun edit(update: Form.() -> Form) = change { copy(form = form.update()) }

    suspend fun findCities(text: String) = flixbus.findCities(text)

    fun start(form: Form = settings.form) {
        val current = form.fromToday()
        val query = current.toQuery(settings.hourValue) ?: return
        change { remember(current) }
        close()
        searchCount++
        run(query)
    }

    /** Checks all prices again. Until that's done, the trips stay as they are. */
    fun refresh() {
        val before = search as? Search.Done ?: return
        run(settings.form.fromToday().toQuery(settings.hourValue, pricesSince = Instant.now()) ?: return, before)
    }

    /** [before] stays on screen during the search. [reopen] is the key of a trip to open as soon as it's found. */
    private fun run(query: Query, before: Search.Done? = null, reopen: String? = null) {
        var wanted = reopen
        /** Whether there's no trip left to wait for. */
        fun reopened(result: Result): Boolean {
            result.trips.find { it.key() == wanted }?.let {
                openTrip = OpenTrip(it, result.checked)
                wanted = null
            }
            return wanted == null
        }
        saved[SEARCHING] = true
        search = before?.copy(refreshing = true) ?: Search.Running(Step.CITIES)
        job?.cancel()
        job = viewModelScope.launch {
            search = try {
                val result = withContext(Dispatchers.Default) {
                    planner.search(
                        query,
                        onStep = { step -> launch(Dispatchers.Main) { if (search is Search.Running) search = Search.Running(step) } },
                        onPartial = { found, next -> launch(Dispatchers.Main) { if (before == null && reopened(found)) search = Search.Done(found, next) } },
                    )
                }
                openTrip?.let { open -> wanted = open.trip.key() }
                reopened(result)
                if (openTrip == null) saved.remove<String>(TRIP) // it's gone
                Search.Done(result)
            } catch (e: SourceException) {
                val problem = "The prices couldn't be checked again. ${e.advice()}"
                before?.copy(result = before.result.let { it.copy(notes = (it.notes + problem).distinct()) }) ?: Search.Failed(e.advice())
            }
        }
    }

    fun open(trip: Trip) {
        openTrip = OpenTrip(trip, (search as? Search.Done)?.result?.checked)
        saved[TRIP] = trip.key()
    }

    private fun close() {
        openTrip = null
        saved.remove<String>(TRIP)
    }

    fun back() {
        if (openTrip != null) {
            close()
        } else {
            job?.cancel()
            search = null
            saved[SEARCHING] = false
            saved.remove<String>(TRIP)
        }
    }

    /** What to bring back after Android ended the app in the background. */
    private companion object {
        const val SEARCHING = "searching"
        const val TRIP = "trip"
        const val COUNT = "count"
    }
}
