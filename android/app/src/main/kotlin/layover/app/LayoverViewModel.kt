package layover.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import layover.PRICES
import layover.Query
import layover.Result
import layover.SourceException
import layover.Step
import layover.Trip

/** A trip on its own screen, and when its prices were [checked]. [from] is set if it was opened from the saved ones. */
data class OpenTrip(val trip: Trip, val checked: ClosedRange<Instant>?, val from: SavedTrip? = null)

class LayoverViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val shared = Shared.of(app)
    private val store = shared.store
    private val cache = shared.cache
    private val planner = shared.planner
    private val trips = shared.trips
    private val messages = Messages(app)
    private var job: Job? = null
    private var query: Query? = null

    var settings by mutableStateOf(store.load())
        private set

    /** The current search, or null on the search screen. */
    var search by mutableStateOf<Search?>(null)
        private set
    val hasTrains = shared.hasTrains
    var searchCount = saved[COUNT] ?: 0
        private set(count) {
            field = count
            saved[COUNT] = count
        }
    private var opened by mutableStateOf<OpenTrip?>(null)

    /** A saved one always has its newest price. */
    val openTrip: OpenTrip? get() = opened?.let { open -> open.from?.let { trips[it.key] }?.opened() ?: open }

    /** The weekends or weeks of the search. */
    val periods: List<Period> get() = query?.periods.orEmpty()

    /** The one of the [periods] on screen, or null for all of them. */
    var period by mutableStateOf<Period?>(null)
        private set

    /** Closer searches of single [periods]. */
    var closer by mutableStateOf(emptyMap<Period, Search.Done>())
        private set
    private var looking: Job? = null

    /** In the order they leave. */
    val savedTrips: List<SavedTrip> get() = trips.all

    /** Whether the prices of the [savedTrips] are being checked. */
    var checking by mutableStateOf(false)
        private set

    /** Why they couldn't be checked the last time. */
    var checkProblem by mutableStateOf<String?>(null)
        private set
    private var checkingSaved: Job? = null

    /** The key of a trip to open as soon as it's found. */
    private var wanted: String? = null

    init {
        viewModelScope.launch(Dispatchers.IO) { cache.prune() }
        // Android can end the app in the background. The answers are saved, so the same search is quick.
        if (saved[SEARCHING] ?: false) settings.form.fromToday().toQuery(settings)?.let { query ->
            wanted = saved[TRIP]
            run(query, reopening = true)
            query.periods.find { it.start.toString() == saved[PERIOD] }?.let(::open)
        } else saved.get<String>(SAVED_TRIP)?.let { trips[it] }?.let(::open)
    }

    fun change(update: Settings.() -> Settings) {
        settings = settings.update()
        store.save(settings)
    }

    fun edit(update: Form.() -> Form) = change { copy(form = form.update()) }

    suspend fun findCities(text: String) = shared.flixbus.findCities(text)

    fun start(form: Form = settings.form) {
        val current = form.fromToday()
        val query = current.toQuery(settings) ?: return
        change { remember(current) }
        close()
        closePeriod()
        closer = emptyMap()
        searchCount++
        run(query)
    }

    /** Checks all prices on screen again. Until that's done, the trips stay as they are. */
    fun refresh() {
        val before = search as? Search.Done ?: return
        period?.let { return look(it, refresh = true) }
        run(settings.form.fromToday().toQuery(settings, pricesSince = Instant.now()) ?: return, before)
    }

    /** [before] stays on screen during the search. When [reopening], the periods that had been checked again are, too. */
    private fun run(query: Query, before: Search.Done? = null, reopening: Boolean = false) {
        this.query = query
        saved[SEARCHING] = true
        search = before?.copy(refreshing = true) ?: Search.Running(Step.CITIES)
        job?.cancel()
        checkingSaved?.cancel() // two searches at once would be too much for Kiwi
        job = viewModelScope.launch {
            search = try {
                val whole = query.start..query.end
                val current = if (before != null) query else query.copy(pricesSince = checkedAgain(query, whole) ?: query.pricesSince)
                this@LayoverViewModel.query = current
                val since = if (reopening) query.periods.mapNotNull { period -> checkedAgain(query, period)?.let { period to it } }.toMap() else emptyMap()
                var result = withContext(Dispatchers.Default) {
                    planner.search(
                        current,
                        onStep = { step -> launch(Dispatchers.Main) { if (search is Search.Running) search = Search.Running(step) } },
                        onPartial = { all, next ->
                            val found = all.without(all.outdated(since))
                            launch(Dispatchers.Main) { if (before == null && reopened(found)) search = Search.Done(found, next) }
                        },
                    )
                }
                if (before != null) {
                    remember(query, whole, query.pricesSince)
                    // Those prices are older now.
                    closer = emptyMap()
                    period?.let(::look)
                }
                for (period in result.outdated(since)) {
                    // The answers are saved, so this is quick.
                    val newer = try { searchOnly(period, current, since.getValue(period)) } catch (_: SourceException) { continue }
                    closer += period to Search.Done(newer)
                    result = result.without(period)
                }
                val done = Search.Done(result)
                update(done.with(closer, period).result, last = period == null || isSearched(period))
                done
            } catch (e: SourceException) {
                if (before == null) closePeriod()
                val problem = "The prices couldn't be checked again. ${e.advice()}"
                before?.copy(result = before.result.noting(problem)) ?: Search.Failed(e.advice())
            }
        }
    }

    /** Shows only the trips of one of the [periods] and searches it alone, which can find more. */
    fun open(period: Period) {
        this.period = period
        saved[PERIOD] = period.start.toString()
        if (!isSearched(period)) look(period)
    }

    private fun isSearched(period: Period?) = closer[period]?.let { it.finished && !it.failed } ?: false

    /** Prices from before [since] are asked for again. */
    private suspend fun searchOnly(period: Period, all: Query, since: Instant, onPartial: (Result, Step) -> Unit = { _, _ -> }): Result = withContext(Dispatchers.Default) {
        planner.search(all.only(period).copy(now = Instant.now(), pricesSince = since), onPartial = { found, next -> launch(Dispatchers.Main) { onPartial(found, next) } })
    }

    /** When all prices of a [period] were last checked again. That's kept as long as the prices are, also for the next search. */
    private suspend fun checkedAgain(query: Query, period: Period): Instant? =
        withContext(Dispatchers.IO) { cache.get(query.key(period), PRICES)?.let { Instant.parse(it.text) } }

    private suspend fun remember(query: Query, period: Period, time: Instant) {
        withContext(Dispatchers.IO) { cache.put(query.key(period), time.toString(), PRICES) }
    }

    /** Names the prices of a [period], whatever else the search is about. */
    private fun Query.key(period: Period) = "checked again ${origin.id} ${destination.id} ${period.start} ${period.endInclusive} $adults $cabinBag"

    /** With [refresh], all prices of the [period] are checked again. */
    private fun look(period: Period, refresh: Boolean = false) {
        val before = closer[period]?.let { if (it.failed) it.result.copy(notes = emptyList()) else it.result } ?: Result(emptyList(), emptyList())
        closer += period to Search.Done(before, Step.CITIES, refresh)
        looking?.cancel()
        looking = viewModelScope.launch {
            job?.join() // two searches at once would be too much for Kiwi
            if (isSearched(period)) return@launch // by the main search, when reopening
            val all = query ?: return@launch
            val since = if (refresh) Instant.now() else checkedAgain(all, period)
            // Then the main search has older prices for the same trips.
            val newer = since != null && (search as? Search.Done)?.result?.outdated(mapOf(period to since))?.isNotEmpty() == true
            val done = try {
                val result = searchOnly(period, all, if (newer) since else all.pricesSince) { found, next -> if (!refresh && reopened(found)) closer += period to Search.Done(found, next) }
                if (refresh) remember(all, period, since!!)
                if (newer) (search as? Search.Done)?.let { search = it.copy(result = it.result.without(period)) }
                update((search as? Search.Done)?.let { it.result.only(period) + result } ?: result, last = true)
                Search.Done(result)
            } catch (e: SourceException) {
                Search.Done(before.noting(if (refresh) "The prices couldn't be checked again. ${e.advice()}" else "A closer search didn't work. ${e.advice()}"), failed = true)
            }
            closer += period to done
        }
    }

    private fun Result.noting(problem: String) = copy(notes = (notes + problem).distinct())

    /** Opens the [wanted] trip if it's there. Says whether there's none left to wait for. */
    private fun reopened(result: Result): Boolean {
        (result.trips + result.tight).find { it.key() == wanted }?.let {
            opened = OpenTrip(it, result.checked)
            wanted = null
        }
        return wanted == null
    }

    /** Shows the new price of an open trip. After the [last] search, there's no trip to wait for any more. */
    private fun update(result: Result, last: Boolean) {
        openTrip?.let { wanted = it.trip.key() }
        reopened(result)
        if (!last) return
        wanted = null
        if (openTrip == null) saved.remove<String>(TRIP) // it's gone
    }

    fun open(trip: Trip, checked: ClosedRange<Instant>?) {
        opened = OpenTrip(trip, checked)
        saved[TRIP] = trip.key()
        saved.remove<String>(SAVED_TRIP)
    }

    fun open(trip: SavedTrip) {
        opened = trip.opened()
        saved[SAVED_TRIP] = trip.key
        saved.remove<String>(TRIP)
    }

    /** Opens the saved trip with this key, from a message about it. */
    fun openSaved(key: String) {
        open(trips[key] ?: return)
        askAgain(Instant.now() - SavedTrips.RECENT)
    }

    private fun SavedTrip.opened() = OpenTrip(trip, checked?.let { it..it }, this)

    private fun close() {
        opened = null
        wanted = null
        saved.remove<String>(TRIP)
        saved.remove<String>(SAVED_TRIP)
    }

    /** The saved trip that is the same as the [open] one. */
    fun savedAs(open: OpenTrip): SavedTrip? = (open.from?.key ?: open.trip.savedKey(settings.form.cabinBag)).let { key -> savedTrips.find { it.key == key } }

    /** Saves the open trip, or removes it from the saved ones. */
    fun toggleSaved() {
        val open = openTrip ?: return
        val same = savedAs(open)
        opened = open // with its newest price, which goes from the list with it
        // One that was only just removed comes back with the price it was first saved with.
        if (same != null) trips.remove(same.key)
        else trips.add(open.from ?: SavedTrip(settings.form.route, open.trip, settings.form.cabinBag, Instant.now(), open.checked?.start))
    }

    /** Whether to send a message when the price of the open trip, which is a saved one, changes. */
    fun watch(on: Boolean) {
        val trip = openTrip?.let(::savedAs) ?: return
        trips.change(trip.key) { copy(watched = on, known = null) }
    }

    /** The saved trips are on screen. Finds out what they cost now: [all] of them, or only those that weren't checked in the last hour. */
    fun checkSaved(all: Boolean = false) {
        val now = Instant.now()
        trips.show(now)
        messages.clear()
        askAgain(if (all) now else now - SavedTrips.RECENT)
    }

    /** Prices of saved trips from before [since] are asked for again. */
    private fun askAgain(since: Instant) {
        val now = Instant.now()
        if (savedTrips.none { it.isDue(now, since) } || checkingSaved?.isActive == true) return
        checkingSaved = viewModelScope.launch {
            checking = true
            checkProblem = null
            try {
                checkProblem = trips.check(since) { it.isDue(now, since) }?.advice()
            } finally {
                checking = false
            }
        }
    }

    private fun closePeriod() {
        looking?.cancel()
        period = null
        saved.remove<String>(PERIOD)
    }

    fun back() {
        when {
            openTrip != null -> close()
            period != null -> closePeriod()
            else -> {
                job?.cancel()
                search = null
                saved[SEARCHING] = false
                close()
            }
        }
    }

    private companion object {
        // What to bring back after Android ended the app in the background.
        const val SEARCHING = "searching"
        const val PERIOD = "period"
        const val TRIP = "trip"
        const val SAVED_TRIP = "savedTrip"
        const val COUNT = "count"
    }
}
