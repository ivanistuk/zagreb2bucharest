package layover.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import java.time.LocalDate
import kotlinx.serialization.json.Json

class MainActivity : ComponentActivity() {
    private val model: LayoverViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // The list of recent apps starts it with the same message again.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) openFrom(intent)
        setContent {
            LayoverTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App(model) }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    override fun onStart() {
        super.onStart()
        Shared.of(this).onScreen = true
    }

    override fun onStop() {
        Shared.of(this).onScreen = false
        super.onStop()
    }

    /** Opens the trip or the search of a message that was tapped. */
    private fun openFrom(intent: Intent) {
        intent.getStringExtra(Messages.TRIP)?.let(model::openSaved)
        val search = intent.getStringExtra(Messages.SEARCH) ?: return
        // One from before an update of the app may not be readable any more.
        runCatching { Json.decodeFromString<Form>(search) to intent.getStringExtra(Messages.WEEK)?.let(LocalDate::parse) }.onSuccess { model.openSearch(it.first, it.second) }
    }
}

/** What's on screen. The key of a trip tells it from others, whatever it costs by now. */
private sealed interface Page {
    data object Form : Page
    data class Results(val search: Int, val period: Period?) : Page
    data class Trip(val key: String) : Page
}

@Composable
private fun App(model: LayoverViewModel) {
    val search = model.search
    val open = model.openTrip
    val route = model.settings.form.route
    BackHandler(enabled = search != null || open != null) { model.back() }
    // Keeps the scroll position and "Show all" while a trip is open.
    val screens = rememberSaveableStateHolder()
    val page = when {
        open != null -> Page.Trip(open.trip.key())
        search != null -> Page.Results(model.searchCount, model.period)
        else -> Page.Form
    }
    Pages(page, { if (it is Page.Trip) 3 else if (it is Page.Results) if (it.period == null) 1 else 2 else 0 }) { shown ->
        when (shown) {
            // Another trip starts at the top.
            is Page.Trip -> latest(open?.takeIf { shown == page })?.let { TripScreen(model, it, it.from?.route ?: route) }
            is Page.Results -> latest(search?.takeIf { model.searchCount == shown.search })?.let {
                screens.SaveableStateProvider("results ${shown.search} ${shown.period?.start}") { ResultsScreen(model, it, shown.period, shown.period?.text() ?: route) }
            }
            Page.Form -> screens.SaveableStateProvider("search") { SearchScreen(model) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BackBar(title: String, onBack: () -> Unit, color: Color = MaterialTheme.colorScheme.surface, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), contentDescription = "Back") }
        },
        actions = actions,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = color),
    )
}
