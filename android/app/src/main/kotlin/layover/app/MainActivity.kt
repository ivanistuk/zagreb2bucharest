package layover.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.viewmodel.compose.viewModel

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            LayoverTheme {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { App() }
            }
        }
    }
}

@Composable
private fun App(model: LayoverViewModel = viewModel()) {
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
fun BackBar(title: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    TopAppBar(
        title = { Text(title) },
        navigationIcon = {
            IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_back), contentDescription = "Back") }
        },
        actions = actions,
    )
}
