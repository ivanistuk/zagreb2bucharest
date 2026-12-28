package layover.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import layover.DiskCache
import layover.FlixBus
import layover.Http
import layover.Kiwi
import layover.Planner
import layover.Result
import layover.Ryanair
import layover.SourceException
import layover.Step
import layover.Transitous
import layover.Trip

sealed interface Search {
    data class Running(val step: Step) : Search
    /** [next] is what the search is still looking for. */
    data class Done(val result: Result, val next: Step? = null) : Search
    data class Failed(val message: String) : Search
}

class LayoverViewModel(app: Application) : AndroidViewModel(app) {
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
    var searchCount = 0
        private set
    var openTrip by mutableStateOf<Trip?>(null)

    init {
        viewModelScope.launch(Dispatchers.IO) { cache.prune() }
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
        openTrip = null
        searchCount++
        search = Search.Running(Step.CITIES)
        job?.cancel()
        job = viewModelScope.launch {
            search = try {
                val result = withContext(Dispatchers.Default) {
                    planner.search(
                        query,
                        onStep = { step -> launch(Dispatchers.Main) { if (search is Search.Running) search = Search.Running(step) } },
                        onPartial = { found, next -> launch(Dispatchers.Main) { search = Search.Done(found, next) } },
                    )
                }
                Search.Done(result)
            } catch (e: SourceException) {
                Search.Failed(e.advice())
            }
        }
    }

    fun back() {
        if (openTrip != null) {
            openTrip = null
        } else {
            job?.cancel()
            search = null
        }
    }
}
