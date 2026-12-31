package layover.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import java.time.Instant
import java.time.LocalDate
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
import layover.week

/** A trip on its own screen, and when its prices were [checked]. [from] is set if it was opened from the saved ones. */
data class OpenTrip(val trip: Trip, val checked: ClosedRange<Instant>?, val from: SavedTrip? = null)

class LayoverViewModel(app: Application, private val saved: SavedStateHandle) : AndroidViewModel(app) {
    private val shared = Shared.of(app)
    private val store = shared.store
    private val cache = shared.cache
    private val planner = shared.planner
    private val trips = shared.trips
    private val searches = shared.searches
    private val messages = Messages(app)
    val updates = shared.updates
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

    /** What the [periods] are called. */
    val unit: String get() = if (settings.form.weekendOnly) "weekend" else "week"

    /** The one of the [periods] on screen, or null for all of them. */
    var period by mutableStateOf<Period?>(null)
        private set

    /** Closer searches of single [periods]. */
    var closer by mutableStateOf(emptyMap<Period, Search.Done>())
        private set
    private var looking: Job? = null

    /** The one of the [periods] that is being searched closely. */
    var lookingAt by mutableStateOf<Period?>(null)
        private set

    /** The [periods] to search closely without being asked, after the search of all of them. */
    var looks by mutableStateOf(emptyList<Period>())
        private set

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

    /** The searches that the phone does again by itself. */
    val watchedSearches: List<Form> get() = searches.all.filter { it.watched }.map { it.form }

    /** The search on screen as you last saw it, if its prices can be compared. */
    val seen: SeenSearch? get() = searches[settings.form]?.takeIf { it.fits(settings) }
    val isWatched: Boolean get() = searches[settings.form]?.watched ?: false

    /** Whether to send a message when a weekend or week of the search on screen gets cheaper. */
    fun watchSearch(on: Boolean) = searches.watch(settings, on)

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
        searches.tidy(settings.recent)
        messages.clear(current)
        close()
        closePeriod()
        closer = emptyMap()
        looks = emptyList()
        counted.clear()
        searchCount++
        run(query)
    }

    /** Checks all prices on screen again. Until that's done, the trips stay as they are. */
    fun refresh() {
        val before = search as? Search.Done ?: return
        period?.let { return lookAround(it, refresh = true) }
        run(settings.form.fromToday().toQuery(settings, pricesSince = Instant.now()) ?: return, before)
    }

    /** [before] stays on screen during the search. When [reopening], the periods that had been checked again are, too. */
    private fun run(query: Query, before: Search.Done? = null, reopening: Boolean = false) {
        this.query = query
        saved[SEARCHING] = true
        search = before?.copy(refreshing = true) ?: Search.Running(Step.CITIES)
        job?.cancel()
        stopLooking()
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
                    closer = emptyMap() // those prices are older now
                }
                for (period in result.outdated(since)) {
                    // The answers are saved, so this is quick.
                    val newer = try { searchOnly(period, current, since.getValue(period)) } catch (_: SourceException) { continue }
                    closer += period to Search.Done(newer)
                    result = result.without(period)
                }
                looks = result.worthALook(query.periods, settings.wizzClub, tripDay)
                if (looking?.isActive != true) lookAround(period)
                val done = Search.Done(result)
                query.periods.singleOrNull()?.let { searches.saw(settings, it, result, last = true) }
                update(done.with(closer, period).result)
                done
            } catch (e: SourceException) {
                if (before == null) {
                    closePeriod()
                    stopLooking()
                }
                val problem = "The prices couldn't be checked again. ${e.advice()}"
                before?.copy(result = before.result.noting(problem)) ?: Search.Failed(e.advice())
            }
        }
    }

    /** Shows only the trips of one of the [periods]. If it hasn't been searched closely, that's next. */
    fun open(period: Period) {
        this.period = period
        saved[PERIOD] = period.start.toString()
        if (!isSearched(period) && period != lookingAt) lookAround(period)
    }

    fun isSearched(period: Period): Boolean = closer[period]?.let { it.finished && !it.failed } ?: false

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

    /** Searches the [first] of the periods closely, and then all [looks]. Each one alone can find more trips than all at once. */
    private fun lookAround(first: Period?, refresh: Boolean = false) {
        stopLooking()
        val next = first?.takeIf { refresh || !isSearched(it) }
        next?.let { prepare(it, refresh) }
        looking = viewModelScope.launch {
            job?.join() // two searches at once would be too much for Kiwi
            // Without an answer to one, there's no point in asking for the others.
            if (next != null && !look(next, refresh)) return@launch
            while (true) if (!look(looks.find { !isSearched(it) } ?: break)) break
        }
    }

    private fun stopLooking() {
        looking?.cancel()
        lookingAt?.let { closer -= it }
        lookingAt = null
    }

    /** Shows that a closer search of the [period] is on its way. */
    private fun prepare(period: Period, refresh: Boolean) {
        val before = closer[period]?.let { if (it.failed) it.result.copy(notes = emptyList()) else it.result } ?: Result(emptyList(), emptyList())
        closer += period to Search.Done(before, Step.CITIES, refresh)
        lookingAt = period
    }

    /** Searches one [period] alone. With [refresh], all its prices are checked again. Says whether that worked. */
    private suspend fun look(period: Period, refresh: Boolean = false): Boolean {
        val all = query ?: return false
        if (!refresh && isSearched(period)) { // by the main search, when reopening
            lookingAt = null
            return true
        }
        prepare(period, refresh)
        val before = closer.getValue(period).result
        val since = if (refresh) Instant.now() else checkedAgain(all, period)
        // Then the main search has older prices for the same trips.
        val newer = since != null && (search as? Search.Done)?.result?.outdated(mapOf(period to since))?.isNotEmpty() == true
        val done = try {
            val result = searchOnly(period, all, if (newer) since else all.pricesSince) { found, next ->
                // In the whole list, trips are only added once at the end, so that it doesn't change all the time.
                if (!refresh && this.period == period && reopened(found)) closer += period to Search.Done(found, next)
            }
            if (refresh) remember(all, period, since!!)
            if (newer) (search as? Search.Done)?.let { search = it.copy(result = it.result.without(period)) }
            Search.Done(result)
        } catch (e: SourceException) {
            Search.Done(before.noting(if (refresh) "The prices couldn't be checked again. ${e.advice()}" else "A closer search didn't work. ${e.advice()}"), failed = true)
        }
        closer += period to done
        lookingAt = null
        if (done.failed) return false
        val shown = (search as? Search.Done)?.let { it.result.only(period) + done.result } ?: done.result
        searches.saw(settings, period, shown.copy(incomplete = done.result.incomplete), last = looks.all(::isSearched))
        update(shown)
        return true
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

    /** The day that the open or [wanted] trip leaves. */
    private val tripDay: LocalDate? get() = openTrip?.trip?.depart?.toLocalDate() ?: saved.get<String>(TRIP_DAY)?.takeIf { wanted != null }?.let(LocalDate::parse)

    /** Shows the new price of an open trip. After the last search of its day, there's no trip to wait for any more. */
    private fun update(result: Result) {
        val day = tripDay
        openTrip?.takeIf { it.from == null }?.let { wanted = it.trip.key() }
        reopened(result)
        if (day != null && (looks + listOfNotNull(period)).any { day in it && !isSearched(it) }) return
        wanted = null
        if (openTrip == null) saved.remove<String>(TRIP) // it's gone
    }

    fun open(trip: Trip, checked: ClosedRange<Instant>?) {
        opened = OpenTrip(trip, checked)
        saved[TRIP] = trip.key()
        saved[TRIP_DAY] = trip.depart.toLocalDate().toString()
        wanted = null
        saved.remove<String>(SAVED_TRIP)
    }

    fun open(trip: SavedTrip) {
        opened = trip.opened()
        saved[SAVED_TRIP] = trip.key
        saved.remove<String>(TRIP)
        wanted = null
    }

    /** Opens the saved trip with this key, from a message about it. */
    fun openSaved(key: String) {
        open(trips[key] ?: return)
        askAgain(Instant.now() - SavedTrips.RECENT)
    }

    /** Opens the search for what else there is around the day of a saved [trip], and keeps it for the next time. If its cities aren't known, they're looked up first. */
    suspend fun openAround(trip: SavedTrip) {
        val around = trip.searchAround(settings)
        val form = if (around.from != null) around else trip.ends(::findCities)?.let { (from, to) -> around.copy(from = from, to = to) } ?: throw SourceException("The cities weren't found")
        if (trip.search == null) trips.change(trip.key) { copy(search = form) }
        openSearch(form, trip.trip.depart.toLocalDate().week)
    }

    /** Opens a search from a message about it or from a saved trip, at the weekend or week with this Monday if there's one. */
    fun openSearch(form: Form, week: LocalDate?) {
        start(form)
        if (periods.size > 1) periods.find { it.start.week == week }?.let(::open)
    }

    private fun SavedTrip.opened() = OpenTrip(trip, checked?.let { it..it }, this)

    private fun close() {
        opened = null
        wanted = null
        saved.remove<String>(TRIP)
        saved.remove<String>(SAVED_TRIP)
    }

    /** The saved trip that is the same as the [open] one. */
    fun savedAs(open: OpenTrip): SavedTrip? = (open.from?.key ?: open.trip.savedKey(settings.form.cabinBag)).let { key -> savedTrips.find { it.isAt(key) } }

    /** Whether a [trip] of the search on screen is one of the saved ones. */
    fun isSaved(trip: Trip): Boolean = savedAs(OpenTrip(trip, null)) != null

    /** The [trip] with how many seats are left at the price of its flights, if they've been counted. */
    fun counted(trip: Trip): Trip = counted[trip] ?: trip

    /** Counts the seats of some [trips] from a search, one trip after the other, so that the first ones on screen come first. That takes a few seconds for each. */
    suspend fun countSeats(trips: List<Trip>, checked: ClosedRange<Instant>?) = trips.forEach { withSeats(OpenTrip(it, checked)) }

    /** The open trip with how many seats are left at the price of its flights. That takes a few seconds the first time. */
    suspend fun withSeats(open: OpenTrip): Trip {
        val left = open.trip.depart.toInstant() <= Instant.now()
        if (left || open.from?.missing != null) return open.trip
        val cabinBag = open.from?.cabinBag ?: settings.form.cabinBag
        return withContext(Dispatchers.Default) { shared.rechecker.withSeats(open.trip, cabinBag, since = open.checked?.start ?: Instant.EPOCH) }.also { counted[open.trip] = it }
    }

    private val counted = mutableStateMapOf<Trip, Trip>()

    /** Saves the open trip, or removes it from the saved ones. */
    fun toggleSaved() {
        val open = openTrip ?: return
        val same = savedAs(open)
        opened = open // with its newest price, which goes from the list with it
        // One that was only just removed comes back with the price it was first saved with.
        if (same != null) trips.remove(same.key)
        else trips.add(open.from ?: SavedTrip(settings.form.route, counted(open.trip), settings.form.cabinBag, Instant.now(), open.checked?.start, search = settings.form))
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
        messages.clearTrips()
        askAgain(if (all) now else now - SavedTrips.RECENT)
    }

    /** Prices of saved trips from before [since] are asked for again. */
    private fun askAgain(since: Instant) {
        val now = Instant.now()
        if (checkingSaved?.isActive == true) return
        checkProblem = null // also when there's nothing to ask, as they may have been checked in the background since
        if (savedTrips.none { it.isDue(now, since) }) return
        checkingSaved = viewModelScope.launch {
            checking = true
            try {
                checkProblem = trips.check(since) { it.isDue(now, since) }?.advice()
            } finally {
                checking = false
            }
        }
    }

    /** Finds out whether there's a newer version of the app. */
    fun checkVersion() {
        viewModelScope.launch { updates.check() }
    }

    fun installUpdate() {
        viewModelScope.launch { updates.install() }
    }

    private fun closePeriod() {
        period = null
        saved.remove<String>(PERIOD)
    }

    fun back() {
        when {
            openTrip != null -> close()
            period != null -> closePeriod()
            else -> {
                job?.cancel()
                stopLooking()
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
        const val TRIP_DAY = "tripDay"
        const val SAVED_TRIP = "savedTrip"
        const val COUNT = "count"
    }
}
