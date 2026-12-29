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
import androidx.compose.runtime.key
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

@Composable
private fun App(model: LayoverViewModel) {
    val search = model.search
    val open = model.openTrip
    val route = model.settings.form.route
    BackHandler(enabled = search != null || open != null) { model.back() }
    // Keeps the scroll position and "Show all" while a trip is open.
    val screens = rememberSaveableStateHolder()
    when {
        // Another trip starts at the top.
        open != null -> key(open.trip.key()) { TripScreen(model, open, open.from?.route ?: route) }
        search == null -> screens.SaveableStateProvider("search") { SearchScreen(model) }
        else -> model.period.let { period ->
            screens.SaveableStateProvider("results ${model.searchCount} ${period?.start}") { ResultsScreen(model, search, period?.text() ?: route) }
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
